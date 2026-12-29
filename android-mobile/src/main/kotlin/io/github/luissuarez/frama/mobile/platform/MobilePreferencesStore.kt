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

data class MobileUserSettings(
    val cellularQuality: CellularQualityTier = CellularQualityTier.P1080_8M,
    val wifiOnlyDownload: Boolean = true,
    val autoPipOnBackground: Boolean = true,
    val preferChineseSubtitle: Boolean = true,
    val defaultAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val updateChannel: String = "oci",
    val kidsModeEnabled: Boolean = false,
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
            .apply()
        return next
    }

    fun getKidsProfileId(): String? =
        prefs.getString(KEY_KIDS_PROFILE_ID, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setKidsProfileId(profileId: String) {
        prefs.edit().putString(KEY_KIDS_PROFILE_ID, profileId.trim()).apply()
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

    fun takeWatchedRestoreSnapshot(
        profileId: String,
        serverId: String,
        itemId: String,
    ): WatchedRestoreSnapshot? {
        val key = watchedRestoreKey(profileId, serverId, itemId)
        val raw = prefs.getString(key, null) ?: return null
        prefs.edit().remove(key).apply()
        return runCatching {
            val obj = JSONObject(raw)
            WatchedRestoreSnapshot(
                itemId = obj.getString("itemId"),
                previousResumeMs = obj.optLong("resumeMs", 0L).coerceAtLeast(0L),
                previousPlayedPercentage = if (obj.has("pct")) obj.optDouble("pct") else null,
            )
        }.getOrNull()
    }

    private fun recentSearchKey(profileId: String): String = "recent_searches_${profileId.trim()}"

    private fun watchedRestoreKey(profileId: String, serverId: String, itemId: String): String =
        "watched_restore_${profileId.trim()}_${serverId.trim()}_${itemId.trim()}"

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
        private const val MAX_RECENT_SEARCHES = 10
    }
}
