package io.github.luissuarez.frama.mobile.platform

import android.content.Context
import io.github.luissuarez.frama.domain.CellularQualityTier
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.domain.WatchedRestoreSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class MobileUserSettings(
    val cellularQuality: CellularQualityTier = CellularQualityTier.P1080_8M,
    val wifiOnlyDownload: Boolean = true,
    val autoPipOnBackground: Boolean = true,
    val preferChineseSubtitle: Boolean = true,
    val defaultAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val updateChannel: String = "oci",
    val kidsModeEnabled: Boolean = false,
    val hasParentalPin: Boolean = false,
    val kidsAllowedLibraryIds: Set<String> = emptySet(),
    val kidsAuthorizedServerId: String? = null,
)

/**
 * Persistent preference & per-profile metadata store for Android Mobile.
 * Every toggle in Settings writes directly here and takes real effect at runtime (zero cosmetic toggles).
 */
class MobilePreferencesStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<MobileUserSettings> = _settings.asStateFlow()

    private fun loadSettings(): MobileUserSettings = MobileUserSettings(
        cellularQuality = CellularQualityTier.fromStorageKey(
            prefs.getString(KEY_CELLULAR_QUALITY, CellularQualityTier.P1080_8M.storageKey),
        ),
        wifiOnlyDownload = prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOAD, true),
        autoPipOnBackground = prefs.getBoolean(KEY_AUTO_PIP, true),
        preferChineseSubtitle = prefs.getBoolean(KEY_PREFER_ZH_SUB, true),
        defaultAspectMode = VideoAspectMode.fromStorageKey(prefs.getString(KEY_ASPECT_MODE, null)),
        updateChannel = prefs.getString(KEY_UPDATE_CHANNEL, "oci")?.takeIf { it == "oci" || it == "github" } ?: "oci",
        kidsModeEnabled = prefs.getBoolean(KEY_KIDS_MODE, false),
        hasParentalPin = !prefs.getString(KEY_PARENTAL_PIN_HASH, null).isNullOrBlank(),
        kidsAllowedLibraryIds = prefs.getStringSet(KEY_KIDS_ALLOWED_LIBRARIES, emptySet()).orEmpty().toSet(),
        kidsAuthorizedServerId = prefs.getString(KEY_KIDS_AUTH_SERVER_ID, null)?.trim()?.takeIf { it.isNotEmpty() },
    )

    fun updateSettings(transform: (MobileUserSettings) -> MobileUserSettings): MobileUserSettings {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putString(KEY_CELLULAR_QUALITY, next.cellularQuality.storageKey)
            .putBoolean(KEY_WIFI_ONLY_DOWNLOAD, next.wifiOnlyDownload)
            .putBoolean(KEY_AUTO_PIP, next.autoPipOnBackground)
            .putBoolean(KEY_PREFER_ZH_SUB, next.preferChineseSubtitle)
            .putString(KEY_ASPECT_MODE, next.defaultAspectMode.storageKey)
            .putString(KEY_UPDATE_CHANNEL, next.updateChannel)
            .putBoolean(KEY_KIDS_MODE, next.kidsModeEnabled)
            .putStringSet(KEY_KIDS_ALLOWED_LIBRARIES, next.kidsAllowedLibraryIds)
            .putString(KEY_KIDS_AUTH_SERVER_ID, next.kidsAuthorizedServerId)
            .apply()
        return next
    }

    fun setParentalPin(rawPin: String?): Boolean {
        val clean = rawPin?.trim().orEmpty()
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_PARENTAL_PIN_HASH).apply()
            _settings.value = _settings.value.copy(hasParentalPin = false)
            return true
        }
        if (clean.length != 4 || !clean.all(Char::isDigit)) return false
        val hashed = hashParentalPin(clean)
        prefs.edit().putString(KEY_PARENTAL_PIN_HASH, hashed).apply()
        _settings.value = _settings.value.copy(hasParentalPin = true)
        return true
    }

    fun verifyParentalPin(rawPin: String): Boolean {
        val stored = prefs.getString(KEY_PARENTAL_PIN_HASH, null)?.takeIf { it.isNotBlank() } ?: return false
        val clean = rawPin.trim()
        if (clean.length != 4 || !clean.all(Char::isDigit)) return false
        val matched = verifyParentalPinHash(clean, stored)
        if (matched && !stored.startsWith(PIN_V2_PREFIX)) {
            // Transparent upgrade of legacy v1 SHA-256 hash to per-device salted PBKDF2 v2.
            prefs.edit().putString(KEY_PARENTAL_PIN_HASH, hashParentalPin(clean)).apply()
        }
        return matched
    }

    fun getKidsProfileId(): String? =
        prefs.getString(KEY_KIDS_PROFILE_ID, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setKidsProfileId(profileId: String) {
        prefs.edit().putString(KEY_KIDS_PROFILE_ID, profileId.trim()).apply()
    }

    fun getLastActiveIsolationProfileId(): String? =
        prefs.getString(KEY_LAST_ACTIVE_PROFILE_ID, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setLastActiveIsolationProfileId(profileId: String) {
        val clean = profileId.trim()
        if (clean.isNotEmpty()) {
            prefs.edit().putString(KEY_LAST_ACTIVE_PROFILE_ID, clean).apply()
        }
    }

    fun getParentalGateFailCount(): Int = prefs.getInt(KEY_PARENTAL_FAIL_COUNT, 0).coerceAtLeast(0)

    fun getParentalGateLockoutUntilMs(): Long = prefs.getLong(KEY_PARENTAL_LOCKOUT_UNTIL_MS, 0L).coerceAtLeast(0L)

    fun saveParentalGateThrottle(failCount: Int, lockoutUntilMs: Long) {
        prefs.edit()
            .putInt(KEY_PARENTAL_FAIL_COUNT, failCount.coerceAtLeast(0))
            .putLong(KEY_PARENTAL_LOCKOUT_UNTIL_MS, lockoutUntilMs.coerceAtLeast(0L))
            .apply()
    }

    fun clearParentalGateThrottle() {
        prefs.edit()
            .remove(KEY_PARENTAL_FAIL_COUNT)
            .remove(KEY_PARENTAL_LOCKOUT_UNTIL_MS)
            .apply()
    }

    fun getPreKidsPersonalServerId(): String? =
        prefs.getString(KEY_PRE_KIDS_PERSONAL_SERVER_ID, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setPreKidsPersonalServerId(serverId: String?) {
        val clean = serverId?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().apply {
            if (clean == null) remove(KEY_PRE_KIDS_PERSONAL_SERVER_ID) else putString(KEY_PRE_KIDS_PERSONAL_SERVER_ID, clean)
        }.apply()
    }

    fun saveSeriesWatchedRestoreSnapshots(
        profileId: String,
        serverId: String,
        seriesId: String,
        snapshotsJson: String,
    ) {
        prefs.edit()
            .putString(seriesWatchedRestoreKey(profileId, serverId, seriesId), snapshotsJson)
            .apply()
    }

    fun peekSeriesWatchedRestoreSnapshots(
        profileId: String,
        serverId: String,
        seriesId: String,
    ): String? = prefs.getString(seriesWatchedRestoreKey(profileId, serverId, seriesId), null)

    fun clearSeriesWatchedRestoreSnapshots(
        profileId: String,
        serverId: String,
        seriesId: String,
    ) {
        prefs.edit().remove(seriesWatchedRestoreKey(profileId, serverId, seriesId)).apply()
    }

    fun takeSeriesWatchedRestoreSnapshots(
        profileId: String,
        serverId: String,
        seriesId: String,
    ): String? {
        val raw = peekSeriesWatchedRestoreSnapshots(profileId, serverId, seriesId) ?: return null
        clearSeriesWatchedRestoreSnapshots(profileId, serverId, seriesId)
        return raw
    }

    fun getRecentSearches(profileId: String): List<String> {
        val raw = prefs.getString(recentSearchKey(profileId), null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addRecentSearch(profileId: String, keyword: String): List<String> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return getRecentSearches(profileId)
        val updated = (listOf(clean) + getRecentSearches(profileId).filterNot { it.equals(clean, ignoreCase = true) })
            .take(MAX_RECENT_SEARCHES)
        val arr = JSONArray()
        updated.forEach { arr.put(it) }
        prefs.edit().putString(recentSearchKey(profileId), arr.toString()).apply()
        return updated
    }

    fun clearRecentSearches(profileId: String) {
        prefs.edit().remove(recentSearchKey(profileId)).apply()
    }

    fun saveWatchedRestoreSnapshot(
        profileId: String,
        serverId: String,
        snapshot: WatchedRestoreSnapshot,
    ) {
        val obj = JSONObject().apply {
            put("itemId", snapshot.itemId)
            put("resumeMs", snapshot.previousResumeMs)
            snapshot.previousPlayedPercentage?.let { put("pct", it) }
        }
        prefs.edit()
            .putString(watchedRestoreKey(profileId, serverId, snapshot.itemId), obj.toString())
            .apply()
    }

    fun peekWatchedRestoreSnapshot(
        profileId: String,
        serverId: String,
        itemId: String,
    ): WatchedRestoreSnapshot? {
        val raw = prefs.getString(watchedRestoreKey(profileId, serverId, itemId), null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            WatchedRestoreSnapshot(
                itemId = obj.getString("itemId"),
                previousResumeMs = obj.optLong("resumeMs", 0L).coerceAtLeast(0L),
                previousPlayedPercentage = if (obj.has("pct")) obj.optDouble("pct") else null,
            )
        }.getOrNull()
    }

    fun clearWatchedRestoreSnapshot(
        profileId: String,
        serverId: String,
        itemId: String,
    ) {
        prefs.edit().remove(watchedRestoreKey(profileId, serverId, itemId)).apply()
    }

    fun takeWatchedRestoreSnapshot(
        profileId: String,
        serverId: String,
        itemId: String,
    ): WatchedRestoreSnapshot? {
        val snap = peekWatchedRestoreSnapshot(profileId, serverId, itemId) ?: return null
        clearWatchedRestoreSnapshot(profileId, serverId, itemId)
        return snap
    }

    fun saveOfflineTrackSelection(
        recordKey: String,
        selection: io.github.luissuarez.frama.domain.RememberedTrackSelection,
    ) {
        val obj = JSONObject().apply {
            selection.audioLanguage?.let { put("audioLang", it) }
            selection.audioLabel?.let { put("audioLabel", it) }
            selection.audioCodec?.let { put("audioCodec", it) }
            selection.audioTrackIndex?.let { put("audioIdx", it) }
            selection.subtitleMode?.let { put("subMode", it) }
            selection.subtitleLanguage?.let { put("subLang", it) }
            selection.subtitleLabel?.let { put("subLabel", it) }
            selection.subtitleCodec?.let { put("subCodec", it) }
            selection.subtitleTrackIndex?.let { put("subIdx", it) }
            selection.subtitleExternalId?.let { put("subExtId", it) }
        }
        prefs.edit().putString(offlineTrackSelectionKey(recordKey), obj.toString()).apply()
    }

    fun getOfflineTrackSelection(recordKey: String): io.github.luissuarez.frama.domain.RememberedTrackSelection? {
        val raw = prefs.getString(offlineTrackSelectionKey(recordKey), null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            io.github.luissuarez.frama.domain.RememberedTrackSelection(
                exactSourceMatch = true,
                audioLanguage = obj.optString("audioLang").takeIf { it.isNotBlank() },
                audioLabel = obj.optString("audioLabel").takeIf { it.isNotBlank() },
                audioCodec = obj.optString("audioCodec").takeIf { it.isNotBlank() },
                audioTrackIndex = if (obj.has("audioIdx")) obj.optInt("audioIdx") else null,
                subtitleMode = obj.optString("subMode").takeIf { it.isNotBlank() },
                subtitleLanguage = obj.optString("subLang").takeIf { it.isNotBlank() },
                subtitleLabel = obj.optString("subLabel").takeIf { it.isNotBlank() },
                subtitleCodec = obj.optString("subCodec").takeIf { it.isNotBlank() },
                subtitleTrackIndex = if (obj.has("subIdx")) obj.optInt("subIdx") else null,
                subtitleExternalId = obj.optString("subExtId").takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }

    fun clearOfflineTrackSelection(recordKey: String) {
        prefs.edit().remove(offlineTrackSelectionKey(recordKey)).apply()
    }

    /**
     * Cache non-sensitive personal-space library metadata (id / title / collectionType + serverId)
     * so opening "Authorize Kids Libraries" inside Kids Mode reads locally without switching
     * SQLite `active_profile` to the adult profile.
     */
    fun saveParentLibrariesSnapshot(
        serverId: String,
        libraries: List<io.github.luissuarez.frama.domain.MediaLibraryView>,
    ) {
        if (serverId.isBlank() || libraries.isEmpty()) return
        val arr = JSONArray()
        libraries.forEach { lib ->
            arr.put(
                JSONObject().apply {
                    put("id", lib.id)
                    put("name", lib.name)
                    lib.collectionType?.let { put("type", it) }
                },
            )
        }
        val payload = JSONObject().apply {
            put("serverId", serverId)
            put("libraries", arr)
        }
        prefs.edit().putString(KEY_PARENT_LIBRARIES_SNAPSHOT, payload.toString()).apply()
    }

    fun clearParentLibrariesSnapshot() {
        prefs.edit().remove(KEY_PARENT_LIBRARIES_SNAPSHOT).apply()
    }

    fun getParentLibrariesSnapshot(): Pair<List<io.github.luissuarez.frama.domain.MediaLibraryView>, String?> {
        val raw = prefs.getString(KEY_PARENT_LIBRARIES_SNAPSHOT, null) ?: return emptyList<io.github.luissuarez.frama.domain.MediaLibraryView>() to null
        return runCatching {
            val obj = JSONObject(raw)
            val serverId = obj.optString("serverId").takeIf { it.isNotBlank() }
            val arr = obj.optJSONArray("libraries") ?: return emptyList<io.github.luissuarez.frama.domain.MediaLibraryView>() to serverId
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val type = item.optString("type").takeIf { it.isNotBlank() }
                    add(
                        io.github.luissuarez.frama.domain.MediaLibraryView(
                            id = id,
                            name = name,
                            collectionType = type,
                            posterUrl = null,
                        ),
                    )
                }
            }
            list to serverId
        }.getOrDefault(emptyList<io.github.luissuarez.frama.domain.MediaLibraryView>() to null)
    }

    fun saveImportedPendingServers(
        profileId: String,
        servers: List<io.github.luissuarez.frama.domain.ImportedServerHint>,
    ) {
        val key = importedPendingKey(profileId)
        if (servers.isEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val arr = JSONArray()
        servers.forEach { hint ->
            val routes = JSONArray()
            hint.endpointUrls.forEach { url ->
                if (url.isNotBlank()) routes.put(url.trim())
            }
            arr.put(
                JSONObject().apply {
                    put("kind", hint.serverKind.name)
                    put("name", hint.name)
                    put("baseUrl", hint.baseUrl)
                    put("username", hint.username)
                    put("endpointUrls", routes)
                },
            )
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    fun getImportedPendingServers(profileId: String): List<io.github.luissuarez.frama.domain.ImportedServerHint> {
        val raw = prefs.getString(importedPendingKey(profileId), null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val kind = runCatching {
                        io.github.luissuarez.frama.domain.ServerKind.valueOf(obj.optString("kind"))
                    }.getOrDefault(io.github.luissuarez.frama.domain.ServerKind.EMBY)
                    val baseUrl = obj.optString("baseUrl").trim()
                    if (baseUrl.isEmpty()) continue
                    val routesArr = obj.optJSONArray("endpointUrls")
                    val routes = buildList {
                        if (routesArr != null) {
                            for (j in 0 until routesArr.length()) {
                                routesArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    add(
                        io.github.luissuarez.frama.domain.ImportedServerHint(
                            serverKind = kind,
                            name = obj.optString("name").ifBlank { baseUrl },
                            baseUrl = baseUrl,
                            username = obj.optString("username"),
                            proxyUrl = null, // Mobile strictly strips TV proxies
                            endpointUrls = routes,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun importedPendingKey(profileId: String): String =
        "imported_pending_servers_${profileId.trim()}"

    data class RememberedEditionHint(
        val mediaSourceId: String?,
        val mediaSourceName: String?,
        val mediaSourceBadge: String?,
        val updatedAtMs: Long = 0L,
    )

    private fun rememberedEditionsKey(profileId: String, serverId: String): String =
        "remembered_editions_${profileId.trim()}_${serverId.trim()}"

    fun saveRememberedEditionHint(
        profileId: String,
        serverId: String,
        itemId: String,
        seriesId: String?,
        mediaSourceId: String?,
        mediaSourceName: String?,
        mediaSourceBadge: String?,
    ) {
        val cleanServer = serverId.trim()
        val cleanItem = itemId.trim()
        if (cleanServer.isEmpty() || cleanItem.isEmpty()) return
        val cleanId = mediaSourceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanName = mediaSourceName?.trim()?.takeIf { it.isNotEmpty() }
        val cleanBadge = mediaSourceBadge?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanId == null && cleanName == null && cleanBadge == null) return
        val storeKey = rememberedEditionsKey(profileId, cleanServer)
        val root = runCatching {
            prefs.getString(storeKey, null)?.let(::JSONObject) ?: JSONObject()
        }.getOrElse { JSONObject() }
        val now = System.currentTimeMillis()
        val itemObj = JSONObject().apply {
            cleanId?.let { put("id", it) }
            cleanName?.let { put("name", it) }
            cleanBadge?.let { put("badge", it) }
            put("ts", now)
        }
        root.put(cleanItem, itemObj)
        val cleanSeries = seriesId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSeries != null && (cleanName != null || cleanBadge != null)) {
            val seriesObj = JSONObject().apply {
                cleanName?.let { put("name", it) }
                cleanBadge?.let { put("badge", it) }
                put("ts", now)
            }
            root.put("series:$cleanSeries", seriesObj)
        }
        // Cap persisted map to 128 most recent entries to keep SharedPreferences tiny.
        if (root.length() > 128) {
            val entries = mutableListOf<Pair<String, Long>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val ts = root.optJSONObject(k)?.optLong("ts", 0L) ?: 0L
                entries += k to ts
            }
            entries.sortedBy { it.second }.take(entries.size - 128).forEach { (oldKey, _) ->
                root.remove(oldKey)
            }
        }
        prefs.edit().putString(storeKey, root.toString()).apply()
    }

    fun getRememberedEditionHint(
        profileId: String,
        serverId: String,
        itemId: String,
        seriesId: String? = null,
    ): RememberedEditionHint? {
        val cleanServer = serverId.trim()
        val cleanItem = itemId.trim()
        if (cleanServer.isEmpty() || cleanItem.isEmpty()) return null
        val raw = prefs.getString(rememberedEditionsKey(profileId, cleanServer), null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            fun parseHint(obj: JSONObject?): RememberedEditionHint? {
                if (obj == null) return null
                val id = obj.optString("id").takeIf { it.isNotBlank() }
                val name = obj.optString("name").takeIf { it.isNotBlank() }
                val badge = obj.optString("badge").takeIf { it.isNotBlank() }
                if (id == null && name == null && badge == null) return null
                return RememberedEditionHint(
                    mediaSourceId = id,
                    mediaSourceName = name,
                    mediaSourceBadge = badge,
                    updatedAtMs = obj.optLong("ts", 0L),
                )
            }
            val itemHint = parseHint(root.optJSONObject(cleanItem))
            val seriesHint = seriesId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                parseHint(root.optJSONObject("series:$it"))
            }
            when {
                itemHint != null && seriesHint != null ->
                    if (seriesHint.updatedAtMs > itemHint.updatedAtMs) seriesHint else itemHint
                itemHint != null -> itemHint
                else -> seriesHint
            }
        }.getOrNull()
    }

    private fun offlineTrackSelectionKey(recordKey: String): String =
        "offline_track_sel_${recordKey.trim()}"

    private fun recentSearchKey(profileId: String): String = "recent_searches_${profileId.trim()}"

    private fun watchedRestoreKey(profileId: String, serverId: String, itemId: String): String =
        "watched_restore_${profileId.trim()}_${serverId.trim()}_${itemId.trim()}"

    private fun seriesWatchedRestoreKey(profileId: String, serverId: String, seriesId: String): String =
        "series_watched_restore_${profileId.trim()}_${serverId.trim()}_${seriesId.trim()}"

    companion object {
        private const val PREFS_NAME = "frama_mobile_prefs"
        private const val KEY_CELLULAR_QUALITY = "cellular_quality"
        private const val KEY_WIFI_ONLY_DOWNLOAD = "wifi_only_download"
        private const val KEY_AUTO_PIP = "auto_pip"
        private const val KEY_PREFER_ZH_SUB = "prefer_zh_sub"
        private const val KEY_ASPECT_MODE = "default_aspect_mode"
        private const val KEY_UPDATE_CHANNEL = "update_channel"
        private const val KEY_KIDS_MODE = "kids_mode_enabled"
        private const val KEY_KIDS_PROFILE_ID = "kids_profile_id"
        private const val KEY_LAST_ACTIVE_PROFILE_ID = "last_active_profile_id"
        private const val KEY_PARENTAL_PIN_HASH = "parental_pin_hash_v1"
        private const val KEY_PARENTAL_FAIL_COUNT = "parental_gate_fail_count"
        private const val KEY_PARENTAL_LOCKOUT_UNTIL_MS = "parental_gate_lockout_until_ms"
        private const val KEY_KIDS_ALLOWED_LIBRARIES = "kids_allowed_library_ids"
        private const val KEY_KIDS_AUTH_SERVER_ID = "kids_authorized_server_id"
        private const val KEY_PRE_KIDS_PERSONAL_SERVER_ID = "kids_pre_borrow_personal_server_id"
        private const val KEY_PARENT_LIBRARIES_SNAPSHOT = "kids_parent_libraries_snapshot_v1"
        private const val MAX_RECENT_SEARCHES = 10
        private const val PIN_V2_PREFIX = "pbkdf2_v2:"
        private const val PBKDF2_ITERATIONS = 10_000
        private const val PBKDF2_KEY_BITS = 256

        private fun hashParentalPinLegacyV1(pin: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("frama-parental-pin-v1:$pin".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.US, it) }

        private fun pbkdf2Hex(pin: String, salt: ByteArray): String {
            val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
            val bytes = try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
            return bytes.joinToString("") { "%02x".format(Locale.US, it) }
        }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.isEmpty() || hex.length % 2 != 0) return null
            return runCatching {
                ByteArray(hex.length / 2) { i ->
                    hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            }.getOrNull()
        }

        internal fun hashParentalPin(pin: String): String {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val saltHex = salt.joinToString("") { "%02x".format(Locale.US, it) }
            val derived = pbkdf2Hex(pin, salt)
            return "$PIN_V2_PREFIX$saltHex:$derived"
        }

        internal fun verifyParentalPinHash(pin: String, stored: String): Boolean {
            if (stored.startsWith(PIN_V2_PREFIX)) {
                val parts = stored.removePrefix(PIN_V2_PREFIX).split(':')
                if (parts.size != 2) return false
                val salt = hexToBytes(parts[0]) ?: return false
                val expected = parts[1]
                val actual = pbkdf2Hex(pin, salt)
                return MessageDigest.isEqual(
                    expected.toByteArray(Charsets.UTF_8),
                    actual.toByteArray(Charsets.UTF_8),
                )
            }
            return MessageDigest.isEqual(
                stored.toByteArray(Charsets.UTF_8),
                hashParentalPinLegacyV1(pin).toByteArray(Charsets.UTF_8),
            )
        }
    }
}
