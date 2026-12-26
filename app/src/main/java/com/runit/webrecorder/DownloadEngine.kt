package com.runit.webrecorder

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/** Thrown when the user paused (kind 1), cancelled (kind 2) or the network / Wi-Fi went away (kind 3). */
class Interrupted(val kind: Int) : Exception("interrupted")

/** The server ignored a Range request: fall back to one plain stream. */
class RangeUnsupported : IOException("range not supported")

/** The file changed on the server since the first part was downloaded. */
class SourceChanged : IOException("file changed on the server")

class HttpFail(val code: Int) : IOException(
    when (code) {
        401, 403 -> "Blocked by the site (HTTP $code). Play the video again, then retry"
        404, 410 -> "Link expired (HTTP $code). Play the video again, then retry"
        else -> "HTTP $code"
    }
) {
    fun retryable(): Boolean = code >= 500 || code == 429 || code == 408
}

/** Keeps item.progress / speed / ETA up to date, throttled. */
class Tracker(private val item: VideoItem, @Volatile var total: Long) {
    private val done = AtomicLong(0)
    private val meter = SpeedMeter()
    private val started = System.currentTimeMillis()
    private var lastTick = 0L

    @Volatile private var segDone = 0
    @Volatile private var segTotal = 0

    fun setDone(n: Long) {
        done.set(n)
    }

    fun add(n: Long) {
        done.addAndGet(n)
        tick(false)
    }

    fun setSegments(d: Int, t: Int) {
        segDone = d
        segTotal = t
        tick(true)
    }

    @Synchronized
    fun tick(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastTick < 350) return
        lastTick = now
        val d = done.get()
        meter.add(now, d)
        item.doneBytes = d
        item.speedBps = meter.speed()
        if (total > 0) {
            item.progress = (d * 100 / total).toInt().coerceIn(0, 100)
            item.etaSec = if (item.speedBps > 0) (total - d) / item.speedBps else -1L
        } else if (segTotal > 0) {
            item.progress = (segDone * 100 / segTotal).coerceIn(0, 100)
            item.etaSec = if (segDone > 0) {
                ((now - started) / 1000.0 * (segTotal - segDone) / segDone).toLong()
            } else -1L
        } else {
            item.progress = -1
            item.etaSec = -1L
        }
        DownloadCenter.onChange?.invoke()
        DownloadStore.saveSoon()
    }
}

fun checkControl(item: VideoItem) {
    val c = item.control
    if (c != 0) throw Interrupted(c)
    if (!NetMonitor.allowed()) throw Interrupted(3)
}

/** Sleeps in short slices so pause / cancel react quickly. */
fun sleepControlled(item: VideoItem, ms: Long) {
    var left = ms
    while (left > 0) {
        checkControl(item)
        val s = minOf(200L, left)
        Thread.sleep(s)
        left -= s
    }
}

object Naming {
    private val VIDEO_EXTS = listOf("mp4", "webm", "mkv", "mov", "m4v", "3gp")

    fun baseName(item: VideoItem): String {
        var base = DownloadUtil.cleanFileBase(item.title)
        val generic = base.isEmpty() || Regex("Video \\d+").matches(base)
        if (generic) {
            val sn = item.serverFileName
            if (sn != null) {
                val b = DownloadUtil.cleanFileBase(sn.substringBeforeLast('.', sn))
                if (b.length >= 3) base = b
            }
        }
        if (base.isEmpty()) base = "video"
        return base
    }

    fun directExt(item: VideoItem): String {
        val fromServer = item.serverFileName?.substringAfterLast('.', "")?.lowercase(Locale.US)
        if (fromServer != null && fromServer in VIDEO_EXTS) return fromServer
        val path = item.url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val fromUrl = path.substringAfterLast('.', "")
        if (fromUrl in VIDEO_EXTS) return fromUrl
        val m = item.mime ?: ""
        return when {
            m.contains("webm") -> "webm"
            m.contains("matroska") -> "mkv"
            m.contains("quicktime") -> "mov"
            m.contains("3gpp") -> "3gp"
            else -> "mp4"
        }
    }

