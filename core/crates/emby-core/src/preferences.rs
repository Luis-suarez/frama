use emby_api::{
    apply_github_mirror, is_newer_semver, normalize_sha256_hex, parse_sha256_for_asset,
    select_apk_asset,
};
use emby_store::ProfileSettingsSnapshot;
use url::Url;

use crate::mappers::now_epoch_secs;
use crate::types::{AppPreferences, AppUpdateInfo, CoreError};
use crate::EmbyCore;

pub(crate) const SETTING_BUFFER_PRESET: &str = "default_buffer_preset";
pub(crate) const SETTING_AUTO_PLAY_NEXT: &str = "auto_play_next_episode";
pub(crate) const SETTING_AUTO_SKIP_INTRO: &str = "auto_skip_intro";
pub(crate) const SETTING_SUBTITLE_SCALE: &str = "subtitle_scale";
pub(crate) const SETTING_SUBTITLE_BOTTOM: &str = "subtitle_bottom_padding";
pub(crate) const SETTING_SUBTITLE_STYLE: &str = "subtitle_style_preset";
pub(crate) const SETTING_ENABLE_ASS_LIBASS: &str = "enable_ass_libass";
pub(crate) const SETTING_ENABLE_LOCAL_MEDIA_RELAY: &str = "enable_local_media_relay";
pub(crate) const SETTING_ENABLE_AUTO_FRAME_RATE: &str = "enable_auto_frame_rate";
pub(crate) const SETTING_AUTO_CHECK_UPDATE: &str = "auto_check_update";
pub(crate) const SETTING_UPDATE_SOURCE_URL: &str = "update_source_url";
pub(crate) const SETTING_LAST_AUTO_UPDATE_CHECK_AT: &str = "last_auto_update_check_at";
pub(crate) const SETTING_DISMISSED_UPDATE_VERSION: &str = "dismissed_update_version";
pub(crate) const AUTO_UPDATE_CHECK_COOLDOWN_SECS: i64 = 12 * 3600;
pub(crate) const DEFAULT_OTA_MIRROR_MANIFEST_URL: &str =
    "https://objectstorage.ap-tokyo-1.oraclecloud.com/n/nrbmxewmn63f/b/frama-ota/o/releases/latest.json";
pub(crate) const GITHUB_LATEST_RELEASE_URL: &str =
    "https://api.github.com/repos/Luis-suarez/frama/releases/latest";

pub(crate) const PROFILE_PREFERENCE_KEYS: &[&str] = &[
    SETTING_BUFFER_PRESET,
    SETTING_AUTO_PLAY_NEXT,
    SETTING_AUTO_SKIP_INTRO,
    SETTING_SUBTITLE_SCALE,
    SETTING_SUBTITLE_BOTTOM,
    SETTING_SUBTITLE_STYLE,
    SETTING_ENABLE_ASS_LIBASS,
    SETTING_ENABLE_LOCAL_MEDIA_RELAY,
    SETTING_ENABLE_AUTO_FRAME_RATE,
    SETTING_AUTO_CHECK_UPDATE,
];

