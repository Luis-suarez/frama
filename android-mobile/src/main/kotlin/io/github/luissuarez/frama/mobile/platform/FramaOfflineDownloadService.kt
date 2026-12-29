package io.github.luissuarez.frama.mobile.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.luissuarez.frama.mobile.MobileMainActivity

/**
 * Lightweight process-scoped foreground download service (`dataSync`) that keeps multi-GB
 * offline media caching alive when the user switches apps or locks the screen, and cleanly
 * tears itself down as soon as active downloads reach zero.
 *
 * Uses normal `startService()` followed by an immediate `startForeground()` promotion when active
 * so rapid cancel/finish transitions can NEVER throw `ForegroundServiceDidNotStartInTimeException`.
 */
class FramaOfflineDownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 0) ?: 0
        val title = intent?.getStringExtra(EXTRA_SUMMARY_TITLE).orEmpty()
        if (activeCount <= 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notification = buildNotification(activeCount, title)
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
        if (!promoted) {
            // Fall back gracefully without crashing if OS denies FGS in background/test state.
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (targetSdk 35) enforces a 6-hour rolling window on dataSync foreground services.
        // Pause active downloads cleanly to preserve resume checkpoints before tearing down.
        onTimeoutPauseHandler?.invoke()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "离线缓存进度",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "后台离线下载影片进度通知"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(activeCount: Int, summaryTitle: String): Notification {
        val openIntent = Intent(this, MobileMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            202,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val contentText = if (summaryTitle.isNotBlank()) {
            if (activeCount > 1) "正在缓存《$summaryTitle》等 $activeCount 项" else "正在缓存《$summaryTitle》"
        } else {
            "正在后台缓存 $activeCount 项影片"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Frama 离线缓存")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "frama_offline_download"
        private const val NOTIFICATION_ID = 2042
        private const val EXTRA_ACTIVE_COUNT = "active_count"
        private const val EXTRA_SUMMARY_TITLE = "summary_title"

        @Volatile
        var onTimeoutPauseHandler: (() -> Unit)? = null

        @Volatile
        private var pendingForegroundPromotion: Boolean = false

        @Volatile
        private var lastActiveCount: Int = 0

        @Volatile
        private var lastSummaryTitle: String = ""

        private fun ensureChannelStatic(appCtx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        "离线缓存进度",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "后台离线下载影片进度通知"
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        private fun postFallbackProgressNotification(appCtx: Context, activeCount: Int, summaryTitle: String) {
            ensureChannelStatic(appCtx)
            val openIntent = Intent(appCtx, MobileMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                202,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val contentText = if (summaryTitle.isNotBlank()) {
                if (activeCount > 1) "正在缓存《$summaryTitle》等 $activeCount 项" else "正在缓存《$summaryTitle》"
            } else {
                "正在后台缓存 $activeCount 项影片"
            }
            val n = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Frama 离线缓存")
                .setContentText(contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, n)
            }
        }

        fun syncState(context: Context, activeCount: Int, summaryTitle: String) {
            val appCtx = context.applicationContext
            lastActiveCount = activeCount
            lastSummaryTitle = summaryTitle
            val intent = Intent(appCtx, FramaOfflineDownloadService::class.java).apply {
                putExtra(EXTRA_ACTIVE_COUNT, activeCount)
                putExtra(EXTRA_SUMMARY_TITLE, summaryTitle)
            }
            if (activeCount > 0) {
                // Prefer compliant ForegroundService start; if Android 12+ background restrictions reject FGS
                // during auto Wi-Fi resume while locked, surface a real ongoing notification and promote
                // immediately upon next foreground resume instead of silently swallowing the failure.
                val started = runCatching {
                    ContextCompat.startForegroundService(appCtx, intent)
                    true
                }.getOrDefault(false)
                if (started) {
                    pendingForegroundPromotion = false
                } else {
                    pendingForegroundPromotion = true
                    postFallbackProgressNotification(appCtx, activeCount, summaryTitle)
                }
            } else {
                pendingForegroundPromotion = false
                runCatching { appCtx.stopService(intent) }
                runCatching { appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
            }
        }

        fun promoteIfPending(context: Context) {
            if (!pendingForegroundPromotion) return
            val count = lastActiveCount
            if (count > 0) {
                syncState(context, count, lastSummaryTitle)
            } else {
                pendingForegroundPromotion = false
            }
        }
    }
}