    /** File name (with extension) for a finished download. */
    fun finalName(item: VideoItem, ext: String): String {
        if (!item.generic) return baseName(item) + "." + ext
        val sn = item.serverFileName ?: item.title
        val stem = DownloadUtil.cleanFileBase(sn.substringBeforeLast('.', sn)).ifEmpty { "file" }
        val e = if (sn.contains('.')) {
            sn.substringAfterLast('.')
        } else {
            // no extension in the name: use the one that goes with the file type, else .bin
            val m = item.mime
            val fromMime = if (m != null) android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m) else null
            fromMime ?: "bin"
        }
        return "$stem.${e.ifEmpty { "bin" }}"
    }

    fun mimeFor(ext: String): String = when (ext) {
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "ts" -> "video/mp2t"
        else -> "video/mp4"
    }
}

/** Moves a finished temp file into the public folder for its category (Movies/WebRecorder, Music/Vio ...). */
object Publisher {

    /** Removes characters Android refuses in file names and keeps the extension short and plain. */
    fun sanitizeName(name: String): String {
        val dot = name.lastIndexOf('.')
        val rawStem = if (dot > 0) name.substring(0, dot) else name
        val rawExt = if (dot > 0) name.substring(dot + 1) else ""
        val stem = DownloadUtil.cleanFileBase(rawStem, 100).trimStart('.').ifEmpty { "file" }
        val ext = rawExt.filter { it.isLetterOrDigit() && it.code < 128 }.take(8).lowercase(Locale.US)
        return if (ext.isEmpty()) stem else "$stem.$ext"
    }

    private fun uniqueName(name: String): String {
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        val tag = (1000 + java.util.Random().nextInt(9000)).toString()
        return if (ext.isEmpty()) "$stem $tag" else "$stem $tag.$ext"
    }

    private class Attempt(val collection: android.net.Uri, val folder: String, val name: String, val mime: String)

    fun publish(ctx: Context, src: File, displayName: String, mime: String, cat: Cat = Cat.VIDEO): String {
        val name = sanitizeName(displayName)
        if (Build.VERSION.SDK_INT >= 29) return publishScoped(ctx, src, name, mime, cat)

        val dir = Library.legacyDir(ctx, cat)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("Can't create the folder ${dir.name}. Check the storage permission")
        }
        var f = File(dir, name)
        var n = 1
        val stem = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "")
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext")
            n++
        }
        try {
            src.inputStream().use { i -> f.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
        } catch (e: IOException) {
            f.delete()
            throw explain(e)
        }
        return f.name
    }

    private fun explain(e: IOException): IOException {
        val m = e.message ?: ""
        return if (m.contains("ENOSPC") || m.contains("No space left", true)) {
            IOException("Not enough storage space")
        } else e
    }

    private fun publishScoped(ctx: Context, src: File, name: String, mime: String, cat: Cat): String {
        val resolver = ctx.contentResolver
        val folder = Library.folder(cat)
        val unique = uniqueName(name)
        // Try the normal place first, then fall back step by step: another name, then the Downloads folder
        val attempts = listOf(
            Attempt(Library.collection(cat), folder, name, mime),
            Attempt(Library.collection(cat), folder, unique, mime),
            Attempt(MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS + "/Vio", name, mime),
            Attempt(MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS + "/Vio", unique, "application/octet-stream")
        )
        var lastError: Exception? = null
        for (a in attempts) {
            var uri: android.net.Uri? = null
            try {
                val values = ContentValues()
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, a.name)
                values.put(MediaStore.MediaColumns.MIME_TYPE, a.mime)
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, a.folder)
                values.put(MediaStore.MediaColumns.IS_PENDING, 1)
                uri = resolver.insert(a.collection, values)
            } catch (e: Exception) {
                lastError = e
            }
            if (uri == null) continue

            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot open file")
                out.use { o -> src.inputStream().use { it.copyTo(o, 256 * 1024) } }
                val upd = ContentValues()
                upd.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, upd, null, null)
                return a.name
            } catch (e: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                if (e is IOException) {
                    val x = explain(e)
                    if (x !== e) throw x // out of space: another place won't help
                }
                lastError = e
            }
        }
        val why = lastError?.message?.takeIf { it.isNotBlank() }
        throw IOException(
            "Couldn't save the file to $folder" + (if (why != null) " ($why)" else "") +
                ". Try again, or free some storage"
        )
    }
}

