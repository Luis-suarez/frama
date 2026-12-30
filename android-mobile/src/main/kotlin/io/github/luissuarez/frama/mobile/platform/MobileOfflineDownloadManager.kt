package io.github.luissuarez.frama.mobile.platform

import android.content.Context
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.OfflineSubtitleEntry
import io.github.luissuarez.frama.domain.offlineIsolationKey
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.platform.EmbyOriginSafeHttp
import io.github.luissuarez.frama.player.ExternalSubtitle
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.planUsesLoopbackRelayOnly
import io.github.luissuarez.frama.player.selectEffectivePlaybackUrl
import io.github.luissuarez.frama.player.selectEffectiveSubtitleUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Real disk-backed offline cache engine for Android Mobile:
 * - Resolves media & subtitles exclusively via Rust Core `resolveOfflineDownload` (zero direct Emby REST calls).
 * - Supports HTTP Range resume (`Range: bytes=<offset>-`), pause, cancel, delete, Wi-Fi-only guard,
 *   and strict `(profileId, serverId, itemId, episodeId)` four-way isolation (Personal Space vs Kids Mode).
 * - Plays back completed files offline via `file://` URI directly into Media3PlayerEngine.
 */
class MobileOfflineDownloadManager(
    context: Context,
    private val repository: EmbyRepository,
    private val prefsStore: MobilePreferencesStore,
    private val scope: CoroutineScope,
    private val onActiveDownloadsChanged: (activeCount: Int, summaryTitle: String) -> Unit = { _, _ -> },
) {
    private val appContext = context.applicationContext
    private val baseDir = File(appContext.filesDir, "offline_media").apply { mkdirs() }
    private val baseDirCanonicalPrefix: String =
        runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath) + File.separator
    private val indexFile = File(baseDir, "index.json")
    private val indexBackupFile = File(baseDir, "index.json.bak")
    private val indexFileLock = Any()

    private val _records = MutableStateFlow<Map<String, OfflineDownloadRecord>>(
        loadIndex().let { (loaded, corrupted) ->
            // If index files exist on disk yet both primary & backup are unreadable, NEVER sweep
            // media files — preserving user gigabytes of cached movies against catastrophic wipe.
            if (!corrupted) {
                sweepOrphanedDiskFiles(loaded)
            }
            loaded
        },
    )
    val records: StateFlow<Map<String, OfflineDownloadRecord>> = _records.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val drainingJobs = ConcurrentHashMap<String, Job>()
    private val keyFileMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val attemptCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeAttemptIds = ConcurrentHashMap<String, Long>()
    // Cap concurrent offline media downloads to 2 streams so batch "Cache Season" stays friendly
    // to Emby/Jellyfin/Plex/fnOS server rate limits and avoids bandwidth thrashing.
    private val downloadSemaphore = Semaphore(permits = 2)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val indexPersistDispatcher = Dispatchers.IO.limitedParallelism(1)

    internal fun isWithinBaseDirForRead(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        if (!canonical.startsWith(baseDirCanonicalPrefix)) return false
        val target = File(canonical)
        val ext = target.extension.lowercase(Locale.ROOT)
        if (ext !in setOf("media", "ass", "ssa", "srt", "vtt")) return false
        return target.isFile
    }

    private fun isWithinBaseDirForDelete(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        if (!canonical.startsWith(baseDirCanonicalPrefix)) return false
        val target = File(canonical)
        if (target.isDirectory) return false
        val ext = target.extension.lowercase(Locale.ROOT)
        return ext in setOf("media", "part", "ass", "ssa", "srt", "vtt")
    }

    private fun notifyActiveDownloads() {
        // Count BOTH DOWNLOADING and QUEUED so batch "Cache Season" never momentarily drops to 0
        // during episode handoff and kills the ForegroundService while backgrounded.
        val active = _records.value.values.filter {
            it.status == OfflineDownloadStatus.DOWNLOADING || it.status == OfflineDownloadStatus.QUEUED
        }
        val headline = active.firstOrNull { it.status == OfflineDownloadStatus.DOWNLOADING }?.title
            ?: active.firstOrNull()?.title.orEmpty()
        onActiveDownloadsChanged(active.size, headline)
    }

    fun recordsForProfile(profileId: String): List<OfflineDownloadRecord> =
        _records.value.values
            .filter { it.profileId == profileId }
            .sortedByDescending { it.createdAtMs }

    fun findRecord(
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String? = null,
    ): OfflineDownloadRecord? {
        val key = offlineIsolationKey(profileId, serverId, itemId, episodeId)
        val rec = _records.value[key] ?: return null
        val file = File(rec.localFilePath)
        if (rec.status == OfflineDownloadStatus.COMPLETED && !isWithinBaseDirForRead(file)) {
            return rec.copy(status = OfflineDownloadStatus.FAILED, errorMessage = "本地缓存文件已丢失")
        }
        return rec
    }

    /**
     * Locate a completed, verified local cache matching a playback request (either a standalone
     * movie `itemId` or a specific episode `episodeId == targetItemId`) within the active profile
     * and server so tapping Play from Detail or Episode lists plays locally with zero data usage.
     *
     * When [allowFallbackAnyCompleted] is true (e.g. device is offline), falls back to any verified
     * completed local file for the same item if the preferred edition wasn't cached locally.
     */
    fun findCompletedRecordForPlayback(
        profileId: String,
        serverId: String,
        targetItemId: String,
        requestedMediaSourceId: String? = null,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
        allowFallbackAnyCompleted: Boolean = false,
    ): OfflineDownloadRecord? {
        val cleanSource = requestedMediaSourceId?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = _records.value.values.filter { rec ->
            if (rec.profileId != profileId || rec.serverId != serverId) return@filter false
            if (rec.status != OfflineDownloadStatus.COMPLETED) return@filter false
            val matchesTarget = (rec.episodeId != null && rec.episodeId == targetItemId) ||
                (rec.episodeId == null && rec.itemId == targetItemId)
            if (!matchesTarget) return@filter false
            val file = File(rec.localFilePath)
            isWithinBaseDirForRead(file) && file.length() > 0L
        }
        val exactMatch = candidates.firstOrNull { rec ->
            !isSwitchingOfflinePreferredVersion(
                existing = rec,
                requestedSourceId = cleanSource,
                preferredSourceName = preferredSourceName,
                preferredSourceBadge = preferredSourceBadge,
            )
        }
        if (exactMatch != null) return exactMatch
        return if (allowFallbackAnyCompleted) candidates.firstOrNull() else null
    }

    /**
     * Find a completed local cache for [targetItemId] whose bitrate/resolution fits within the
     * active cellular cap so 5G users with a cached 1080p/720p lightweight file NEVER waste
     * cellular data re-streaming the same lightweight edition just because Wi-Fi remembered 4K.
     */
    fun findCompletedRecordForCellularCap(
        profileId: String,
        serverId: String,
        targetItemId: String,
        cellularCapBps: Long,
    ): OfflineDownloadRecord? {
        if (cellularCapBps <= 0L) return null
        return _records.value.values.firstOrNull { rec ->
            if (rec.profileId != profileId || rec.serverId != serverId) return@firstOrNull false
            if (rec.status != OfflineDownloadStatus.COMPLETED) return@firstOrNull false
            val matchesTarget = (rec.episodeId != null && rec.episodeId == targetItemId) ||
                (rec.episodeId == null && rec.itemId == targetItemId)
            if (!matchesTarget) return@firstOrNull false
            val file = File(rec.localFilePath)
            isWithinBaseDirForRead(file) &&
                file.length() > 0L &&
                isOfflineRecordCompatibleWithCellularCap(rec, cellularCapBps)
        }
    }

    /**
     * Resume Wi-Fi-paused downloads strictly scoped to the active profile (and optionally active
     * server) so restoring Wi-Fi while inside Kids Mode NEVER attempts to resolve Personal Space
     * downloads (which Rust Core would reject and flip to FAILED).
     */
    fun resumeWifiPausedDownloads(
        activeProfileId: String? = null,
        activeServerId: String? = null,
    ): Int {
        if (prefsStore.settings.value.wifiOnlyDownload &&
            MobileNetworkHelper.isOnMeteredCellular(appContext)
        ) {
            return 0
        }
        val cleanProfile = activeProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        val cleanServer = activeServerId?.trim()?.takeIf { it.isNotEmpty() }
        var resumed = 0
        _records.value.values
            .filter {
                it.status == OfflineDownloadStatus.PAUSED &&
                    it.pausedByWifiPolicy &&
                    it.profileId == cleanProfile &&
                    (cleanServer == null || it.serverId == cleanServer)
            }
            .forEach { rec ->
                val blocked = startOrResumeDownload(
                    profileId = rec.profileId,
                    serverId = rec.serverId,
                    itemId = rec.itemId,
                    episodeId = rec.episodeId,
                    mediaSourceId = rec.mediaSourceId.takeIf { it.isNotBlank() },
                    title = rec.title,
                    subtitle = rec.subtitle,
                    posterUrl = rec.posterUrl,
                    durationMs = rec.durationMs,
                    seasonNumber = rec.seasonNumber,
                    episodeNumber = rec.episodeNumber,
                    preferredSourceName = rec.mediaSourceName,
                    preferredSourceBadge = rec.videoBadge,
                )
                if (blocked == null) resumed += 1
            }
        return resumed
    }

    fun pauseDownloadsForWifiPolicy(reason: String = "已切换移动网络，自动暂停离线缓存（仅 Wi-Fi 保护）"): Int {
        val targets = _records.value.values
            .filter { it.status == OfflineDownloadStatus.DOWNLOADING || it.status == OfflineDownloadStatus.QUEUED }
            .map { it.key }
        targets.forEach { key ->
            val cur = _records.value[key] ?: return@forEach
            activeAttemptIds.remove(key)
            val partLen = File("${cur.localFilePath}.part").takeIf { it.isFile }?.length() ?: 0L
            val nextBytes = maxOf(cur.downloadedBytes, partLen).let { b ->
                cur.totalBytes?.takeIf { it > 0L }?.let { total -> b.coerceAtMost(total) } ?: b
            }
            upsertRecord(
                cur.copy(
                    status = OfflineDownloadStatus.PAUSED,
                    downloadedBytes = nextBytes,
                    pausedByWifiPolicy = true,
                    errorMessage = reason,
                ),
                persist = false,
            )
            activeCalls.remove(key)?.cancel()
            activeJobs.remove(key)?.let { oldJob ->
                drainingJobs[key] = oldJob
                oldJob.cancel()
            }
        }
        if (targets.isNotEmpty()) {
            persistIndexSync()
        }
        notifyActiveDownloads()
        return targets.size
    }

    fun pauseDownloadsForServer(serverId: String, reason: String = "所属服务器已移除，已暂停未完成缓存"): Int {
        val clean = serverId.trim()
        if (clean.isEmpty()) return 0
        val targets = _records.value.values
            .filter {
                it.serverId == clean &&
                    (it.status == OfflineDownloadStatus.DOWNLOADING || it.status == OfflineDownloadStatus.QUEUED)
            }
            .map { it.key }
        targets.forEach { key ->
            val cur = _records.value[key] ?: return@forEach
            activeAttemptIds.remove(key)
            val partLen = File("${cur.localFilePath}.part").takeIf { it.isFile }?.length() ?: 0L
            val nextBytes = maxOf(cur.downloadedBytes, partLen).let { b ->
                cur.totalBytes?.takeIf { it > 0L }?.let { total -> b.coerceAtMost(total) } ?: b
            }
            upsertRecord(
                cur.copy(
                    status = OfflineDownloadStatus.PAUSED,
                    downloadedBytes = nextBytes,
                    pausedByWifiPolicy = false,
                    errorMessage = reason,
                ),
                persist = false,
            )
            activeCalls.remove(key)?.cancel()
            activeJobs.remove(key)?.let { oldJob ->
                drainingJobs[key] = oldJob
                oldJob.cancel()
            }
        }
        if (targets.isNotEmpty()) {
            persistIndexSync()
        }
        notifyActiveDownloads()
        return targets.size
    }

    fun pauseAllActiveDownloads(reason: String = "已暂停（保留断点）") {
        val activeKeys = _records.value.values
            .filter { it.status == OfflineDownloadStatus.DOWNLOADING || it.status == OfflineDownloadStatus.QUEUED }
            .map { it.key }
        activeKeys.forEach { key ->
            val cur = _records.value[key] ?: return@forEach
            activeAttemptIds.remove(key)
            val partLen = File("${cur.localFilePath}.part").takeIf { it.isFile }?.length() ?: 0L
            val nextBytes = maxOf(cur.downloadedBytes, partLen).let { b ->
                cur.totalBytes?.takeIf { it > 0L }?.let { total -> b.coerceAtMost(total) } ?: b
            }
            upsertRecord(
                cur.copy(
                    status = OfflineDownloadStatus.PAUSED,
                    downloadedBytes = nextBytes,
                    pausedByWifiPolicy = false,
                    errorMessage = reason,
                ),
                persist = false,
            )
            activeCalls.remove(key)?.cancel()
            activeJobs.remove(key)?.let { oldJob ->
                drainingJobs[key] = oldJob
                oldJob.cancel()
            }
        }
        if (activeKeys.isNotEmpty()) {
            persistIndexSync()
        }
        notifyActiveDownloads()
    }

    internal enum class ExistingOfflineDisposition {
        ALREADY_COMPLETED,
        ALREADY_ACTIVE,
        REPLACE_SOURCE_AND_DOWNLOAD,
        START_OR_RESUME,
    }

    enum class OfflineEnqueueStatus {
        ENQUEUED,
        REPLACED_SOURCE_ENQUEUED,
        ALREADY_COMPLETED,
        ALREADY_ACTIVE,
        BLOCKED,
    }

    data class OfflineEnqueueResult(
        val status: OfflineEnqueueStatus,
        val message: String? = null,
    )

    fun startOrResumeDownload(
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        mediaSourceId: String?,
        title: String,
        subtitle: String?,
        posterUrl: String?,
        durationMs: Long?,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        initialResumePositionMs: Long = 0L,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
    ): String? {
        val result = enqueueOrResumeDownload(
            profileId = profileId,
            serverId = serverId,
            itemId = itemId,
            episodeId = episodeId,
            mediaSourceId = mediaSourceId,
            title = title,
            subtitle = subtitle,
            posterUrl = posterUrl,
            durationMs = durationMs,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            initialResumePositionMs = initialResumePositionMs,
            preferredSourceName = preferredSourceName,
            preferredSourceBadge = preferredSourceBadge,
        )
        return if (result.status == OfflineEnqueueStatus.BLOCKED) result.message else null
    }

    fun enqueueOrResumeDownload(
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        mediaSourceId: String?,
        title: String,
        subtitle: String?,
        posterUrl: String?,
        durationMs: Long?,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        initialResumePositionMs: Long = 0L,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
        initialCloudCompleted: Boolean = false,
    ): OfflineEnqueueResult {
        val wifiOnly = prefsStore.settings.value.wifiOnlyDownload
        if (wifiOnly && MobileNetworkHelper.isOnMeteredCellular(appContext)) {
            return OfflineEnqueueResult(
                OfflineEnqueueStatus.BLOCKED,
                "当前为移动蜂窝网络，已开启「仅 Wi-Fi 缓存」保护",
            )
        }
        if (baseDir.usableSpace < MIN_FREE_STORAGE_BYTES) {
            return OfflineEnqueueResult(
                OfflineEnqueueStatus.BLOCKED,
                "本机可用存储空间不足（需至少预留 200 MB），请先清理缓存",
            )
        }

        val key = offlineIsolationKey(profileId, serverId, itemId, episodeId)
        val existing = _records.value[key]
        val existingFile = existing?.localFilePath?.let(::File)
        val existingCompletedReadable = existing?.status == OfflineDownloadStatus.COMPLETED &&
            existingFile != null &&
            isWithinBaseDirForRead(existingFile)
        val requestedSourceId = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() }
        val priorSourceId = existing?.mediaSourceId?.trim()?.takeIf { it.isNotEmpty() }
        val switchingPreferredVersion = existing != null && isSwitchingOfflinePreferredVersion(
            existing = existing,
            requestedSourceId = requestedSourceId,
            preferredSourceName = preferredSourceName,
            preferredSourceBadge = preferredSourceBadge,
        )
        val disposition = resolveExistingOfflineDownloadDisposition(
            existingStatus = existing?.status,
            existingCompletedReadable = existingCompletedReadable,
            existingActiveJob = activeJobs[key]?.isActive == true,
            existingSourceId = priorSourceId,
            requestedSourceId = requestedSourceId,
            switchingPreferredVersion = switchingPreferredVersion,
        )
        when (disposition) {
            ExistingOfflineDisposition.ALREADY_COMPLETED -> {
                if (existing != null && initialResumePositionMs > existing.lastPositionMs) {
                    updatePlaybackProgress(key, initialResumePositionMs)
                }
                return OfflineEnqueueResult(
                    OfflineEnqueueStatus.ALREADY_COMPLETED,
                    "当前版本已完成离线缓存",
                )
            }
            ExistingOfflineDisposition.ALREADY_ACTIVE -> {
                return OfflineEnqueueResult(
                    OfflineEnqueueStatus.ALREADY_ACTIVE,
                    "该条目已在离线缓存队列中",
                )
            }
            ExistingOfflineDisposition.REPLACE_SOURCE_AND_DOWNLOAD,
            ExistingOfflineDisposition.START_OR_RESUME -> Unit
        }

        val switchingSource = disposition == ExistingOfflineDisposition.REPLACE_SOURCE_AND_DOWNLOAD
        val fileSlug = sha256Hex(key).take(24)
        val finalFile = File(baseDir, "$fileSlug.media")
        val partFile = File(baseDir, "$fileSlug.media.part")

        if (switchingSource) {
            // Cancel any in-flight job on the previous mediaSourceId and discard old files so we
            // NEVER stitch bytes from two distinct encodes via HTTP Range resume.
            activeAttemptIds.remove(key)
            activeCalls.remove(key)?.cancel()
            activeJobs.remove(key)?.let { oldJob ->
                drainingJobs[key] = oldJob
                oldJob.cancel()
            }
            if (isWithinBaseDirForDelete(finalFile)) runCatching { finalFile.delete() }
            if (isWithinBaseDirForDelete(partFile)) runCatching { partFile.delete() }
            if (existing != null) {
                val oldSubPaths = (existing.localSubtitlePaths + existing.localSubtitleEntries.map { it.localFilePath }).distinct()
                oldSubPaths.forEach { path ->
                    val subFile = File(path)
                    if (isWithinBaseDirForDelete(subFile)) runCatching { subFile.delete() }
                }
            }
            prefsStore.clearOfflineTrackSelection(key)
        }

        val existingPartBytes = if (switchingSource) 0L else (partFile.takeIf { it.isFile }?.length() ?: 0L)
        val safeInitialResume = initialResumePositionMs.coerceAtLeast(0L)

        val cleanPreferredSourceName = preferredSourceName?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (!switchingSource) existing?.mediaSourceName?.trim()?.takeIf { it.isNotEmpty() } else null
        val cleanPreferredSourceBadge = preferredSourceBadge?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (!switchingSource) existing?.videoBadge?.trim()?.takeIf { it.isNotEmpty() } else null
        val initialRecord = existing?.copy(
            mediaSourceId = if (switchingSource) requestedSourceId.orEmpty() else (requestedSourceId ?: existing.mediaSourceId),
            mediaSourceName = cleanPreferredSourceName,
            status = OfflineDownloadStatus.QUEUED,
            downloadedBytes = existingPartBytes,
            totalBytes = if (switchingSource) null else existing.totalBytes,
            lastPositionMs = maxOf(existing.lastPositionMs, safeInitialResume),
            seasonNumber = seasonNumber ?: existing.seasonNumber,
            episodeNumber = episodeNumber ?: existing.episodeNumber,
            videoBadge = cleanPreferredSourceBadge,
            localSubtitlePaths = if (switchingSource) emptyList() else existing.localSubtitlePaths,
            localSubtitleEntries = if (switchingSource) emptyList() else existing.localSubtitleEntries,
            pausedByWifiPolicy = false,
            errorMessage = null,
            cloudCompletedBaseline = initialCloudCompleted || existing.cloudCompletedBaseline,
        ) ?: OfflineDownloadRecord(
            key = key,
            profileId = profileId,
            serverId = serverId,
            itemId = itemId,
            episodeId = episodeId,
            mediaSourceId = requestedSourceId.orEmpty(),
            mediaSourceName = cleanPreferredSourceName,
            title = title,
            subtitle = subtitle,
            posterUrl = posterUrl,
            localFilePath = finalFile.absolutePath,
            downloadedBytes = existingPartBytes,
            durationMs = durationMs,
            lastPositionMs = safeInitialResume,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            videoBadge = cleanPreferredSourceBadge,
            status = OfflineDownloadStatus.QUEUED,
            createdAtMs = System.currentTimeMillis(),
            cloudCompletedBaseline = initialCloudCompleted,
        )
        upsertRecord(initialRecord)
        notifyActiveDownloads()

        val priorDrainingJob = drainingJobs[key]
        val keyMutex = keyFileMutexes.computeIfAbsent(key) { Mutex() }
        val myAttemptId = attemptCounter.incrementAndGet()
        activeAttemptIds[key] = myAttemptId
        lateinit var selfJob: Job
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var relayClientSessionId: String? = null
            var httpHandle: EmbyOriginSafeHttp.MediaHttpClientHandle? = null
            var currentCall: Call? = null
            try {
                // Wait for any concurrently cancelled predecessor job on the same key AND acquire
                // per-key Mutex so even rapid 4x Pause->Resume clicks NEVER double-write `.part`.
                if (priorDrainingJob != null && priorDrainingJob !== selfJob) {
                    runCatching { priorDrainingJob.cancelAndJoin() }
                }
                keyMutex.withLock {
                if (switchingSource) {
                    // Re-sweep inside keyMutex AFTER predecessor drained so late IO flushes from
                    // the previous source can NEVER survive into the new source's Range request.
                    if (isWithinBaseDirForDelete(finalFile)) runCatching { finalFile.delete() }
                    if (isWithinBaseDirForDelete(partFile)) runCatching { partFile.delete() }
                    updateIfPresent(key) { cur ->
                        if (cur.downloadedBytes != 0L || cur.totalBytes != null) {
                            cur.copy(downloadedBytes = 0L, totalBytes = null)
                        } else {
                            cur
                        }
                    }
                }
                downloadSemaphore.withPermit {
                coroutineContext.ensureActive()
                val preStatus = _records.value[key]?.status
                if (preStatus != OfflineDownloadStatus.QUEUED && preStatus != OfflineDownloadStatus.DOWNLOADING) {
                    return@withPermit
                }
                // Re-check Wi-Fi-only policy AFTER acquiring semaphore permit so queued "Cache Season"
                // jobs NEVER issue resolveOfflineDownload or OkHttp range requests after switching to 5G.
                if (prefsStore.settings.value.wifiOnlyDownload && MobileNetworkHelper.isOnMeteredCellular(appContext)) {
                    updateIfPresent(key) {
                        it.copy(
                            status = OfflineDownloadStatus.PAUSED,
                            pausedByWifiPolicy = true,
                            errorMessage = "当前为移动蜂窝网络，已暂停等待 Wi-Fi 恢复",
                        )
                    }
                    notifyActiveDownloads()
                    return@withPermit
                }
                updateIfPresent(key) { it.copy(status = OfflineDownloadStatus.DOWNLOADING) }
                notifyActiveDownloads()
                val targetItemId = episodeId?.takeIf { it.isNotBlank() } ?: itemId
                // Resolve explicit sibling version matching BEFORE resolveOfflineDownload so
                // "Cache Season" / multi-version episodes immediately inherit the user's chosen
                // lightweight edition with zero SQLite write/read race AND full Kids Readonly Borrow support.
                val effectiveMediaSourceId = requestedSourceId
                    ?: if (!cleanPreferredSourceName.isNullOrBlank() || !cleanPreferredSourceBadge.isNullOrBlank()) {
                        val candidateSources = runCatching {
                            repository.getItemDetail(targetItemId).mediaSources
                        }.getOrDefault(emptyList())
                        matchPreferredOfflineMediaSourceId(
                            sources = candidateSources,
                            preferredName = cleanPreferredSourceName,
                            preferredBadge = cleanPreferredSourceBadge,
                        )
                    } else {
                        null
                    }
                val plan = repository.resolveOfflineDownload(
                    itemId = targetItemId,
                    mediaSourceId = effectiveMediaSourceId,
                    expectedServerId = serverId,
                )
                relayClientSessionId = plan.clientSessionId.takeIf { it.isNotBlank() }
                // Second line of defense: if resolved plan points to a different mediaSourceId
                // than the paused `.part` on disk (e.g. sibling preferredName matched another encode),
                // wipe `.media`, `.part`, associated subtitles, and track memory before any Range request
                // so bytes NEVER get spliced across encodes.
                val resolvedSourceName = plan.mediaSources.firstOrNull { it.id == plan.mediaSourceId }
                    ?.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: cleanPreferredSourceName
                if (priorSourceId != null &&
                    plan.mediaSourceId.isNotBlank() &&
                    plan.mediaSourceId != priorSourceId
                ) {
                    if (isWithinBaseDirForDelete(finalFile)) runCatching { finalFile.delete() }
                    if (isWithinBaseDirForDelete(partFile)) runCatching { partFile.delete() }
                    val curSubs = _records.value[key]?.let { rec ->
                        (rec.localSubtitlePaths + rec.localSubtitleEntries.map { it.localFilePath }).distinct()
                    }.orEmpty()
                    curSubs.forEach { path ->
                        val subFile = File(path)
                        if (isWithinBaseDirForDelete(subFile)) runCatching { subFile.delete() }
                    }
                    prefsStore.clearOfflineTrackSelection(key)
                    updateIfPresent(key) { cur ->
                        cur.copy(
                            mediaSourceId = plan.mediaSourceId,
                            mediaSourceName = resolvedSourceName ?: cur.mediaSourceName,
                            localSubtitlePaths = emptyList(),
                            localSubtitleEntries = emptyList(),
                            downloadedBytes = 0L,
                            totalBytes = null,
                        )
                    }
                } else if (resolvedSourceName != null) {
                    updateIfPresent(key, persist = false) { cur ->
                        if (cur.mediaSourceName == resolvedSourceName) cur else cur.copy(mediaSourceName = resolvedSourceName)
                    }
                }
                // Abort immediately without re-inserting if user cancelled/deleted while resolve blocked.
                coroutineContext.ensureActive()
                if (_records.value[key]?.status != OfflineDownloadStatus.DOWNLOADING) {
                    return@withPermit
                }
                val downloadUrl = selectEffectivePlaybackUrl(plan)
                val boundAuth = if (planUsesLoopbackRelayOnly(plan)) null else plan.authContext
                val sessionHandle = EmbyOriginSafeHttp.createSessionMediaClientHandle(
                    boundAuth = boundAuth,
                    followSystemProxy = true,
                ).also { httpHandle = it }

                var written = 0L
                var resolvedTotalBytes: Long? = null
                var streamReadyForFinalize = false
                for (attempt in 0..1) {
                    val resumeOffset = partFile.takeIf { it.isFile }?.length()?.coerceAtLeast(0L) ?: 0L
                    val reqBuilder = Request.Builder().url(downloadUrl)
                    if (resumeOffset > 0L) {
                        reqBuilder.header("Range", "bytes=$resumeOffset-")
                    }
                    val call = sessionHandle.client.newCall(reqBuilder.build())
                    currentCall = call
                    activeCalls[key] = call
                    coroutineContext.ensureActive()
                    if (_records.value[key]?.status != OfflineDownloadStatus.DOWNLOADING) {
                        call.cancel()
                        activeCalls.remove(key, call)
                        return@withPermit
                    }

                    var retryFromZeroAfter416 = false
                    call.execute().use { resp ->
                        if (resp.code == 416 && resumeOffset > 0L) {
                            val totalFrom416 = parseContentRangeTotal(resp.header("Content-Range"))
                            when (classifyHttp416ResumeAction(resumeOffset, totalFrom416)) {
                                Http416ResumeAction.PROMOTE_COMPLETE -> {
                                    written = resumeOffset
                                    resolvedTotalBytes = totalFrom416
                                    streamReadyForFinalize = true
                                    return@use
                                }
                                Http416ResumeAction.RESTART_FROM_ZERO -> {
                                    if (attempt == 0) {
                                        runCatching { partFile.delete() }
                                        updateIfPresent(key) { cur ->
                                            cur.copy(downloadedBytes = 0L, totalBytes = totalFrom416)
                                        }
                                        retryFromZeroAfter416 = true
                                        return@use
                                    }
                                    error("服务器拒绝断点续传（HTTP 416），已重置断点请重试")
                                }
                            }
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            error("下载失败（HTTP ${resp.code}）")
                        }
                        val body = resp.body ?: error("媒体服务器返回空数据流")
                        val rangeStart = parseContentRangeStart(resp.header("Content-Range"))
                        // Fail closed on HTTP 206 offset mismatch so we NEVER truncate and overwrite
                        // the existing checkpoint with a headerless partial slice.
                        val appendMode = resolveHttpResumeAppendMode(
                            httpCode = resp.code,
                            resumeOffset = resumeOffset,
                            contentRangeStart = rangeStart,
                        )
                        val baseOffset = if (appendMode) resumeOffset else 0L
                        val contentLength = body.contentLength().takeIf { it > 0L }
                        val totalBytes = contentLength?.let { baseOffset + it }
                            ?: parseContentRangeTotal(resp.header("Content-Range"))
                        val remainingBytes = totalBytes?.let { (it - baseOffset).coerceAtLeast(0L) } ?: 0L
                        if (baseDir.usableSpace < remainingBytes + MIN_FREE_STORAGE_BYTES) {
                            error("本机可用存储空间不足，已中止离线缓存（需预留至少 200 MB 安全余量）")
                        }

                        // Strict CAS without `?: initialRecord` fallback so a deleted task can NEVER resurrect.
                        var stillDownloading = false
                        _records.update { map ->
                            val cur = map[key]
                            if (cur == null || cur.status != OfflineDownloadStatus.DOWNLOADING) {
                                map
                            } else {
                                stillDownloading = true
                                map + (
                                    key to cur.copy(
                                        mediaSourceId = plan.mediaSourceId,
                                        durationMs = plan.durationMs ?: durationMs,
                                        introStartMs = plan.introStartMs ?: cur.introStartMs,
                                        introEndMs = plan.introEndMs ?: cur.introEndMs,
                                        outroStartMs = plan.outroStartMs ?: cur.outroStartMs,
                                        videoBadge = plan.videoBadge?.takeIf { it.isNotBlank() } ?: cur.videoBadge,
                                        downloadedBytes = baseOffset,
                                        totalBytes = totalBytes,
                                        pausedByWifiPolicy = false,
                                        errorMessage = null,
                                    )
                                )
                            }
                        }
                        if (!stillDownloading) return@withPermit
                        persistIndex()

                        written = baseOffset
                        resolvedTotalBytes = totalBytes
                        var bytesSinceSpaceCheck = 0L
                        var lastEmitMs = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(partFile, appendMode).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val currentRec = _records.value[key]
                                    if (currentRec == null || currentRec.status != OfflineDownloadStatus.DOWNLOADING) {
                                        output.flush()
                                        if (currentRec == null) runCatching { partFile.delete() }
                                        return@withPermit
                                    }
                                    if (prefsStore.settings.value.wifiOnlyDownload &&
                                        MobileNetworkHelper.isOnMeteredCellular(appContext)
                                    ) {
                                        output.flush()
                                        updateIfPresent(key) { cur ->
                                            cur.copy(
                                                downloadedBytes = written,
                                                totalBytes = totalBytes,
                                                status = OfflineDownloadStatus.PAUSED,
                                                pausedByWifiPolicy = true,
                                                errorMessage = "已切至移动网络，等待 Wi-Fi 自动续传",
                                            )
                                        }
                                        return@withPermit
                                    }
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                    written += read
                                    bytesSinceSpaceCheck += read
                                    if (bytesSinceSpaceCheck >= SPACE_CHECK_INTERVAL_BYTES) {
                                        bytesSinceSpaceCheck = 0L
                                        if (baseDir.usableSpace < MIN_FREE_STORAGE_BYTES) {
                                            output.flush()
                                            error("本机剩余存储空间不足 200 MB，已暂停离线缓存")
                                        }
                                    }
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitMs >= 200L) {
                                        lastEmitMs = now
                                        // Atomic CAS update: never overwrite a concurrent PAUSED/deleted transition.
                                        _records.update { map ->
                                            val cur = map[key]
                                            if (cur != null && cur.status == OfflineDownloadStatus.DOWNLOADING) {
                                                map + (key to cur.copy(downloadedBytes = written, totalBytes = totalBytes))
                                            } else {
                                                map
                                            }
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                        streamReadyForFinalize = true
                    }
                    if (!retryFromZeroAfter416) break
                }

                if (!streamReadyForFinalize) return@withPermit
                val preFinalize = _records.value[key]
                if (preFinalize == null || preFinalize.status != OfflineDownloadStatus.DOWNLOADING) {
                    if (preFinalize == null) runCatching { partFile.delete() }
                    return@withPermit
                }
                if (!isDownloadComplete(written, resolvedTotalBytes)) {
                    error("离线缓存传输未完成（已接收 $written / ${resolvedTotalBytes ?: 0L} 字节），请重试续传")
                }

                // Best-effort download of external subtitles BEFORE renaming `.part -> .media` so any
                // pause / 5G switch / process kill during subtitle fetches preserves the full `.part`
                // checkpoint instead of forcing a multi-GB full redownload from byte 0.
                val savedSubEntries = downloadExternalSubtitles(
                    key = key,
                    plan = plan,
                    httpHandle = sessionHandle,
                    fileSlug = fileSlug,
                )

                val beforeRename = _records.value[key]
                if (beforeRename == null || beforeRename.status != OfflineDownloadStatus.DOWNLOADING) {
                    savedSubEntries.forEach { entry ->
                        val f = File(entry.localFilePath)
                        if (isWithinBaseDirForDelete(f)) runCatching { f.delete() }
                    }
                    if (beforeRename == null) {
                        runCatching { partFile.delete() }
                    }
                    return@withPermit
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                val finalized = updateIfPresent(key, persist = false) { cur ->
                    if (cur.status != OfflineDownloadStatus.DOWNLOADING) {
                        cur
                    } else {
                        cur.copy(
                            mediaSourceId = plan.mediaSourceId,
                            localFilePath = finalFile.absolutePath,
                            localSubtitlePaths = savedSubEntries.map { it.localFilePath },
                            localSubtitleEntries = savedSubEntries,
                            downloadedBytes = written,
                            totalBytes = resolvedTotalBytes ?: written,
                            durationMs = plan.durationMs ?: durationMs,
                            introStartMs = plan.introStartMs ?: cur.introStartMs,
                            introEndMs = plan.introEndMs ?: cur.introEndMs,
                            outroStartMs = plan.outroStartMs ?: cur.outroStartMs,
                            videoBadge = plan.videoBadge?.takeIf { it.isNotBlank() } ?: cur.videoBadge,
                            status = OfflineDownloadStatus.COMPLETED,
                            pausedByWifiPolicy = false,
                            errorMessage = null,
                            completedAtMs = System.currentTimeMillis(),
                        )
                    }
                }
                if (finalized) {
                    // Synchronously flush + fsync COMPLETED state while still holding keyMutex so
                    // an immediate process kill right after `.part -> .media` rename never loses it.
                    persistIndexSync()
                } else {
                    // Record was deleted/paused concurrently during final commit: purge orphaned files.
                    if (isWithinBaseDirForDelete(finalFile)) runCatching { finalFile.delete() }
                    savedSubEntries.forEach { entry ->
                        val f = File(entry.localFilePath)
                        if (isWithinBaseDirForDelete(f)) runCatching { f.delete() }
                    }
                }
                } // end downloadSemaphore.withPermit
                } // end keyMutex.withLock
            } catch (ce: CancellationException) {
                if (_records.value[key] == null) {
                    runCatching { partFile.delete() }
                    runCatching { finalFile.delete() }
                }
                throw ce
            } catch (err: Throwable) {
                val cur = _records.value[key]
                val currentAttempt = activeAttemptIds[key]
                if (cur == null) {
                    // Only purge disk artifacts if no newer download attempt replaced this key.
                    if (currentAttempt == null || currentAttempt == myAttemptId) {
                        runCatching { partFile.delete() }
                        runCatching { finalFile.delete() }
                    }
                } else if (shouldRecordOfflineDownloadFailure(
                        jobActive = selfJob.isActive,
                        currentAttemptId = currentAttempt,
                        myAttemptId = myAttemptId,
                        isCurrentActiveJob = activeJobs[key] === selfJob,
                        currentStatus = cur.status,
                    )
                ) {
                    updateIfPresent(key) { latest ->
                        latest.copy(
                            downloadedBytes = partFile.takeIf { it.isFile }?.length() ?: latest.downloadedBytes,
                            status = OfflineDownloadStatus.FAILED,
                            pausedByWifiPolicy = false,
                            errorMessage = redactSensitiveText(err.message ?: "离线缓存失败"),
                        )
                    }
                }
            } finally {
                currentCall?.let { activeCalls.remove(key, it) }
                activeJobs.remove(key, selfJob)
                drainingJobs.remove(key, selfJob)
                activeAttemptIds.remove(key, myAttemptId)
                httpHandle?.close()
                notifyActiveDownloads()
                relayClientSessionId?.let { cid ->
                    withContext(NonCancellable) {
                        try {
                            repository.revokePlaybackRelay(cid)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        selfJob = job
        activeJobs[key] = job
        job.start()
        return OfflineEnqueueResult(
            if (switchingSource) OfflineEnqueueStatus.REPLACED_SOURCE_ENQUEUED else OfflineEnqueueStatus.ENQUEUED,
        )
    }

    fun pauseDownload(key: String) {
        val current = _records.value[key] ?: return
        if (current.status != OfflineDownloadStatus.DOWNLOADING && current.status != OfflineDownloadStatus.QUEUED) {
            return
        }
        activeAttemptIds.remove(key)
        val partLen = File("${current.localFilePath}.part").takeIf { it.isFile }?.length() ?: 0L
        val mergedBytes = maxOf(current.downloadedBytes, partLen).let { bytes ->
            current.totalBytes?.let { total -> bytes.coerceAtMost(total) } ?: bytes
        }
        upsertRecord(
            current.copy(
                downloadedBytes = mergedBytes,
                status = OfflineDownloadStatus.PAUSED,
                pausedByWifiPolicy = false,
                errorMessage = "已暂停（保留断点）",
            ),
        )
        activeCalls.remove(key)?.cancel()
        activeJobs.remove(key)?.let { oldJob ->
            drainingJobs[key] = oldJob
            oldJob.cancel()
        }
        notifyActiveDownloads()
    }

    fun cancelAndDelete(key: String) {
        activeAttemptIds.remove(key)
        val existing = _records.value[key]
        // Remove record BEFORE cancelling socket/job so a concurrently waking IO thread observes
        // `cur == null` and never resurrects or mutates the deleted entry.
        _records.update { it - key }
        activeCalls.remove(key)?.cancel()
        val cancelledJob = activeJobs.remove(key)?.also { oldJob ->
            drainingJobs[key] = oldJob
            oldJob.cancel()
        }
        if (existing != null) {
            val mediaFile = File(existing.localFilePath)
            if (isWithinBaseDirForDelete(mediaFile)) runCatching { mediaFile.delete() }
            val partFile = File("${existing.localFilePath}.part")
            if (isWithinBaseDirForDelete(partFile)) runCatching { partFile.delete() }
            val allSubPaths = (existing.localSubtitlePaths + existing.localSubtitleEntries.map { it.localFilePath }).distinct()
            allSubPaths.forEach { path ->
                val subFile = File(path)
                if (isWithinBaseDirForDelete(subFile)) runCatching { subFile.delete() }
            }
            // Wait for any draining IO worker under `keyMutex` and re-sweep only if the key was
            // NOT re-created by a rapid "Delete -> Redownload" action.
            if (cancelledJob != null) {
                val keyMutex = keyFileMutexes.computeIfAbsent(key) { Mutex() }
                scope.launch(Dispatchers.IO) {
                    runCatching { cancelledJob.cancelAndJoin() }
                    keyMutex.withLock {
                        if (_records.value[key] == null && activeAttemptIds[key] == null) {
                            if (isWithinBaseDirForDelete(mediaFile)) runCatching { mediaFile.delete() }
                            if (isWithinBaseDirForDelete(partFile)) runCatching { partFile.delete() }
                            allSubPaths.forEach { path ->
                                val subFile = File(path)
                                if (isWithinBaseDirForDelete(subFile)) runCatching { subFile.delete() }
                            }
                        }
                    }
                }
            }
        }
        prefsStore.clearOfflineTrackSelection(key)
        persistIndex()
        notifyActiveDownloads()
    }

    fun updatePlaybackProgress(key: String, positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        var changed = false
        val updated = updateIfPresent(key, persist = false) { cur ->
            if (kotlin.math.abs(cur.lastPositionMs - clamped) < 500L) {
                cur
            } else {
                changed = true
                val playedAt = if (clamped > 0L) System.currentTimeMillis() else cur.lastPlayedAtMs
                cur.copy(lastPositionMs = clamped, lastPlayedAtMs = playedAt)
            }
        }
        if (updated && changed) {
            persistIndex()
        }
    }

    fun updateCloudCompletedBaseline(key: String, baseline: Boolean) {
        updateIfPresent(key) { cur ->
            if (cur.cloudCompletedBaseline == baseline) cur else cur.copy(cloudCompletedBaseline = baseline)
        }
    }

    fun buildOfflinePlaybackPlan(
        record: OfflineDownloadRecord,
        overrideResumePositionMs: Long? = null,
    ): PlaybackPlan? {
        val mediaFile = File(record.localFilePath)
        if (!isWithinBaseDirForRead(mediaFile) || mediaFile.length() <= 0L) return null
        val subMetaByPath = record.localSubtitleEntries.associateBy { it.localFilePath }
        val externalSubs = record.localSubtitlePaths.mapIndexedNotNull { idx, path ->
            val subFile = File(path)
            if (!isWithinBaseDirForRead(subFile)) return@mapIndexedNotNull null
            val meta = subMetaByPath[path]
            val ext = (meta?.format ?: subFile.extension).lowercase(Locale.ROOT)
            val mime = when (ext) {
                "ass", "ssa" -> "text/x-ssa"
                "vtt" -> "text/vtt"
                else -> "application/x-subrip"
            }
            ExternalSubtitle(
                id = "offline-sub-$idx",
                label = meta?.label?.takeIf { it.isNotBlank() } ?: "离线字幕 ${idx + 1} (${ext.uppercase(Locale.ROOT)})",
                language = meta?.language?.takeIf { it.isNotBlank() } ?: "und",
                format = ext.uppercase(Locale.ROOT),
                mimeType = mime,
                url = subFile.toURI().toString(),
            )
        }
        val isEpisode = !record.episodeId.isNullOrBlank()
        val effectivePosMs = overrideResumePositionMs?.coerceAtLeast(0L) ?: record.lastPositionMs
        val safeResumeMs = record.durationMs?.let { dur ->
            if (dur > 10_000L && effectivePosMs >= dur - 3_000L) 0L else effectivePosMs
        } ?: effectivePosMs
        return PlaybackPlan(
            itemId = if (isEpisode) record.episodeId!! else record.itemId,
            title = if (!record.subtitle.isNullOrBlank()) "${record.title} · ${record.subtitle}" else record.title,
            streamUrl = mediaFile.toURI().toString(),
            playSessionId = "offline-${sha256Hex(record.key).take(12)}",
            mediaSourceId = record.mediaSourceId.ifEmpty { "offline-local" },
            resumePositionMs = safeResumeMs.coerceAtLeast(0L),
            durationMs = record.durationMs,
            videoBadge = record.videoBadge?.takeIf { it.isNotBlank() } ?: "本地离线",
            externalSubtitles = externalSubs,
            introStartMs = record.introStartMs,
            introEndMs = record.introEndMs,
            outroStartMs = record.outroStartMs,
            seriesId = if (isEpisode) record.itemId else null,
            serverId = record.serverId,
            clientSessionId = "",
            posterUrl = record.posterUrl,
        )
    }

    fun resetPlaybackProgressForUnplayed(
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        targetPositionMs: Long = 0L,
        cloudCompletedBaseline: Boolean? = null,
    ) {
        val key = offlineIsolationKey(profileId, serverId, itemId, episodeId)
        val safePos = targetPositionMs.coerceAtLeast(0L)
        updateIfPresent(key) { cur ->
            val nextBaseline = cloudCompletedBaseline ?: cur.cloudCompletedBaseline
            val nextPlayedAt = if (safePos == 0L) 0L else cur.lastPlayedAtMs
            if (cur.lastPositionMs == safePos &&
                cur.cloudCompletedBaseline == nextBaseline &&
                cur.lastPlayedAtMs == nextPlayedAt
            ) {
                cur
            } else {
                cur.copy(
                    lastPositionMs = safePos,
                    lastPlayedAtMs = nextPlayedAt,
                    cloudCompletedBaseline = nextBaseline,
                )
            }
        }
    }

    private fun downloadExternalSubtitles(
        key: String,
        plan: PlaybackPlan,
        httpHandle: EmbyOriginSafeHttp.MediaHttpClientHandle,
        fileSlug: String,
    ): List<OfflineSubtitleEntry> {
        val out = mutableListOf<OfflineSubtitleEntry>()
        val createdFiles = mutableListOf<File>()
        val prioritized = plan.externalSubtitles.sortedBy { sub ->
            val lang = sub.language.orEmpty().lowercase(Locale.ROOT)
            val lbl = sub.label.lowercase(Locale.ROOT)
            val isZh = lang in setOf("zh", "zho", "chi", "chs", "cht", "zh-cn", "zh-tw", "zh-hans", "zh-hant") ||
                lbl.contains("中") || lbl.contains("简") || lbl.contains("繁") || lbl.contains("双语")
            if (isZh) 0 else 1
        }
        try {
            for ((idx, sub) in prioritized.take(8).withIndex()) {
                val curRec = _records.value[key]
                if (curRec == null || curRec.status != OfflineDownloadStatus.DOWNLOADING) {
                    break
                }
                if (prefsStore.settings.value.wifiOnlyDownload &&
                    MobileNetworkHelper.isOnMeteredCellular(appContext)
                ) {
                    updateIfPresent(key) { cur ->
                        cur.copy(
                            status = OfflineDownloadStatus.PAUSED,
                            pausedByWifiPolicy = true,
                            errorMessage = "已切至移动网络，等待 Wi-Fi 自动续传",
                        )
                    }
                    break
                }
                if (baseDir.usableSpace < MIN_FREE_STORAGE_BYTES + MAX_EXTERNAL_SUBTITLE_BYTES) continue
                val url = selectEffectiveSubtitleUrl(sub)
                val scheme = url.substringBefore("://", "").lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") continue
                val ext = sub.format.lowercase(Locale.ROOT).takeIf { it in setOf("ass", "ssa", "srt", "vtt") } ?: "srt"
                val dest = File(baseDir, "${fileSlug}_sub$idx.$ext")
                createdFiles += dest
                val succeeded = try {
                    val req = Request.Builder().url(url).build()
                    val subCall = httpHandle.client.newCall(req)
                    activeCalls[key] = subCall
                    try {
                    subCall.execute().use { resp ->
                        if (!resp.isSuccessful) return@use false
                        val body = resp.body ?: return@use false
                        var written = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(dest).use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val live = _records.value[key]
                                    if (live == null || live.status != OfflineDownloadStatus.DOWNLOADING) {
                                        return@use false
                                    }
                                    if (prefsStore.settings.value.wifiOnlyDownload &&
                                        MobileNetworkHelper.isOnMeteredCellular(appContext)
                                    ) {
                                        updateIfPresent(key) { cur ->
                                            cur.copy(
                                                status = OfflineDownloadStatus.PAUSED,
                                                pausedByWifiPolicy = true,
                                                errorMessage = "已切至移动网络，等待 Wi-Fi 自动续传",
                                            )
                                        }
                                        return@use false
                                    }
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    written += read
                                    if (written > MAX_EXTERNAL_SUBTITLE_BYTES) {
                                        error("Subtitle exceeded 20 MB cap")
                                    }
                                    output.write(buf, 0, read)
                                }
                                output.flush()
                            }
                        }
                        written > 0L
                    }
                    } finally {
                        activeCalls.remove(key, subCall)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                if (succeeded && dest.isFile && dest.length() > 0L) {
                    out += OfflineSubtitleEntry(
                        localFilePath = dest.absolutePath,
                        label = sub.label.takeIf { it.isNotBlank() } ?: "离线字幕 ${idx + 1}",
                        language = sub.language?.takeIf { it.isNotBlank() }
                            ?: LocalSubtitleStore.inferSubtitleLanguage(sub.label),
                        format = ext.uppercase(Locale.ROOT),
                    )
                } else {
                    runCatching { dest.delete() }
                }
            }
            return out
        } catch (ce: CancellationException) {
            createdFiles.forEach { f ->
                if (isWithinBaseDirForDelete(f)) runCatching { f.delete() }
            }
            throw ce
        }
    }

    /**
     * Startup hygiene sweep: delete orphaned media/subtitle files left behind by process force-kills
     * during external subtitle downloads or incomplete writes that are not referenced by `index.json`.
     */
    private fun sweepOrphanedDiskFiles(indexed: Map<String, OfflineDownloadRecord>) {
        runCatching {
            val referenced = buildSet {
                indexed.values.forEach { rec ->
                    runCatching { File(rec.localFilePath).canonicalPath }.getOrNull()?.let(::add)
                    runCatching { File("${rec.localFilePath}.part").canonicalPath }.getOrNull()?.let(::add)
                    rec.localSubtitlePaths.forEach { p ->
                        runCatching { File(p).canonicalPath }.getOrNull()?.let(::add)
                    }
                    rec.localSubtitleEntries.forEach { e ->
                        runCatching { File(e.localFilePath).canonicalPath }.getOrNull()?.let(::add)
                    }
                }
            }
            baseDir.listFiles()?.forEach { file ->
                if (!isWithinBaseDirForDelete(file)) return@forEach
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
                if (canonical !in referenced) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun upsertRecord(record: OfflineDownloadRecord, persist: Boolean = true) {
        _records.update { it + (record.key to record) }
        if (persist) persistIndex()
    }

    /**
     * Atomic update that ONLY mutates an existing record and NEVER resurrects a concurrently
     * cancelled/deleted entry. Returns true iff the entry still existed and was updated.
     */
    private fun updateIfPresent(
        key: String,
        persist: Boolean = true,
        transform: (OfflineDownloadRecord) -> OfflineDownloadRecord,
    ): Boolean {
        var updated = false
        _records.update { map ->
            val cur = map[key] ?: return@update map
            updated = true
            map + (key to transform(cur))
        }
        if (updated && persist) persistIndex()
        return updated
    }

    private fun persistIndex() {
        scope.launch(indexPersistDispatcher) {
            writeCurrentIndexLocked()
        }
    }

    private fun persistIndexSync() {
        writeCurrentIndexLocked()
    }

    private fun writeCurrentIndexLocked() {
        synchronized(indexFileLock) {
            val snapshot = _records.value.values.toList()
            runCatching {
                val payload = serializeIndexRecords(snapshot)
                writeIndexPayloadAtomically(
                    indexFile = indexFile,
                    backupFile = indexBackupFile,
                    payload = payload,
                )
            }
        }
    }

    private fun loadIndex(): Pair<Map<String, OfflineDownloadRecord>, Boolean> {
        val loaded = readIndexPayloadWithBackupFallback(indexFile, indexBackupFile) { JSONArray(it) }
        if (loaded.corrupted) {
            return emptyMap<String, OfflineDownloadRecord>() to true
        }
        val arr = loaded.value ?: return emptyMap<String, OfflineDownloadRecord>() to false
        var reconciledAny = false
        val records = buildMap {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key").takeIf { it.isNotBlank() } ?: continue
                val localPath = obj.optString("localFilePath", "")
                if (localPath.isBlank() || !isWithinBaseDirForDelete(File(localPath))) continue
                val rawStatus = obj.optString("status", OfflineDownloadStatus.PAUSED.name)
                val parsedStatus = runCatching { OfflineDownloadStatus.valueOf(rawStatus) }
                    .getOrDefault(OfflineDownloadStatus.PAUSED)
                val finalFile = File(localPath)
                val partFile = File("$localPath.part")
                val finalReadable = isWithinBaseDirForRead(finalFile)
                val finalLen = if (finalReadable) finalFile.length() else 0L
                val partLen = if (partFile.isFile) partFile.length() else 0L
                if (parsedStatus == OfflineDownloadStatus.COMPLETED && !finalReadable) continue
                val totalBytes = if (obj.has("totalBytes")) obj.optLong("totalBytes").takeIf { it > 0L } else null
                val storedBytes = obj.optLong("downloadedBytes", 0L).coerceAtLeast(0L)
                val reconciled = resolveRestoredOfflineRecordState(
                    parsedStatus = parsedStatus,
                    finalFileReadable = finalReadable,
                    finalFileLength = finalLen,
                    partFileExists = partFile.isFile,
                    partFileLength = partLen,
                    storedBytes = storedBytes,
                    totalBytes = totalBytes,
                )
                if (reconciled.promotedToCompleted) {
                    reconciledAny = true
                }
                val restoredStatus = reconciled.status
                val restoredBytes = reconciled.downloadedBytes
                val restoredTotalBytes = reconciled.totalBytes
                val subsArr = obj.optJSONArray("localSubtitlePaths")
                val subPaths = buildList {
                    if (subsArr != null) {
                        for (sIdx in 0 until subsArr.length()) {
                            subsArr.optString(sIdx)
                                .takeIf { it.isNotBlank() && isWithinBaseDirForRead(File(it)) }
                                ?.let(::add)
                        }
                    }
                }
                val entriesArr = obj.optJSONArray("localSubtitleEntries")
                val subEntries = buildList {
                    if (entriesArr != null) {
                        for (eIdx in 0 until entriesArr.length()) {
                            val eObj = entriesArr.optJSONObject(eIdx) ?: continue
                            val p = eObj.optString("localFilePath")
                            if (p.isBlank() || !isWithinBaseDirForRead(File(p))) continue
                            add(
                                OfflineSubtitleEntry(
                                    localFilePath = p,
                                    label = eObj.optString("label", "离线字幕"),
                                    language = eObj.optString("language", "und"),
                                    format = eObj.optString("format", "SRT"),
                                ),
                            )
                        }
                    }
                }
                put(
                    key,
                    OfflineDownloadRecord(
                        key = key,
                        profileId = obj.optString("profileId", "default"),
                        serverId = obj.optString("serverId", ""),
                        itemId = obj.optString("itemId", ""),
                        episodeId = obj.optString("episodeId").takeIf { it.isNotBlank() },
                        mediaSourceId = obj.optString("mediaSourceId", ""),
                        mediaSourceName = obj.optString("mediaSourceName").takeIf { it.isNotBlank() },
                        title = obj.optString("title", ""),
                        subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() },
                        posterUrl = obj.optString("posterUrl").takeIf { it.isNotBlank() },
                        localFilePath = localPath,
                        localSubtitlePaths = subPaths,
                        localSubtitleEntries = subEntries,
                        downloadedBytes = restoredBytes,
                        totalBytes = restoredTotalBytes,
                        durationMs = if (obj.has("durationMs")) obj.optLong("durationMs") else null,
                        lastPositionMs = obj.optLong("lastPositionMs", 0L).coerceAtLeast(0L),
                        seasonNumber = if (obj.has("seasonNumber")) obj.optInt("seasonNumber") else null,
                        episodeNumber = if (obj.has("episodeNumber")) obj.optInt("episodeNumber") else null,
                        introStartMs = if (obj.has("introStartMs")) obj.optLong("introStartMs") else null,
                        introEndMs = if (obj.has("introEndMs")) obj.optLong("introEndMs") else null,
                        outroStartMs = if (obj.has("outroStartMs")) obj.optLong("outroStartMs") else null,
                        outroEndMs = if (obj.has("outroEndMs")) obj.optLong("outroEndMs") else null,
                        videoBadge = obj.optString("videoBadge").takeIf { it.isNotBlank() },
                        status = restoredStatus,
                        pausedByWifiPolicy = if (reconciled.promotedToCompleted) false else obj.optBoolean("pausedByWifiPolicy", false),
                        errorMessage = if (reconciled.promotedToCompleted) null else obj.optString("errorMessage").takeIf { it.isNotBlank() },
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        completedAtMs = if (obj.has("completedAtMs")) {
                            obj.optLong("completedAtMs")
                        } else if (reconciled.promotedToCompleted) {
                            finalFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        } else {
                            null
                        },
                        lastPlayedAtMs = obj.optLong("lastPlayedAtMs", 0L).coerceAtLeast(0L),
                        cloudCompletedBaseline = obj.optBoolean("cloudCompletedBaseline", false),
                    ),
                )
            }
        }
        if (loaded.recoveredFromBackup || reconciledAny) {
            runCatching {
                synchronized(indexFileLock) {
                    writeIndexPayloadAtomically(
                        indexFile = indexFile,
                        backupFile = indexBackupFile,
                        payload = serializeIndexRecords(records.values.toList()),
                    )
                }
            }
        }
        return records to false
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        val raw = header?.trim() ?: return null
        val slash = raw.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= raw.length) return null
        return raw.substring(slash + 1).toLongOrNull()?.takeIf { it > 0L }
    }

    private fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it) }

    internal enum class Http416ResumeAction {
        PROMOTE_COMPLETE,
        RESTART_FROM_ZERO,
    }

    companion object {
        private const val MIN_FREE_STORAGE_BYTES = 200L * 1024L * 1024L
        private const val SPACE_CHECK_INTERVAL_BYTES = 8L * 1024L * 1024L
        private const val MAX_EXTERNAL_SUBTITLE_BYTES = 20L * 1024L * 1024L

        internal fun parseContentRangeStart(header: String?): Long? {
            val raw = header?.trim() ?: return null
            if (!raw.lowercase(Locale.ROOT).startsWith("bytes ")) return null
            val rangePart = raw.substring(6).trim().substringBefore('/')
            val dash = rangePart.indexOf('-')
            if (dash <= 0) return null
            return rangePart.substring(0, dash).trim().toLongOrNull()?.takeIf { it >= 0L }
        }

        /**
         * Pure verifier for HTTP Range resume responses:
         * - HTTP 206 with `resumeOffset > 0`: ONLY append if `contentRangeStart == resumeOffset`,
         *   or restart from offset 0 if `contentRangeStart == 0L`. Any other missing/mismatched
         *   offset throws so the existing `.part` checkpoint is preserved intact.
         * - HTTP 200: full restart from byte 0 (`appendMode = false`).
         */
        internal fun resolveHttpResumeAppendMode(
            httpCode: Int,
            resumeOffset: Long,
            contentRangeStart: Long?,
        ): Boolean {
            if (httpCode != 206) return false
            if (resumeOffset <= 0L) {
                if (contentRangeStart != null && contentRangeStart != 0L) {
                    error("服务器返回了非零分片偏移（$contentRangeStart），已中止缓存防文件损坏")
                }
                return false
            }
            return when (contentRangeStart) {
                resumeOffset -> true
                0L -> false
                else -> error("服务器返回的断点偏移（${contentRangeStart ?: "缺失"}）与本地进度不一致，已保留断点")
            }
        }

        internal fun isSwitchingOfflineMediaSource(
            existingSourceId: String?,
            requestedSourceId: String?,
        ): Boolean {
            val prev = existingSourceId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val next = requestedSourceId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return prev != next
        }

        internal data class RestoredOfflineRecordState(
            val status: OfflineDownloadStatus,
            val downloadedBytes: Long,
            val totalBytes: Long?,
            val promotedToCompleted: Boolean,
        )

        /**
         * Reconcile persisted index state against on-disk `.media` / `.part` artifacts on startup:
         * if a force-kill happened in the tiny window after renaming `.part -> .media` but before
         * `index.json` persisted COMPLETED, promote the intact file back to COMPLETED instead of
         * downgrading it to PAUSED and triggering a full redownload.
         */
        internal fun resolveRestoredOfflineRecordState(
            parsedStatus: OfflineDownloadStatus,
            finalFileReadable: Boolean,
            finalFileLength: Long,
            partFileExists: Boolean,
            partFileLength: Long,
            storedBytes: Long,
            totalBytes: Long?,
        ): RestoredOfflineRecordState {
            val safeStored = storedBytes.coerceAtLeast(0L)
            if (parsedStatus == OfflineDownloadStatus.DOWNLOADING ||
                parsedStatus == OfflineDownloadStatus.QUEUED
            ) {
                val completeOnDisk = !partFileExists &&
                    finalFileReadable &&
                    finalFileLength > 0L &&
                    (totalBytes == null || finalFileLength == totalBytes)
                if (completeOnDisk) {
                    return RestoredOfflineRecordState(
                        status = OfflineDownloadStatus.COMPLETED,
                        downloadedBytes = finalFileLength,
                        totalBytes = totalBytes ?: finalFileLength,
                        promotedToCompleted = true,
                    )
                }
                val merged = maxOf(safeStored, if (partFileExists) partFileLength else 0L)
                val clamped = if (totalBytes != null) merged.coerceAtMost(totalBytes) else merged
                return RestoredOfflineRecordState(
                    status = OfflineDownloadStatus.PAUSED,
                    downloadedBytes = clamped,
                    totalBytes = totalBytes,
                    promotedToCompleted = false,
                )
            }
            val restoredBytes = if (parsedStatus == OfflineDownloadStatus.COMPLETED) {
                maxOf(safeStored, if (finalFileReadable) finalFileLength else 0L)
            } else {
                val merged = maxOf(safeStored, if (partFileExists) partFileLength else 0L)
                if (totalBytes != null) merged.coerceAtMost(totalBytes) else merged
            }
            return RestoredOfflineRecordState(
                status = parsedStatus,
                downloadedBytes = restoredBytes,
                totalBytes = totalBytes,
                promotedToCompleted = false,
            )
        }

        private val EPISODE_CODE_REGEX = Regex(
            "(?i)(?:(?<![A-Za-z0-9])S\\d{1,3}\\s*E\\d{1,4}(?:[-–~]E?\\d{1,4})?(?![A-Za-z0-9])|(?<![A-Za-z0-9])EP?\\d{1,4}(?![A-Za-z0-9])|(?<![A-Za-z0-9])\\d{1,2}x\\d{1,4}(?![A-Za-z0-9])|第\\s*\\d{1,4}\\s*[集话話期])",
        )
        private val BITRATE_NOISE_REGEX = Regex(
            "(?i)(?<![A-Za-z0-9])\\d+(?:\\.\\d+)?\\s*(?:kbps|mbps|kb/s|mb/s|bps)(?![A-Za-z0-9])",
        )
        private val CONTAINER_EXT_REGEX = Regex(
            "(?i)\\.(?:mkv|mp4|m2ts|ts|avi|mov|wmv|flv|webm|iso)(?![A-Za-z0-9])",
        )
        private val ASCII_DISTINCT_KEYWORDS = setOf(
            "director", "extended", "theatrical", "uncut", "unrated", "remastered", "imax", "lite", "mobile",
        )
        private val CJK_DISTINCT_KEYWORDS = listOf(
            "国语", "粤语", "日语", "英语", "韩语", "双语", "配音", "原声",
            "轻量", "省流", "移动", "标清", "流畅", "原盘", "原画", "无损",
            "导剪", "剪辑", "加长", "重制", "未删减", "高码", "低码",
        )

        private fun resolutionRank(v: String?): Int = when (v) {
            "4k" -> 4
            "1080p" -> 3
            "720p" -> 2
            "480p" -> 1
            else -> 0
        }

        private fun sourceRank(v: String?): Int = when (v) {
            "remux" -> 4
            "bluray" -> 3
            "web" -> 2
            "hdtv" -> 1
            else -> 0
        }

        private fun dynamicRangeRank(v: String?): Int = when (v) {
            "dv" -> 4
            "hdr10+" -> 3
            "hdr" -> 2
            "sdr" -> 1
            else -> 0
        }

        private fun codecRank(v: String?): Int = when (v) {
            "av1" -> 4
            "hevc" -> 3
            "vp9" -> 2
            "avc" -> 1
            else -> 0
        }

        internal data class EditionSignature(
            val resolution: String?,
            val source: String?,
            val dynamicRange: String?,
            val codec: String?,
            val normalizedName: String,
            val tokens: Set<String>,
            val distinctKeywords: Set<String>,
        ) {
            fun hasStructuredSpec(): Boolean =
                resolution != null || source != null || dynamicRange != null || codec != null
        }

        private fun stripEpisodeAndBitrateNoise(raw: String): String {
            var cleaned = raw.trim()
            if (cleaned.isEmpty()) return ""
            cleaned = cleaned.replace(CONTAINER_EXT_REGEX, " ")
            cleaned = cleaned.replace(EPISODE_CODE_REGEX, " ")
            cleaned = cleaned.replace(BITRATE_NOISE_REGEX, " ")
            // Collapse compound release tags before tokenization (1:1 aligned with Rust edition_match.rs).
            cleaned = cleaned
                .replace(Regex("(?i)web[-_\\s.]?dl"), "webdl")
                .replace(Regex("(?i)web[-_\\s.]?rip"), "webrip")
                .replace(Regex("(?i)blu[-_\\s.]?ray"), "bluray")
                .replace(Regex("(?i)h\\.?265"), "h265")
                .replace(Regex("(?i)h\\.?264"), "h264")
                .replace(Regex("(?i)dts[-_\\s.]?hd"), "dtshd")
                .replace(Regex("(?i)dolby[-_\\s.]?vision"), "dolbyvision")
                .replace(Regex("(?i)hdr10plus"), "hdr10+")
            return cleaned
        }

        internal fun extractEditionSignature(
            name: String?,
            badge: String?,
        ): EditionSignature {
            val strippedName = stripEpisodeAndBitrateNoise(name.orEmpty())
            val strippedBadge = stripEpisodeAndBitrateNoise(badge.orEmpty())
            val combined = "$strippedName $strippedBadge".lowercase(Locale.ROOT)
            val normName = strippedName
                .lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}+]+"), " ")
                .trim()

            var resolution: String? = null
            var source: String? = null
            var dynamicRange: String? = null
            var codec: String? = null
            val tokens = linkedSetOf<String>()
            val distinct = linkedSetOf<String>()

            fun promoteResolution(candidate: String) {
                if (resolutionRank(candidate) > resolutionRank(resolution)) resolution = candidate
            }
            fun promoteSource(candidate: String) {
                if (sourceRank(candidate) > sourceRank(source)) source = candidate
            }
            fun promoteDynamicRange(candidate: String) {
                if (dynamicRangeRank(candidate) > dynamicRangeRank(dynamicRange)) dynamicRange = candidate
            }
            fun promoteCodec(candidate: String) {
                if (codecRank(candidate) > codecRank(codec)) codec = candidate
            }

            combined.split(Regex("[^a-z0-9+]+")).forEach { rawTok ->
                val tok = rawTok.trim()
                if (tok.isEmpty()) return@forEach
                when (tok) {
                    "2160p", "4k", "uhd" -> {
                        promoteResolution("4k")
                        tokens += "4k"
                    }
                    "1080p", "fhd" -> {
                        promoteResolution("1080p")
                        tokens += "1080p"
                    }
                    "720p" -> {
                        promoteResolution("720p")
                        tokens += "720p"
                    }
                    "hd" -> {
                        // Bare `hd` is a low-priority fallback so `HD.1080p` always resolves to `1080p`.
                        if (resolution == null) resolution = "720p"
                        tokens += "720p"
                    }
                    "576p", "480p", "sd" -> {
                        promoteResolution("480p")
                        tokens += "480p"
                    }
                    "remux", "bdremux" -> {
                        promoteSource("remux")
                        tokens += "remux"
                    }
                    "bluray", "bdrip" -> {
                        promoteSource("bluray")
                        tokens += "bluray"
                    }
                    "webdl", "webrip", "web" -> {
                        promoteSource("web")
                        tokens += "web"
                    }
                    "hdtv" -> {
                        promoteSource("hdtv")
                        tokens += "hdtv"
                    }
                    "dv", "dovi", "dolbyvision" -> {
                        promoteDynamicRange("dv")
                        tokens += "dv"
                    }
                    "hdr10+" -> {
                        promoteDynamicRange("hdr10+")
                        tokens += "hdr10+"
                    }
                    "hdr10", "hdr" -> {
                        promoteDynamicRange("hdr")
                        tokens += "hdr"
                    }
                    "sdr" -> {
                        promoteDynamicRange("sdr")
                        tokens += "sdr"
                    }
                    "hevc", "x265", "h265" -> {
                        promoteCodec("hevc")
                        tokens += "hevc"
                    }
                    "avc", "x264", "h264" -> {
                        promoteCodec("avc")
                        tokens += "avc"
                    }
                    "av1" -> {
                        promoteCodec("av1")
                        tokens += "av1"
                    }
                    "vp9" -> {
                        promoteCodec("vp9")
                        tokens += "vp9"
                    }
                    "atmos", "truehd" -> tokens += "atmos"
                    "dts", "dtshd", "dtsma" -> tokens += "dts"
                    "ddp", "eac3" -> tokens += "ddp"
                    else -> {
                        // Word-level ASCII distinct keywords (never false-match "Elite"/"Climax"/"Automobile").
                        if (tok in ASCII_DISTINCT_KEYWORDS) {
                            distinct += tok
                            tokens += tok
                        } else if (tok.length >= 3 && !tok.all { it.isDigit() }) {
                            tokens += tok
                        }
                    }
                }
            }

            if (combined.contains("杜比视界")) {
                promoteDynamicRange("dv")
                tokens += "dv"
            }
            if (combined.contains("原盘")) {
                promoteSource("remux")
                tokens += "remux"
            }
            CJK_DISTINCT_KEYWORDS.forEach { kw ->
                if (combined.contains(kw)) {
                    distinct += kw
                    tokens += kw
                }
            }

            return EditionSignature(
                resolution = resolution,
                source = source,
                dynamicRange = dynamicRange,
                codec = codec,
                normalizedName = normName,
                tokens = tokens,
                distinctKeywords = distinct,
            )
        }

        internal fun scoreMediaSourceEditionMatch(
            candidateName: String?,
            candidateBadge: String?,
            preferredName: String?,
            preferredBadge: String?,
        ): Int {
            val cRawName = candidateName?.trim()?.takeIf { it.isNotEmpty() }
            val pRawName = preferredName?.trim()?.takeIf { it.isNotEmpty() }
            val cRawBadge = candidateBadge?.trim()?.takeIf { it.isNotEmpty() }
            val pRawBadge = preferredBadge?.trim()?.takeIf { it.isNotEmpty() }
            if (pRawName == null && pRawBadge == null) return 0

            val cSig = extractEditionSignature(cRawName, cRawBadge)
            val pSig = extractEditionSignature(pRawName, pRawBadge)
            var score = 0

            if (cRawName != null && pRawName != null && cRawName.equals(pRawName, ignoreCase = true)) {
                score += 120
            } else if (cSig.normalizedName.isNotEmpty() &&
                pSig.normalizedName.isNotEmpty() &&
                cSig.normalizedName == pSig.normalizedName
            ) {
                score += 100
            }

            if (cRawBadge != null && pRawBadge != null && cRawBadge.equals(pRawBadge, ignoreCase = true)) {
                score += 60
            }

            fun scoreDimension(cVal: String?, pVal: String?, matchPts: Int, conflictPenalty: Int) {
                if (cVal != null && pVal != null) {
                    score += if (cVal == pVal) matchPts else -conflictPenalty
                }
            }
            scoreDimension(cSig.resolution, pSig.resolution, matchPts = 35, conflictPenalty = 60)
            scoreDimension(cSig.source, pSig.source, matchPts = 25, conflictPenalty = 45)
            scoreDimension(cSig.dynamicRange, pSig.dynamicRange, matchPts = 20, conflictPenalty = 30)
            scoreDimension(cSig.codec, pSig.codec, matchPts = 20, conflictPenalty = 30)

            // Penalize one-sided REMUX mismatch (e.g. BluRay.REMUX vs generic 4K encode).
            if ((cSig.source == "remux") != (pSig.source == "remux") &&
                (cSig.source == null || pSig.source == null)
            ) {
                score -= 35
            }

            if (pSig.distinctKeywords.isNotEmpty() || cSig.distinctKeywords.isNotEmpty()) {
                val overlapKw = pSig.distinctKeywords.intersect(cSig.distinctKeywords).size
                val diffKw = (pSig.distinctKeywords - cSig.distinctKeywords).size +
                    (cSig.distinctKeywords - pSig.distinctKeywords).size
                score += overlapKw * 30 - diffKw * 25
            }

            if (pSig.tokens.isNotEmpty() && cSig.tokens.isNotEmpty()) {
                val overlap = pSig.tokens.intersect(cSig.tokens).size
                score += overlap * 15
            }
            return score
        }

        internal fun isSwitchingOfflinePreferredVersion(
            existing: OfflineDownloadRecord?,
            requestedSourceId: String?,
            preferredSourceName: String?,
            preferredSourceBadge: String?,
        ): Boolean {
            if (existing == null) return false
            val reqId = requestedSourceId?.trim()?.takeIf { it.isNotEmpty() }
            if (reqId != null) {
                return isSwitchingOfflineMediaSource(existing.mediaSourceId, reqId)
            }
            val prefName = preferredSourceName?.trim()?.takeIf { it.isNotEmpty() }
            val prefBadge = preferredSourceBadge?.trim()?.takeIf { it.isNotEmpty() }
            if (prefName == null && prefBadge == null) return false
            val existName = existing.mediaSourceName?.trim()?.takeIf { it.isNotEmpty() }
            val existBadge = existing.videoBadge?.trim()?.takeIf { it.isNotEmpty() }
            if (existName == null && existBadge == null) return false

            val prefSig = extractEditionSignature(prefName, prefBadge)
            val existSig = extractEditionSignature(existName, existBadge)

            // Explicit conflict on any normalized technical dimension -> definitely a different edition.
            if (prefSig.resolution != null && existSig.resolution != null && prefSig.resolution != existSig.resolution) {
                return true
            }
            if (prefSig.source != null && existSig.source != null && prefSig.source != existSig.source) {
                return true
            }
            if (prefSig.dynamicRange != null && existSig.dynamicRange != null && prefSig.dynamicRange != existSig.dynamicRange) {
                return true
            }
            if (prefSig.codec != null && existSig.codec != null && prefSig.codec != existSig.codec) {
                return true
            }
            // Explicit conflict on edition keywords (e.g. "国语" vs "日语", "移动轻量" vs "原画", "director" vs "theatrical").
            if (prefSig.distinctKeywords != existSig.distinctKeywords) {
                return true
            }
            // One side is explicitly a REMUX while the other omits source tag -> treat as different edition.
            if ((prefSig.source == "remux") != (existSig.source == "remux")) {
                return true
            }
            // Same normalized name after stripping episode number & floating bitrate -> same edition.
            if (prefSig.normalizedName.isNotEmpty() &&
                existSig.normalizedName.isNotEmpty() &&
                prefSig.normalizedName == existSig.normalizedName
            ) {
                return false
            }
            // Cross-episode PT/NAS files often include per-episode titles ("S01E01.Pilot" vs
            // "S01E02.Winter") and slightly different bitrates ("8.2 Mbps" vs "7.9 Mbps"): treat as
            // the same edition ONLY when all present structured specs agree AND they share resolution
            // (or identical non-null source + codec when resolution is omitted on both sides).
            val sameResolution = prefSig.resolution != null && prefSig.resolution == existSig.resolution
            val sameSourceAndCodecWithoutRes = prefSig.resolution == null && existSig.resolution == null &&
                ((prefSig.source != null && prefSig.source == existSig.source) ||
                    (prefSig.codec != null && prefSig.codec == existSig.codec))
            if (sameResolution || sameSourceAndCodecWithoutRes) {
                return false
            }
            // Neither side had matching structured specs: fall back to normalized name equality.
            if (prefSig.normalizedName.isNotEmpty() && existSig.normalizedName.isNotEmpty()) {
                return prefSig.normalizedName != existSig.normalizedName
            }
            return false
        }

        /**
         * Determine whether a completed local offline file fits within the user's active cellular
         * bitrate cap (e.g. 1080p 8 Mbps / 720p 4 Mbps) so 5G playback reuses local lightweight
         * caches instead of burning cellular data re-streaming the same edition.
         */
        internal fun isOfflineRecordCompatibleWithCellularCap(
            record: OfflineDownloadRecord,
            cellularCapBps: Long,
        ): Boolean {
            if (cellularCapBps <= 0L) return false
            val bytes = record.totalBytes?.takeIf { it > 0L } ?: record.downloadedBytes.takeIf { it > 0L }
            val durMs = record.durationMs?.takeIf { it >= 5_000L }
            if (bytes != null && durMs != null) {
                val avgBps = (bytes.toDouble() * 8_000.0) / durMs.toDouble()
                // Allow 25% container/VBR headroom over nominal cellular cap.
                if (avgBps <= cellularCapBps.toDouble() * 1.25) return true
            }
            val sig = extractEditionSignature(record.mediaSourceName, record.videoBadge)
            if (sig.source == "remux" || sig.resolution == "4k") return false
            if (cellularCapBps <= 4_500_000L) {
                return sig.resolution == "720p" || sig.resolution == "480p" ||
                    "轻量" in sig.distinctKeywords || "省流" in sig.distinctKeywords || "lite" in sig.distinctKeywords
            }
            return sig.resolution == "1080p" || sig.resolution == "720p" || sig.resolution == "480p" ||
                "轻量" in sig.distinctKeywords || "省流" in sig.distinctKeywords || "lite" in sig.distinctKeywords
        }

        internal fun resolveExistingOfflineDownloadDisposition(
            existingStatus: OfflineDownloadStatus?,
            existingCompletedReadable: Boolean,
            existingActiveJob: Boolean,
            existingSourceId: String?,
            requestedSourceId: String?,
            switchingPreferredVersion: Boolean = false,
        ): ExistingOfflineDisposition {
            if (existingStatus != null &&
                (switchingPreferredVersion || isSwitchingOfflineMediaSource(existingSourceId, requestedSourceId))
            ) {
                return ExistingOfflineDisposition.REPLACE_SOURCE_AND_DOWNLOAD
            }
            if (existingStatus == OfflineDownloadStatus.COMPLETED && existingCompletedReadable) {
                return ExistingOfflineDisposition.ALREADY_COMPLETED
            }
            if (existingActiveJob) {
                return ExistingOfflineDisposition.ALREADY_ACTIVE
            }
            return ExistingOfflineDisposition.START_OR_RESUME
        }

        internal fun shouldRecordOfflineDownloadFailure(
            jobActive: Boolean,
            currentAttemptId: Long?,
            myAttemptId: Long,
            isCurrentActiveJob: Boolean,
            currentStatus: OfflineDownloadStatus,
        ): Boolean =
            jobActive &&
                isCurrentActiveJob &&
                currentAttemptId == myAttemptId &&
                currentStatus != OfflineDownloadStatus.PAUSED &&
                currentStatus != OfflineDownloadStatus.COMPLETED

        internal fun classifyHttp416ResumeAction(
            resumeOffset: Long,
            contentRangeTotal: Long?,
        ): Http416ResumeAction =
            if (resumeOffset > 0L && contentRangeTotal != null && resumeOffset == contentRangeTotal) {
                Http416ResumeAction.PROMOTE_COMPLETE
            } else {
                Http416ResumeAction.RESTART_FROM_ZERO
            }

        internal fun matchPreferredOfflineMediaSourceId(
            sources: List<MediaSourceSummary>,
            preferredName: String?,
            preferredBadge: String?,
        ): String? {
            if (sources.isEmpty()) return null
            val cleanName = preferredName?.trim()?.takeIf { it.isNotEmpty() }
            val cleanBadge = preferredBadge?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanName == null && cleanBadge == null) return null

            val scored = sources.map { src ->
                src to scoreMediaSourceEditionMatch(
                    candidateName = src.name,
                    candidateBadge = src.videoBadge,
                    preferredName = cleanName,
                    preferredBadge = cleanBadge,
                )
            }
            val best = scored.maxByOrNull { it.second } ?: return null
            return best.first.id.takeIf { best.second >= 20 }
        }

        /**
         * Reject truncated/premature EOF streams before promoting a `.part` file to COMPLETED.
         */
        internal fun isDownloadComplete(writtenBytes: Long, expectedTotalBytes: Long?): Boolean {
            if (writtenBytes <= 0L) return false
            if (expectedTotalBytes != null && expectedTotalBytes > 0L) {
                return writtenBytes == expectedTotalBytes
            }
            return true
        }

        internal data class IndexLoadOutcome<T>(
            val value: T?,
            val recoveredFromBackup: Boolean,
            val corrupted: Boolean,
        )

        internal fun serializeIndexRecords(snapshot: List<OfflineDownloadRecord>): String {
            val arr = JSONArray()
            snapshot.forEach { rec ->
                arr.put(
                    JSONObject().apply {
                        put("key", rec.key)
                        put("profileId", rec.profileId)
                        put("serverId", rec.serverId)
                        put("itemId", rec.itemId)
                        rec.episodeId?.let { put("episodeId", it) }
                        put("mediaSourceId", rec.mediaSourceId)
                        rec.mediaSourceName?.let { put("mediaSourceName", it) }
                        put("title", rec.title)
                        rec.subtitle?.let { put("subtitle", it) }
                        rec.posterUrl?.let { put("posterUrl", it) }
                        put("localFilePath", rec.localFilePath)
                        put("localSubtitlePaths", JSONArray(rec.localSubtitlePaths))
                        put(
                            "localSubtitleEntries",
                            JSONArray().apply {
                                rec.localSubtitleEntries.forEach { entry ->
                                    put(
                                        JSONObject().apply {
                                            put("localFilePath", entry.localFilePath)
                                            put("label", entry.label)
                                            put("language", entry.language)
                                            put("format", entry.format)
                                        },
                                    )
                                }
                            },
                        )
                        put("downloadedBytes", rec.downloadedBytes)
                        rec.totalBytes?.let { put("totalBytes", it) }
                        rec.durationMs?.let { put("durationMs", it) }
                        put("lastPositionMs", rec.lastPositionMs)
                        rec.seasonNumber?.let { put("seasonNumber", it) }
                        rec.episodeNumber?.let { put("episodeNumber", it) }
                        rec.introStartMs?.let { put("introStartMs", it) }
                        rec.introEndMs?.let { put("introEndMs", it) }
                        rec.outroStartMs?.let { put("outroStartMs", it) }
                        rec.outroEndMs?.let { put("outroEndMs", it) }
                        rec.videoBadge?.let { put("videoBadge", it) }
                        put("status", rec.status.name)
                        put("pausedByWifiPolicy", rec.pausedByWifiPolicy)
                        rec.errorMessage?.let { put("errorMessage", it) }
                        put("createdAtMs", rec.createdAtMs)
                        rec.completedAtMs?.let { put("completedAtMs", it) }
                        if (rec.lastPlayedAtMs > 0L) put("lastPlayedAtMs", rec.lastPlayedAtMs)
                        if (rec.cloudCompletedBaseline) put("cloudCompletedBaseline", true)
                    },
                )
            }
            return arr.toString()
        }

        private fun writeSyncedAtomicFile(target: File, content: String) {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            val moved = runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.getOrDefault(false)
            if (!moved && !tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                runCatching { tmp.delete() }
            }
        }

        internal fun writeIndexPayloadAtomically(
            indexFile: File,
            backupFile: File,
            payload: String,
            isValidPayload: (String) -> Boolean = { raw -> runCatching { JSONArray(raw) }.isSuccess },
        ) {
            // Preserve the last verified index snapshot into `index.json.bak` BEFORE replacing
            // `index.json`, and fsync both so abrupt kills or power loss always retain a valid copy.
            if (indexFile.isFile) {
                val prevContent = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrNull()
                if (!prevContent.isNullOrBlank() && isValidPayload(prevContent)) {
                    runCatching { writeSyncedAtomicFile(backupFile, prevContent) }
                }
            }
            writeSyncedAtomicFile(indexFile, payload)
        }

        internal fun <T> readIndexPayloadWithBackupFallback(
            indexFile: File,
            backupFile: File,
            parse: (String) -> T,
        ): IndexLoadOutcome<T> {
            val primaryExists = indexFile.isFile
            val backupExists = backupFile.isFile
            if (!primaryExists && !backupExists) {
                return IndexLoadOutcome(value = null, recoveredFromBackup = false, corrupted = false)
            }
            if (primaryExists) {
                val primaryVal = runCatching { parse(indexFile.readText(Charsets.UTF_8)) }.getOrNull()
                if (primaryVal != null) {
                    return IndexLoadOutcome(value = primaryVal, recoveredFromBackup = false, corrupted = false)
                }
            }
            if (backupExists) {
                val backupVal = runCatching { parse(backupFile.readText(Charsets.UTF_8)) }.getOrNull()
                if (backupVal != null) {
                    return IndexLoadOutcome(value = backupVal, recoveredFromBackup = true, corrupted = false)
                }
            }
            return IndexLoadOutcome(value = null, recoveredFromBackup = false, corrupted = true)
        }
    }
}
