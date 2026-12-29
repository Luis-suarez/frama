package io.github.luissuarez.frama.mobile.platform

import android.content.Context
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    private val _records = MutableStateFlow<Map<String, OfflineDownloadRecord>>(loadIndex())
    val records: StateFlow<Map<String, OfflineDownloadRecord>> = _records.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()

    private fun isWithinBaseDir(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        return canonical.startsWith(baseDirCanonicalPrefix)
    }

    private fun notifyActiveDownloads() {
        val active = _records.value.values.filter { it.status == OfflineDownloadStatus.DOWNLOADING }
        onActiveDownloadsChanged(active.size, active.firstOrNull()?.title.orEmpty())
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
        if (rec.status == OfflineDownloadStatus.COMPLETED && (!isWithinBaseDir(file) || !file.isFile)) {
            return rec.copy(status = OfflineDownloadStatus.FAILED, errorMessage = "本地缓存文件已丢失")
        }
        return rec
    }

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
    ): String? {
        val wifiOnly = prefsStore.settings.value.wifiOnlyDownload
        if (wifiOnly && MobileNetworkHelper.isOnMeteredCellular(appContext)) {
            return "当前为移动蜂窝网络，已开启「仅 Wi-Fi 缓存」保护"
        }
        if (baseDir.usableSpace < MIN_FREE_STORAGE_BYTES) {
            return "本机可用存储空间不足（需至少预留 200 MB），请先清理缓存"
        }

        val key = offlineIsolationKey(profileId, serverId, itemId, episodeId)
        val existing = _records.value[key]
        if (existing?.status == OfflineDownloadStatus.COMPLETED && File(existing.localFilePath).isFile) {
            return null
        }
        if (activeJobs[key]?.isActive == true) {
            return null
        }

        val fileSlug = sha256Hex(key).take(24)
        val finalFile = File(baseDir, "$fileSlug.media")
        val partFile = File(baseDir, "$fileSlug.media.part")
        val existingPartBytes = partFile.takeIf { it.isFile }?.length() ?: 0L

        val initialRecord = existing?.copy(
            status = OfflineDownloadStatus.DOWNLOADING,
            downloadedBytes = existingPartBytes,
            errorMessage = null,
        ) ?: OfflineDownloadRecord(
            key = key,
            profileId = profileId,
            serverId = serverId,
            itemId = itemId,
            episodeId = episodeId,
            mediaSourceId = mediaSourceId.orEmpty(),
            title = title,
            subtitle = subtitle,
            posterUrl = posterUrl,
            localFilePath = finalFile.absolutePath,
            downloadedBytes = existingPartBytes,
            durationMs = durationMs,
            status = OfflineDownloadStatus.DOWNLOADING,
            createdAtMs = System.currentTimeMillis(),
        )
        upsertRecord(initialRecord)
        notifyActiveDownloads()

        val job = scope.launch(Dispatchers.IO) {
            var relayClientSessionId: String? = null
            try {
                val targetItemId = episodeId?.takeIf { it.isNotBlank() } ?: itemId
                val plan = repository.resolveOfflineDownload(
                    itemId = targetItemId,
                    mediaSourceId = mediaSourceId,
                    expectedServerId = serverId,
                )
                relayClientSessionId = plan.clientSessionId.takeIf { it.isNotBlank() }
                val downloadUrl = selectEffectivePlaybackUrl(plan)
                val boundAuth = if (planUsesLoopbackRelayOnly(plan)) null else plan.authContext
                val httpHandle = EmbyOriginSafeHttp.createSessionMediaClientHandle(
                    boundAuth = boundAuth,
                    followSystemProxy = true,
                )

                val resumeOffset = partFile.takeIf { it.isFile }?.length()?.coerceAtLeast(0L) ?: 0L
                val reqBuilder = Request.Builder().url(downloadUrl)
                if (resumeOffset > 0L) {
                    reqBuilder.header("Range", "bytes=$resumeOffset-")
                }
                val call = httpHandle.client.newCall(reqBuilder.build())
                activeCalls[key] = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        error("下载失败（HTTP ${resp.code}）")
                    }
                    val body = resp.body ?: error("媒体服务器返回空数据流")
                    val rangeStart = parseContentRangeStart(resp.header("Content-Range"))
                    // Strictly verify HTTP 206 Content-Range starts at exact resumeOffset so a broken
                    // reverse proxy returning an offset mismatch can never corrupt the cached video file.
                    val appendMode = resp.code == 206 && resumeOffset > 0L && rangeStart == resumeOffset
                    val baseOffset = if (appendMode) resumeOffset else 0L
                    val contentLength = body.contentLength().takeIf { it > 0L }
                    val totalBytes = contentLength?.let { baseOffset + it }
                        ?: parseContentRangeTotal(resp.header("Content-Range"))
                    val remainingBytes = totalBytes?.let { (it - baseOffset).coerceAtLeast(0L) } ?: 0L
                    if (baseDir.usableSpace < remainingBytes + MIN_FREE_STORAGE_BYTES) {
                        error("本机可用存储空间不足，已中止离线缓存（需预留至少 200 MB 安全余量）")
                    }

                    var stillDownloading = false
                    _records.update { map ->
                        val cur = map[key] ?: initialRecord
                        if (cur.status != OfflineDownloadStatus.DOWNLOADING) {
                            map
                        } else {
                            stillDownloading = true
                            map + (
                                key to cur.copy(
                                    mediaSourceId = plan.mediaSourceId,
                                    durationMs = plan.durationMs ?: durationMs,
                                    downloadedBytes = baseOffset,
                                    totalBytes = totalBytes,
                                    errorMessage = null,
                                )
                            )
                        }
                    }
                    if (!stillDownloading) return@launch
                    persistIndex()

                    var written = baseOffset
                    var bytesSinceSpaceCheck = 0L
                    var lastEmitMs = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (_records.value[key]?.status != OfflineDownloadStatus.DOWNLOADING) {
                                    output.flush()
                                    return@launch
                                }
                                if (prefsStore.settings.value.wifiOnlyDownload &&
                                    MobileNetworkHelper.isOnMeteredCellular(appContext)
                                ) {
                                    output.flush()
                                    upsertRecord(
                                        (_records.value[key] ?: initialRecord).copy(
                                            downloadedBytes = written,
                                            totalBytes = totalBytes,
                                            status = OfflineDownloadStatus.PAUSED,
                                            errorMessage = "已切至移动网络，等待 Wi-Fi 自动续传",
                                        ),
                                    )
                                    return@launch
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

                    if (_records.value[key]?.status != OfflineDownloadStatus.DOWNLOADING) {
                        return@launch
                    }
                    if (written <= 0L) {
                        error("缓存文件为空")
                    }
                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }

                    // Best-effort download of external subtitles alongside cached media.
                    val savedSubs = downloadExternalSubtitles(
                        plan = plan,
                        httpHandle = httpHandle,
                        fileSlug = fileSlug,
                    )

                    upsertRecord(
                        (_records.value[key] ?: initialRecord).copy(
                            mediaSourceId = plan.mediaSourceId,
                            localFilePath = finalFile.absolutePath,
                            localSubtitlePaths = savedSubs,
                            downloadedBytes = written,
                            totalBytes = totalBytes ?: written,
                            durationMs = plan.durationMs ?: durationMs,
                            status = OfflineDownloadStatus.COMPLETED,
                            errorMessage = null,
                            completedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                val cur = _records.value[key]
                if (cur != null && cur.status != OfflineDownloadStatus.PAUSED) {
                    upsertRecord(
                        cur.copy(
                            downloadedBytes = partFile.takeIf { it.isFile }?.length() ?: cur.downloadedBytes,
                            status = OfflineDownloadStatus.FAILED,
                            errorMessage = redactSensitiveText(err.message ?: "离线缓存失败"),
                        ),
                    )
                }
            } finally {
                activeCalls.remove(key)
                activeJobs.remove(key)
                notifyActiveDownloads()
                relayClientSessionId?.let { cid ->
                    try {
                        repository.revokePlaybackRelay(cid)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        activeJobs[key] = job
        return null
    }

    fun pauseDownload(key: String) {
        val current = _records.value[key] ?: return
        if (current.status != OfflineDownloadStatus.DOWNLOADING && current.status != OfflineDownloadStatus.QUEUED) {
            return
        }
        upsertRecord(current.copy(status = OfflineDownloadStatus.PAUSED, errorMessage = "已暂停（保留断点）"))
        activeCalls.remove(key)?.cancel()
        activeJobs.remove(key)?.cancel()
        notifyActiveDownloads()
    }

    fun cancelAndDelete(key: String) {
        activeCalls.remove(key)?.cancel()
        activeJobs.remove(key)?.cancel()
        val existing = _records.value[key]
        if (existing != null) {
            val mediaFile = File(existing.localFilePath)
            if (isWithinBaseDir(mediaFile)) runCatching { mediaFile.delete() }
            val partFile = File("${existing.localFilePath}.part")
            if (isWithinBaseDir(partFile)) runCatching { partFile.delete() }
            existing.localSubtitlePaths.forEach { path ->
                val subFile = File(path)
                if (isWithinBaseDir(subFile)) runCatching { subFile.delete() }
            }
        }
        _records.update { it - key }
        persistIndex()
        notifyActiveDownloads()
    }

    fun updatePlaybackProgress(key: String, positionMs: Long) {
        val current = _records.value[key] ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        if (kotlin.math.abs(current.lastPositionMs - clamped) < 500L) return
        upsertRecord(current.copy(lastPositionMs = clamped), persist = true)
    }

    fun buildOfflinePlaybackPlan(record: OfflineDownloadRecord): PlaybackPlan? {
        val mediaFile = File(record.localFilePath)
        if (!isWithinBaseDir(mediaFile) || !mediaFile.isFile || mediaFile.length() <= 0L) return null
        val externalSubs = record.localSubtitlePaths.mapIndexedNotNull { idx, path ->
            val subFile = File(path)
            if (!isWithinBaseDir(subFile) || !subFile.isFile) return@mapIndexedNotNull null
            val ext = subFile.extension.lowercase(Locale.ROOT)
            val mime = when (ext) {
                "ass", "ssa" -> "text/x-ssa"
                "vtt" -> "text/vtt"
                else -> "application/x-subrip"
            }
            ExternalSubtitle(
                id = "offline-sub-$idx",
                label = "离线字幕 ${idx + 1} (${ext.uppercase(Locale.ROOT)})",
                language = "und",
                format = ext.uppercase(Locale.ROOT),
                mimeType = mime,
                url = subFile.toURI().toString(),
            )
        }
        val isEpisode = !record.episodeId.isNullOrBlank()
        val safeResumeMs = record.durationMs?.let { dur ->
            if (dur > 10_000L && record.lastPositionMs >= dur - 3_000L) 0L else record.lastPositionMs
        } ?: record.lastPositionMs
        return PlaybackPlan(
            itemId = if (isEpisode) record.episodeId!! else record.itemId,
            title = if (!record.subtitle.isNullOrBlank()) "${record.title} · ${record.subtitle}" else record.title,
            streamUrl = mediaFile.toURI().toString(),
            playSessionId = "offline-${sha256Hex(record.key).take(12)}",
            mediaSourceId = record.mediaSourceId.ifEmpty { "offline-local" },
            resumePositionMs = safeResumeMs.coerceAtLeast(0L),
            durationMs = record.durationMs,
            videoBadge = "本地离线",
            externalSubtitles = externalSubs,
            seriesId = if (isEpisode) record.itemId else null,
            serverId = record.serverId,
            clientSessionId = "",
        )
    }

    private fun downloadExternalSubtitles(
        plan: PlaybackPlan,
        httpHandle: EmbyOriginSafeHttp.MediaHttpClientHandle,
        fileSlug: String,
    ): List<String> {
        val out = mutableListOf<String>()
        plan.externalSubtitles.take(4).forEachIndexed { idx, sub ->
            if (baseDir.usableSpace < MIN_FREE_STORAGE_BYTES + MAX_EXTERNAL_SUBTITLE_BYTES) return@forEachIndexed
            val url = selectEffectiveSubtitleUrl(sub)
            val scheme = url.substringBefore("://", "").lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return@forEachIndexed
            val ext = sub.format.lowercase(Locale.ROOT).takeIf { it in setOf("ass", "ssa", "srt", "vtt") } ?: "srt"
            val dest = File(baseDir, "${fileSlug}_sub$idx.$ext")
            val succeeded = try {
                val req = Request.Builder().url(url).build()
                httpHandle.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body ?: return@use false
                    var written = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(dest).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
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
            } catch (ce: CancellationException) {
                runCatching { dest.delete() }
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (succeeded && dest.isFile && dest.length() > 0L) {
                out += dest.absolutePath
            } else {
                runCatching { dest.delete() }
            }
        }
        return out
    }

    private fun upsertRecord(record: OfflineDownloadRecord, persist: Boolean = true) {
        _records.update { it + (record.key to record) }
        if (persist) persistIndex()
    }

    @Synchronized
    private fun persistIndex() {
        runCatching {
            val arr = JSONArray()
            _records.value.values.forEach { rec ->
                arr.put(
                    JSONObject().apply {
                        put("key", rec.key)
                        put("profileId", rec.profileId)
                        put("serverId", rec.serverId)
                        put("itemId", rec.itemId)
                        rec.episodeId?.let { put("episodeId", it) }
                        put("mediaSourceId", rec.mediaSourceId)
                        put("title", rec.title)
                        rec.subtitle?.let { put("subtitle", it) }
                        rec.posterUrl?.let { put("posterUrl", it) }
                        put("localFilePath", rec.localFilePath)
                        put("localSubtitlePaths", JSONArray(rec.localSubtitlePaths))
                        put("downloadedBytes", rec.downloadedBytes)
                        rec.totalBytes?.let { put("totalBytes", it) }
                        rec.durationMs?.let { put("durationMs", it) }
                        put("lastPositionMs", rec.lastPositionMs)
                        put("status", rec.status.name)
                        rec.errorMessage?.let { put("errorMessage", it) }
                        put("createdAtMs", rec.createdAtMs)
                        rec.completedAtMs?.let { put("completedAtMs", it) }
                    },
                )
            }
            val tmp = File(baseDir, "index.json.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                tmp.copyTo(indexFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun loadIndex(): Map<String, OfflineDownloadRecord> {
        if (!indexFile.isFile) return emptyMap()
        return runCatching {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            buildMap {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val key = obj.optString("key").takeIf { it.isNotBlank() } ?: continue
                    val localPath = obj.optString("localFilePath", "")
                    if (localPath.isBlank() || !isWithinBaseDir(File(localPath))) continue
                    val rawStatus = obj.optString("status", OfflineDownloadStatus.PAUSED.name)
                    val parsedStatus = runCatching { OfflineDownloadStatus.valueOf(rawStatus) }
                        .getOrDefault(OfflineDownloadStatus.PAUSED)
                    // Interrupted downloads across app restart resume as PAUSED with partial bytes intact.
                    val restoredStatus = if (parsedStatus == OfflineDownloadStatus.DOWNLOADING ||
                        parsedStatus == OfflineDownloadStatus.QUEUED
                    ) {
                        OfflineDownloadStatus.PAUSED
                    } else {
                        parsedStatus
                    }
                    val subsArr = obj.optJSONArray("localSubtitlePaths")
                    val subPaths = buildList {
                        if (subsArr != null) {
                            for (sIdx in 0 until subsArr.length()) {
                                subsArr.optString(sIdx)
                                    .takeIf { it.isNotBlank() && isWithinBaseDir(File(it)) }
                                    ?.let(::add)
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
                            title = obj.optString("title", ""),
                            subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() },
                            posterUrl = obj.optString("posterUrl").takeIf { it.isNotBlank() },
                            localFilePath = localPath,
                            localSubtitlePaths = subPaths,
                            downloadedBytes = obj.optLong("downloadedBytes", 0L),
                            totalBytes = if (obj.has("totalBytes")) obj.optLong("totalBytes") else null,
                            durationMs = if (obj.has("durationMs")) obj.optLong("durationMs") else null,
                            lastPositionMs = obj.optLong("lastPositionMs", 0L).coerceAtLeast(0L),
                            status = restoredStatus,
                            errorMessage = obj.optString("errorMessage").takeIf { it.isNotBlank() },
                            createdAtMs = obj.optLong("createdAtMs", 0L),
                            completedAtMs = if (obj.has("completedAtMs")) obj.optLong("completedAtMs") else null,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())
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
    }
}
