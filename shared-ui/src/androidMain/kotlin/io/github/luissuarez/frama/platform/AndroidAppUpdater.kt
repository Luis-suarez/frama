package io.github.luissuarez.frama.platform

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.redactSensitiveText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val MAX_APK_SIZE_BYTES = 200L * 1024L * 1024L
private const val MIN_APK_SIZE_BYTES = 64L * 1024L

/**
 * Android TV in-app OTA updater:
 * - Downloads APK strictly into app-private `cacheDir/updates/` (never `/sdcard/Download/`, immune to Dangbei cleanup).
 * - Streams SHA-256 digest & ZIP/APK magic header checks before atomic promotion.
 * - Launches system package installer via `FileProvider`, with seamless first-time Unknown Sources permission flow.
 */
class AndroidAppUpdater(
    private val context: Context,
    private val isMobileDevice: Boolean = false,
) : AppUpdater {

    private val appContext = context.applicationContext
    private val updatesDir = File(appContext.cacheDir, "updates")

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(
            object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    val resolved = okhttp3.Dns.SYSTEM.lookup(hostname)
                    if (resolved.isEmpty() || resolved.any { addr -> isBlockedOtaResolvedAddress(addr) }) {
                        throw java.net.UnknownHostException("OTA host resolved to a blocked metadata/loopback address")
                    }
                    return resolved
                }
            },
        )
        .build()

    private val _state = MutableStateFlow(UpdateInstallState())
    override val state: StateFlow<UpdateInstallState> = _state.asStateFlow()

    @Volatile
    private var activeCall: Call? = null

    private val activeGeneration = AtomicLong(0L)

    @Volatile
    private var downloadedApkFile: File? = null

    @Volatile
    private var downloadedVersionLabel: String? = null

    override val preferredAbi: String
        get() {
            val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() } ?: "armeabi-v7a"
            return if (isMobileDevice) "mobile:$primaryAbi" else primaryAbi
        }

    override suspend fun downloadAndInstall(update: AppUpdateInfo) {
        val downloadUrl = update.apkDownloadUrl?.trim().orEmpty()
        if (downloadUrl.isEmpty()) {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.ERROR,
                versionLabel = update.latestVersion,
                message = "该版本未提供适配当前设备（$preferredAbi）的安装包直链",
            )
            return
        }
        if (!isAllowedOtaDownloadUrl(downloadUrl)) {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.ERROR,
                versionLabel = update.latestVersion,
                message = "公网更新直链必须使用 HTTPS 加密传输（仅允许可信私网局域网 IP 使用 HTTP），已拒绝不安全下载",
            )
            return
        }
        if (!hasValidSha256Hex(update.apkSha256)) {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.ERROR,
                versionLabel = update.latestVersion,
                message = "更新清单缺少有效 SHA-256 校验摘要，已拒绝不安全下载安装",
            )
            return
        }

        cancel()
        val generation = activeGeneration.incrementAndGet()
        _state.value = UpdateInstallState(
            phase = UpdateInstallPhase.DOWNLOADING,
            progress = 0f,
            downloadedBytes = 0L,
            totalBytes = update.apkSizeBytes,
            versionLabel = update.latestVersion,
            message = "正在连接 ${update.sourceLabel}…",
        )

        val result = withContext(Dispatchers.IO) {
            val partFile = File(updatesDir, "frama-update-$generation.apk.part")
            val stagingFile = File(updatesDir, stagingApkFilename(generation))
            val finalFile = File(updatesDir, FINAL_APK_FILENAME)
            runCatching {
                if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                    error("无法创建应用更新缓存目录")
                }
                if (activeGeneration.get() != generation) {
                    throw CancellationException("OTA download superseded before start")
                }
                // Clear stale APKs from previous completed/aborted generations before downloading.
                updatesDir.listFiles()?.forEach { old ->
                    if (old.name != partFile.name && old.name != stagingFile.name) {
                        runCatching { old.delete() }
                    }
                }

                val userAgent = if (isMobileDevice) "Frama-AndroidMobile-Updater" else "Frama-AndroidTV-Updater"
                val digest = MessageDigest.getInstance("SHA-256")
                val headerBytes = ByteArray(4)
                var headerRead = 0
                var downloaded = 0L

                executeWithValidatedRedirects(downloadUrl, userAgent, generation).use { resp ->
                    if (activeGeneration.get() != generation) {
                        throw CancellationException("OTA download superseded after connect")
                    }
                    if (!resp.isSuccessful) {
                        error("下载失败（HTTP ${resp.code}）")
                    }
                    val body = resp.body ?: error("更新服务器返回空响应体")
                    val contentLength = body.contentLength().takeIf { it > 0L } ?: update.apkSizeBytes
                    if (contentLength != null && contentLength > MAX_APK_SIZE_BYTES) {
                        error("安装包体积异常（超过 200 MB 安全上限）")
                    }

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var lastEmitAt = 0L
                            while (true) {
                                if (activeGeneration.get() != generation) {
                                    throw CancellationException("OTA download cancelled during transfer")
                                }
                                val read = input.read(buffer)
                                if (read <= 0) break
                                if (headerRead < 4) {
                                    val copyLen = minOf(read, 4 - headerRead)
                                    System.arraycopy(buffer, 0, headerBytes, headerRead, copyLen)
                                    headerRead += copyLen
                                }
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                downloaded += read
                                if (downloaded > MAX_APK_SIZE_BYTES) {
                                    error("下载超出 200 MB 安全上限")
                                }
                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= 120L && activeGeneration.get() == generation) {
                                    lastEmitAt = now
                                    val pct = contentLength?.takeIf { it > 0L }?.let { total ->
                                        (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                    }
                                    _state.value = UpdateInstallState(
                                        phase = UpdateInstallPhase.DOWNLOADING,
                                        progress = pct,
                                        downloadedBytes = downloaded,
                                        totalBytes = contentLength,
                                        versionLabel = update.latestVersion,
                                        message = "正在下载 ${update.latestVersion}…",
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    if (activeGeneration.get() != generation) {
                        throw CancellationException("OTA download superseded before verify")
                    }
                    _state.value = UpdateInstallState(
                        phase = UpdateInstallPhase.VERIFYING,
                        progress = 1f,
                        downloadedBytes = downloaded,
                        totalBytes = contentLength ?: downloaded,
                        versionLabel = update.latestVersion,
                        message = "正在校验安装包完整性…",
                    )

                    if (downloaded < MIN_APK_SIZE_BYTES || !isValidApkHeader(headerBytes)) {
                        partFile.delete()
                        error("下载内容不是有效的 APK 安装包（可能被网关拦截或重定向到网页）")
                    }

                    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!verifySha256Hex(actualSha256, update.apkSha256)) {
                        partFile.delete()
                        error("SHA-256 完整性校验失败，已自动清理以防文件损坏或篡改")
                    }

                    if (activeGeneration.get() != generation) {
                        throw CancellationException("OTA download superseded before staging")
                    }

                    // Promote to an isolated `.apk` staging path BEFORE calling getPackageArchiveInfo:
                    // Android PackageParser / OEM ROMs reject non-`.apk` suffixes (such as `.part`)
                    // with INSTALL_PARSE_FAILED_NOT_APK.
                    if (stagingFile.exists()) {
                        stagingFile.delete()
                    }
                    if (!partFile.renameTo(stagingFile)) {
                        partFile.copyTo(stagingFile, overwrite = true)
                        partFile.delete()
                    }

                    verifyDownloadedApkMatchesInstalledApp(stagingFile)?.let { mismatchReason ->
                        stagingFile.delete()
                        error(mismatchReason)
                    }

                    if (activeGeneration.get() != generation) {
                        throw CancellationException("OTA download superseded before final promotion")
                    }

                    if (finalFile.exists()) {
                        finalFile.delete()
                    }
                    if (!stagingFile.renameTo(finalFile)) {
                        stagingFile.copyTo(finalFile, overwrite = true)
                        stagingFile.delete()
                    }
                    finalFile
                }
            }.onFailure { err ->
                runCatching { partFile.delete() }
                runCatching { stagingFile.delete() }
                if (err is CancellationException) throw err
            }
        }

        if (activeGeneration.get() != generation) {
            return
        }
        activeCall = null
        result.onSuccess { readyFile ->
            if (activeGeneration.get() != generation) {
                return@onSuccess
            }
            downloadedApkFile = readyFile
            downloadedVersionLabel = update.latestVersion
            launchInstallerOrRequestPermission(readyFile, update.latestVersion)
        }.onFailure { err ->
            if (activeGeneration.get() != generation) {
                return@onFailure
            }
            if (err is CancellationException) {
                _state.value = UpdateInstallState()
            } else {
                _state.value = UpdateInstallState(
                    phase = UpdateInstallPhase.ERROR,
                    versionLabel = update.latestVersion,
                    message = redactSensitiveText(err.message ?: "下载更新失败"),
                )
            }
        }
    }

    override fun retryInstallDownloaded() {
        val ready = downloadedApkFile
        val ver = downloadedVersionLabel
        if (ready == null || !ready.isFile) {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.ERROR,
                message = "本地安装包缓存已失效，请重新下载",
            )
            return
        }
        launchInstallerOrRequestPermission(ready, ver)
    }

    override fun openUnknownSourcesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            appContext.startActivity(intent)
        }.onFailure { err ->
            _state.value = _state.value.copy(
                phase = UpdateInstallPhase.ERROR,
                message = "无法打开系统安装授权页：${redactSensitiveText(err.message ?: "请前往系统设置手动开启")}",
            )
        }
    }

    override fun cancel() {
        activeGeneration.incrementAndGet()
        activeCall?.cancel()
        activeCall = null
        if (_state.value.phase == UpdateInstallPhase.DOWNLOADING ||
            _state.value.phase == UpdateInstallPhase.VERIFYING
        ) {
            _state.value = UpdateInstallState()
        }
    }

    override fun reset() {
        activeGeneration.incrementAndGet()
        activeCall?.cancel()
        activeCall = null
        downloadedApkFile = null
        downloadedVersionLabel = null
        _state.value = UpdateInstallState()
    }

    private fun launchInstallerOrRequestPermission(apkFile: File, versionLabel: String?) {
        val canInstall = runCatching {
            appContext.packageManager.canRequestPackageInstalls()
        }.getOrDefault(false)

        if (!canInstall) {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.PERMISSION_REQUIRED,
                progress = 1f,
                downloadedBytes = apkFile.length(),
                totalBytes = apkFile.length(),
                versionLabel = versionLabel,
                message = "安装包已就绪并通过校验，首次应用内更新需授权允许 Frama 安装应用",
            )
            return
        }

        runCatching {
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.updateprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }.onSuccess {
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.INSTALLER_LAUNCHED,
                progress = 1f,
                downloadedBytes = apkFile.length(),
                totalBytes = apkFile.length(),
                versionLabel = versionLabel,
                message = if (isMobileDevice) {
                    "已拉起系统安装界面，请在系统弹窗中点击确认覆盖升级"
                } else {
                    "已拉起系统安装界面，请在电视弹窗中点击确认覆盖升级"
                },
            )
        }.onFailure { err ->
            _state.value = UpdateInstallState(
                phase = UpdateInstallPhase.ERROR,
                versionLabel = versionLabel,
                message = "拉起系统安装器失败：${redactSensitiveText(err.message ?: "未知错误")}",
            )
        }
    }

    private fun verifyDownloadedApkMatchesInstalledApp(apkFile: File): String? {
        val pm = appContext.packageManager
        val archiveInfo = readPackageArchiveInfoWithSigners(pm, apkFile.absolutePath)
            ?: return "无法解析安装包元信息，已自动清理以防损坏或篡改"
        val installedInfo = readInstalledPackageInfoWithSigners(pm, appContext.packageName)
            ?: return "无法读取当前应用签名信息，已中止安装以确保安全"
        val archiveSigning = extractApkSigningSet(archiveInfo)
        val installedSigning = extractApkSigningSet(installedInfo)
        val archiveFlavor = archiveInfo.applicationInfo?.metaData?.getString(META_CLIENT_FLAVOR)
        val installedFlavor = installedInfo.applicationInfo?.metaData?.getString(META_CLIENT_FLAVOR)
            ?: if (isMobileDevice) "mobile" else "tv"
        return verifyApkArchiveIdentity(
            archivePackageName = archiveInfo.packageName,
            expectedPackageName = appContext.packageName,
            archiveSigning = archiveSigning,
            installedSigning = installedSigning,
            archiveFlavor = archiveFlavor,
            installedFlavor = installedFlavor,
        )
    }

    @Suppress("DEPRECATION")
    private fun readPackageArchiveInfoWithSigners(pm: PackageManager, apkPath: String): PackageInfo? {
        // AOSP Android 9 (API 28), 10 (API 29), and early 13 (API 33) only invoke collectCertificates()
        // inside getPackageArchiveInfo() when GET_SIGNATURES is set. Combine both flags and fall back
        // to legacy GET_SIGNATURES alone if the combined query yields no signers.
        val combinedFlags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA
        val primary = queryPackageArchiveInfo(pm, apkPath, combinedFlags)
        if (primary != null && extractApkSigningSet(primary).currentSigners.isNotEmpty()) {
            return primary
        }
        val legacy = queryPackageArchiveInfo(pm, apkPath, PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA)
        return legacy ?: primary
    }

    @Suppress("DEPRECATION")
    private fun queryPackageArchiveInfo(pm: PackageManager, apkPath: String, flags: Int): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageArchiveInfo(apkPath, flags)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun readInstalledPackageInfoWithSigners(pm: PackageManager, packageName: String): PackageInfo? {
        val combinedFlags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA
        val primary = queryInstalledPackageInfo(pm, packageName, combinedFlags)
        if (primary != null && extractApkSigningSet(primary).currentSigners.isNotEmpty()) {
            return primary
        }
        val legacy = queryInstalledPackageInfo(pm, packageName, PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA)
        return legacy ?: primary
    }

    @Suppress("DEPRECATION")
    private fun queryInstalledPackageInfo(pm: PackageManager, packageName: String, flags: Int): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractApkSigningSet(info: PackageInfo): ApkSigningSet {
        fun digestSignatures(sigs: Array<android.content.pm.Signature>?): Set<String> =
            sigs?.mapNotNull { sig ->
                runCatching {
                    MessageDigest.getInstance("SHA-256")
                        .digest(sig.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                }.getOrNull()
            }?.toSet().orEmpty()

        val signingInfo = info.signingInfo
        if (signingInfo != null) {
            val multiple = signingInfo.hasMultipleSigners()
            val contents = digestSignatures(signingInfo.apkContentsSigners)
            val history = digestSignatures(signingInfo.signingCertificateHistory)
            if (multiple && contents.isNotEmpty()) {
                return ApkSigningSet(
                    currentSigners = contents,
                    lineageHistory = contents,
                    hasMultipleSigners = true,
                )
            }
            val current = contents.ifEmpty {
                signingInfo.signingCertificateHistory
                    ?.lastOrNull()
                    ?.let { digestSignatures(arrayOf(it)) }
                    .orEmpty()
            }
            val lineage = history.ifEmpty { current }
            if (current.isNotEmpty()) {
                return ApkSigningSet(
                    currentSigners = current,
                    lineageHistory = lineage,
                    hasMultipleSigners = current.size > 1,
                )
            }
        }

        val legacy = digestSignatures(info.signatures)
        return ApkSigningSet(
            currentSigners = legacy,
            lineageHistory = legacy,
            hasMultipleSigners = legacy.size > 1,
        )
    }

    private fun executeWithValidatedRedirects(
        initialUrl: String,
        userAgent: String,
        generation: Long,
    ): okhttp3.Response {
        var currentUrl = initialUrl
        for (hop in 0..MAX_OTA_REDIRECT_HOPS) {
            if (activeGeneration.get() != generation) {
                throw CancellationException("OTA download superseded during redirect")
            }
            if (!isAllowedOtaDownloadUrl(currentUrl)) {
                error("更新下载跳转至不安全地址（仅允许 HTTPS 或可信私网局域网 HTTP），已中止下载")
            }
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", userAgent)
                .build()
            val call = httpClient.newCall(req)
            activeCall = call
            if (activeGeneration.get() != generation) {
                call.cancel()
                throw CancellationException("OTA download cancelled concurrently")
            }
            val resp = call.execute()
            val isRedirect = resp.code in setOf(301, 302, 303, 307, 308)
            if (!isRedirect) {
                return resp
            }
            val location = resp.header("Location")?.trim().orEmpty()
            val resolved = if (location.isNotEmpty()) resp.request.url.resolve(location)?.toString() else null
            resp.close()
            if (resolved.isNullOrBlank()) {
                error("更新服务器重定向缺少有效目标地址")
            }
            if (currentUrl.startsWith("https://", ignoreCase = true) &&
                resolved.startsWith("http://", ignoreCase = true)
            ) {
                error("拒绝从 HTTPS 更新源降级重定向至明文 HTTP 地址")
            }
            if (hop == MAX_OTA_REDIRECT_HOPS) {
                error("更新下载重定向次数过多，已中止")
            }
            currentUrl = resolved
        }
        error("更新下载重定向异常")
    }

    companion object {
        private const val MAX_OTA_REDIRECT_HOPS = 5
        internal const val STAGING_APK_FILENAME = "frama-update-staging.apk"
        internal const val FINAL_APK_FILENAME = "frama-update.apk"
        internal const val META_CLIENT_FLAVOR = "frama.client_flavor"

        internal fun stagingApkFilename(generation: Long): String =
            "frama-update-staging-$generation.apk"
    }
}

