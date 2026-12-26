package io.github.luissuarez.frama.tv

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.luissuarez.frama.data.RustEmbyRepository
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.DeviceMetadata
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.platform.AndroidAppUpdater
import io.github.luissuarez.frama.platform.AndroidDeviceCapabilityProbe
import io.github.luissuarez.frama.platform.AndroidNetworkMonitor
import io.github.luissuarez.frama.platform.AndroidNetworkUtils
import io.github.luissuarez.frama.platform.FramaImageLoader
import io.github.luissuarez.frama.player.AndroidFrameRateController
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.Media3VideoViewport
import io.github.luissuarez.frama.player.PlaybackSessionController
import io.github.luissuarez.frama.ui.FramaApp
import io.github.luissuarez.frama.ui.FramaStartupRecoveryScreen
import io.github.luissuarez.frama.ui.HostLifecycleEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

class MainActivity : ComponentActivity() {

    private var repository: RustEmbyRepository? = null
    private var playerEngine: Media3PlayerEngine? = null
    private var frameRateController: AndroidFrameRateController? = null
    private var sessionController: PlaybackSessionController? = null
    private var networkMonitor: AndroidNetworkMonitor? = null
    private var appUpdater: AndroidAppUpdater? = null
    private val appIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val backPressEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    private val hostLifecycleEvents = MutableSharedFlow<HostLifecycleEvent>(extraBufferCapacity = 4)

    private data class BootstrapBundle(
        val repository: RustEmbyRepository,
        val engine: Media3PlayerEngine,
        val controller: PlaybackSessionController,
        val updater: AndroidAppUpdater,
        val deviceCapabilities: DeviceCapabilitySnapshot,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Register singleton low-RAM Coil 3 ImageLoader once per process.
        FramaImageLoader.install(applicationContext)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    backPressEvents.tryEmit(Unit)
                }
            },
        )

        val deviceCapabilities = AndroidDeviceCapabilityProbe.probe(this)
        val afrController = AndroidFrameRateController { window }.also {
            frameRateController = it
        }
        val engine = Media3PlayerEngine(
            context = applicationContext,
            authProvider = { FramaImageLoader.currentAuthContext() },
            frameRateController = afrController,
        ).also { playerEngine = it }
        val updater = AndroidAppUpdater(applicationContext).also { appUpdater = it }

        setContent {
            var bootstrapError by remember { mutableStateOf<String?>(null) }
            var readyBundle by remember { mutableStateOf<BootstrapBundle?>(null) }

            fun attemptBootstrap() {
                bootstrapError = null
                runCatching {
                    val repo = RustEmbyRepository(
                        dataDir = filesDir.absolutePath,
                        device = DeviceMetadata(
                            clientName = "Frama",
                            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                            deviceId = getOrCreateDeviceId(),
                            appVersion = BuildConfig.VERSION_NAME,
                        ),
                    )
                    repository = repo
                    networkMonitor?.stop()
                    AndroidNetworkMonitor(applicationContext) {
                        appIoScope.launch {
                            runCatching { repo.flushOfflinePlaybackEvents() }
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
                    BootstrapBundle(
                        repository = repo,
                        engine = engine,
                        controller = controller,
                        updater = updater,
                        deviceCapabilities = deviceCapabilities,
                    )
                }.onSuccess { bundle ->
                    readyBundle = bundle
                }.onFailure { err ->
                    // Transient Keystore/storage failure preserves existing key material and
                    // lets the user retry without crashing the Activity (P2-B). Always redact raw text.
                    bootstrapError = redactSensitiveText(
                        err.message ?: "本地安全凭据存储暂不可用，请重试",
                    )
                }
            }

            LaunchedEffect(Unit) {
                attemptBootstrap()
            }

            val bundle = readyBundle
            if (bundle != null) {
                FramaApp(
                    repository = bundle.repository,
                    lanIpProvider = { AndroidNetworkUtils.findLanIpv4Address() },
                    playerEngine = bundle.engine,
                    sessionController = bundle.controller,
                    videoViewport = { eng, mod -> Media3VideoViewport(engine = eng, modifier = mod) },
                    appUpdater = bundle.updater,
                    deviceCapabilities = bundle.deviceCapabilities,
                    appVersion = BuildConfig.VERSION_NAME,
                    backPressEvents = backPressEvents,
                    hostLifecycleEvents = hostLifecycleEvents,
                    onActiveServerChanged = {
                        val auth = runCatching { bundle.repository.getActiveServerAuthContext() }.getOrNull()
                        FramaImageLoader.updateActiveAuthContext(auth)
                        if (auth != null) {
                            appIoScope.launch {
                                runCatching { bundle.repository.flushOfflinePlaybackEvents() }
                            }
                        }
                    },
                    onRequestExitApp = { finish() },
                )
            } else {
                FramaStartupRecoveryScreen(
                    errorMessage = bootstrapError,
                    onRetry = { attemptBootstrap() },
                    onExit = { finish() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        hostLifecycleEvents.tryEmit(HostLifecycleEvent.STARTED)
    }

    override fun onStop() {
        hostLifecycleEvents.tryEmit(HostLifecycleEvent.STOPPED)
        // Defensive fallback in case the Compose tree is already leaving composition during ON_STOP.
        sessionController?.finishSession(releaseEngine = true)
        frameRateController?.restoreOriginalMode()
        super.onStop()
    }

    override fun onDestroy() {
        val controller = sessionController
        controller?.finishSession(releaseEngine = true)
        // Ensure final Stopped report AND bounded diagnostic flush/cancellation finish strictly
        // before closing the Rust store so zero diagnostic retries can run post-close (P2-02).
        runBlocking {
            withTimeoutOrNull(1_500L) {
                controller?.lastFinalizationJob?.join()
            }
            controller?.shutdownDiagnostics(timeoutMs = 1_000L)
        }
        networkMonitor?.stop()
        networkMonitor = null
        appUpdater?.cancel()
        appUpdater = null
        playerEngine?.release()
        playerEngine = null
        frameRateController?.restoreOriginalMode()
        frameRateController = null
        sessionController = null
        appIoScope.cancel()
        repository?.close()
        repository = null
        super.onDestroy()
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
