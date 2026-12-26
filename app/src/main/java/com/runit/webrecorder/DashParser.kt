package com.runit.webrecorder

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** One quality (Representation) of a DASH stream, already turned into a list of segments. */
class DashRep(
    val id: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val codecs: String,
    val mime: String,
    val media: HlsMedia
)

class DashManifest(
    val videos: List<DashRep>,
    val audios: List<DashRep>,
    val durationSec: Double,
    val live: Boolean,
    val drm: Boolean
) {
    fun bestVideo(): DashRep? = videos.maxWithOrNull(compareBy<DashRep>({ it.height }, { it.bandwidth }))

    /** Audio that goes with [v]: prefer the same container (mp4 with mp4), then the highest bitrate. */
    fun audioFor(v: DashRep?): DashRep? {
        if (audios.isEmpty()) return null
        val mp4 = v?.mime?.contains("mp4") == true
        val same = audios.filter { it.mime.contains("mp4") == mp4 }
        return (if (same.isNotEmpty()) same else audios).maxByOrNull { it.bandwidth }
    }

    /** The quality list shown in the "Choose quality" dialog; the url holds the Representation id. */
    fun variants(mpdUrl: String): List<HlsVariant> =
        videos.map { HlsVariant("$mpdUrl#rep=${it.id}", it.bandwidth, it.width, it.height, it.codecs, null) }
}

/**
 * Reads a DASH manifest (.mpd) and turns each Representation into the same segment list the HLS downloader
 * already knows how to fetch and join. Handles SegmentTemplate (number / time / timeline), SegmentList and
 * single-file (BaseURL / SegmentBase) streams. Only the longest Period is used.
 */
object DashParser {

    fun parse(text: String, mpdUrl: String): DashManifest {
        val doc = try {
            val f = DocumentBuilderFactory.newInstance()
            f.isNamespaceAware = false
            try {
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
            }
            f.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            throw IOException("Not a valid DASH manifest")
        }
        val mpd = doc.documentElement
        if (mpd == null || !mpd.tagName.endsWith("MPD")) throw IOException("Not a DASH manifest")

        val live = mpd.getAttribute("type") == "dynamic"
        val mpdDur = isoSeconds(mpd.getAttribute("mediaPresentationDuration"))
        val periods = kids(mpd, "Period")
        if (periods.isEmpty()) throw IOException("Manifest has no content")

        // The longest Period is the main video (the others are usually ads)
        var best: Element = periods[0]
        var bestDur = -1.0
        for ((i, p) in periods.withIndex()) {
            var d = isoSeconds(p.getAttribute("duration"))
            if (d <= 0 && periods.size == 1) d = mpdDur
            if (d <= 0 && i + 1 < periods.size) {
                val next = isoSeconds(periods[i + 1].getAttribute("start"))
                val cur = isoSeconds(p.getAttribute("start"))
                if (next > cur) d = next - cur
            }
            if (d <= 0) d = mpdDur
            if (d > bestDur) {
                bestDur = d
                best = p
            }
        }
        val period = best
        val periodDur = if (bestDur > 0) bestDur else mpdDur

        var base = mpdUrl
        kids(mpd, "BaseURL").firstOrNull()?.let { base = HlsParser.resolve(base, it.textContent.trim()) }
        kids(period, "BaseURL").firstOrNull()?.let { base = HlsParser.resolve(base, it.textContent.trim()) }

        val videos = ArrayList<DashRep>()
        val audios = ArrayList<DashRep>()
        var drm = false

        for (set in kids(period, "AdaptationSet")) {
            if (kids(set, "ContentProtection").isNotEmpty() || kids(period, "ContentProtection").isNotEmpty()) drm = true
            var setBase = base
            kids(set, "BaseURL").firstOrNull()?.let { setBase = HlsParser.resolve(setBase, it.textContent.trim()) }

            for (rep in kids(set, "Representation")) {
                if (kids(rep, "ContentProtection").isNotEmpty()) drm = true
                val mime = attr(rep, set, "mimeType").lowercase(Locale.US)
                val contentType = attr(rep, set, "contentType").lowercase(Locale.US)
                val codecs = attr(rep, set, "codecs")
                val kind = when {
                    contentType == "video" || mime.startsWith("video/") -> 1
                    contentType == "audio" || mime.startsWith("audio/") -> 2
                    codecs.startsWith("avc") || codecs.startsWith("hev") || codecs.startsWith("hvc") ||
                        codecs.startsWith("vp") || codecs.startsWith("av01") -> 1
                    codecs.startsWith("mp4a") || codecs.startsWith("opus") || codecs.startsWith("ac-3") ||
                        codecs.startsWith("ec-3") -> 2
                    else -> 0
                }
                if (kind == 0) continue

                var repBase = setBase
                kids(rep, "BaseURL").firstOrNull()?.let { repBase = HlsParser.resolve(repBase, it.textContent.trim()) }

                val id = rep.getAttribute("id").ifEmpty { "r${videos.size + audios.size}" }
                val bw = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L
                val w = attr(rep, set, "width").toIntOrNull() ?: 0
                val h = attr(rep, set, "height").toIntOrNull() ?: 0

                val media = try {
                    buildMedia(rep, set, period, id, bw, repBase, repBase != mpdUrl, periodDur)
                } catch (e: IOException) {
                    continue
                } ?: continue
                val r = DashRep(id, bw, w, h, codecs, mime.ifEmpty { if (kind == 1) "video/mp4" else "audio/mp4" }, media)
                if (kind == 1) videos.add(r) else audios.add(r)
            }
        }

        // If the stream offers MP4 video, drop WebM extras: they can't be joined into an MP4
        if (videos.any { it.mime.contains("mp4") } && videos.any { !it.mime.contains("mp4") }) {
            videos.removeAll { !it.mime.contains("mp4") }
        }
        if (videos.isEmpty() && audios.isEmpty()) throw IOException("No playable streams in the manifest")
        val dur = if (periodDur > 0) periodDur else (videos.firstOrNull() ?: audios.first()).media.totalDuration
        return DashManifest(videos, audios, dur, live, drm)
    }