/**
 * Resume data of a plain file download: the file is cut into chunks, workers take the next free chunk,
 * and [done] holds how many bytes of each chunk are already on disk.
 */
class DirectState(
    val total: Long,
    val chunkSize: Long,
    val done: AtomicLongArray,
    val file: File,
    val validator: String?
) {
    val chunks: Int get() = done.length()
    fun start(i: Int): Long = i * chunkSize
    fun len(i: Int): Long = minOf(chunkSize, total - start(i))
}

/** Downloads a plain video file with several parallel range connections, retries and resume. */
object DirectDownloader {

    fun download(item: VideoItem, dir: File, tracker: Tracker, retried: Boolean = false): File {
        MetadataFetcher.probeNow(item)
        val total = item.sizeBytes
        val canSplit = total > 0 && item.acceptsRanges

        if (canSplit) {
            try {
                return multi(item, dir, tracker, total)
            } catch (e: RangeUnsupported) {
                item.engineState = null
                File(dir, "${item.id}.part").delete()
                // fall through to a single stream
            } catch (e: SourceChanged) {
                item.engineState = null
                File(dir, "${item.id}.part").delete()
                if (retried) throw IOException("The file keeps changing on the server. Try again later")
                // start over once with fresh size and validator
                item.etag = null
                item.lastModified = null
                item.sizeBytes = -1L
                item.probeState = 0
                tracker.setDone(0)
                return download(item, dir, tracker, true)
            }
        }
        return single(item, dir, tracker)
    }

    private fun multi(item: VideoItem, dir: File, tracker: Tracker, total: Long): File {
        val workers = DownloadUtil.connectionsFor(total, Settings.connections)
        var st = item.engineState as? DirectState
        val v = item.validator()
        val stale = st != null && st.validator != null && v != null && st.validator != v
        if (st == null || stale || st.total != total || !st.file.exists()) {
            if (st != null) st.file.delete()
            if (dir.usableSpace < total + total / 10) throw IOException("Not enough storage space")
            dir.mkdirs()
            val file = File(dir, "${item.id}.part")
            try {
                RandomAccessFile(file, "rw").use { it.setLength(total) }
            } catch (e: IOException) {
                file.delete()
                throw IOException("Can't create the temporary file (" + (e.message ?: "storage error") + ")")
            }
            val chunk = DownloadUtil.chunkSizeFor(total, workers)
            val n = ((total + chunk - 1) / chunk).toInt()
            st = DirectState(total, chunk, AtomicLongArray(n), file, v)
            item.engineState = st
        }
        val state = st

        var already = 0L
        for (i in 0 until state.chunks) already += state.done.get(i)
        tracker.total = total
        tracker.setDone(already)
        tracker.tick(true)

        val abort = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)
        val cursor = AtomicInteger(0)
        val url = item.finalUrl ?: item.url

        var remaining = 0
        for (i in 0 until state.chunks) if (state.done.get(i) < state.len(i)) remaining++
        val threadCount = minOf(workers, remaining).coerceAtLeast(1)
        val threads = ArrayList<Thread>()
        for (w in 0 until threadCount) {
            val t = Thread {
                try {
                    while (!abort.get()) {
                        val i = cursor.getAndIncrement()
                        if (i >= state.chunks) break
                        if (state.done.get(i) >= state.len(i)) continue
                        runChunk(item, state, i, url, tracker, abort)
                    }
                } catch (e: Throwable) {
                    error.compareAndSet(null, e)
                    abort.set(true)
                }
            }
            t.isDaemon = true
            t.start()
            threads.add(t)
        }
        for (t in threads) t.join()
        tracker.tick(true)