internal data class ApkSigningSet(
    val currentSigners: Set<String>,
    val lineageHistory: Set<String> = currentSigners,
    val hasMultipleSigners: Boolean = currentSigners.size > 1,
)

/**
 * Pure fail-closed verifier ensuring a downloaded OTA APK matches the installed application's
 * packageName, client flavor (when present), and signing certificate identity:
 * - Both installed and archive signing sets MUST be non-empty (fail closed if unreadable).
 * - Multi-signer APKs require exact set equality (rejecting partial overlap `{A, B}` vs `{A, C}`).
 * - Single-signer APKs accept exact match or valid key rotation where the archive's lineage history
 *   contains the currently installed signer.
 */
internal fun verifyApkArchiveIdentity(
    archivePackageName: String?,
    expectedPackageName: String,
    archiveSigning: ApkSigningSet,
    installedSigning: ApkSigningSet,
    archiveFlavor: String? = null,
    installedFlavor: String? = null,
): String? {
    val pkg = archivePackageName?.trim().orEmpty()
    if (pkg != expectedPackageName) {
        return "安装包标识不匹配（期望 $expectedPackageName），已中止安装以防伪造更新"
    }
    val cleanArchiveFlavor = archiveFlavor?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val cleanInstalledFlavor = installedFlavor?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    if (cleanInstalledFlavor == "mobile" && cleanArchiveFlavor != "mobile") {
        val targetDesc = cleanArchiveFlavor ?: "未声明形态（可能为 TV 旧版包）"
        return "安装包设备形态不匹配（当前为 mobile，目标包为 $targetDesc），已阻止跨端覆盖安装"
    }
    if (cleanArchiveFlavor != null && cleanInstalledFlavor != null && cleanArchiveFlavor != cleanInstalledFlavor) {
        return "安装包设备形态不匹配（当前为 $cleanInstalledFlavor，目标包为 $cleanArchiveFlavor），已阻止跨端覆盖安装"
    }
    if (installedSigning.currentSigners.isEmpty()) {
        return "无法校验当前应用签名证书，已中止安装以确保安全"
    }
    if (archiveSigning.currentSigners.isEmpty()) {
        return "安装包缺少有效签名证书，已中止安装"
    }
    val multiSigner = installedSigning.hasMultipleSigners ||
        archiveSigning.hasMultipleSigners ||
        installedSigning.currentSigners.size > 1 ||
        archiveSigning.currentSigners.size > 1
    if (multiSigner) {
        if (archiveSigning.currentSigners != installedSigning.currentSigners) {
            return "安装包签名证书集合与当前应用不一致，无法覆盖升级"
        }
        return null
    }
    if (archiveSigning.currentSigners == installedSigning.currentSigners) {
        return null
    }
    // Single-signer key rotation: the incoming APK's signing lineage must prove continuity from installed signer.
    val installedCert = installedSigning.currentSigners.single()
    if (installedCert in archiveSigning.lineageHistory) {
        return null
    }
    return "安装包签名证书与当前应用不一致，无法覆盖升级（请检查是否误用了测试签名包）"
}

