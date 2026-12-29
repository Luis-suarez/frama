package io.github.luissuarez.frama.mobile

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import io.github.luissuarez.frama.data.RustEmbyRepository
import io.github.luissuarez.frama.domain.DeviceMetadata
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.platform.MobilePlaybackServiceBridge
import io.github.luissuarez.frama.mobile.platform.MobilePreferencesStore
import io.github.luissuarez.frama.mobile.ui.FramaBrandLogoMark
import io.github.luissuarez.frama.mobile.ui.FramaMobileApp
import io.github.luissuarez.frama.mobile.ui.MobileAppStateHolder
import io.github.luissuarez.frama.mobile.ui.MobileRoute
import io.github.luissuarez.frama.mobile.ui.MobileTokens
import io.github.luissuarez.frama.platform.AndroidAppUpdater
import io.github.luissuarez.frama.platform.AndroidNetworkMonitor
import io.github.luissuarez.frama.platform.FramaImageLoader
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.PlaybackSessionController
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.ui.FramaStartupRecoveryScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

@OptIn(UnstableApi::class)
class MobileMainActivity : ComponentActivity() {

    private var repository: RustEmbyRepository? = null
    private var playerEngine: Media3PlayerEngine? = null
    private var sessionController: PlaybackSessionController? = null
    private var appUpdater: AndroidAppUpdater? = null
    private var networkMonitor: AndroidNetworkMonitor? = null
    private var lanDiscovery: LanServerDiscoveryManager? = null
    private var stateHolder: MobileAppStateHolder? = null

