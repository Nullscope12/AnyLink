package com.anylink.downloader.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.anylink.downloader.MainActivity
import com.anylink.downloader.model.DownloadJob

class DownloadForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val count = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 1) ?: 1
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Downloading media..."
        val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
        val speedBps = intent?.getDoubleExtra(EXTRA_SPEED_BPS, 0.0) ?: 0.0

        acquireWakeLock()
        val notification = buildActiveNotification(this, count, title, progress, speedBps)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        val stopFlags = if (keepPausedNotification) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE
        stopForeground(stopFlags)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyLink::DownloadWakeLock").apply {
                setReferenceCounted(false)
                acquire(2L * 60L * 60L * 1000L) // Safety cap: 2 hours
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        const val CHANNEL_ID = "anylink_downloads"
        const val CHANNEL_DONE_ID = "anylink_downloads_done"
        const val NOTIFICATION_ID = 8765
        const val EXTRA_ACTIVE_COUNT = "active_count"
        const val EXTRA_TITLE = "title"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_SPEED_BPS = "speed_bps"

        @Volatile
        var keepPausedNotification: Boolean = false

        @Volatile
        private var lastActiveNotifyMs: Long = 0L

        fun sync(context: Context, active: List<DownloadJob>, paused: List<DownloadJob>) {
            val appCtx = context.applicationContext
            createNotificationChannels(appCtx)

            if (active.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val avgProgress = active.map { it.progress }.average().toInt().coerceIn(0, 100)
                val totalSpeed = active.sumOf { it.speedBps }
                val firstTitle = active.first().title

                val wasPausedOnly = keepPausedNotification
                keepPausedNotification = true // Remember session started so Pause keeps bar visible

                if (!wasPausedOnly && now - lastActiveNotifyMs < 400L) {
                    // Throttle rapid progress intents slightly while keeping live speed responsive
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    if (nm != null && canPostNotifications(appCtx)) {
                        runCatching {
                            nm.notify(NOTIFICATION_ID, buildActiveNotification(appCtx, active.size, firstTitle, avgProgress, totalSpeed))
                        }
                        return
                    }
                }
                lastActiveNotifyMs = now
                val intent = Intent(appCtx, DownloadForegroundService::class.java).apply {
                    putExtra(EXTRA_ACTIVE_COUNT, active.size)
                    putExtra(EXTRA_TITLE, firstTitle)
                    putExtra(EXTRA_PROGRESS, avgProgress)
                    putExtra(EXTRA_SPEED_BPS, totalSpeed)
                }
                runCatching { appCtx.startForegroundService(intent) }
                return
            }

            if (paused.isNotEmpty() && keepPausedNotification) {
                runCatching { appCtx.stopService(Intent(appCtx, DownloadForegroundService::class.java)) }
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (canPostNotifications(appCtx)) {
                    val avgProgress = paused.map { it.progress }.average().toInt().coerceIn(0, 100)
                    runCatching {
                        nm.notify(
                            NOTIFICATION_ID,
                            buildPausedNotification(appCtx, paused.size, paused.first().title, avgProgress),
                        )
                    }
                }
                return
            }

            keepPausedNotification = false
            runCatching { appCtx.stopService(Intent(appCtx, DownloadForegroundService::class.java)) }
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching { nm?.cancel(NOTIFICATION_ID) }
        }

        fun notifyCompleted(context: Context, job: DownloadJob) {
            val appCtx = context.applicationContext
            if (!canPostNotifications(appCtx)) return
            createNotificationChannels(appCtx)
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_queue_tab", true)
            }
            val pendingOpen = PendingIntent.getActivity(
                appCtx,
                job.id.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_DONE_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download complete")
                .setContentText(job.filename)
                .setAutoCancel(true)
                .setContentIntent(pendingOpen)
                .build()
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val id = NOTIFICATION_ID + 100 + (job.id.hashCode() and 0x0FFF)
            runCatching { nm.notify(id, notif) }
        }

        private fun canPostNotifications(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
        }

        private fun actionPendingIntent(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, DownloadActionReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun openAppPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_queue_tab", true)
            }
            return PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildActiveNotification(
            context: Context,
            count: Int,
            title: String,
            progress: Int,
            speedBps: Double,
        ): Notification {
            val speedText = formatSpeedCompact(speedBps)
            val header = if (count > 1) "AnyLink ($count active · $speedText)" else "AnyLink · $speedText"
            val pausePi = actionPendingIntent(context, DownloadActionReceiver.ACTION_PAUSE_ALL, 101)
            val cancelPi = actionPendingIntent(context, DownloadActionReceiver.ACTION_CANCEL_ALL, 102)

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(header)
                .setContentText(title)
                .setSubText(if (progress > 0) "$progress%" else null)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, progress, progress <= 0)
                .setContentIntent(openAppPendingIntent(context))
                .addAction(android.R.drawable.ic_media_pause, "Pause", pausePi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
                .build()
        }

        private fun buildPausedNotification(
            context: Context,
            pausedCount: Int,
            title: String,
            progress: Int,
        ): Notification {
            val header = if (pausedCount > 1) "AnyLink · Paused ($pausedCount)" else "AnyLink · Paused"
            val resumePi = actionPendingIntent(context, DownloadActionReceiver.ACTION_RESUME_ALL, 103)
            val cancelPi = actionPendingIntent(context, DownloadActionReceiver.ACTION_CANCEL_ALL, 104)

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_pause)
                .setContentTitle(header)
                .setContentText(title)
                .setSubText(if (progress > 0) "$progress% paused" else "Paused")
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, progress, false)
                .setContentIntent(openAppPendingIntent(context))
                .addAction(android.R.drawable.ic_media_play, "Resume", resumePi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
                .build()
        }

        private fun createNotificationChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val activeChannel = NotificationChannel(
                CHANNEL_ID,
                "AnyLink Active Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows progress and Pause/Resume controls for active downloads"
            }
            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                "AnyLink Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Notifies when downloads finish"
            }
            nm.createNotificationChannel(activeChannel)
            nm.createNotificationChannel(doneChannel)
        }

        private fun formatSpeedCompact(bps: Double): String {
            if (bps <= 0.0) return "Starting"
            return when {
                bps >= 1024 * 1024 -> String.format("%.1f MB/s", bps / (1024 * 1024))
                bps >= 1024 -> String.format("%.0f KB/s", bps / 1024)
                else -> "${bps.toInt()} B/s"
            }
        }
    }
}
