package io.github.luissuarez.frama.state

import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.ConfigImportReport
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.FramaError
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.UserProfile
import kotlinx.coroutines.CancellationException

const val MIN_CONFIG_TRANSFER_PASSPHRASE_LENGTH = 6
const val MAX_USER_PROFILE_NAME_LENGTH = 24
const val CONFIG_TRANSFER_PREFIX = "FRAMA-CFG-V1:"

data class ProfileSwitchOutcome(
    val activeProfile: UserProfile,
    val profiles: List<UserProfile>,
    val servers: List<ServerProfile>,
    val preferences: AppPreferences,
    val requiresServerSetup: Boolean,
)

fun validateProfileName(raw: String): String? {
    val clean = raw.trim()
    if (clean.isEmpty()) return "成员空间名称不能为空"
    if (clean.length > MAX_USER_PROFILE_NAME_LENGTH) {
        return "成员空间名称不能超过 $MAX_USER_PROFILE_NAME_LENGTH 个字符"
    }
    return null
}

fun validateTransferPassphrase(raw: String): String? {
    val clean = raw.trim()
    if (clean.length < MIN_CONFIG_TRANSFER_PASSPHRASE_LENGTH) {
        return "迁移口令至少需要 $MIN_CONFIG_TRANSFER_PASSPHRASE_LENGTH 位字符"
    }
    return null
}

/**
 * Pure Kotlin cross-platform coordinator for multi-user profile isolation and
 * encrypted pure-configuration migration (zero Compose or Android dependencies).
 */
class ProfileSessionCoordinator(
    private val repository: EmbyRepository,
) {
    suspend fun switchAndLoadProfile(profileId: String): ProfileSwitchOutcome {
        val active = repository.switchProfile(profileId)
        val profiles = repository.listProfiles()
        val servers = repository.listServers()
        val preferences = try {
            repository.getAppPreferences()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            AppPreferences()
        }
        return ProfileSwitchOutcome(
            activeProfile = active,
            profiles = profiles,
            servers = servers,
            preferences = preferences,
            requiresServerSetup = servers.isEmpty(),
        )
    }

    suspend fun createAndSwitchProfile(rawName: String): ProfileSwitchOutcome {
        validateProfileName(rawName)?.let { throw FramaError.InvalidInput(it) }
        val created = repository.createProfile(rawName.trim())
        return switchAndLoadProfile(created.id)
    }

    suspend fun exportEncryptedBundle(passphrase: String): String {
        validateTransferPassphrase(passphrase)?.let { throw FramaError.InvalidInput(it) }
        return repository.exportEncryptedConfig(passphrase.trim())
    }

    suspend fun importEncryptedBundle(
        rawPayload: String,
        passphrase: String,
    ): ConfigImportReport {
        val cleanedPayload = rawPayload.trim()
        if (!cleanedPayload.startsWith(CONFIG_TRANSFER_PREFIX)) {
            throw FramaError.InvalidInput("配置包格式无效（缺少 $CONFIG_TRANSFER_PREFIX 前缀）")
        }
        validateTransferPassphrase(passphrase)?.let { throw FramaError.InvalidInput(it) }
        return repository.importEncryptedConfig(cleanedPayload, passphrase.trim())
    }
}
