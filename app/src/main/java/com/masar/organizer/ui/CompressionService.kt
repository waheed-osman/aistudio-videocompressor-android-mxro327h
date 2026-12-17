package com.masar.organizer.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.masar.organizer.core.Classifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps video compression alive when the app is in the background
 * or the screen is off, and shows progress with a cancel button.
 */
class CompressionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watchJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            CompressionManager.cancel()
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        // Keep the CPU awake while the screen is off, otherwise the encoder stalls or fails.
        if (wakeLock == null) {
            runCatching {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "masar:compression").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
            }
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildProgressNotification(0, 0, 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        if (watchJob == null) {
            watchJob = scope.launch {
                combine(
                    CompressionManager.queue,
                    CompressionManager.progress,
                    CompressionManager.isCompressing
                ) { queue, progress, running -> Triple(queue, progress, running) }
                    .collect { (queue, progress, running) ->
                        if (!running) {
                            postFinishedNotification(queue)
                            ServiceCompat.stopForeground(this@CompressionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            val total = queue.size
                            val index = queue.count { it.state == JobState.DONE || it.state == JobState.FAILED } + 1
                            val notification = buildProgressNotification(index.coerceAtMost(total), total, progress)
                            runCatching {
                                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
                            }
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        scope.cancel()
        watchJob = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ضغط الفيديو",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun openAppIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildProgressNotification(index: Int, total: Int, percent: Int): android.app.Notification {
        val cancelIntent = Intent(this, CompressionService::class.java).setAction(ACTION_CANCEL)
        val cancelPending = PendingIntent.getService(
            this, 1, cancelIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (total > 0) "الفيديو $index من $total · $percent%" else "جارٍ التحضير..."
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("جارٍ ضغط الفيديوهات")
            .setContentText(text)
            .setProgress(100, percent.coerceIn(0, 100), total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "إلغاء", cancelPending)
            .build()
    }

    private fun postFinishedNotification(queue: List<VideoJob>) {
        val done = queue.filter { it.state == JobState.DONE && it.result != null }
        if (done.isEmpty()) return
        val saved = done.sumOf { (it.result!!.originalBytes - it.result!!.compressedBytes).coerceAtLeast(0L) }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("اكتمل ضغط الفيديوهات")
            .setContentText("تم ضغط ${done.size} فيديو ووفّرت ${Classifier.formatBytes(saved)}")
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        // Without the notification permission (Android 13+) this is silently skipped.
        runCatching {
            if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                getSystemService(NotificationManager::class.java).notify(FINISHED_NOTIFICATION_ID, notification)
            }
        }
    }

    companion object {
        const val ACTION_CANCEL = "com.masar.organizer.action.CANCEL_COMPRESSION"
        private const val CHANNEL_ID = "video_compression"
        private const val NOTIFICATION_ID = 2001
        private const val FINISHED_NOTIFICATION_ID = 2002
    }
}
