package io.github.luissuarez.frama.mobile.platform

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import io.github.luissuarez.frama.mobile.FramaMobileApplication
import io.github.luissuarez.frama.mobile.MobileMainActivity

/**
 * Process-scoped bridge binding the active ExoPlayer from MobileMainActivity into
 * [FramaMediaPlaybackService] so lockscreen/notification media controls and background audio-only
 * listening run inside a single Media3 MediaSession without duplicating decoders.
 *
 * Explicitly separates in-place player replacement (buffer preset / PCM speed / libass toggle)
 * from final playback exit so the service never races `stopSelf()` against a newly created ExoPlayer.
 */
@OptIn(UnstableApi::class)
object MobilePlaybackServiceBridge {
    private val lock = Any()

    @Volatile
    private var activePlayer: ExoPlayer? = null

    @Volatile
    private var activeService: FramaMediaPlaybackService? = null

    @Volatile
    private var serviceStopping: Boolean = false

    @Volatile
    private var keepAliveForAudioTransition: Boolean = false

    @Volatile
    private var fgsPromotionInFlight: Boolean = false

    fun setKeepAliveForAudioTransition(keepAlive: Boolean) {
        synchronized(lock) {
            keepAliveForAudioTransition = keepAlive
        }
    }

    fun attachPlayer(context: Context, player: ExoPlayer?) {
        val serviceToUse: FramaMediaPlaybackService?
        val shouldStartService: Boolean
        val deferStop: Boolean
        synchronized(lock) {
            activePlayer = player
            val current = activeService
            if (player != null) {
                if (current != null && !serviceStopping) {
                    serviceToUse = current
                    shouldStartService = false
                } else {
                    serviceToUse = null
                    shouldStartService = true
                }
                deferStop = false
            } else {
                serviceToUse = current
                shouldStartService = false
                // If startForegroundService() was dispatched and hasn't entered onStartCommand() yet,
                // defer stopping so onStartCommand() fulfills startForeground() before stopSelf().
                deferStop = keepAliveForAudioTransition || fgsPromotionInFlight
                if (current != null && !deferStop) {
                    serviceStopping = true
                }
            }
        }

        if (player != null) {
            if (serviceToUse != null) {
                serviceToUse.bindPlayer(player)
            } else if (shouldStartService) {
                val intent = Intent(context.applicationContext, FramaMediaPlaybackService::class.java)
                // Try normal startService while in foreground so instant back/autoPlay=false can NEVER
                // trip ForegroundServiceDidNotStartInTimeException; if Android 8+/12+ rejects startService
                // while backgrounded (e.g. background audio-only reconnect), escalate to startForegroundService
                // with an immediate foreground notification guarantee inside onStartCommand.
                val startedNormal = runCatching {
                    context.applicationContext.startService(intent)
                    true
                }.getOrDefault(false)
                if (!startedNormal) {
                    intent.putExtra(FramaMediaPlaybackService.EXTRA_ENSURE_FOREGROUND, true)
                    synchronized(lock) { fgsPromotionInFlight = true }
                    val promoted = runCatching {
                        androidx.core.content.ContextCompat.startForegroundService(
                            context.applicationContext,
                            intent,
                        )
                        true
                    }.getOrDefault(false)
                    if (!promoted) {
                        synchronized(lock) { fgsPromotionInFlight = false }
                    }
                }
            }
        } else if (!deferStop) {
            serviceToUse?.unbindAndStop()
        }
    }

    internal fun consumeFgsPromotionAndRegister(service: FramaMediaPlaybackService, consumedEnsureFg: Boolean): ExoPlayer? =
        synchronized(lock) {
            if (consumedEnsureFg) {
                fgsPromotionInFlight = false
            }
            activeService = service
            serviceStopping = false
            activePlayer
        }

    internal fun registerService(service: FramaMediaPlaybackService): ExoPlayer? = synchronized(lock) {
        activeService = service
        serviceStopping = false
        activePlayer
    }

    internal fun unregisterService(service: FramaMediaPlaybackService) {
        synchronized(lock) {
            if (activeService === service) {
                activeService = null
                serviceStopping = false
            }
        }
    }
}

