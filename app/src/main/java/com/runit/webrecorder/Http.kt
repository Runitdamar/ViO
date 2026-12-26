package com.runit.webrecorder

import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Small HTTP helper: manual redirects (including http -> https), cookies, referer, user agent.
 * When a site answers 403 it retries with other Referer / Origin combinations and remembers the one that worked.
 */
object Http {

    class Opened(val conn: HttpURLConnection, val finalUrl: String)

    private const val PROFILES = 5

    /** Header profile that worked last time, per host. */
    private val workingProfile = ConcurrentHashMap<String, Int>()

    /** Headers the page itself sent to a host (Origin, Authorization, x-*), replayed on downloads. */
    private val pageHeaders = ConcurrentHashMap<String, Map<String, String>>()

    fun cookieFor(url: String): String? {
        return try {
            CookieManager.getInstance().getCookie(url)
        } catch (_: Exception) {
            null
        }
    }

    private fun hostOf(url: String): String = try {
        URL(url).host.lowercase()
    } catch (_: Exception) {
        ""
    }

    private fun originOf(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return try {
            val u = URL(url)
            val port = if (u.port != -1 && u.port != u.defaultPort) ":" + u.port else ""
            u.protocol + "://" + u.host + port
        } catch (_: Exception) {
            null
        }
    }

    /** Remembers the interesting request headers the page used for [url] (called for every sniffed request). */
    fun remember(url: String, headers: Map<String, String>?) {
        if (headers.isNullOrEmpty()) return
        val keep = HashMap<String, String>()
        for ((k, v) in headers) {
            val lk = k.lowercase()
            if (lk == "origin" || lk == "authorization" || (lk.startsWith("x-") && lk != "x-requested-with")) {
                keep[k] = v
            }
        }
        if (keep.isEmpty()) return
        val host = hostOf(url)
        if (host.isEmpty()) return
        if (pageHeaders.size > 200) pageHeaders.clear()
        pageHeaders[host] = keep
    }

    private fun openOnce(
        url: String,
        ua: String,
        referer: String?,
        range: String?,
        ifRange: String?,
        connectMs: Int,
        readMs: Int,
        profile: Int
    ): Opened {
        var current = url
        var hops = 0
        while (true) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", ua)
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")

            val refOrigin = originOf(referer)
            val hostOrigin = originOf(current)
            var ref: String? = null
            var origin: String? = null
            when (profile) {
                0 -> ref = referer
                1 -> {
                    ref = referer
                    origin = refOrigin
                }
                2 -> {
                    if (refOrigin != null) ref = "$refOrigin/"
                    origin = refOrigin
                }
                3 -> {}
                else -> {
                    if (hostOrigin != null) ref = "$hostOrigin/"
                    origin = hostOrigin
                }
            }
            if (profile == 0) {
                val extra = pageHeaders[hostOf(current)]
                if (extra != null) for ((k, v) in extra) conn.setRequestProperty(k, v)
            }
            if (!ref.isNullOrEmpty()) conn.setRequestProperty("Referer", ref)
            if (!origin.isNullOrEmpty()) conn.setRequestProperty("Origin", origin)

            val cookie = cookieFor(current)
            if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)
            if (range != null) {
                conn.setRequestProperty("Range", range)
                if (!ifRange.isNullOrEmpty()) conn.setRequestProperty("If-Range", ifRange)
            }

            val code = conn.responseCode
            if (code in 300..399 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrEmpty() || ++hops > 8) throw IOException("too many redirects")
                current = HlsParser.resolve(current, loc)
                continue
            }
            return Opened(conn, current)
        }
    }

    /**
     * Opens [url] and follows up to 8 redirects. The caller must disconnect the connection.
     * [range] is a full Range header value such as "bytes=0-99", or null.
     * [ifRange] (a strong ETag or a Last-Modified date) makes the server send the whole file if it changed.
     */
    fun open(
        url: String,
        ua: String,
        referer: String?,
        range: String?,
        connectMs: Int = 12000,
        readMs: Int = 25000,
        ifRange: String? = null
    ): Opened {
        val host = hostOf(url)
        val first = workingProfile[host] ?: 0
        val order = ArrayList<Int>()
        order.add(first)
        for (i in 0 until PROFILES) if (i != first) order.add(i)

        var last: Opened? = null
        for (p in order) {
            val o = openOnce(url, ua, referer, range, ifRange, connectMs, readMs, p)
            val code = o.conn.responseCode
            if (code != 403) {
                if (p != first) workingProfile[host] = p
                else if (code in 200..299 && p != 0) workingProfile[host] = p
                return o
            }
            last?.conn?.disconnect()
            last = o
        }
        return last!!
    }

    fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun getBytes(url: String, ua: String, referer: String?, maxBytes: Int = 4_000_000): ByteArray {
        val o = open(url, ua, referer, null)
        try {
            val code = o.conn.responseCode
            if (code !in 200..299) throw HttpFail(code)
            return o.conn.inputStream.use { readLimited(it, maxBytes) }
        } finally {
            o.conn.disconnect()
        }
    }

    /** Like [getBytes] but tries again (with a short wait) on network errors and server hiccups. */
    fun getBytesRetry(url: String, ua: String, referer: String?, maxBytes: Int = 4_000_000, tries: Int = 3): ByteArray {
        var attempt = 0
        while (true) {
            try {
                return getBytes(url, ua, referer, maxBytes)
            } catch (e: HttpFail) {
                attempt++
                if (!e.retryable() || attempt >= tries) throw e
            } catch (e: IOException) {
                attempt++
                if (attempt >= tries) throw e
            }
            Thread.sleep(600L * attempt)
        }
    }

    fun getText(url: String, ua: String, referer: String?, maxBytes: Int = 2_000_000): String =
        String(getBytesRetry(url, ua, referer, maxBytes), Charsets.UTF_8)
}
