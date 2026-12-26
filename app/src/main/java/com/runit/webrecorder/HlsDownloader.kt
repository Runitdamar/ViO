package com.runit.webrecorder

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads an HLS or DASH stream (VOD): parallel segment fetching, AES-128 decryption, optional separate
 * audio stream, then joins everything into an MP4. DASH manifests are turned into the same segment lists.
 * Progress is committed after every written segment so the download can resume after a restart.
 */
object HlsDownloader {

    private fun window(): Int {
        val c = Settings.connections
        return if (c <= 0) 4 else c.coerceIn(2, 8)
    }

    /** How far a track got: segments written, and the file length that goes with them. */
    class Commit(val next: Int, val bytes: Long)

    class Track(val media: HlsMedia, val file: File, val ext: String? = null) {
        @Volatile var commit = Commit(0, 0L)
        val next: Int get() = commit.next
        val whole: Boolean get() = media.segments.size == 1 && media.keys.isEmpty()
    }

    class State(val tracks: List<Track>, val keys: ConcurrentHashMap<String, ByteArray>)

    /** Returns the finished temp file and its extension ("mp4" or "ts"). */
    fun download(item: VideoItem, dir: File, tracker: Tracker): Pair<File, String> {
        var st = item.engineState as? State
        if (st == null) {
            st = if (item.kind == VideoItem.Kind.DASH) planDash(item, dir) else plan(item, dir)
            item.engineState = st
            applyResume(item, st)
        }
        val state = st
        tracker.total = -1L

        val est = if (item.bitrate > 0 && item.durationMs > 0) item.bitrate / 8 * (item.durationMs / 1000) else 80_000_000L
        if (dir.usableSpace < est * 2) throw IOException("Not enough storage space")

        val totalSegs = state.tracks.sumOf { it.media.segments.size }
        // A stream that is just whole files can show real byte progress
        if (state.tracks.all { it.whole }) {
            var sum = 0L
            for (t in state.tracks) {
                val n = wholeLength(item, t.media.segments[0].url)
                if (n <= 0) {
                    sum = -1L
                    break
                }
                sum += n
            }
            if (sum > 0) {
                if (dir.usableSpace < sum + sum / 10) throw IOException("Not enough storage space")
                tracker.total = sum
            }
        }
        var base = 0L
        for (t in state.tracks) base += if (t.whole) t.file.length() else 0L
        if (tracker.total > 0) tracker.setDone(base)
        tracker.setSegments(state.tracks.sumOf { it.next }, totalSegs)
        for (t in state.tracks) {
            if (t.whole) downloadWhole(item, t, tracker) else downloadTrack(item, t, state, tracker, totalSegs)
        }

        // Join into one MP4
        item.message = "Merging..."
        item.speedBps = 0
        item.etaSec = -1
        DownloadCenter.onChange?.invoke()

        val v = state.tracks[0].file
        val a = state.tracks.getOrNull(1)?.file
        val out = File(dir, "${item.id}.mp4")
        out.delete()
        val ok = Remuxer.remux(v, a, out, item.durationMs, { item.progress = it }, { item.control == 2 })
        if (item.control == 2) {
            out.delete()
            throw Interrupted(2)
        }
        if (ok) {
            for (t in state.tracks) t.file.delete()
            item.engineState = null
            return Pair(out, "mp4")
        }
        out.delete()
        if (a == null) {
            item.engineState = null
            val t0 = state.tracks[0]
            val fmp4 = t0.media.map != null
            return Pair(v, t0.ext ?: if (fmp4) "mp4" else "ts")
        }
        throw IOException("Couldn't merge audio and video")
    }

    // ------------------------------------------------------------------ planning

    private fun plan(item: VideoItem, dir: File): State {
        val ua = item.userAgent
        val ref = item.referer
        val text = Http.getText(item.url, ua, ref)
        var mediaText = text
        var base = item.url
        var audioUrl: String? = null
        if (HlsParser.isMaster(text)) {
            val master = HlsParser.parseMaster(text, item.url)
            val variant = item.chosenVariant ?: master.best() ?: throw IOException("No streams in playlist")
            base = variant.url
            mediaText = Http.getText(variant.url, ua, ref)
            audioUrl = master.audioFor(variant)?.url
        }
        val media = HlsParser.parseMedia(mediaText, base)
        validate(media)

        val tracks = ArrayList<Track>()
        val vf = File(dir, "${item.id}_v.bin")
        if (item.hlsResume == null) vf.delete()
        tracks.add(Track(media, vf))
        if (audioUrl != null) {
            val am = HlsParser.parseMedia(Http.getText(audioUrl, ua, ref), audioUrl)
            validate(am)
            val af = File(dir, "${item.id}_a.bin")
            if (item.hlsResume == null) af.delete()
            tracks.add(Track(am, af))
        }
        return State(tracks, ConcurrentHashMap())
    }

