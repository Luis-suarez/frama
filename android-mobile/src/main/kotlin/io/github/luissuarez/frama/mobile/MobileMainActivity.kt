package io.github.luissuarez.frama.mobile

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import io.github.luissuarez.frama.data.RustEmbyRepository
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager
import io.github.luissuarez.frama.mobile.platform.MobilePlaybackServiceBridge
import io.github.luissuarez.frama.mobile.ui.FramaBrandLogoMark
import io.github.luissuarez.frama.mobile.ui.FramaMobileApp
import io.github.luissuarez.frama.mobile.ui.MobileAppStateHolder
import io.github.luissuarez.frama.mobile.ui.MobileRoute
import io.github.luissuarez.frama.mobile.ui.MobileTokens
import io.github.luissuarez.frama.platform.AndroidAppUpdater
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
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(UnstableApi::class)
class MobileMainActivity : ComponentActivity() {

    private var repository: RustEmbyRepository? = null
    private var playerEngine: Media3PlayerEngine? = null
    private var sessionController: PlaybackSessionController? = null
    private var appUpdater: AndroidAppUpdater? = null
    private var lanDiscovery: LanServerDiscoveryManager? = null
    private var stateHolder: MobileAppStateHolder? = null
    private var orientationBeforeScreenLock: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    internal fun inspectPlayerEngineForTest(): Media3PlayerEngine? = playerEngine
    internal fun inspectStateHolderForTest(): MobileAppStateHolder? = stateHolder

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            stateHolder?.showToast("未开启通知权限，后台听剧与锁屏播控将无法显示通知栏控制条")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    private fun resetWindowBrightnessToSystem() {
        val lp = window.attributes
        if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val engine = playerEngine ?: return
            when (intent?.action) {
                ACTION_PIP_TOGGLE_PLAY -> {
                    if (engine.state.value.playWhenReady) {
                        engine.pause()
                        sessionController?.reportPaused(true)
                    } else {
                        engine.play()
                        sessionController?.reportPaused(false)
                    }
                    stateHolder?.checkpointOfflineInteraction()
                    updatePipParams()
                }
                ACTION_PIP_REWIND_10 -> {
                    val dur = engine.progress.value.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                    val target = (engine.currentPositionMs() - 10_000L).coerceIn(0L, dur)
                    engine.seekTo(target)
                    sessionController?.reportSeeked(target, isPaused = !engine.state.value.playWhenReady)
                    stateHolder?.checkpointOfflineInteraction(target)
                }
                ACTION_PIP_FORWARD_10 -> {
                    val dur = engine.progress.value.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                    val target = (engine.currentPositionMs() + 10_000L).coerceIn(0L, dur)
                    engine.seekTo(target)
                    sessionController?.reportSeeked(target, isPaused = !engine.state.value.playWhenReady)
                    stateHolder?.checkpointOfflineInteraction(target)
                }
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
            IntentFilter().apply {
                addAction(ACTION_PIP_TOGGLE_PLAY)
                addAction(ACTION_PIP_REWIND_10)
                addAction(ACTION_PIP_FORWARD_10)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val holder = stateHolder
                    val st = holder?.uiState?.value
                    if (st?.meteredPlaybackPauseNotice == true) {
                        holder.dismissMeteredNoticeAndExitPlayer()
                        return
                    }
                    val isPhoneLandscapePlayer = st?.route is MobileRoute.Player &&
                        st.activeSheet == null &&
                        st.parentalGate == null &&
                        resources.configuration.smallestScreenWidthDp < 600 &&
                        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    if (isPhoneLandscapePlayer) {
                        if (st.screenLocked) {
                            holder.showToast("屏幕已锁定，请先点按解锁")
                        } else {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            setImmersiveSystemBars(false)
                            // Unlock back to sensor-unspecified after 1.5s so tilting phone horizontal again auto-rotates.
                            window.decorView.postDelayed(
                                {
                                    val cur = stateHolder?.uiState?.value
                                    if (!isDestroyed && !isFinishing &&
                                        cur?.route is MobileRoute.Player &&
                                        !cur.screenLocked &&
                                        requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                    ) {
                                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    }
                                },
                                1_500L,
                            )
                        }
                        return
                    }
                    val handled = holder?.navigateBack() == true
                    if (!handled) {
                        finish()
                    }
                }
            },
        )

