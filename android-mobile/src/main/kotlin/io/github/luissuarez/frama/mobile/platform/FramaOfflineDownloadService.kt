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
 * tears itself down as soon as active/queued downloads reach zero.
 *
 * Uses dual-track compliant startup: tries normal `startService()` while foregrounded and
 * escalates to `ContextCompat.startForegroundService()` with `EXTRA_STARTED_AS_FGS = true`
 * when backgrounded. Whenever started via `startForegroundService`, `onStartCommand()` ALWAYS
 * calls `startForeground()` immediately (even if `activeCount <= 0` by the time it runs)
 * before tearing down, guaranteeing zero Android 12–15 `ForegroundServiceDidNotStartInTimeException`.
 */
class FramaOfflineDownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        if (action == ACTION_PAUSE_ALL) {
            if (startedAsFgs) {
                promoteForegroundSafely(buildNotification(0, ""))
            }
            fgsPromotionInFlight = false
            onTimeoutPauseHandler?.invoke()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val activeCount = intent?.getIntExtra(EXTRA_ACTIVE_COUNT, 0) ?: 0
        val title = intent?.getStringExtra(EXTRA_SUMMARY_TITLE).orEmpty()
        if (activeCount <= 0) {
            if (startedAsFgs || fgsPromotionInFlight) {
                // Fulfill Android 12+ AMS 5s FGS contract before stopping on instant cancel/complete race.
                promoteForegroundSafely(buildNotification(0, title))
            }
            fgsPromotionInFlight = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notification = buildNotification(activeCount, title)
        val promoted = promoteForegroundSafely(notification)
        fgsPromotionInFlight = false
        if (!promoted) {
            // Fall back gracefully without triggering 5s FGS crash if OS denies FGS in background/test state.
            pendingForegroundPromotion = true
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        pendingForegroundPromotion = false
        return START_NOT_STICKY
    }

    private fun promoteForegroundSafely(notification: Notification): Boolean = runCatching {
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Persist resume checkpoints cleanly when user explicitly swipes the app away from Recents.
        onTimeoutPauseHandler?.invoke()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (targetSdk 35) enforces a 6-hour rolling window on dataSync foreground services.
        // Pause active downloads cleanly to preserve resume checkpoints before tearing down.
        onTimeoutPauseHandler?.invoke()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        fgsPromotionInFlight = false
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
        val pauseIntent = Intent(this, FramaOfflineDownloadService::class.java).apply {
            action = ACTION_PAUSE_ALL
        }
        val pausePi = PendingIntent.getService(
            this,
            203,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Frama 离线缓存")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "全部暂停", pausePi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "frama_offline_download"
        private const val NOTIFICATION_ID = 2042
        private const val EXTRA_ACTIVE_COUNT = "active_count"
        private const val EXTRA_SUMMARY_TITLE = "summary_title"
        private const val EXTRA_STARTED_AS_FGS = "started_as_fgs"
        private const val ACTION_PAUSE_ALL = "io.github.luissuarez.frama.mobile.action.PAUSE_ALL_DOWNLOADS"

        @Volatile
        var onTimeoutPauseHandler: (() -> Unit)? = null

        @Volatile
        private var pendingForegroundPromotion: Boolean = false

        @Volatile
        private var fgsPromotionInFlight: Boolean = false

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
                // Dual-track startup: foreground calls succeed via startService (avoiding 5s FGS race on instant
                // cancel/complete); backgrounded Wi-Fi auto-resume escalates to startForegroundService with
                // EXTRA_STARTED_AS_FGS=true, and gracefully posts a fallback progress notification if OS denies FGS.
                val startedNormal = runCatching {
                    appCtx.startService(intent)
                    true
                }.getOrDefault(false)
                val started = if (startedNormal) {
                    true
                } else {
                    intent.putExtra(EXTRA_STARTED_AS_FGS, true)
                    runCatching {
                        fgsPromotionInFlight = true
                        ContextCompat.startForegroundService(appCtx, intent)
                        true
                    }.onFailure {
                        fgsPromotionInFlight = false
                    }.getOrDefault(false)
                }
                if (started) {
                    pendingForegroundPromotion = false
                } else {
                    pendingForegroundPromotion = true
                    postFallbackProgressNotification(appCtx, activeCount, summaryTitle)
                }
            } else {
                pendingForegroundPromotion = false
                if (fgsPromotionInFlight) {
                    // An async startForegroundService() is still queued for onStartCommand():
                    // NEVER call external stopService() before startForeground() executes, or AMS
                    // throws ForegroundServiceDidNotStartInTimeException. Dispatch activeCount=0
                    // so onStartCommand fulfills startForeground -> stopForeground -> stopSelf cleanly.
                    intent.putExtra(EXTRA_STARTED_AS_FGS, true)
                    val dispatched = runCatching {
                        appCtx.startService(intent)
                        true
                    }.getOrDefault(false) || runCatching {
                        ContextCompat.startForegroundService(appCtx, intent)
                        true
                    }.getOrDefault(false)
                    if (!dispatched) {
                        fgsPromotionInFlight = false
                        runCatching { appCtx.stopService(intent) }
                    }
                } else {
                    runCatching { appCtx.stopService(intent) }
                }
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