        val err = error.get()
        if (err != null) throw err

        for (i in 0 until state.chunks) {
            if (state.done.get(i) < state.len(i)) throw IOException("Download incomplete")
        }
        item.engineState = null
        return state.file
    }

    private fun runChunk(
        item: VideoItem,
        st: DirectState,
        i: Int,
        url: String,
        tracker: Tracker,
        abort: AtomicBoolean
    ) {
        val chunkStart = st.start(i)
        val len = st.len(i)
        val chunkEnd = chunkStart + len - 1
        val buf = ByteArray(64 * 1024)
        var attempt = 0

        while (true) {
            if (abort.get()) return
            checkControl(item)
            val have = st.done.get(i)
            if (have >= len) return
            val start = chunkStart + have
            try {
                val o = Http.open(url, item.userAgent, item.referer, "bytes=$start-$chunkEnd", 15000, 20000, st.validator)
                try {
                    val code = o.conn.responseCode
                    if (code == 416 && st.validator != null) throw SourceChanged()
                    if (code == 200 && !(start == 0L && st.chunks == 1)) {
                        // The server sent the whole file: it ignored Range, or the file changed (If-Range)
                        if (st.validator != null) throw SourceChanged() else throw RangeUnsupported()
                    }
                    if (code != 200 && code != 206) throw HttpFail(code)

                    RandomAccessFile(st.file, "rw").use { raf ->
                        raf.seek(start)
                        o.conn.inputStream.use { input ->
                            var left = chunkEnd - start + 1
                            while (left > 0) {
                                if (abort.get()) return
                                checkControl(item)
                                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (n < 0) break
                                Throttle.acquire(item, n)
                                raf.write(buf, 0, n)
                                st.done.addAndGet(i, n.toLong())
                                left -= n
                                tracker.add(n.toLong())
                                attempt = 0
                            }
                        }
                    }
                } finally {
                    o.conn.disconnect()
                }
                if (st.done.get(i) >= len) return
                throw IOException("Connection closed early")
            } catch (e: Interrupted) {
                throw e
            } catch (e: RangeUnsupported) {
                throw e
            } catch (e: SourceChanged) {
                throw e
            } catch (e: Exception) {
                if (e is HttpFail && !e.retryable()) throw e
                if (e is java.io.FileNotFoundException) throw IOException("Can't write the temporary file", e)
                attempt++
                if (attempt > DownloadUtil.MAX_RETRIES) throw e
                sleepControlled(item, 1000L * attempt) // also stops early if the network is gone
            }
        }
    }

    private fun single(item: VideoItem, dir: File, tracker: Tracker): File {
        dir.mkdirs()
        val file = File(dir, "${item.id}.part")
        file.delete()
        val o = Http.open(item.finalUrl ?: item.url, item.userAgent, item.referer, null, 15000, 30000)
        try {
            val code = o.conn.responseCode
            if (code !in 200..299) throw HttpFail(code)
            val total = o.conn.contentLengthLong
            tracker.total = total
            tracker.setDone(0)
            if (total > 0 && dir.usableSpace < total + total / 10) throw IOException("Not enough storage space")
            val buf = ByteArray(64 * 1024)
            var got = 0L
            o.conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    while (true) {
                        checkControl(item)
                        val n = input.read(buf)
                        if (n < 0) break
                        Throttle.acquire(item, n)
                        out.write(buf, 0, n)
                        got += n
                        tracker.add(n.toLong())
                    }
                }
            }
            if (got == 0L) throw IOException("Empty file")
            if (total > 0 && got < total) throw IOException("Download incomplete")
            tracker.tick(true)
            return file
        } catch (e: Exception) {
            if (e is Interrupted || e is IOException) file.delete() // a plain stream cannot resume
            throw e
        } finally {
            o.conn.disconnect()
        }
    }
}