@OptIn(UnstableApi::class)
class FramaMediaPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var boundPlayer: ExoPlayer? = null
    private var fallbackForegroundActive: Boolean = false

    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val isTrustedCaller = controller.packageName == packageName ||
                session.isMediaNotificationController(controller) ||
                controller.isTrusted
            if (isTrustedCaller) {
                return super.onConnect(session, controller)
            }
            // Reject untrusted third-party apps so private library titles/metadata and playback
            // controls are never exposed outside Frama & trusted system/Bluetooth/Auto controllers.
            return MediaSession.ConnectionResult.reject()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = MobilePlaybackServiceBridge.registerService(this)
        if (player != null) {
            bindPlayer(player)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val ensureFg = intent?.getBooleanExtra(EXTRA_ENSURE_FOREGROUND, false) == true
        if (ensureFg) {
            ensureImmediateForegroundFallback()
        }
        val player = MobilePlaybackServiceBridge.consumeFgsPromotionAndRegister(this, ensureFg)
        if (player != null) {
            bindPlayer(player)
        } else {
            if (ensureFg) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun ensureImmediateForegroundFallback() {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val nm = getSystemService(android.app.NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(FALLBACK_CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        android.app.NotificationChannel(
                            FALLBACK_CHANNEL_ID,
                            "后台播放控制",
                            android.app.NotificationManager.IMPORTANCE_LOW,
                        ),
                    )
                }
            }
            val n = androidx.core.app.NotificationCompat.Builder(this, FALLBACK_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Frama 帧影")
                .setContentText("后台音频播放恢复中")
                .setOngoing(true)
                .build()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    FALLBACK_NOTIFICATION_ID,
                    n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(FALLBACK_NOTIFICATION_ID, n)
            }
            fallbackForegroundActive = true
        }
    }

    private fun cancelFallbackNotification() {
        fallbackForegroundActive = false
        runCatching {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm?.cancel(FALLBACK_NOTIFICATION_ID)
        }
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired)
        // Only dismiss the temporary fallback FGS notification AFTER Media3 posts/updates
        // its official media notification so there is zero gap in foreground status.
        if (fallbackForegroundActive) {
            cancelFallbackNotification()
        }
    }

    companion object {
        internal const val EXTRA_ENSURE_FOREGROUND = "ensure_foreground"
        private const val FALLBACK_CHANNEL_ID = "frama_media_playback_fallback"
        private const val FALLBACK_NOTIFICATION_ID = 2043
    }

    fun bindPlayer(player: ExoPlayer) {
        if (boundPlayer === player && mediaSession != null) {
            if (fallbackForegroundActive) {
                mediaSession?.let { onUpdateNotification(it, player.playWhenReady) }
            }
            return
        }
        val existingSession = mediaSession
        if (existingSession != null) {
            // Atomically swap ExoPlayer inside the existing MediaSession when possible so
            // notification/lockscreen controls never drop during buffer/speed/libass rebuilds.
            val swapped = runCatching {
                existingSession.player = player
                boundPlayer = player
                true
            }.getOrDefault(false)
            if (swapped) {
                if (fallbackForegroundActive) {
                    onUpdateNotification(existingSession, player.playWhenReady)
                }
                return
            }
            runCatching { removeSession(existingSession) }
            runCatching { existingSession.release() }
        }
        boundPlayer = player
        val sessionActivityIntent = Intent(this, MobileMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val session = runCatching {
            MediaSession.Builder(this, player)
                .setId("frama-mobile-session")
                .setSessionActivity(pendingIntent)
                .setCallback(sessionCallback)
                .setBitmapLoader(
                    io.github.luissuarez.frama.platform.FramaImageLoader
                        .createAuthenticatedMediaSessionBitmapLoader(followSystemProxy = true),
                )
                .build()
        }.getOrNull()
        mediaSession = session
        if (session != null) {
            runCatching { addSession(session) }
            if (fallbackForegroundActive) {
                onUpdateNotification(session, player.playWhenReady)
            }
        }
    }

    fun unbindAndStop() {
        mediaSession?.let { old ->
            runCatching { removeSession(old) }
            runCatching { old.release() }
        }
        mediaSession = null
        boundPlayer = null
        cancelFallbackNotification()
        stopSelf()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Explicit user swipe-away from Recents always stops playback and releases ExoPlayer/decoders
        // (distinct from Activity.onDestroy under OS memory reclaim, which preserves background audio).
        unbindAndStop()
        (applicationContext as? FramaMobileApplication)?.releaseSharedPlayerResources()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        cancelFallbackNotification()
        MobilePlaybackServiceBridge.unregisterService(this)
        mediaSession?.let { runCatching { it.release() } }
        mediaSession = null
        boundPlayer = null
        super.onDestroy()
    }
}