pub(crate) fn preferences_from_snapshot(snapshot: &ProfileSettingsSnapshot) -> AppPreferences {
    let raw_preset = snapshot
        .values
        .get(SETTING_BUFFER_PRESET)
        .map(String::as_str);
    let raw_auto_next = snapshot
        .values
        .get(SETTING_AUTO_PLAY_NEXT)
        .map(String::as_str);
    let raw_auto_skip = snapshot
        .values
        .get(SETTING_AUTO_SKIP_INTRO)
        .map(String::as_str);
    let raw_sub_scale = snapshot
        .values
        .get(SETTING_SUBTITLE_SCALE)
        .map(String::as_str);
    let raw_sub_bottom = snapshot
        .values
        .get(SETTING_SUBTITLE_BOTTOM)
        .map(String::as_str);
    let raw_sub_style = snapshot
        .values
        .get(SETTING_SUBTITLE_STYLE)
        .map(String::as_str);
    let raw_enable_ass_libass = snapshot
        .values
        .get(SETTING_ENABLE_ASS_LIBASS)
        .map(String::as_str);
    let raw_enable_local_media_relay = snapshot
        .values
        .get(SETTING_ENABLE_LOCAL_MEDIA_RELAY)
        .map(String::as_str);
    let raw_enable_auto_frame_rate = snapshot
        .values
        .get(SETTING_ENABLE_AUTO_FRAME_RATE)
        .map(String::as_str);
    let raw_auto_check_update = snapshot
        .values
        .get(SETTING_AUTO_CHECK_UPDATE)
        .map(String::as_str);
    AppPreferences {
        default_buffer_preset: normalize_buffer_preset(raw_preset).to_string(),
        auto_play_next_episode: parse_bool_setting(raw_auto_next, true),
        auto_skip_intro: parse_bool_setting(raw_auto_skip, false),
        subtitle_scale: raw_sub_scale
            .and_then(|v| v.trim().parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(1.0)
            .clamp(0.7, 1.8),
        subtitle_bottom_padding: raw_sub_bottom
            .and_then(|v| v.trim().parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(0.07)
            .clamp(0.03, 0.20),
        subtitle_style_preset: normalize_subtitle_style(raw_sub_style).to_string(),
        enable_ass_libass: parse_bool_setting(raw_enable_ass_libass, true),
        enable_local_media_relay: parse_bool_setting(raw_enable_local_media_relay, true),
        enable_auto_frame_rate: parse_bool_setting(raw_enable_auto_frame_rate, false),
        update_source_url: snapshot
            .device_value
            .as_deref()
            .and_then(|s| normalize_update_source_url(s).ok().flatten()),
        auto_check_update: parse_bool_setting(raw_auto_check_update, true),
    }
}

pub(crate) fn normalize_app_preferences(
    prefs: AppPreferences,
) -> Result<AppPreferences, CoreError> {
    let cleaned_update_source = match prefs.update_source_url.as_deref() {
        Some(raw) => normalize_update_source_url(raw)?,
        None => None,
    };
    Ok(AppPreferences {
        default_buffer_preset: normalize_buffer_preset(Some(&prefs.default_buffer_preset))
            .to_string(),
        auto_play_next_episode: prefs.auto_play_next_episode,
        auto_skip_intro: prefs.auto_skip_intro,
        subtitle_scale: if prefs.subtitle_scale.is_finite() {
            prefs.subtitle_scale.clamp(0.7, 1.8)
        } else {
            1.0
        },
        subtitle_bottom_padding: if prefs.subtitle_bottom_padding.is_finite() {
            prefs.subtitle_bottom_padding.clamp(0.03, 0.20)
        } else {
            0.07
        },
        subtitle_style_preset: normalize_subtitle_style(Some(&prefs.subtitle_style_preset))
            .to_string(),
        enable_ass_libass: prefs.enable_ass_libass,
        enable_local_media_relay: prefs.enable_local_media_relay,
        enable_auto_frame_rate: prefs.enable_auto_frame_rate,
        update_source_url: cleaned_update_source,
        auto_check_update: prefs.auto_check_update,
    })
}

impl EmbyCore {
    pub(crate) async fn get_app_preferences_impl(&self) -> Result<AppPreferences, CoreError> {
        let snapshot = self
            .store
            .run(|db| {
                db.read_profile_settings_snapshot(
                    PROFILE_PREFERENCE_KEYS,
                    SETTING_UPDATE_SOURCE_URL,
                )
            })
            .await?;
        Ok(preferences_from_snapshot(&snapshot))
    }

    pub(crate) async fn save_app_preferences_impl(
        &self,
        prefs: AppPreferences,
    ) -> Result<AppPreferences, CoreError> {
        if self.is_kids_readonly_borrow() {
            return normalize_app_preferences(prefs);
        }
        let target_profile_id = self.store.run(|db| db.get_active_profile()).await?.id;
        let normalized = normalize_app_preferences(prefs)?;
        let now = now_epoch_secs();
        let norm_for_store = normalized.clone();
        self.store
            .run(move |db| {
                let auto_next = if norm_for_store.auto_play_next_episode {
                    "true"
                } else {
                    "false"
                };
                let auto_skip = if norm_for_store.auto_skip_intro {
                    "true"
                } else {
                    "false"
                };
                let sub_scale = format!("{:.2}", norm_for_store.subtitle_scale);
                let sub_bottom = format!("{:.2}", norm_for_store.subtitle_bottom_padding);
                let enable_libass = if norm_for_store.enable_ass_libass {
                    "true"
                } else {
                    "false"
                };
                let enable_relay = if norm_for_store.enable_local_media_relay {
                    "true"
                } else {
                    "false"
                };
                let enable_afr = if norm_for_store.enable_auto_frame_rate {
                    "true"
                } else {
                    "false"
                };
                let auto_check_update = if norm_for_store.auto_check_update {
                    "true"
                } else {
                    "false"
                };
                let entries = [
                    (
                        SETTING_BUFFER_PRESET,
                        norm_for_store.default_buffer_preset.as_str(),
                    ),
                    (SETTING_AUTO_PLAY_NEXT, auto_next),
                    (SETTING_AUTO_SKIP_INTRO, auto_skip),
                    (SETTING_SUBTITLE_SCALE, sub_scale.as_str()),
                    (SETTING_SUBTITLE_BOTTOM, sub_bottom.as_str()),
                    (
                        SETTING_SUBTITLE_STYLE,
                        norm_for_store.subtitle_style_preset.as_str(),
                    ),
                    (SETTING_ENABLE_ASS_LIBASS, enable_libass),
                    (SETTING_ENABLE_LOCAL_MEDIA_RELAY, enable_relay),
                    (SETTING_ENABLE_AUTO_FRAME_RATE, enable_afr),
                    (SETTING_AUTO_CHECK_UPDATE, auto_check_update),
                ];
                db.write_profile_settings_in_tx(
                    &target_profile_id,
                    &entries,
                    Some((
                        SETTING_UPDATE_SOURCE_URL,
                        norm_for_store.update_source_url.as_deref().unwrap_or(""),
                    )),
                    now,
                )
            })
            .await?;
        if !normalized.enable_local_media_relay {
            self.media_relay.revoke_all();
        }
        Ok(normalized)
    }

    pub(crate) async fn check_app_update_impl(
        &self,
        current_version: String,
        preferred_abi: String,
        custom_source_url: Option<String>,
    ) -> Result<AppUpdateInfo, CoreError> {
        let persisted = if custom_source_url.is_none() {
            self.store
                .run(|db| db.get_setting(SETTING_UPDATE_SOURCE_URL))
                .await?
        } else {
            None
        };
        let effective_source =
            resolve_effective_update_source(custom_source_url.as_deref(), persisted.as_deref())?;

        if let Some(custom) = effective_source {
            let (manifest_url, mirror_prefix, source_label) =
                resolve_update_route(Some(custom.as_str()))?;
            return self
                .check_app_update_from_url(
                    &current_version,
                    &preferred_abi,
                    &manifest_url,
                    mirror_prefix.as_deref(),
                    source_label,
                )
                .await;
        }

        let primary_url =
            Url::parse(DEFAULT_OTA_MIRROR_MANIFEST_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        let fallback_url =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        self.check_app_update_with_fallback_urls(
            &current_version,
            &preferred_abi,
            &primary_url,
            "官方加速源 (Tokyo)",
            &fallback_url,
            "GitHub Releases",
        )
        .await
    }

    pub(crate) async fn check_app_update_with_fallback_urls(
        &self,
        current_version: &str,
        preferred_abi: &str,
        primary_url: &Url,
        primary_label: &str,
        fallback_url: &Url,
        fallback_label: &str,
    ) -> Result<AppUpdateInfo, CoreError> {
        let primary_res = self
            .check_app_update_from_url(
                current_version,
                preferred_abi,
                primary_url,
                None,
                primary_label,
            )
            .await;

        let primary_usable = match &primary_res {
            Ok(info) if info.latest_version.is_empty() => false,
            Ok(info) if info.has_update => {
                info.apk_download_url.is_some() && info.apk_sha256.is_some()
            }
            Ok(_) => true,
            Err(_) => false,
        };
        if primary_usable {
            return primary_res;
        }

        match self
            .check_app_update_from_url(
                current_version,
                preferred_abi,
                fallback_url,
                None,
                fallback_label,
            )
            .await
        {
            Ok(fallback_info) => Ok(fallback_info),
            Err(fallback_err) => {
                if let Ok(primary_info) = primary_res {
                    if !primary_info.latest_version.is_empty() {
                        return Ok(primary_info);
                    }
                }
                Err(fallback_err)
            }
        }
    }

    pub(crate) async fn check_app_update_auto_impl(
        &self,
        current_version: String,
        preferred_abi: String,
    ) -> Result<Option<AppUpdateInfo>, CoreError> {
        let prefs = self.get_app_preferences_impl().await?;
        if !prefs.auto_check_update {
            return Ok(None);
        }
        let now = now_epoch_secs();
        let last_checked_at = self
            .store
            .run(|db| db.get_setting(SETTING_LAST_AUTO_UPDATE_CHECK_AT))
            .await?
            .and_then(|raw| raw.trim().parse::<i64>().ok())
            .unwrap_or(0);
        if last_checked_at > 0
            && now.saturating_sub(last_checked_at) < AUTO_UPDATE_CHECK_COOLDOWN_SECS
        {
            return Ok(None);
        }

        let info = self
            .check_app_update_impl(current_version, preferred_abi, None)
            .await?;

        let now_str = now.to_string();
        let _ = self
            .store
            .run(move |db| db.set_setting(SETTING_LAST_AUTO_UPDATE_CHECK_AT, &now_str, now))
            .await;

        if info.has_update {
            Ok(Some(info))
        } else {
            Ok(None)
        }
    }

    pub(crate) async fn dismiss_app_update_impl(&self, version: String) -> Result<(), CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let clean = normalize_update_version_key(&version);
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "版本号不能为空".to_string(),
            });
        }
        let now = now_epoch_secs();
        self.store
            .run(move |db| db.set_setting(SETTING_DISMISSED_UPDATE_VERSION, &clean, now))
            .await?;
        Ok(())
    }

    pub(crate) async fn check_app_update_from_url(
        &self,
        current_version: &str,
        preferred_abi: &str,
        release_api_url: &Url,
        mirror_prefix: Option<&str>,
        source_label: &str,
    ) -> Result<AppUpdateInfo, CoreError> {
        let release = self
            .api
            .fetch_latest_github_release(release_api_url)
            .await?;

        let latest = if !release.tag_name.trim().is_empty() {
            release.tag_name.trim().to_string()
        } else {
            release.version.unwrap_or_default().trim().to_string()
        };
        let has_update = !latest.is_empty() && is_newer_semver(current_version, &latest);

        let raw_notes = release.body.or(release.notes);
        let notes_preview = raw_notes
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().take(240).collect::<String>());

        let mut apk_download_url: Option<String> = None;
        let mut apk_sha256: Option<String> =
            release.sha256.as_deref().and_then(normalize_sha256_hex);
        let mut apk_size_bytes: Option<u64> = release.size_bytes.filter(|&sz| sz > 0);

        if has_update {
            if let Some(raw_apk) = release
                .apk_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty() && top_level_apk_matches_flavor(s, preferred_abi))
            {
                let resolved = Url::parse(raw_apk)
                    .or_else(|_| release_api_url.join(raw_apk))
                    .map(|u| u.to_string())
                    .unwrap_or_else(|_| raw_apk.to_string());
                apk_download_url = Some(match mirror_prefix {
                    Some(prefix) => apply_github_mirror(prefix, &resolved),
                    None => resolved,
                });
            } else if let Some(asset) = select_apk_asset(&release.assets, preferred_abi) {
                let raw_dl = asset.browser_download_url.trim().to_string();
                apk_download_url = Some(match mirror_prefix {
                    Some(prefix) => apply_github_mirror(prefix, &raw_dl),
                    None => raw_dl,
                });
                if asset.size > 0 {
                    apk_size_bytes = Some(asset.size);
                }
                if apk_sha256.is_none() {
                    apk_sha256 = asset.sha256.as_deref().and_then(normalize_sha256_hex);
                }
                if apk_sha256.is_none() {
                    if let Some(sums_asset) = release.assets.iter().find(|a| {
                        let lower = a.name.to_ascii_lowercase();
                        lower == "sha256sums.txt" || lower.ends_with(".sha256")
                    }) {
                        let sums_raw = match mirror_prefix {
                            Some(prefix) => {
                                apply_github_mirror(prefix, sums_asset.browser_download_url.trim())
                            }
                            None => sums_asset.browser_download_url.trim().to_string(),
                        };
                        let sums_url = Url::parse(&sums_raw).map_err(|e| CoreError::Network {
                            detail: format!("SHA256SUMS 地址无效：{e}"),
                        })?;
                        let sums_text =
                            self.api.fetch_text_resource(&sums_url).await.map_err(|e| {
                                CoreError::Network {
                                    detail: format!(
                                        "无法拉取 SHA256SUMS 校验清单，已中止升级检查：{e}"
                                    ),
                                }
                            })?;
                        apk_sha256 = parse_sha256_for_asset(&sums_text, &asset.name);
                    }
                }
            }
        }

        let release_url = if !release.html_url.trim().is_empty() {
            release.html_url.trim().to_string()
        } else {
            release_api_url.to_string()
        };

        let dismissed_version = self
            .store
            .run(|db| db.get_setting(SETTING_DISMISSED_UPDATE_VERSION))
            .await
            .ok()
            .flatten();
        let is_dismissed = has_update
            && dismissed_version
                .as_deref()
                .map(|d| {
                    let norm_d = normalize_update_version_key(d);
                    !norm_d.is_empty() && norm_d == normalize_update_version_key(&latest)
                })
                .unwrap_or(false);

        Ok(AppUpdateInfo {
            current_version: current_version.trim().to_string(),
            latest_version: latest,
            has_update,
            release_url,
            apk_download_url,
            apk_sha256,
            apk_size_bytes,
            notes_preview,
            source_label: source_label.to_string(),
            is_dismissed,
        })
    }
}