        val app = application as FramaMobileApplication
        val engine = app.getOrCreatePlayerEngine().also { playerEngine = it }
        val updater = app.getOrCreateAppUpdater().also { appUpdater = it }
        val discovery = LanServerDiscoveryManager(applicationContext, appScope).also { lanDiscovery = it }

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            var bootstrapError by remember { mutableStateOf<String?>(null) }
            var readyHolder by remember { mutableStateOf<MobileAppStateHolder?>(null) }
            var bootstrapAttempt by remember { mutableIntStateOf(0) }

            LaunchedEffect(bootstrapAttempt) {
                bootstrapError = null
                try {
                    val (repo, offlineManager) = app.getOrCreateCoreServices()
                    repository = repo
                    app.uiNetworkRestoredListener = { resumedDownloads ->
                        stateHolder?.onNetworkRestored(alreadyResumedDownloads = resumedDownloads)
                    }
                    app.uiMeteredNetworkEnteredListener = {
                        stateHolder?.onMeteredNetworkEntered()
                    }
                    val controller = app.getOrCreateSessionController(repo, engine)
                        .also { sessionController = it }
                    val (holder, isFreshHolder) = app.getOrCreateStateHolder(
                        repository = repo,
                        offlineManager = offlineManager,
                        engine = engine,
                        controller = controller,
                        updater = updater,
                    )
                    holder.attachActivityCallbacks(
                        ownerToken = this@MobileMainActivity,
                        onPlaybackExitSync = {
                            // Synchronously disable auto-PiP and restore system screen brightness
                            // before exitPlayer() finishes so Home/Detail never inherit player overrides.
                            MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
                            updatePipParams(forceDisable = true)
                            resetWindowBrightnessToSystem()
                            orientationBeforeScreenLock = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            setImmersiveSystemBars(false)
                            ViewCompat.requestApplyInsets(window.decorView)
                        },
                        onRequestNotificationPermission = {
                            requestNotificationPermissionIfNeeded()
                        },
                    )
                    stateHolder = holder
                    if (isFreshHolder) {
                        holder.bootstrap()
                    }
                    readyHolder = holder
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (err: Throwable) {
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
                // Also lock current orientation while screenLock is active so lying on side never flips out of landscape.
                LaunchedEffect(
                    uiState.route,
                    uiState.screenLocked,
                    playerUi.transport,
                    playerUi.playWhenReady,
                    playerUi.videoResolution,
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
                        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        if (uiState.screenLocked) {
                            if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_LOCKED) {
                                orientationBeforeScreenLock = if (
                                    requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED && isLand
                                ) {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                } else {
                                    requestedOrientation
                                }
                                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
                            }
                        } else if (requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED) {
                            // Restore the pre-lock orientation (e.g. SENSOR_LANDSCAPE) so unlocking
                            // while lying on side with system portrait-lock enabled NEVER snaps back to portrait.
                            requestedOrientation = orientationBeforeScreenLock
                        }
                        val isTabletExpanded = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded &&
                            windowSizeClass.heightSizeClass != WindowHeightSizeClass.Compact
                        setImmersiveSystemBars(isTabletExpanded || isLand)
                    } else {
                        orientationBeforeScreenLock = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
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
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            setImmersiveSystemBars(false)
                            // Briefly hold portrait to prevent immediate snap-back while user holds phone
                            // tilted, then unlock back to sensor-unspecified after 1.5s so auto-rotate works again.
                            window.decorView.postDelayed(
                                {
                                    val cur = stateHolder?.uiState?.value
                                    if (!isDestroyed && !isFinishing &&
                                        cur?.route is MobileRoute.Player &&
                                        !cur.screenLocked &&
                                        requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                    ) {
                                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    }
                                },
                                1_500L,
                            )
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
        // Mirror WindowSizeClass.Expanded + non-Compact height strictly so Portrait Tablets
        // (600..839dp Medium) NEVER conflict between onConfigurationChanged and LaunchedEffect.
        val isTabletExpanded = newConfig.screenWidthDp >= 840 && newConfig.screenHeightDp >= 480
        setImmersiveSystemBars(inPlayer && (isTabletExpanded || newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE))
        ViewCompat.requestApplyInsets(window.decorView)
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

    @Volatile
    private var pipDismissedPendingStop: Boolean = false

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        stateHolder?.setPipState(isInPictureInPictureMode)
        // Follow AndroidX official PiP lifecycle contract: tapping PiP close ('X') delivers
        // onPictureInPictureModeChanged(false) while lifecycle is CREATED (before onStop);
        // expanding back to fullscreen is already STARTED/RESUMED so it NEVER flags a false close.
        pipDismissedPendingStop = !isInPictureInPictureMode &&
            lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED
    }

    override fun onResume() {
        super.onResume()
        pipDismissedPendingStop = false
        io.github.luissuarez.frama.mobile.platform.FramaOfflineDownloadService.promoteIfPending(this)
    }

    override fun onStop() {
        val st = stateHolder?.uiState?.value
        // Strictly narrow background continuation in onStop() to Audio-Only listening mode.
        // Active floating PiP stays in PAUSED (never triggers onStop); entering onStop while
        // isInPictureInPictureMode == true means the user locked/turned off the screen, so
        // standard video PiP MUST pause instead of playing invisibly in a locked pocket.
        val keepRunningInBackground = st != null &&
            st.route is MobileRoute.Player &&
            st.audioOnlyMode
        if (!keepRunningInBackground && !isChangingConfigurations) {
            if (st?.route is MobileRoute.Player) {
                if (pipDismissedPendingStop) {
                    // User closed the floating PiP window: tear down decoder & finish Emby session cleanly.
                    pipDismissedPendingStop = false
                    stateHolder?.exitPlayer()
                } else {
                    playerEngine?.pause()
                    if (st.playingOfflineRecord != null) {
                        stateHolder?.checkpointActiveOfflineProgress(markStopped = true)
                    } else {
                        sessionController?.reportPaused(isPaused = true)
                    }
                }
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipActionReceiver) }
        val app = application as FramaMobileApplication
        app.uiNetworkRestoredListener = null
        app.uiMeteredNetworkEnteredListener = null
        lanDiscovery?.close()
        lanDiscovery = null

        val holder = stateHolder
        holder?.detachActivityCallbacks(this)

        val keepAudioAlive = !isChangingConfigurations &&
            holder?.shouldKeepAudioPlaybackAliveInBackground() == true
        if (!keepAudioAlive && !isChangingConfigurations) {
            // Checkpoint offline playback progress BEFORE releasing the Media3 engine so
            // currentPositionMs() is never sampled as 0L after playerEngine.release().
            val offlineCheckpointJob = holder?.checkpointActiveOfflineProgress(
                markStopped = true,
                flushIfOnline = true,
            )
            val controller = sessionController
            controller?.finishSession(releaseEngine = true)
            runBlocking {
                withTimeoutOrNull(1_000L) {
                    offlineCheckpointJob?.join()
                }
                withTimeoutOrNull(1_500L) {
                    controller?.lastFinalizationJob?.join()
                }
                controller?.shutdownDiagnostics(timeoutMs = 1_000L)
            }
            app.releaseSharedPlayerResources()
        }
        appUpdater = null
        playerEngine = null
        sessionController = null
        resetWindowBrightnessToSystem()
        stateHolder = null
        appScope.cancel()
        appIoScope.cancel()
        // Repository, process network monitor, offline download manager, and (when audio-only
        // background listening is active) the Media3 engine + MobileAppStateHolder stay alive in
        // FramaMobileApplication so sleep timers, heartbeats, ENDED auto-advance & reopening work seamlessly.
        repository = null
        super.onDestroy()
    }

    private fun enterMobilePipIfEligible() {
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            stateHolder?.showToast("当前设备不支持原生画中画", isError = true)
            return
        }
        val holder = stateHolder ?: return
        val st = holder.uiState.value
        if (st.route !is MobileRoute.Player) return
        // Re-enable video decoding when entering PiP from Audio-Only mode and allow a brief frame
        // settle window so the floating PiP surface avoids an initial solid-black flash.
        if (st.audioOnlyMode) {
            holder.toggleAudioOnlyMode()
            window.decorView.postDelayed(
                {
                    if (!isDestroyed && !isFinishing && stateHolder?.uiState?.value?.route is MobileRoute.Player) {
                        runCatching { enterPictureInPictureMode(buildPipParams(forceDisable = false)) }
                    }
                },
                120L,
            )
            return
        }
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

    private fun resolvePipAspectRatio(): Rational {
        val raw = playerEngine?.state?.value?.videoResolution ?: return Rational(16, 9)
        val sep = if ('×' in raw) '×' else 'x'
        val parts = raw.split(sep)
        if (parts.size != 2) return Rational(16, 9)
        val w = parts[0].trim().toIntOrNull() ?: return Rational(16, 9)
        val h = parts[1].trim().toIntOrNull() ?: return Rational(16, 9)
        if (w <= 0 || h <= 0) return Rational(16, 9)
        val ratio = w.toFloat() / h.toFloat()
        // Android strictly requires PiP aspect ratio within [1/2.39, 2.39] (approx 0.42..2.39).
        val clamped = ratio.coerceIn(0.45f, 2.35f)
        return Rational((clamped * 1000).toInt(), 1000)
    }

    private fun buildPipParams(forceDisable: Boolean): PictureInPictureParams {
        val st = stateHolder?.uiState?.value
        val inPlayer = !forceDisable && st?.route is MobileRoute.Player
        val isPlaying = inPlayer &&
            playerEngine?.state?.value?.playWhenReady == true &&
            playerEngine?.state?.value?.transport != TransportState.IDLE
        val rewindIntent = PendingIntent.getBroadcast(
            this,
            100,
            Intent(ACTION_PIP_REWIND_10).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_TOGGLE_PLAY).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val forwardIntent = PendingIntent.getBroadcast(
            this,
            102,
            Intent(ACTION_PIP_FORWARD_10).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val title = if (isPlaying) "暂停" else "播放"
        val actions = listOf(
            RemoteAction(
                Icon.createWithResource(this, android.R.drawable.ic_media_rew),
                "快退 10 秒",
                "快退 10 秒",
                rewindIntent,
            ),
            RemoteAction(
                Icon.createWithResource(this, iconRes),
                title,
                title,
                toggleIntent,
            ),
            RemoteAction(
                Icon.createWithResource(this, android.R.drawable.ic_media_ff),
                "快进 10 秒",
                "快进 10 秒",
                forwardIntent,
            ),
        )
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(resolvePipAspectRatio())
            .setActions(actions)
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

    companion object {
        private const val ACTION_PIP_TOGGLE_PLAY = "io.github.luissuarez.frama.mobile.ACTION_PIP_TOGGLE_PLAY"
        private const val ACTION_PIP_REWIND_10 = "io.github.luissuarez.frama.mobile.ACTION_PIP_REWIND_10"
        private const val ACTION_PIP_FORWARD_10 = "io.github.luissuarez.frama.mobile.ACTION_PIP_FORWARD_10"
    }
}