    // ------------------------------------------------------------------ segment lists

    private fun buildMedia(
        rep: Element,
        set: Element,
        period: Element,
        id: String,
        bandwidth: Long,
        base: String,
        hasBaseUrl: Boolean,
        periodDur: Double
    ): HlsMedia? {
        val tmpl = chain(rep, set, period, "SegmentTemplate")
        if (tmpl.isNotEmpty()) return fromTemplate(tmpl, id, bandwidth, base, periodDur)

        val list = chain(rep, set, period, "SegmentList")
        if (list.isNotEmpty()) return fromList(list, base, periodDur)

        // One whole file (BaseURL / SegmentBase). Without either there is nothing to fetch.
        if (!hasBaseUrl && kids(rep, "SegmentBase").isEmpty() && kids(set, "SegmentBase").isEmpty()) return null
        val seg = HlsSegment(base, periodDur.coerceAtLeast(0.0), -1L, -1L, -1)
        return HlsMedia(listOf(seg), emptyList(), null, 0L, true)
    }

    private class Chain(val items: List<Element>) {
        fun isNotEmpty() = items.isNotEmpty()
        fun attr(name: String): String {
            for (e in items) {
                val v = e.getAttribute(name)
                if (v.isNotEmpty()) return v
            }
            return ""
        }

        fun child(name: String): Element? {
            for (e in items) kids(e, name).firstOrNull()?.let { return it }
            return null
        }

        fun children(name: String): List<Element> {
            for (e in items) {
                val l = kids(e, name)
                if (l.isNotEmpty()) return l
            }
            return emptyList()
        }
    }

    private fun chain(rep: Element, set: Element, period: Element, tag: String): Chain {
        val l = ArrayList<Element>()
        kids(rep, tag).firstOrNull()?.let { l.add(it) }
        kids(set, tag).firstOrNull()?.let { l.add(it) }
        kids(period, tag).firstOrNull()?.let { l.add(it) }
        return Chain(l)
    }

    private val TOKEN = Regex("\\$(RepresentationID|Number|Bandwidth|Time)(%0(\\d+)d)?\\$")

    private fun fill(t: String, id: String, bandwidth: Long, number: Long, time: Long): String {
        val s = TOKEN.replace(t) { m ->
            val v: String = when (m.groupValues[1]) {
                "RepresentationID" -> id
                "Bandwidth" -> bandwidth.toString()
                "Number" -> number.toString()
                else -> time.toString()
            }
            val width = m.groupValues[3].toIntOrNull()
            if (width != null) v.padStart(width, '0') else v
        }
        return s.replace("$$", "$")
    }