/**
 * Validate OTA APK download URL transport policy (enforced on BOTH initial URL and every redirect hop):
 * - Rejects embedded userinfo (`user:pass@host`) and cloud/link-local metadata endpoints
 *   (`100.100.100.200`, `169.254.0.0/16`, `fe80::/10`) across BOTH `https://` and `http://`.
 * - Public origins MUST use `https://`.
 * - Plain `http://` is permitted ONLY for numeric private LAN IPs verified via [isAllowedPrivateLanIp]
 *   (restoring `:android-tv` `scripts/serve-lan-ota.py` LAN OTA workflow while strictly rejecting
 *   public HTTP and hostname HTTP).
 * Note: Every accepted URL still enforces 64-hex SHA-256 integrity + APK signing identity checks.
 */
internal fun isAllowedOtaDownloadUrl(rawUrl: String): Boolean {
    val clean = rawUrl.trim()
    val isHttps = clean.startsWith("https://", ignoreCase = true)
    val isHttp = clean.startsWith("http://", ignoreCase = true)
    if (!isHttps && !isHttp) return false
    val afterScheme = clean.substring(if (isHttps) 8 else 7)
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority || authority.any { it.isWhitespace() }) return false
    val host = if (authority.startsWith("[")) {
        authority.substringAfter('[').substringBefore(']')
    } else {
        authority.substringBefore(':')
    }.trim().lowercase()
    if (host.isEmpty()) return false
    // Symmetrically block cloud metadata & IPv6 link-local (fe80::/10) literals even over HTTPS
    if (isBlockedOtaMetadataOrLinkLocalHost(host)) {
        return false
    }
    if (isHttps) return true
    return io.github.luissuarez.frama.domain.isAllowedPrivateLanIp(host)
}

