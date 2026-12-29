package io.github.luissuarez.frama.mobile.platform

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.luissuarez.frama.domain.LocalSubtitleAttachment
import io.github.luissuarez.frama.domain.subtitleIsolationKey
import io.github.luissuarez.frama.domain.subtitleMimeTypeForFilename
import io.github.luissuarez.frama.player.ExternalSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Local subtitle importer & store with strict 5-part isolation:
 * `profileId + serverId + itemId + episodeId + sourceId`.
 * Copies user-picked `.ass/.ssa/.srt/.vtt` files off the main thread with a hard streaming
 * 20 MB cap, atomic temp-file staging, automatic failure cleanup, and canonical-path confinement.
 */
class LocalSubtitleStore(context: Context) {

    private val appContext = context.applicationContext
    private val subDir = File(appContext.filesDir, "local_subtitles").apply { mkdirs() }
    private val subDirCanonicalPrefix: String = runCatching { subDir.canonicalPath }.getOrDefault(subDir.absolutePath) + File.separator
    private val indexFile = File(subDir, "index.json")

    private val lock = Any()
    private val entries: MutableList<LocalSubtitleAttachment> = loadIndex().toMutableList()

    fun listForScope(
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        sourceId: String,
    ): List<LocalSubtitleAttachment> {
        val scope = subtitleIsolationKey(profileId, serverId, itemId, episodeId, sourceId)
        synchronized(lock) {
            return entries.filter { it.scopeKey == scope && isWithinSubDir(File(it.localFilePath)) }
        }
    }

    fun toExternalSubtitles(attachments: List<LocalSubtitleAttachment>): List<ExternalSubtitle> =
        attachments.map { att ->
            ExternalSubtitle(
                id = "local-${att.id}",
                label = "${att.label} (${att.format} · 本地)",
                language = inferSubtitleLanguage(att.label),
                format = att.format,
                mimeType = att.mimeType,
                url = File(att.localFilePath).toURI().toString(),
            )
        }

    suspend fun importFromUri(
        uri: Uri,
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        sourceId: String,
    ): Result<LocalSubtitleAttachment> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        var destFile: File? = null
        try {
            val displayName = resolveDisplayName(uri) ?: "imported_subtitle.srt"
            val (format, mimeType) = subtitleMimeTypeForFilename(displayName)
                ?: throw IllegalArgumentException("仅支持导入 .ass / .ssa / .srt / .vtt 字幕文件")

            val id = UUID.randomUUID().toString().take(12)
            val ext = format.lowercase(Locale.ROOT)
            val staging = File(subDir, "sub_$id.$ext.tmp")
            val target = File(subDir, "sub_$id.$ext")
            tmpFile = staging
            destFile = target

            val input = appContext.contentResolver.openInputStream(uri)
                ?: error("无法读取所选字幕文件")
            input.use { stream ->
                FileOutputStream(staging).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var totalBytes = 0L
                    while (true) {
                        ensureActive()
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_SUBTITLE_BYTES) {
                            error("字幕文件超过 20 MB 限制")
                        }
                        output.write(buffer, 0, read)
                    }
                    if (totalBytes <= 0L) {
                        error("所选字幕文件为空")
                    }
                    output.flush()
                }
            }

            if (target.exists()) target.delete()
            if (!staging.renameTo(target)) {
                staging.copyTo(target, overwrite = true)
                staging.delete()
            }

            val scope = subtitleIsolationKey(profileId, serverId, itemId, episodeId, sourceId)
            val attachment = LocalSubtitleAttachment(
                id = id,
                scopeKey = scope,
                label = displayName.substringBeforeLast('.').take(48).ifBlank { "本地字幕" },
                format = format,
                mimeType = mimeType,
                localFilePath = target.absolutePath,
                addedAtMs = System.currentTimeMillis(),
            )
            synchronized(lock) {
                entries.add(0, attachment)
                persistIndexLocked()
            }
            Result.success(attachment)
        } catch (ce: CancellationException) {
            runCatching { tmpFile?.delete() }
            runCatching { destFile?.delete() }
            throw ce
        } catch (err: Throwable) {
            runCatching { tmpFile?.delete() }
            runCatching { destFile?.delete() }
            Result.failure(err)
        }
    }

    fun remove(attachmentId: String) {
        synchronized(lock) {
            val found = entries.firstOrNull { it.id == attachmentId } ?: return
            val f = File(found.localFilePath)
            if (isWithinSubDir(f)) {
                runCatching { f.delete() }
            }
            entries.removeAll { it.id == attachmentId }
            persistIndexLocked()
        }
    }

    private fun isWithinSubDir(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        if (!canonical.startsWith(subDirCanonicalPrefix)) return false
        val target = File(canonical)
        val name = target.name.lowercase(Locale.ROOT)
        if (name.endsWith(".json") || name.endsWith(".tmp") || name.endsWith(".part")) return false
        return target.isFile
    }

    private fun resolveDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun loadIndex(): List<LocalSubtitleAttachment> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val path = obj.optString("localFilePath")
                    if (path.isBlank() || !isWithinSubDir(File(path))) continue
                    add(
                        LocalSubtitleAttachment(
                            id = obj.optString("id"),
                            scopeKey = obj.optString("scopeKey"),
                            label = obj.optString("label"),
                            format = obj.optString("format"),
                            mimeType = obj.optString("mimeType"),
                            localFilePath = path,
                            addedAtMs = obj.optLong("addedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistIndexLocked() {
        runCatching {
            val arr = JSONArray()
            entries.forEach { att ->
                arr.put(
                    JSONObject().apply {
                        put("id", att.id)
                        put("scopeKey", att.scopeKey)
                        put("label", att.label)
                        put("format", att.format)
                        put("mimeType", att.mimeType)
                        put("localFilePath", att.localFilePath)
                        put("addedAtMs", att.addedAtMs)
                    },
                )
            }
            val tmp = File(subDir, "index.json.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                tmp.copyTo(indexFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        internal const val MAX_SUBTITLE_BYTES = 20L * 1024L * 1024L

        internal fun inferSubtitleLanguage(label: String): String {
            val lower = label.lowercase(Locale.ROOT)
            return when {
                "chs" in lower || "cht" in lower || "zho" in lower || "chi" in lower ||
                    ".zh" in lower || "简" in lower || "繁" in lower || "中" in lower || "双语" in lower -> "chi"
                ".en" in lower || "eng" in lower || "english" in lower -> "eng"
                ".ja" in lower || "jpn" in lower || "日" in lower -> "jpn"
                ".ko" in lower || "kor" in lower || "韩" in lower -> "kor"
                else -> "und"
            }
        }
    }
}