    private fun planDash(item: VideoItem, dir: File): State {
        dir.mkdirs()
        val text = Http.getText(item.url, item.userAgent, item.referer)
        val mf = DashParser.parse(text, item.url)
        if (mf.live) throw IOException("Live streams aren't supported yet")
        if (mf.drm) throw IOException("Protected stream (DRM) can't be downloaded")
        val wanted = item.chosenVariant?.url?.substringAfter("#rep=", "") ?: ""
        val v = (if (wanted.isNotEmpty()) mf.videos.firstOrNull { it.id == wanted } else null) ?: mf.bestVideo()
        val a = mf.audioFor(v)

        fun extOf(r: DashRep) = if (r.mime.contains("webm")) "webm" else "mp4"
        val tracks = ArrayList<Track>()
        if (v != null) {
            val vf = File(dir, "${item.id}_v.bin")
            if (item.hlsResume == null) vf.delete()
            tracks.add(Track(v.media, vf, extOf(v)))
            if (a != null) {
                val af = File(dir, "${item.id}_a.bin")
                if (item.hlsResume == null) af.delete()
                tracks.add(Track(a.media, af, extOf(a)))
            }
        } else if (a != null) {
            val af = File(dir, "${item.id}_v.bin")
            if (item.hlsResume == null) af.delete()
            tracks.add(Track(a.media, af, extOf(a)))
        }
        if (tracks.isEmpty()) throw IOException("No streams in manifest")
        return State(tracks, ConcurrentHashMap())
    }

    /** Takes over the progress loaded from disk, if it still matches the playlist and the files. */
    private fun applyResume(item: VideoItem, st: State) {
        val saved = item.hlsResume ?: return
        item.hlsResume = null
        try {
            val arr = saved.optJSONArray("tracks")
            var ok = arr != null && arr.length() == st.tracks.size
            val commits = ArrayList<Commit>()
            if (ok) {
                for ((i, t) in st.tracks.withIndex()) {
                    val o = arr!!.getJSONObject(i)
                    val next = o.getInt("next")
                    val len = o.getLong("len")
                    val segs = o.getInt("segs")
                    if (segs != t.media.segments.size || next < 0 || next > segs || !t.file.exists() || t.file.length() < len) {
                        ok = false
                        break
                    }
                    commits.add(Commit(next, len))
                }
            }
            if (ok) {
                for ((i, t) in st.tracks.withIndex()) {
                    val c = commits[i]
                    if (t.file.length() > c.bytes) {
                        java.io.RandomAccessFile(t.file, "rw").use { it.setLength(c.bytes) }
                    }
                    t.commit = c
                }
                return
            }
        } catch (_: Exception) {
        }
        for (t in st.tracks) {
            t.file.delete()
            t.commit = Commit(0, 0L)
        }
        item.progress = 0
        item.doneBytes = 0
    }

    /** Size of a whole-file stream part, or -1 when the server doesn't say. */
    private fun wholeLength(item: VideoItem, url: String): Long {
        return try {
            val o = Http.open(url, item.userAgent, item.referer, "bytes=0-0", 10000, 10000)
            try {
                val code = o.conn.responseCode
                val cr = o.conn.getHeaderField("Content-Range")
                when {
                    code == 206 && cr != null && cr.contains("/") -> cr.substringAfter('/').trim().toLongOrNull() ?: -1L
                    code == 200 -> o.conn.contentLengthLong
                    else -> -1L
                }
            } finally {
                o.conn.disconnect()
            }
        } catch (_: Exception) {
            -1L
        }
    }

    private fun validate(m: HlsMedia) {
        if (m.segments.isEmpty()) throw IOException("Playlist has no video")
        if (!m.ended) throw IOException("Live streams aren't supported yet")
        if (m.keys.any { it.method != "AES-128" }) throw IOException("Protected stream (DRM) can't be downloaded")
    }

    // ------------------------------------------------------------------ downloading