pub(crate) fn normalize_update_version_key(raw: &str) -> String {
    raw.trim()
        .trim_start_matches(['v', 'V'])
        .trim()
        .to_ascii_lowercase()
}

pub(crate) fn normalize_update_source_url(raw: &str) -> Result<Option<String>, CoreError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let parsed = Url::parse(trimmed).map_err(|e| CoreError::InvalidInput {
        detail: format!("更新源地址无效：{e}"),
    })?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err(CoreError::InvalidInput {
            detail: "更新源地址仅支持 http:// 或 https://".to_string(),
        });
    }
    Ok(Some(parsed.to_string()))
}

pub(crate) fn resolve_effective_update_source(
    custom_source_url: Option<&str>,
    persisted_source_url: Option<&str>,
) -> Result<Option<String>, CoreError> {
    match custom_source_url {
        Some(raw) if raw.trim().is_empty() => Ok(None),
        Some(raw) => normalize_update_source_url(raw),
        None => {
            Ok(persisted_source_url.and_then(|s| normalize_update_source_url(s).ok().flatten()))
        }
    }
}

pub(crate) fn resolve_update_route(
    configured: Option<&str>,
) -> Result<(Url, Option<String>, &'static str), CoreError> {
    let Some(raw) = configured.map(str::trim).filter(|s| !s.is_empty()) else {
        let official =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        return Ok((official, None, "GitHub Releases"));
    };

    let parsed = Url::parse(raw).map_err(|e| CoreError::InvalidInput {
        detail: format!("更新源地址无效：{e}"),
    })?;
    let host_lower = parsed.host_str().unwrap_or_default().to_ascii_lowercase();
    let path_lower = parsed.path().to_ascii_lowercase();
    let is_official_github = (host_lower == "api.github.com"
        && path_lower.starts_with("/repos/luis-suarez/frama/releases"))
        || (host_lower == "github.com" && path_lower.starts_with("/luis-suarez/frama/releases"));
    if is_official_github {
        return Ok((parsed, None, "GitHub Releases"));
    }
    let is_direct_manifest = path_lower.ends_with(".json")
        || path_lower.contains("/releases/latest")
        || path_lower.contains("/update");

    if is_direct_manifest {
        Ok((parsed, None, "局域网 / 自定义源"))
    } else {
        let prefix = raw.trim_end_matches('/').to_string();
        let official =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        Ok((official, Some(prefix), "GitHub 镜像加速"))
    }
}

