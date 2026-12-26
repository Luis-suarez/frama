package io.github.luissuarez.frama.platform

import io.github.luissuarez.frama.domain.AppUpdateInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

enum class UpdateInstallPhase {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    PERMISSION_REQUIRED,
    INSTALLER_LAUNCHED,
    ERROR,
}

data class UpdateInstallState(
    val phase: UpdateInstallPhase = UpdateInstallPhase.IDLE,
    val progress: Float? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val versionLabel: String? = null,
    val message: String? = null,
)

/**
 * Pure commonMain in-app update contract.
 * Platform download, SHA-256 verification, and Android FileProvider install live strictly in androidMain.
 */
interface AppUpdater {
    val preferredAbi: String
    val state: StateFlow<UpdateInstallState>

    suspend fun downloadAndInstall(update: AppUpdateInfo)

    fun retryInstallDownloaded()

    fun openUnknownSourcesSettings()

    fun cancel()

    fun reset()
}

object NoOpAppUpdater : AppUpdater {
    override val preferredAbi: String = "universal"
    override val state: StateFlow<UpdateInstallState> = MutableStateFlow(UpdateInstallState())

    override suspend fun downloadAndInstall(update: AppUpdateInfo) = Unit
    override fun retryInstallDownloaded() = Unit
    override fun openUnknownSourcesSettings() = Unit
    override fun cancel() = Unit
    override fun reset() = Unit
}

fun formatByteSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= 1024L * 1024L -> {
            val mbTenths = (safe * 10.0 / (1024.0 * 1024.0)).roundToInt()
            "${mbTenths / 10}.${mbTenths % 10} MB"
        }
        safe >= 1024L -> "${safe / 1024L} KB"
        else -> "$safe B"
    }
}

fun hasValidSha256Hex(expectedHex: String?): Boolean {
    val expected = expectedHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return expected.length == 64 && expected.all { it in '0'..'9' || it in 'a'..'f' }
}

fun verifySha256Hex(actualHex: String, expectedHex: String?): Boolean {
    if (!hasValidSha256Hex(expectedHex)) {
        return false
    }
    return actualHex.trim().lowercase() == expectedHex!!.trim().lowercase()
}

fun isValidApkHeader(firstFourBytes: ByteArray): Boolean =
    firstFourBytes.size >= 4 &&
        firstFourBytes[0] == 0x50.toByte() &&
        firstFourBytes[1] == 0x4B.toByte() &&
        firstFourBytes[2] == 0x03.toByte() &&
        firstFourBytes[3] == 0x04.toByte()
