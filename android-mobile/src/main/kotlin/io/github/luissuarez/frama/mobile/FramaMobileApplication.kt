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
import io.github.luissuarez.frama.mobile.ui.MobileAppStateHolder
import io.github.luissuarez.frama.platform.AndroidAppUpdater
import io.github.luissuarez.frama.platform.AndroidNetworkMonitor
import io.github.luissuarez.frama.platform.FramaImageLoader
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.PlaybackSessionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    private var sharedAppUpdater: AndroidAppUpdater? = null

    @Volatile
    private var sharedStateHolder: MobileAppStateHolder? = null

    @Volatile
    private var sharedStateHolderScope: CoroutineScope? = null

    @Volatile
    var uiNetworkRestoredListener: ((resumedDownloads: Int) -> Unit)? = null

    @Volatile
    var uiMeteredNetworkEnteredListener: (() -> Unit)? = null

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
            isMobileDevice = true,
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

    fun getOrCreateAppUpdater(): AndroidAppUpdater = synchronized(playerLock) {
        sharedAppUpdater ?: AndroidAppUpdater(
            context = applicationContext,
            isMobileDevice = true,
        ).also { sharedAppUpdater = it }
    }

    /**
     * Process-hosted [MobileAppStateHolder] so background audio-only listening keeps sleep timer,
     * 12s progress heartbeats, ENDED episode auto-advance, and lockscreen controls alive even if
     * the system or user destroys MobileMainActivity — and seamlessly restores the live Player
     * route when reopening from the notification bar.
     */
    fun getOrCreateStateHolder(
        repository: RustEmbyRepository,
        offlineManager: MobileOfflineDownloadManager,
        engine: Media3PlayerEngine,
        controller: PlaybackSessionController,
        updater: AndroidAppUpdater,
    ): Pair<MobileAppStateHolder, Boolean> = synchronized(playerLock) {
        val existing = sharedStateHolder
        if (existing != null) {
            return@synchronized existing to false
        }
        val holderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sharedStateHolderScope = holderScope
        val created = MobileAppStateHolder(
            appContext = applicationContext,
            repository = repository,
            playerEngine = engine,
            sessionController = controller,
            appUpdater = updater,
            prefsStore = prefsStore,
            offlineManager = offlineManager,
            localSubtitleStore = localSubtitleStore,
            appVersion = BuildConfig.VERSION_NAME,
            scope = holderScope,
            ioScope = applicationIoScope,
            onActiveServerChanged = {
                applicationIoScope.launch {
                    try {
                        val auth = repository.getActiveServerAuthContext()
                        FramaImageLoader.updateActiveAuthContext(auth)
                        repository.flushOfflinePlaybackEvents()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
            },
        )
        sharedStateHolder = created
        created to true
    }

    fun releaseSharedPlayerResources() {
        val engine: Media3PlayerEngine?
        val controller: PlaybackSessionController?
        val holder: MobileAppStateHolder?
        val holderScope: CoroutineScope?
        val updater: AndroidAppUpdater?
        synchronized(playerLock) {
            engine = sharedPlayerEngine
            controller = sharedSessionController
            holder = sharedStateHolder
            holderScope = sharedStateHolderScope
            updater = sharedAppUpdater
            sharedPlayerEngine = null
            sharedSessionController = null
            sharedStateHolder = null
            sharedStateHolderScope = null
            sharedAppUpdater = null
        }
        // Single unified teardown: flush offline bookmark & STOPPED sync BEFORE releasing Media3,
        // then finish session and shut down diagnostics off the main thread on process-lived IO scope.
        val offlineJob = holder?.checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
        holderScope?.cancel()
        updater?.cancel()
        MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
        MobilePlaybackServiceBridge.attachPlayer(applicationContext, null)
        controller?.finishSession(releaseEngine = true)
        engine?.release()
        if (offlineJob != null || controller != null) {
            applicationIoScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(1_500L) { offlineJob?.join() }
                kotlinx.coroutines.withTimeoutOrNull(1_500L) { controller?.lastFinalizationJob?.join() }
                runCatching { controller?.shutdownDiagnostics(timeoutMs = 1_000L) }
            }
        }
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
                        val holder = sharedStateHolder
                        val targetProfileId = holder?.activeIsolationProfileId()
                            ?: if (prefsStore.settings.value.kidsModeEnabled) {
                                prefsStore.getKidsProfileId()
                            } else {
                                prefsStore.getLastActiveIsolationProfileId()
                            }
                        val resumed = if (!targetProfileId.isNullOrBlank()) {
                            offline.resumeWifiPausedDownloads(
                                activeProfileId = targetProfileId,
                                activeServerId = holder?.uiState?.value?.activeServer?.id,
                            )
                        } else {
                            0
                        }
                        applicationMainScope.launch {
                            uiNetworkRestoredListener?.invoke(resumed)
                        }
                    },
                    onUnmeteredNetworkAvailable = {
                        val holder = sharedStateHolder
                        val targetProfileId = holder?.activeIsolationProfileId()
                            ?: if (prefsStore.settings.value.kidsModeEnabled) {
                                prefsStore.getKidsProfileId()
                            } else {
                                prefsStore.getLastActiveIsolationProfileId()
                            }
                        val resumed = if (!targetProfileId.isNullOrBlank()) {
                            offline.resumeWifiPausedDownloads(
                                activeProfileId = targetProfileId,
                                activeServerId = holder?.uiState?.value?.activeServer?.id,
                            )
                        } else {
                            0
                        }
                        if (resumed > 0) {
                            applicationMainScope.launch {
                                uiNetworkRestoredListener?.invoke(resumed)
                            }
                        }
                    },
                    onMeteredNetworkEntered = {
                        if (prefsStore.settings.value.wifiOnlyDownload) {
                            offline.pauseDownloadsForWifiPolicy()
                        }
                        applicationMainScope.launch {
                            uiMeteredNetworkEnteredListener?.invoke()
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