    internal fun inspectPlayerEngineForTest(): Media3PlayerEngine? = playerEngine
    internal fun inspectStateHolderForTest(): MobileAppStateHolder? = stateHolder

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE_PLAY) {
                val engine = playerEngine ?: return
                if (engine.state.value.playWhenReady) {
                    engine.pause()
                    sessionController?.reportPaused(true)
                } else {
                    engine.play()
                    sessionController?.reportPaused(false)
                }
                updatePipParams()
            }
        }
    }

    @kotlin.OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        // Declare permanent obsidian night mode for Android 12+ system bars / tablet Taskbar.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                getSystemService(UiModeManager::class.java)
                    ?.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
            }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        // Register singleton Coil 3 ImageLoader following Android system proxy & low-RAM caps.
        FramaImageLoader.install(applicationContext, followSystemProxy = true)

        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            IntentFilter(ACTION_PIP_TOGGLE_PLAY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val handled = stateHolder?.navigateBack() == true
                    if (!handled) {
                        finish()
                    }
                }
            },
        )

        val engine = Media3PlayerEngine(
            context = applicationContext,
            authProvider = { FramaImageLoader.currentAuthContext() },
            frameRateController = null,
            followSystemProxy = true,
            externalMediaSessionManaged = true,
        ).also {
            it.setExoPlayerListener { exo ->
                MobilePlaybackServiceBridge.attachPlayer(applicationContext, exo)
            }
            playerEngine = it
        }

        val updater = AndroidAppUpdater(
            context = applicationContext,
            isMobileDevice = true,
        ).also { appUpdater = it }

        val prefsStore = MobilePreferencesStore(applicationContext)
        val localSubStore = LocalSubtitleStore(applicationContext)
        val discovery = LanServerDiscoveryManager(applicationContext, appScope).also { lanDiscovery = it }

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            var bootstrapError by remember { mutableStateOf<String?>(null) }
            var readyHolder by remember { mutableStateOf<MobileAppStateHolder?>(null) }
            var bootstrapAttempt by remember { mutableIntStateOf(0) }

            LaunchedEffect(bootstrapAttempt) {
                bootstrapError = null
                runCatching {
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
                    repository = repo
                    networkMonitor?.stop()
                    AndroidNetworkMonitor(applicationContext) {
                        appIoScope.launch {
                            runCatching { repo.flushOfflinePlaybackEvents() }
                        }
                        appScope.launch {
                            stateHolder?.onNetworkRestored()
                        }
                    }.also {
                        networkMonitor = it
                        it.start()
                    }
                    val controller = PlaybackSessionController(
                        repository = repo,
                        engine = engine,
                        appScope = appIoScope,
                    ).also { sessionController = it }
                    val offlineManager = MobileOfflineDownloadManager(
                        context = applicationContext,
                        repository = repo,
                        prefsStore = prefsStore,
                        scope = appIoScope,
                    )
                    MobileAppStateHolder(
                        appContext = applicationContext,
                        repository = repo,
                        playerEngine = engine,
                        sessionController = controller,
                        appUpdater = updater,
                        prefsStore = prefsStore,
                        offlineManager = offlineManager,
                        localSubtitleStore = localSubStore,
                        appVersion = BuildConfig.VERSION_NAME,
                        scope = appScope,
                        onActiveServerChanged = {
                            appIoScope.launch {
                                val auth = runCatching { repo.getActiveServerAuthContext() }.getOrNull()
                                FramaImageLoader.updateActiveAuthContext(auth)
                                if (auth != null) {
                                    runCatching { repo.flushOfflinePlaybackEvents() }
                                }
                            }
                        },
                        onPlaybackExitSync = {
                            // Synchronously disable auto-PiP before exitPlayer() finishes so leaving
                            // the app right after closing the player NEVER drags Detail/Home into PiP.
                            updatePipParams(forceDisable = true)
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            setImmersiveSystemBars(false)
                        },
                    ).also { holder ->
                        stateHolder = holder
                        holder.bootstrap()
                    }
                }.onSuccess { holder ->
                    readyHolder = holder
                }.onFailure { err ->
                    bootstrapError = redactSensitiveText(
                        err.message ?: "本地安全凭据存储暂不可用，请重试",
                    )
                }
            }

            val holder = readyHolder
            if (holder != null) {
                val uiState by holder.uiState.collectAsState()
                val playerUi by engine.state.collectAsState()

                // Keep screen awake ONLY while actively playing video; release on pause, exit, or audio-only.
                LaunchedEffect(
                    uiState.route,
                    playerUi.transport,
                    playerUi.playWhenReady,
                    uiState.audioOnlyMode,
                    uiState.mobileSettings.autoPipOnBackground,
                    uiState.isInPipMode,
                ) {
                    val keepOn = uiState.route is MobileRoute.Player &&
                        !uiState.audioOnlyMode &&
                        (playerUi.transport == TransportState.PLAYING || playerUi.transport == TransportState.BUFFERING)
                    if (keepOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    if (uiState.route is MobileRoute.Player) {
                        val isTabletExpanded = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded &&
                            windowSizeClass.heightSizeClass != WindowHeightSizeClass.Compact
                        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        setImmersiveSystemBars(isTabletExpanded || isLand)
                    } else {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        setImmersiveSystemBars(false)
                    }
                    updatePipParams(forceDisable = uiState.route !is MobileRoute.Player)
                }

                FramaMobileApp(
                    stateHolder = holder,
                    lanDiscovery = discovery,
                    windowSizeClass = windowSizeClass,
                    onRequestToggleFullscreen = { fullscreen ->
                        if (fullscreen) {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            setImmersiveSystemBars(true)
                        } else {
                            // Explicitly return phone to portrait then unlock sensor so user can
                            // immediately exit landscape without fighting a locked sensor state.
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            setImmersiveSystemBars(false)
                            appScope.launch {
                                delay(350L)
                                if (stateHolder?.uiState?.value?.route is MobileRoute.Player &&
                                    resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                                ) {
                                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                }
                            }
                        }
                    },
                    onRequestEnterPip = { enterMobilePipIfEligible() },
                )
            } else if (bootstrapError != null) {
                FramaStartupRecoveryScreen(
                    errorMessage = bootstrapError,
                    onRetry = { bootstrapAttempt += 1 },
                    onExit = { finish() },
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MobileTokens.Bg),
                    contentAlignment = Alignment.Center,
                ) {
                    FramaBrandLogoMark(size = 56.dp)
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val inPlayer = stateHolder?.uiState?.value?.route is MobileRoute.Player
        val isLargeScreen = newConfig.smallestScreenWidthDp >= 600
        setImmersiveSystemBars(inPlayer && (isLargeScreen || newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE))
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val holder = stateHolder ?: return
        val st = holder.uiState.value
        val playing = playerEngine?.state?.value?.playWhenReady == true &&
            playerEngine?.state?.value?.transport != TransportState.IDLE
        if (st.route is MobileRoute.Player && playing && !st.audioOnlyMode && st.mobileSettings.autoPipOnBackground) {
            enterMobilePipIfEligible()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        stateHolder?.setPipState(isInPictureInPictureMode)
    }

    override fun onStop() {
        val st = stateHolder?.uiState?.value
        // Keep audio running in foreground MediaSessionService when in Audio-Only mode or PiP.
        val keepRunningInBackground = st != null &&
            st.route is MobileRoute.Player &&
            (st.audioOnlyMode || isInPictureInPictureMode)
        if (!keepRunningInBackground && !isChangingConfigurations) {
            if (st?.route is MobileRoute.Player) {
                playerEngine?.pause()
                sessionController?.reportPaused(isPaused = true)
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipActionReceiver) }
        lanDiscovery?.close()
        lanDiscovery = null
        val controller = sessionController
        controller?.finishSession(releaseEngine = true)
        runBlocking {
            withTimeoutOrNull(1_500L) {
                controller?.lastFinalizationJob?.join()
            }
            controller?.shutdownDiagnostics(timeoutMs = 1_000L)
        }
        MobilePlaybackServiceBridge.attachPlayer(applicationContext, null)
        networkMonitor?.stop()
        networkMonitor = null
        appUpdater?.cancel()
        appUpdater = null
        playerEngine?.release()
        playerEngine = null
        sessionController = null
        stateHolder = null
        appScope.cancel()
        appIoScope.cancel()
        repository?.close()
        repository = null
        super.onDestroy()
    }

    private fun enterMobilePipIfEligible() {
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            stateHolder?.showToast("当前设备不支持原生画中画", isError = true)
            return
        }
        if (stateHolder?.uiState?.value?.route !is MobileRoute.Player) return
        runCatching {
            enterPictureInPictureMode(buildPipParams(forceDisable = false))
        }
    }

    private fun updatePipParams(forceDisable: Boolean = false) {
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return
        }
        runCatching { setPictureInPictureParams(buildPipParams(forceDisable = forceDisable)) }
    }

    private fun buildPipParams(forceDisable: Boolean): PictureInPictureParams {
        val st = stateHolder?.uiState?.value
        val inPlayer = !forceDisable && st?.route is MobileRoute.Player
        val isPlaying = inPlayer &&
            playerEngine?.state?.value?.playWhenReady == true &&
            playerEngine?.state?.value?.transport != TransportState.IDLE
        val toggleIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_TOGGLE_PLAY).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val title = if (isPlaying) "暂停" else "播放"
        val action = RemoteAction(Icon.createWithResource(this, iconRes), title, title, toggleIntent)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(listOf(action))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter = inPlayer &&
                isPlaying &&
                st?.audioOnlyMode == false &&
                st.mobileSettings.autoPipOnBackground
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun setImmersiveSystemBars(immersive: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (immersive) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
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

    companion object {
        private const val ACTION_PIP_TOGGLE_PLAY = "io.github.luissuarez.frama.mobile.ACTION_PIP_TOGGLE_PLAY"
    }
}
