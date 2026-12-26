package com.runit.webrecorder

/**
 * Keeps all downloads together under the speed limit from Settings (0 = no limit).
 * Every reader asks for the bytes it just read and waits its turn when it is going too fast.
 */
object Throttle {

    private var nextFree = 0L

    fun acquire(item: VideoItem, bytes: Int) {
        val limit = Settings.speedLimitKBps * 1024L
        if (limit <= 0L || bytes <= 0) return
        val waitMs: Long
        synchronized(this) {
            val now = System.nanoTime()
            if (nextFree < now) nextFree = now
            waitMs = (nextFree - now) / 1_000_000L
            nextFree += bytes * 1_000_000_000L / limit
        }
        if (waitMs > 0L) sleepControlled(item, waitMs)
    }
}
