package io.github.luissuarez.frama.mobile

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import io.github.luissuarez.frama.data.RustEmbyRepository
import io.github.luissuarez.frama.domain.DeviceMetadata
import io.github.luissuarez.frama.mobile.platform.FramaOfflineDownloadService
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.platform.MobilePlaybackServiceBridge
import io.github.luissuarez.frama.mobile.platform.MobilePreferencesStore
import io.github.luissuarez.frama.platform.AndroidNetworkMonitor
import io.github.luissuarez.frama.platform.FramaImageLoader
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.PlaybackSessionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Process-scoped application container for Frama Mobile.
 * Owns the long-lived Rust repository, preference store, local subtitle store, offline download
 * manager, process-level network monitor (for seamless 5G -> Wi-Fi auto-resume even when no
 * Activity is alive), and background-audio playback engine hosting so background listening
 * survives Activity dismissal or system reclamation.
 */
@OptIn(UnstableApi::class)
class FramaMobileApplication : Application() {

    val applicationIoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val applicationMainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var prefsStore: MobilePreferencesStore
        private set

    lateinit var localSubtitleStore: LocalSubtitleStore
        private set

    private val repoMutex = Mutex()
    private val playerLock = Any()

    @Volatile
    private var repositoryInstance: RustEmbyRepository? = null

    @Volatile
    private var offlineManagerInstance: MobileOfflineDownloadManager? = null

    @Volatile
    private var processNetworkMonitor: AndroidNetworkMonitor? = null

    @Volatile
    private var sharedPlayerEngine: Media3PlayerEngine? = null

    @Volatile
    private var sharedSessionController: PlaybackSessionController? = null

    @Volatile
    var uiNetworkRestoredListener: ((resumedDownloads: Int) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        prefsStore = MobilePreferencesStore(applicationContext)
        localSubtitleStore = LocalSubtitleStore(applicationContext)
    }

    fun getOrCreatePlayerEngine(): Media3PlayerEngine = synchronized(playerLock) {
        sharedPlayerEngine ?: Media3PlayerEngine(
            context = applicationContext,
            authProvider = { FramaImageLoader.currentAuthContext() },
            frameRateController = null,
            followSystemProxy = true,
            externalMediaSessionManaged = true,
        ).also { engine ->
            engine.setExoPlayerListener { exo ->
                MobilePlaybackServiceBridge.attachPlayer(applicationContext, exo)
            }
            sharedPlayerEngine = engine
        }
    }

    fun getOrCreateSessionController(
        repository: RustEmbyRepository,
        engine: Media3PlayerEngine,
    ): PlaybackSessionController = synchronized(playerLock) {
        sharedSessionController ?: PlaybackSessionController(
            repository = repository,
            engine = engine,
            appScope = applicationIoScope,
        ).also { sharedSessionController = it }
    }

    fun releaseSharedPlayerResources() {
        val engine: Media3PlayerEngine?
        val controller: PlaybackSessionController?
        synchronized(playerLock) {
            engine = sharedPlayerEngine
            controller = sharedSessionController
            sharedPlayerEngine = null
            sharedSessionController = null
        }
        MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
        MobilePlaybackServiceBridge.attachPlayer(applicationContext, null)
        controller?.finishSession(releaseEngine = true)
        engine?.release()
    }

    suspend fun getOrCreateCoreServices(): Pair<RustEmbyRepository, MobileOfflineDownloadManager> {
        val existingRepo = repositoryInstance
        val existingOffline = offlineManagerInstance
        if (existingRepo != null && existingOffline != null) {
            return existingRepo to existingOffline
        }
        return repoMutex.withLock {
            val cachedRepo = repositoryInstance
            val cachedOffline = offlineManagerInstance
            if (cachedRepo != null && cachedOffline != null) {
                return@withLock cachedRepo to cachedOffline
            }
            val deviceId = withContext(Dispatchers.IO) { getOrCreateDeviceId() }
            val repo = withContext(Dispatchers.IO) {
                RustEmbyRepository(
                    dataDir = filesDir.absolutePath,
                    device = DeviceMetadata(
                        clientName = "Frama",
                        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                        deviceId = deviceId,
                        appVersion = BuildConfig.VERSION_NAME,
                    ),
                    followSystemProxy = true,
                )
            }
            val offline = MobileOfflineDownloadManager(
                context = applicationContext,
                repository = repo,
                prefsStore = prefsStore,
                scope = applicationIoScope,
                onActiveDownloadsChanged = { activeCount, summaryTitle ->
                    FramaOfflineDownloadService.syncState(
                        context = applicationContext,
                        activeCount = activeCount,
                        summaryTitle = summaryTitle,
                    )
                },
            )
            FramaOfflineDownloadService.onTimeoutPauseHandler = {
                offline.pauseAllActiveDownloads("已达系统后台缓存时限，已暂停并保留断点")
            }
            if (processNetworkMonitor == null) {
                processNetworkMonitor = AndroidNetworkMonitor(
                    context = applicationContext,
                    onNetworkRecovered = {
                        applicationIoScope.launch {
                            try {
                                repo.flushOfflinePlaybackEvents()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                            }
                        }
                        val resumed = offline.resumeWifiPausedDownloads()
                        applicationMainScope.launch {
                            uiNetworkRestoredListener?.invoke(resumed)
                        }
                    },
                    onUnmeteredNetworkAvailable = {
                        val resumed = offline.resumeWifiPausedDownloads()
                        if (resumed > 0) {
                            applicationMainScope.launch {
                                uiNetworkRestoredListener?.invoke(resumed)
                            }
                        }
                    },
                ).also { it.start() }
            }
            repositoryInstance = repo
            offlineManagerInstance = offline
            repo to offline
        }
    }

    private fun getOrCreateDeviceId(): String {
        val prefs = getSharedPreferences("frama_device", Context.MODE_PRIVATE)
        val existing = prefs.getString("device_id", null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString("device_id", created).apply()
        return created
    }
}