    private fun fromTemplate(t: Chain, id: String, bandwidth: Long, base: String, periodDur: Double): HlsMedia? {
        val mediaT = t.attr("media")
        if (mediaT.isEmpty()) return null
        val initT = t.attr("initialization")
        val timescale = (t.attr("timescale").toLongOrNull() ?: 1L).coerceAtLeast(1L)
        val startNumber = t.attr("startNumber").toLongOrNull() ?: 1L

        val segs = ArrayList<HlsSegment>()
        val timeline = t.child("SegmentTimeline")
        if (timeline != null) {
            var time = 0L
            var number = startNumber
            val endTicks = if (periodDur > 0) (periodDur * timescale).toLong() else Long.MAX_VALUE
            for (s in kids(timeline, "S")) {
                val d = s.getAttribute("d").toLongOrNull() ?: continue
                if (d <= 0) continue
                s.getAttribute("t").toLongOrNull()?.let { time = it }
                var r = s.getAttribute("r").toIntOrNull() ?: 0
                if (r < 0) {
                    r = if (endTicks == Long.MAX_VALUE) 0 else (((endTicks - time) + d - 1) / d - 1).toInt().coerceAtLeast(0)
                }
                for (k in 0..r) {
                    val url = HlsParser.resolve(base, fill(mediaT, id, bandwidth, number, time))
                    segs.add(HlsSegment(url, d.toDouble() / timescale, -1L, -1L, -1))
                    time += d
                    number++
                    if (segs.size > 200_000) throw IOException("Manifest is too large")
                }
            }
        } else {
            val dur = t.attr("duration").toLongOrNull() ?: return null
            if (dur <= 0 || periodDur <= 0) return null
            val segSec = dur.toDouble() / timescale
            val count = Math.ceil(periodDur / segSec).toInt()
            if (count > 200_000) throw IOException("Manifest is too large")
            for (i in 0 until count) {
                val number = startNumber + i
                val url = HlsParser.resolve(base, fill(mediaT, id, bandwidth, number, i * dur))
                val thisDur = if (i == count - 1) periodDur - segSec * i else segSec
                segs.add(HlsSegment(url, thisDur.coerceAtLeast(0.0), -1L, -1L, -1))
            }
        }
        if (segs.isEmpty()) return null
        val map = if (initT.isNotEmpty()) {
            HlsMapInfo(HlsParser.resolve(base, fill(initT, id, bandwidth, 0, 0)), -1L, -1L)
        } else null
        return HlsMedia(segs, emptyList(), map, 0L, true)
    }

    private fun parseRange(r: String): LongArray? {
        if (r.isEmpty() || !r.contains('-')) return null
        val a = r.substringBefore('-').trim().toLongOrNull() ?: return null
        val b = r.substringAfter('-').trim().toLongOrNull() ?: return null
        return longArrayOf(a, b - a + 1)
    }

    private fun fromList(l: Chain, base: String, periodDur: Double): HlsMedia? {
        val timescale = (l.attr("timescale").toLongOrNull() ?: 1L).coerceAtLeast(1L)
        val dur = l.attr("duration").toLongOrNull() ?: 0L
        val segSec = if (dur > 0) dur.toDouble() / timescale else 0.0
        val urls = l.children("SegmentURL")
        if (urls.isEmpty()) return null
        val segs = ArrayList<HlsSegment>()
        for ((i, u) in urls.withIndex()) {
            val m = u.getAttribute("media")
            val url = if (m.isEmpty()) base else HlsParser.resolve(base, m)
            val rg = parseRange(u.getAttribute("mediaRange"))
            val d = if (segSec > 0) segSec else if (periodDur > 0) periodDur / urls.size else 0.0
            segs.add(HlsSegment(url, d, rg?.get(0) ?: -1L, rg?.get(1) ?: -1L, -1))
            if (i > 200_000) throw IOException("Manifest is too large")
        }
        val init = l.child("Initialization")
        val map = if (init != null) {
            val su = init.getAttribute("sourceURL")
            val rg = parseRange(init.getAttribute("range"))
            HlsMapInfo(if (su.isEmpty()) base else HlsParser.resolve(base, su), rg?.get(0) ?: -1L, rg?.get(1) ?: -1L)
        } else null
        return HlsMedia(segs, emptyList(), map, 0L, true)
    }

    // ------------------------------------------------------------------ helpers

    private fun kids(e: Element, tag: String): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element && n.tagName == tag) out.add(n)
            n = n.nextSibling
        }
        return out
    }

    private fun attr(rep: Element, set: Element, name: String): String {
        val v = rep.getAttribute(name)
        return if (v.isNotEmpty()) v else set.getAttribute(name)
    }

    /** ISO 8601 duration such as PT1H2M3.5S to seconds, or 0. */
    fun isoSeconds(s: String): Double {
        if (s.isEmpty() || !s.startsWith("P")) return 0.0
        val m = Regex("^P(?:(\\d+(?:\\.\\d+)?)D)?(?:T(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?$").find(s)
            ?: return 0.0
        fun g(i: Int) = m.groupValues[i].toDoubleOrNull() ?: 0.0
        return g(1) * 86400 + g(2) * 3600 + g(3) * 60 + g(4)
    }
}