    private fun downloadTrack(item: VideoItem, track: Track, st: State, tracker: Tracker, totalSegs: Int) {
        val m = track.media
        val n = m.segments.size
        val win = window()
        val ex = Executors.newFixedThreadPool(win)
        try {
            FileOutputStream(track.file, true).use { out ->
                var written = track.file.length()
                if (m.map != null && written == 0L) {
                    val mp = m.map
                    val init = fetch(item, mp.url, mp.offset, mp.length, tracker)
                    out.write(init)
                    written += init.size
                    track.commit = Commit(0, written)
                }
                val pending = ArrayDeque<Future<ByteArray>>()
                var submit = track.next
                while (track.next < n) {
                    checkControl(item)
                    while (pending.size < win && submit < n) {
                        val idx = submit
                        pending.addLast(ex.submit(Callable { segment(item, m, idx, st, tracker) }))
                        submit++
                    }
                    val data = try {
                        pending.removeFirst().get()
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                    out.write(data)
                    written += data.size
                    track.commit = Commit(track.next + 1, written)
                    var done = 0
                    for (t in st.tracks) done += t.next
                    tracker.setSegments(done, totalSegs)
                }
            }
        } finally {
            ex.shutdownNow()
        }
    }

    /** A track that is one plain file: stream it straight to disk (no memory buffer), resuming with Range. */
    private fun downloadWhole(item: VideoItem, track: Track, tracker: Tracker) {
        if (track.next >= 1) return
        val seg = track.media.segments[0]
        val buf = ByteArray(64 * 1024)
        var attempt = 0
        while (true) {
            checkControl(item)
            var have = track.file.length()
            try {
                val range = if (have > 0) "bytes=$have-" else null
                val o = Http.open(seg.url, item.userAgent, item.referer, range, 15000, 20000)
                try {
                    val code = o.conn.responseCode
                    if (code == 416 && have > 0) {
                        // already complete
                        track.commit = Commit(1, have)
                        return
                    }
                    if (code != 200 && code != 206) throw HttpFail(code)
                    var append = true
                    if (have > 0 && code == 200) {
                        // the server ignored Range: start this file over
                        tracker.add(-have)
                        have = 0
                        append = false
                    }
                    FileOutputStream(track.file, append).use { out ->
                        o.conn.inputStream.use { input ->
                            while (true) {
                                checkControl(item)
                                val r = input.read(buf)
                                if (r < 0) break
                                Throttle.acquire(item, r)
                                out.write(buf, 0, r)
                                have += r
                                track.commit = Commit(0, have)
                                tracker.add(r.toLong())
                                attempt = 0
                            }
                        }
                    }
                } finally {
                    o.conn.disconnect()
                }
                track.commit = Commit(1, have)
                tracker.setSegments(1, 1)
                return
            } catch (e: Interrupted) {
                throw e
            } catch (e: Exception) {
                if (e is HttpFail && !e.retryable()) throw e
                attempt++
                if (attempt > DownloadUtil.MAX_RETRIES) throw e
                sleepControlled(item, 1000L * attempt)
            }
        }
    }

    private fun segment(item: VideoItem, m: HlsMedia, idx: Int, st: State, tracker: Tracker): ByteArray {
        val seg = m.segments[idx]
        val data = fetch(item, seg.url, seg.offset, seg.length, tracker)
        if (seg.keyIndex < 0) return data
        val key = m.keys[seg.keyIndex]
        val uri = key.uri ?: throw IOException("Missing key")
        val keyBytes = st.keys[uri] ?: run {
            val k = fetch(item, uri, -1, -1, tracker)
            if (k.size != 16) throw IOException("Bad key")
            st.keys[uri] = k
            k
        }
        val iv = key.iv ?: DownloadUtil.ivFromSequence(m.mediaSequence + idx)
        return try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            c.doFinal(data)
        } catch (e: Exception) {
            throw IOException("Couldn't decrypt video")
        }
    }

    private fun fetch(item: VideoItem, url: String, off: Long, len: Long, tracker: Tracker): ByteArray {
        var attempt = 0
        while (true) {
            checkControl(item)
            try {
                val range = if (off >= 0 && len > 0) "bytes=$off-${off + len - 1}" else null
                val o = Http.open(url, item.userAgent, item.referer, range, 15000, 20000)
                try {
                    val code = o.conn.responseCode
                    if (code != 200 && code != 206) throw HttpFail(code)
                    if (range != null && code == 200) throw IOException("Range not supported")
                    val out = ByteArrayOutputStream(if (len > 0) len.toInt() else 256 * 1024)
                    val buf = ByteArray(32 * 1024)
                    o.conn.inputStream.use { input ->
                        while (true) {
                            checkControl(item)
                            val r = input.read(buf)
                            if (r < 0) break
                            Throttle.acquire(item, r)
                            out.write(buf, 0, r)
                            tracker.add(r.toLong())
                        }
                    }
                    return out.toByteArray()
                } finally {
                    o.conn.disconnect()
                }
            } catch (e: Interrupted) {
                throw e
            } catch (e: Exception) {
                if (e is HttpFail && !e.retryable()) throw e
                attempt++
                if (attempt > DownloadUtil.MAX_RETRIES) throw e
                sleepControlled(item, 800L * attempt)
            }
        }
    }
}
