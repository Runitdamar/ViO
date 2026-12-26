package com.runit.webrecorder

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Runs downloads (1-3 at a time, see Settings.maxDownloads) and keeps every VideoItem's progress up to date.
 * Supports pause / resume / cancel and pause-all / resume-all. Finished files go to the folder for their
 * category (Movies/WebRecorder, Music/Vio, Pictures/Vio, Download/Vio).
 */
object DownloadCenter {

    private val pool = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).also {
        it.allowCoreThreadTimeOut(true)
    }
    private val jobs = ConcurrentHashMap<Int, VideoItem>()

    @Volatile
    private var appCtx: Context? = null

    /** Short messages for the UI to show as toasts. */
    @Volatile
    var onEvent: ((String) -> Unit)? = null

    @Volatile
    var onChange: (() -> Unit)? = null

    /** Every video that was ever started in this run, newest first. */
    fun all(): List<VideoItem> = jobs.values.sortedByDescending { it.id }

    fun activeCount(): Int = jobs.values.count { it.isBusy() }

    fun pausedCount(): Int = jobs.values.count { it.state == VideoItem.State.PAUSED }

    /** Paused by the user (will not start again by itself). */
    fun userPausedCount(): Int = jobs.values.count { it.state == VideoItem.State.PAUSED && !it.autoPaused }

    /** Waiting for the network / Wi-Fi; will continue by itself. */
    fun waitingCount(): Int = jobs.values.count { it.state == VideoItem.State.PAUSED && it.autoPaused }

    /** The background service must stay alive for these (running, or waiting to continue). */
    fun serviceCount(): Int = activeCount() + waitingCount()

    fun maxItemId(): Int = jobs.keys.maxOrNull() ?: 0

    /** Brings back downloads saved by a previous run (as paused items). */
    fun restore(ctx: Context) {
        appCtx = ctx.applicationContext
        for (item in DownloadStore.load()) jobs.putIfAbsent(item.id, item)
    }

    /** Called by NetMonitor: continue waiting downloads when the network is back, or mark them as waiting. */
    fun onNetworkChanged() {
        val ctx = appCtx ?: return
        if (NetMonitor.allowed()) {
            for (it in jobs.values.sortedBy { x -> x.id }) {
                if (it.state == VideoItem.State.PAUSED && it.autoPaused) enqueue(ctx, it)
            }
        } else {
            for (it in jobs.values) {
                if (it.state == VideoItem.State.PAUSED && it.autoPaused) it.message = NetMonitor.reason()
            }
        }
        onChange?.invoke()
    }

    private fun holdForNetwork(item: VideoItem) {
        item.state = VideoItem.State.PAUSED
        item.autoPaused = true
        item.message = NetMonitor.reason()
        item.speedBps = 0
        item.etaSec = -1
        item.control = 0
    }

    fun failedCount(): Int = jobs.values.count { it.state == VideoItem.State.FAILED }

    /** Applies Settings.maxDownloads to the worker pool (safe to call any time). */
    fun applyParallelism() {
        val n = Settings.maxDownloads.coerceIn(1, 3)
        try {
            if (n > pool.maximumPoolSize) {
                pool.maximumPoolSize = n
                pool.corePoolSize = n
            } else {
                pool.corePoolSize = n
                pool.maximumPoolSize = n
            }
        } catch (_: Exception) {
        }
    }

    fun pauseAll() {
        for (it in jobs.values) {
            if (it.isBusy()) it.control = 1
            if (it.state == VideoItem.State.PAUSED) {
                it.autoPaused = false
                it.message = ""
            }
        }
        onChange?.invoke()
        DownloadStore.saveSoon(300)
    }

    fun cancelAll(ctx: Context) {
        for (it in jobs.values.toList()) if (it.isActive()) cancel(ctx, it)
    }

    fun resumeAll(ctx: Context) {
        for (it in jobs.values.sortedBy { x -> x.id }) {
            if (it.state == VideoItem.State.PAUSED) enqueue(ctx, it)
        }
    }

    fun retryFailed(ctx: Context) {
        for (it in jobs.values.sortedBy { x -> x.id }) {
            if (it.state == VideoItem.State.FAILED) enqueue(ctx, it)
        }
    }

    /** True if this URL is already being downloaded (or waiting). */
    fun hasActiveUrl(url: String): Boolean = jobs.values.any { it.isActive() && it.url == url }

    fun enqueue(ctx: Context, item: VideoItem, variant: HlsVariant? = null) {
        if (item.isBusy()) return
        if (item.problem != null) {
            onEvent?.invoke(item.problem ?: "Can't download this")
            return
        }
        if (variant != null) item.chosenVariant = variant
        if (item.state != VideoItem.State.PAUSED) {
            item.progress = 0
            item.doneBytes = 0
        }
        item.control = 0
        item.autoPaused = false
        item.state = VideoItem.State.QUEUED
        item.message = ""
        item.speedBps = 0
        item.etaSec = -1
        jobs[item.id] = item
        val app = ctx.applicationContext
        appCtx = app
        applyParallelism()
        DownloadService.sync(app)
        onChange?.invoke()
        DownloadStore.saveSoon(300)
        pool.execute { process(app, item) }
    }

    fun pause(item: VideoItem) {
        if (item.isBusy()) {
            item.control = 1
        }
    }

    fun resume(ctx: Context, item: VideoItem) {
        if (item.state == VideoItem.State.PAUSED) enqueue(ctx, item)
    }

    fun cancel(ctx: Context, item: VideoItem) {
        when {
            item.isBusy() -> item.control = 2
            item.state == VideoItem.State.PAUSED || item.state == VideoItem.State.FAILED -> {
                discard(item)
                item.autoPaused = false
                item.state = VideoItem.State.IDLE
                item.progress = 0
                item.message = ""
                item.speedBps = 0
                jobs.remove(item.id)
                DownloadService.sync(ctx.applicationContext)
                onChange?.invoke()
                DownloadStore.saveSoon(300)
            }
            else -> {}
        }
    }

    /** Remove a finished / failed row from the global list. */
    fun forget(item: VideoItem) {
        if (!item.isActive()) {
            jobs.remove(item.id)
            onChange?.invoke()
        }
    }

    fun tempDir(ctx: Context): File {
        val d = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "tmp")
        d.mkdirs()
        return d
    }

    /** Deletes temp files that belong to no download in the list (files are named <id>.part, <id>_v.bin ...). */
    fun cleanTemp(ctx: Context) {
        try {
            tempDir(ctx).listFiles()?.forEach { f ->
                val id = f.name.takeWhile { it.isDigit() }.toIntOrNull()
                if (id == null || !jobs.containsKey(id)) f.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun discard(item: VideoItem) {
        item.engineState = null
        item.hlsResume = null
        val ctx = appCtx
        if (ctx != null) cleanFiles(tempDir(ctx), item)
    }

    private fun process(ctx: Context, item: VideoItem) {
        val dir = tempDir(ctx)
        when (item.control) {
            1 -> {
                item.state = VideoItem.State.PAUSED
                item.autoPaused = false
                item.speedBps = 0
                item.control = 0
                finishRound(ctx)
                return
            }
            2 -> {
                cleanFiles(dir, item)
                resetToIdle(item)
                finishRound(ctx)
                return
            }
        }
        if (!NetMonitor.allowed()) {
            holdForNetwork(item)
            finishRound(ctx)
            return
        }

        item.state = VideoItem.State.DOWNLOADING
        item.message = if (item.kind != VideoItem.Kind.FILE) "Preparing..." else ""
        onChange?.invoke()

        try {
            MetadataFetcher.probeNow(item)
            if (item.problem != null) throw java.io.IOException(item.problem)

            val tracker = Tracker(item, item.sizeBytes)
            val result: Pair<File, String> = if (item.kind != VideoItem.Kind.FILE) {
                item.message = ""
                HlsDownloader.download(item, dir, tracker)
            } else {
                Pair(DirectDownloader.download(item, dir, tracker), Naming.directExt(item))
            }

            item.message = "Saving..."
            item.speedBps = 0
            item.etaSec = -1
            onChange?.invoke()
            val name = Naming.finalName(item, result.second)
            val cat = if (item.generic) Library.categoryFor(name, item.mime) else Cat.VIDEO
            val mime = if (item.generic) Library.mimeFor(name, cat) else Naming.mimeFor(result.second)
            val saved = Publisher.publish(ctx, result.first, name, mime, cat)
            item.cat = cat
            cleanFiles(dir, item)
            item.engineState = null
            item.message = saved
            item.progress = 100
            item.state = VideoItem.State.DONE
            onEvent?.invoke("Saved to " + Library.folder(cat) + ": " + saved)
            DownloadService.notifyDone(ctx, saved)
        } catch (e: Interrupted) {
            if (e.kind == 1) {
                item.state = VideoItem.State.PAUSED
                item.autoPaused = false
                item.speedBps = 0
                item.etaSec = -1
            } else if (e.kind == 3) {
                holdForNetwork(item)
            } else {
                cleanFiles(dir, item)
                resetToIdle(item)
            }
        } catch (e: Exception) {
            if (!NetMonitor.allowed()) {
                // the network dropped while this was running: wait for it instead of failing
                holdForNetwork(item)
            } else {
                item.message = e.message ?: "unknown error"
                item.state = VideoItem.State.FAILED
                item.speedBps = 0
                item.etaSec = -1
                onEvent?.invoke("Download failed: ${item.message}")
            }
        }
        item.control = 0
        finishRound(ctx)
        // The network may have come back while this round was ending
        if (item.state == VideoItem.State.PAUSED && item.autoPaused && NetMonitor.allowed()) enqueue(ctx, item)
    }

    private fun resetToIdle(item: VideoItem) {
        item.engineState = null
        item.state = VideoItem.State.IDLE
        item.progress = 0
        item.message = ""
        item.speedBps = 0
        item.etaSec = -1
        item.control = 0
        jobs.remove(item.id)
    }

    private fun cleanFiles(dir: File, item: VideoItem) {
        for (n in listOf("${item.id}.part", "${item.id}_v.bin", "${item.id}_a.bin", "${item.id}.mp4")) {
            try {
                File(dir, n).delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun finishRound(ctx: Context) {
        DownloadService.sync(ctx)
        onChange?.invoke()
        DownloadStore.saveSoon(300)
    }
}
