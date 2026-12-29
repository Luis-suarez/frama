package io.github.luissuarez.frama.mobile

import android.app.Application
import android.content.Context
import android.os.Build
import io.github.luissuarez.frama.data.RustEmbyRepository
import io.github.luissuarez.frama.domain.DeviceMetadata
import io.github.luissuarez.frama.mobile.platform.FramaOfflineDownloadService
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.platform.MobilePreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Process-scoped application container for Frama Mobile.
 * Owns the long-lived Rust repository, preference store, local subtitle store, and offline
 * download manager so multi-gigabyte offline downloads survive Activity recreation or backgrounding.
 */
class FramaMobileApplication : Application() {

    val applicationIoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var prefsStore: MobilePreferencesStore
        private set

    lateinit var localSubtitleStore: LocalSubtitleStore
        private set

    private val repoMutex = Mutex()

    @Volatile
    private var repositoryInstance: RustEmbyRepository? = null

    @Volatile
    private var offlineManagerInstance: MobileOfflineDownloadManager? = null

    override fun onCreate() {
        super.onCreate()
        prefsStore = MobilePreferencesStore(applicationContext)
        localSubtitleStore = LocalSubtitleStore(applicationContext)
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