internal fun isBlockedOtaResolvedAddress(addr: java.net.InetAddress): Boolean {
    val hostAddr = addr.hostAddress?.trim().orEmpty()
    if (hostAddr.isEmpty()) return true
    return isBlockedOtaMetadataOrLinkLocalHost(hostAddr)
}

private fun isBlockedOtaMetadataOrLinkLocalHost(normalizedHost: String): Boolean {
    val clean = normalizedHost.trim().trim('[', ']').substringBefore('%').trimEnd('.').lowercase()
    if (clean.isEmpty()) return true
    if (clean == "localhost" || clean.endsWith(".localhost")) return true
    parseNumericIpv4Octets(clean)?.let { octets ->
        return isBlockedMetadataOrLinkLocalIpv4(octets)
    }
    if (':' in clean) {
        val bytes = parseNumericIpv6Bytes(clean) ?: return true
        // IPv6 link-local fe80::/10 (0xfe80..0xfebf)
        val firstHextet = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if ((firstHextet and 0xFFC0) == 0xFE80) return true
        // Unspecified ::
        if (bytes.all { it == 0.toByte() }) return true
        // Loopback ::1
        if ((0..14).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()) return true
        // AWS IMDSv2 IPv6 endpoint fd00:ec2::254
        if (firstHextet == 0xFD00 &&
            bytes[2] == 0x0E.toByte() &&
            bytes[3] == 0xC2.toByte() &&
            (4..13).all { bytes[it] == 0.toByte() } &&
            bytes[14] == 0x02.toByte() &&
            bytes[15] == 0x54.toByte()
        ) {
            return true
        }
        // IPv4-mapped IPv6 (::ffff:0:0/96) — handles BOTH dotted (::ffff:169.254.169.254)
        // and RFC 5952 hex (::ffff:a9fe:a9fe / 0:0:0:0:0:ffff:6464:64c8)
        val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() &&
            bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            val mapped = intArrayOf(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
            return isBlockedMetadataOrLinkLocalIpv4(mapped)
        }
        // Deprecated IPv4-compatible IPv6 (::a.b.c.d / ::a9fe:a9fe where first 96 bits are 0)
        val isIpv4Compatible = (0..11).all { bytes[it] == 0.toByte() }
        if (isIpv4Compatible) {
            val compat = intArrayOf(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
            return isBlockedMetadataOrLinkLocalIpv4(compat)
        }
        // Well-known NAT64 prefix 64:ff9b::/96 (RFC 6052) and local-use 64:ff9b:1::/48 (RFC 8215)
        val isNat64WellKnown = bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
            (4..11).all { bytes[it] == 0.toByte() }
        val isNat64Local = bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
            bytes[4] == 0x00.toByte() && bytes[5] == 0x01.toByte()
        if (isNat64WellKnown || isNat64Local) {
            val embedded = intArrayOf(
                bytes[12].toInt() and 0xFF,
                bytes[13].toInt() and 0xFF,
                bytes[14].toInt() and 0xFF,
                bytes[15].toInt() and 0xFF,
            )
            return isBlockedMetadataOrLinkLocalIpv4(embedded)
        }
    }
    return false
}

private fun isBlockedMetadataOrLinkLocalIpv4(octets: IntArray): Boolean {
    if (octets.size != 4) return true
    val a = octets[0]
    val b = octets[1]
    val c = octets[2]
    val d = octets[3]
    // 169.254.0.0/16 (AWS/GCP/Azure link-local metadata), 100.100.100.200 (Alibaba metadata),
    // 127.0.0.0/8 (loopback), 0.0.0.0/8 (unspecified), 255.255.255.255 (broadcast)
    return (a == 169 && b == 254) ||
        (a == 100 && b == 100 && c == 100 && d == 200) ||
        a == 127 ||
        a == 0 ||
        (a == 255 && b == 255 && c == 255 && d == 255)
}

private fun parseNumericIpv4Octets(host: String): IntArray? {
    // Handle POSIX inet_aton 1-, 2-, 3-, and 4-part numeric IPv4 literals (decimal/octal/hex)
    val parts = host.split('.')
    if (parts.size !in 1..4) return null
    val nums = LongArray(parts.size)
    for (i in parts.indices) {
        val raw = parts[i]
        if (raw.isEmpty()) return null
        nums[i] = when {
            raw.startsWith("0x", ignoreCase = true) && raw.length > 2 -> raw.substring(2).toLongOrNull(16)
            raw.all { it.isDigit() } -> {
                if (raw.length > 1 && raw.startsWith("0")) raw.toLongOrNull(8) else raw.toLongOrNull(10)
            }
            else -> null
        } ?: return null
    }
    return when (parts.size) {
        1 -> {
            val n = nums[0]
            if (n !in 0L..0xFFFFFFFFL) return null
            intArrayOf(((n ushr 24) and 0xFF).toInt(), ((n ushr 16) and 0xFF).toInt(), ((n ushr 8) and 0xFF).toInt(), (n and 0xFF).toInt())
        }
        2 -> {
            val a = nums[0]
            val bcd = nums[1]
            if (a !in 0L..255L || bcd !in 0L..0xFFFFFFL) return null
            intArrayOf(a.toInt(), ((bcd ushr 16) and 0xFF).toInt(), ((bcd ushr 8) and 0xFF).toInt(), (bcd and 0xFF).toInt())
        }
        3 -> {
            val a = nums[0]
            val b = nums[1]
            val cd = nums[2]
            if (a !in 0L..255L || b !in 0L..255L || cd !in 0L..0xFFFFL) return null
            intArrayOf(a.toInt(), b.toInt(), ((cd ushr 8) and 0xFF).toInt(), (cd and 0xFF).toInt())
        }
        4 -> {
            if (nums.any { it !in 0L..255L }) return null
            intArrayOf(nums[0].toInt(), nums[1].toInt(), nums[2].toInt(), nums[3].toInt())
        }
        else -> null
    }
}

private fun parseNumericIpv6Bytes(raw: String): ByteArray? {
    var work = raw
    // Convert trailing embedded IPv4 (e.g. ::ffff:169.254.169.254) into two hex hextets
    val lastColon = work.lastIndexOf(':')
    if (lastColon >= 0 && '.' in work.substring(lastColon + 1)) {
        val v4 = parseNumericIpv4Octets(work.substring(lastColon + 1)) ?: return null
        val hi = (v4[0] shl 8) or v4[1]
        val lo = (v4[2] shl 8) or v4[3]
        work = work.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
    }
    val doubleColonParts = work.split("::")
    if (doubleColonParts.size > 2) return null
    val left = if (doubleColonParts[0].isEmpty()) emptyList() else doubleColonParts[0].split(':')
    val right = if (doubleColonParts.size == 2 && doubleColonParts[1].isNotEmpty()) {
        doubleColonParts[1].split(':')
    } else {
        emptyList()
    }
    val totalExplicit = left.size + right.size
    if (doubleColonParts.size == 1 && totalExplicit != 8) return null
    if (doubleColonParts.size == 2 && totalExplicit > 7) return null
    val hextets = IntArray(8)
    var idx = 0
    for (part in left) {
        if (part.isEmpty() || part.length > 4) return null
        hextets[idx++] = part.toIntOrNull(16) ?: return null
    }
    val zeros = 8 - totalExplicit
    idx += zeros
    for (part in right) {
        if (part.isEmpty() || part.length > 4) return null
        hextets[idx++] = part.toIntOrNull(16) ?: return null
    }
    val out = ByteArray(16)
    for (i in 0 until 8) {
        out[i * 2] = ((hextets[i] ushr 8) and 0xFF).toByte()
        out[i * 2 + 1] = (hextets[i] and 0xFF).toByte()
    }
    return out
}