pub(crate) fn parse_bool_setting(raw: Option<&str>, default_val: bool) -> bool {
    match raw.map(|s| s.trim().to_ascii_lowercase()) {
        Some(v) if matches!(v.as_str(), "true" | "1" | "yes") => true,
        Some(v) if matches!(v.as_str(), "false" | "0" | "no") => false,
        _ => default_val,
    }
}

pub(crate) fn normalize_subtitle_style(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).unwrap_or("outline") {
        "shadow_box" => "shadow_box",
        "yellow_outline" => "yellow_outline",
        _ => "outline",
    }
}

pub(crate) fn top_level_apk_matches_flavor(raw_apk_url: &str, preferred_abi: &str) -> bool {
    let pref_lower = preferred_abi.trim().to_ascii_lowercase();
    let flavor_prefix = pref_lower.split_once(':').map(|(f, _)| f);
    let basename = Url::parse(raw_apk_url)
        .ok()
        .and_then(|u| {
            u.path_segments()
                .and_then(|mut s| s.next_back().map(str::to_string))
        })
        .unwrap_or_else(|| {
            raw_apk_url
                .split(['?', '#'])
                .next()
                .unwrap_or(raw_apk_url)
                .rsplit('/')
                .next()
                .unwrap_or(raw_apk_url)
                .to_string()
        })
        .to_ascii_lowercase();
    let is_mobile_asset = basename.starts_with("frama-mobile-")
        || basename.starts_with("android-mobile-")
        || basename.contains("-mobile-");
    let is_tv_asset = basename.starts_with("frama-tv-")
        || basename.starts_with("android-tv-")
        || basename.contains("-tv-")
        || (!is_mobile_asset && basename.ends_with(".apk"));
    match flavor_prefix {
        Some("mobile") => is_mobile_asset,
        Some("tv") | None => !is_mobile_asset && is_tv_asset,
        Some(other) => basename.contains(&format!("-{other}-")),
    }
}

pub(crate) fn normalize_buffer_preset(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).unwrap_or("standard") {
        "high_bitrate" => "high_bitrate",
        "fast_start" => "fast_start",
        _ => "standard",
    }
}

#[cfg(test)]
mod tests {
    use super::top_level_apk_matches_flavor;

    #[test]
    fn top_level_apk_url_strictly_enforces_mobile_and_tv_flavor_isolation() {
        assert!(top_level_apk_matches_flavor(
            "https://example.invalid/frama-mobile-v1.0.0-arm64-v8a.apk",
            "mobile:arm64-v8a"
        ));
        assert!(!top_level_apk_matches_flavor(
            "https://mobile-mirror.example.invalid/releases/frama-tv-v1.0.0-arm64-v8a.apk",
            "mobile:arm64-v8a"
        ));
        assert!(top_level_apk_matches_flavor(
            "https://mobile-mirror.example.invalid/releases/frama-tv-v1.0.0-arm64-v8a.apk",
            "arm64-v8a"
        ));
        assert!(!top_level_apk_matches_flavor(
            "https://example.invalid/frama-mobile-v1.0.0-arm64-v8a.apk",
            "arm64-v8a"
        ));
    }
}
