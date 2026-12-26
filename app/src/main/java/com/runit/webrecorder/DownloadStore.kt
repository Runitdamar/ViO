package com.runit.webrecorder

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Remembers unfinished downloads on disk so they survive the app being closed or killed.
 * Saved: what each download is, plus how far it got (finished chunks, or finished HLS segments).
 * Brought back as paused downloads that continue where they stopped.
 */
object DownloadStore {

    private const val FILE = "downloads.json"

    private var appCtx: Context? = null
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "download-store").also { it.isDaemon = true }
    }
    private var future: ScheduledFuture<*>? = null
    private var due = 0L
    private val fileLock = Any()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** Writes the list soon (at most once per [delayMs]); an earlier request wins over a later one. */
    @Synchronized
    fun saveSoon(delayMs: Long = 1500L) {
        if (appCtx == null) return
        val newDue = SystemClock.elapsedRealtime() + delayMs
        val f = future
        if (f != null && !f.isDone && due <= newDue) return
        f?.cancel(false)
        due = newDue
        future = worker.schedule({ saveNow() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun saveNow() {
        val ctx = appCtx ?: return
        try {
            val arr = JSONArray()
            for (item in DownloadCenter.all()) {
                val s = item.state
                if (s != VideoItem.State.QUEUED && s != VideoItem.State.DOWNLOADING && s != VideoItem.State.PAUSED) continue
                arr.put(toJson(item))
            }
            synchronized(fileLock) {
                val f = File(ctx.filesDir, FILE)
                if (arr.length() == 0) {
                    f.delete()
                    return
                }
                val tmp = File(ctx.filesDir, "$FILE.tmp")
                tmp.writeText(arr.toString())
                if (!tmp.renameTo(f)) {
                    f.delete()
                    tmp.renameTo(f)
                }
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ write

    private fun toJson(i: VideoItem): JSONObject {
        val o = JSONObject()
        o.put("id", i.id)
        o.put("url", i.url)
        o.putOpt("referer", i.referer)
        o.put("ua", i.userAgent)
        o.put("tabId", i.tabId)
        o.put("host", i.sourceHost)
        o.put("title", i.title)
        o.put("kind", i.kind.name)
        o.put("generic", i.generic)
        o.put("cat", i.cat.name)
        o.put("size", i.sizeBytes)
        o.putOpt("mime", i.mime)
        o.put("ranges", i.acceptsRanges)
        o.putOpt("fname", i.serverFileName)
        o.putOpt("finalUrl", i.finalUrl)
        o.put("dur", i.durationMs)
        o.put("bitrate", i.bitrate)
        o.put("w", i.width)
        o.put("h", i.height)
        o.put("progress", i.progress)
        o.put("doneBytes", i.doneBytes)
        o.putOpt("etag", i.etag)
        o.putOpt("lastMod", i.lastModified)

        val v = i.chosenVariant
        if (v != null) {
            val vo = JSONObject()
            vo.put("url", v.url)
            vo.put("bw", v.bandwidth)
            vo.put("w", v.width)
            vo.put("h", v.height)
            vo.put("codecs", v.codecs)
            vo.putOpt("ag", v.audioGroup)
            o.put("variant", vo)
        }

        when (val st = i.engineState) {
            is DirectState -> {
                val d = JSONObject()
                d.put("total", st.total)
                d.put("chunk", st.chunkSize)
                d.putOpt("validator", st.validator)
                val done = JSONArray()
                for (k in 0 until st.chunks) done.put(st.done.get(k))
                d.put("done", done)
                o.put("direct", d)
            }
            is HlsDownloader.State -> {
                val h = JSONObject()
                val tracks = JSONArray()
                for (t in st.tracks) {
                    val c = t.commit
                    val to = JSONObject()
                    to.put("next", c.next)
                    to.put("len", c.bytes)
                    to.put("segs", t.media.segments.size)
                    tracks.put(to)
                }
                h.put("tracks", tracks)
                o.put("hls", h)
            }
        }
        return o
    }

    // ------------------------------------------------------------------ read

    /** The saved downloads, each one paused and ready to resume. Missing files are dropped quietly. */
    fun load(): List<VideoItem> {
        val ctx = appCtx ?: return emptyList()
        val out = ArrayList<VideoItem>()
        try {
            val f = File(ctx.filesDir, FILE)
            if (!f.exists()) return out
            val arr = JSONArray(f.readText())
            for (k in 0 until arr.length()) {
                try {
                    out.add(fromJson(ctx, arr.getJSONObject(k)))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun fromJson(ctx: Context, o: JSONObject): VideoItem {
        val item = VideoItem(
            o.getInt("id"),
            o.getString("url"),
            o.optString("referer", "").ifEmpty { null },
            o.getString("ua"),
            o.optInt("tabId", -1),
            o.optString("host", ""),
            o.optString("title", "")
        )
        VideoItem.Kind.values().firstOrNull { it.name == o.optString("kind") }?.let { item.kind = it }
        item.generic = o.optBoolean("generic", false)
        Cat.values().firstOrNull { it.name == o.optString("cat") }?.let { item.cat = it }
        item.sizeBytes = o.optLong("size", -1L)
        item.mime = o.optString("mime", "").ifEmpty { null }
        item.acceptsRanges = o.optBoolean("ranges", false)
        item.serverFileName = o.optString("fname", "").ifEmpty { null }
        item.finalUrl = o.optString("finalUrl", "").ifEmpty { null }
        item.durationMs = o.optLong("dur", 0L)
        item.bitrate = o.optLong("bitrate", 0L)
        item.width = o.optInt("w", 0)
        item.height = o.optInt("h", 0)
        item.progress = o.optInt("progress", 0)
        item.doneBytes = o.optLong("doneBytes", 0L)
        item.etag = o.optString("etag", "").ifEmpty { null }
        item.lastModified = o.optString("lastMod", "").ifEmpty { null }

        o.optJSONObject("variant")?.let { v ->
            item.chosenVariant = HlsVariant(
                v.getString("url"),
                v.optLong("bw", 0L),
                v.optInt("w", 0),
                v.optInt("h", 0),
                v.optString("codecs", ""),
                v.optString("ag", "").ifEmpty { null }
            )
        }

        val dir = DownloadCenter.tempDir(ctx)
        var restored = false
        val d = o.optJSONObject("direct")
        if (d != null) {
            val file = File(dir, "${item.id}.part")
            val total = d.getLong("total")
            val doneArr = d.getJSONArray("done")
            if (file.exists() && file.length() == total && doneArr.length() > 0) {
                val done = AtomicLongArray(doneArr.length())
                for (k in 0 until doneArr.length()) done.set(k, doneArr.getLong(k))
                item.engineState = DirectState(
                    total,
                    d.getLong("chunk"),
                    done,
                    file,
                    d.optString("validator", "").ifEmpty { null }
                )
                restored = true
            } else {
                file.delete()
            }
        }
        val h = o.optJSONObject("hls")
        if (h != null) {
            item.hlsResume = h
            restored = true
        }
        if (!restored) {
            item.progress = 0
            item.doneBytes = 0L
        }

        item.state = VideoItem.State.PAUSED
        item.message = ""
        item.autoPaused = false
        return item
    }
}
