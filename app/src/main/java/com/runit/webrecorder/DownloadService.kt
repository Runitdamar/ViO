package com.runit.webrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/** Keeps downloads alive in the background and shows progress (with Pause all / Cancel all) in a notification. */
class DownloadService : Service() {

    companion object {
        const val ACTION_PAUSE_ALL = "com.runit.webrecorder.action.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.runit.webrecorder.action.RESUME_ALL"
        const val ACTION_CANCEL_ALL = "com.runit.webrecorder.action.CANCEL_ALL"

        private const val CHANNEL = "vio_downloads"
        private const val DONE_CHANNEL = "vio_done"
        private const val NOTIF_ID = 4201
        private const val PAUSED_ID = 4202
        private var doneCounter = 5000

        /** Start the service while something is downloading or waiting for network, stop it when nothing is. */
        fun sync(ctx: Context) {
            val intent = Intent(ctx, DownloadService::class.java)
            try {
                if (DownloadCenter.serviceCount() > 0) {
                    if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
                } else {
                    ctx.stopService(intent)
                    showPaused(ctx)
                }
            } catch (_: Exception) {
            }
        }

        private fun actionIntent(ctx: Context, action: String, code: Int): PendingIntent {
            val i = Intent(ctx, DownloadService::class.java).setAction(action)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(ctx, code, i, flags)
            else PendingIntent.getService(ctx, code, i, flags)
        }

        private fun action(ctx: Context, title: String, pi: PendingIntent): Notification.Action =
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_download), title, pi
            ).build()

        /** When the user paused everything and the service has stopped: a quiet notification to resume. */
        private fun showPaused(ctx: Context) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val n = DownloadCenter.userPausedCount()
                if (n == 0) {
                    nm.cancel(PAUSED_ID)
                    return
                }
                ensureChannels(nm)
                val open = PendingIntent.getActivity(
                    ctx, 0, Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
                b.setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(if (n == 1) "1 download paused" else "$n downloads paused")
                    .setContentText("Tap Resume to continue")
                    .setContentIntent(open)
                    .setOngoing(false)
                    .setAutoCancel(false)
                    .addAction(action(ctx, "Resume", actionIntent(ctx, ACTION_RESUME_ALL, 1)))
                    .addAction(action(ctx, "Cancel all", actionIntent(ctx, ACTION_CANCEL_ALL, 2)))
                nm.notify(PAUSED_ID, b.build())
            } catch (_: Exception) {
            }
        }

        fun notifyDone(ctx: Context, name: String) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                ensureChannels(nm)
                val open = PendingIntent.getActivity(
                    ctx, 0, Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val n = Notification.Builder(ctx, DONE_CHANNEL)
                    .setSmallIcon(R.drawable.ic_check)
                    .setContentTitle("Download complete")
                    .setContentText(name)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
                nm.notify(doneCounter++, n)
            } catch (_: Exception) {
            }
        }

        private fun ensureChannels(nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Downloads in progress", NotificationManager.IMPORTANCE_LOW)
                )
                nm.createNotificationChannel(
                    NotificationChannel(DONE_CHANNEL, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (DownloadCenter.serviceCount() == 0) {
                stopSelf()
                showPaused(this@DownloadService)
                return
            }
            update()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannels(nm)
        nm.cancel(PAUSED_ID)
        // A service started from a notification button must call startForeground right away
        val n = build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        when (intent?.action) {
            ACTION_PAUSE_ALL -> DownloadCenter.pauseAll()
            ACTION_RESUME_ALL -> DownloadCenter.resumeAll(this)
            ACTION_CANCEL_ALL -> DownloadCenter.cancelAll(this)
        }
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 700)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun update() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, build())
        } catch (_: Exception) {
        }
    }

    private fun build(): Notification {
        val busy = DownloadCenter.all().filter { it.isBusy() }
        val waiting = DownloadCenter.waitingCount()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_download)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        if (busy.isEmpty()) {
            val title = if (waiting > 0) NetMonitor.reason() else "Starting downloads"
            val text = if (waiting == 1) "1 download will continue by itself"
            else if (waiting > 1) "$waiting downloads will continue by themselves" else "Starting..."
            b.setContentTitle(title).setContentText(text).setProgress(0, 0, waiting == 0)
            b.addAction(action(this, "Cancel all", actionIntent(this, ACTION_CANCEL_ALL, 2)))
            return b.build()
        }

        val speed = busy.sumOf { it.speedBps }
        val known = busy.filter { it.progress >= 0 }
        val avg = if (known.size == busy.size) known.sumOf { it.progress } / busy.size else -1
        val eta = busy.maxOf { it.etaSec }

        val parts = ArrayList<String>()
        if (avg >= 0) parts.add("$avg%")
        DownloadUtil.formatSpeed(speed).takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        DownloadUtil.formatEta(eta).takeIf { it.isNotEmpty() }?.let { parts.add("$it left") }

        if (busy.size == 1) {
            val it = busy[0]
            b.setContentTitle(if (it.message == "Merging..." || it.message == "Saving...") it.message.trimEnd('.') else "Downloading")
            parts.add(0, it.title)
            b.setContentText(parts.joinToString(" • "))
        } else {
            b.setContentTitle("Downloading ${busy.size} files")
            b.setContentText(parts.joinToString(" • "))
            val style = Notification.InboxStyle()
            for (it in busy.take(5)) {
                val p = if (it.progress >= 0) " • ${it.progress}%" else ""
                style.addLine(it.title + p)
            }
            if (busy.size > 5) style.setSummaryText("+${busy.size - 5} more")
            b.setStyle(style)
        }
        if (waiting > 0) b.setSubText("$waiting waiting for network")
        if (avg >= 0) b.setProgress(100, avg, false) else b.setProgress(0, 0, true)
        b.addAction(action(this, "Pause all", actionIntent(this, ACTION_PAUSE_ALL, 0)))
        b.addAction(action(this, "Cancel all", actionIntent(this, ACTION_CANCEL_ALL, 2)))
        return b.build()
    }
}
