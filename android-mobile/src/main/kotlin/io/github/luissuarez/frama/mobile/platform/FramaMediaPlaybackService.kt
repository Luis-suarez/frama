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
                deferStop = keepAliveForAudioTransition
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
                // Start as a normal foreground-process service and let Media3 MediaNotificationManager
                // promote to foreground strictly when playback enters an active notification state.
                // This eliminates ForegroundServiceDidNotStartInTimeException on instant back or autoPlay=false.
                runCatching {
                    context.applicationContext.startService(intent)
                }
            }
        } else if (!deferStop) {
            serviceToUse?.unbindAndStop()
        }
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
        val player = MobilePlaybackServiceBridge.registerService(this)
        if (player != null) {
            bindPlayer(player)
        } else {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    fun bindPlayer(player: ExoPlayer) {
        if (boundPlayer === player && mediaSession != null) return
        val existingSession = mediaSession
        if (existingSession != null) {
            // Atomically swap ExoPlayer inside the existing MediaSession when possible so
            // notification/lockscreen controls never drop during buffer/speed/libass rebuilds.
            val swapped = runCatching {
                existingSession.player = player
                boundPlayer = player
                true
            }.getOrDefault(false)
            if (swapped) return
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
                .build()
        }.getOrNull()
        mediaSession = session
        if (session != null) {
            runCatching { addSession(session) }
        }
    }

    fun unbindAndStop() {
        mediaSession?.let { old ->
            runCatching { removeSession(old) }
            runCatching { old.release() }
        }
        mediaSession = null
        boundPlayer = null
        stopSelf()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = boundPlayer
        if (player == null || !player.playWhenReady) {
            unbindAndStop()
            (applicationContext as? FramaMobileApplication)?.releaseSharedPlayerResources()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        MobilePlaybackServiceBridge.unregisterService(this)
        mediaSession?.let { runCatching { it.release() } }
        mediaSession = null
        boundPlayer = null
        super.onDestroy()
    }
}
