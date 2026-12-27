use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use emby_api::client::normalize_base_url;
use emby_store::EndpointMergeCandidate;
use pbkdf2::pbkdf2_hmac;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use url::Url;

use crate::mappers::now_epoch_secs;
use crate::routing::{
    normalize_app_preferences, preferences_from_snapshot, PROFILE_PREFERENCE_KEYS,
    SETTING_AUTO_CHECK_UPDATE, SETTING_AUTO_PLAY_NEXT, SETTING_AUTO_SKIP_INTRO,
    SETTING_BUFFER_PRESET, SETTING_ENABLE_ASS_LIBASS, SETTING_ENABLE_AUTO_FRAME_RATE,
    SETTING_ENABLE_LOCAL_MEDIA_RELAY, SETTING_SUBTITLE_BOTTOM, SETTING_SUBTITLE_SCALE,
    SETTING_SUBTITLE_STYLE, SETTING_UPDATE_SOURCE_URL,
};
use crate::types::{
    AppPreferences, AppleConfigImportReport, ConfigImportReport, CoreError, ImportedServerHint,
    ServerKind,
};
use crate::EmbyCore;

const CONFIG_PAYLOAD_PREFIX: &str = "FRAMA-CFG-V1:";
const CONFIG_ENVELOPE_VERSION: u32 = 1;
const CONFIG_KDF_ID: &str = "pbkdf2-hmac-sha256";
const CONFIG_CIPHER_ID: &str = "xchacha20poly1305";
const CONFIG_KDF_ITERATIONS: u32 = 100_000;
const CONFIG_AAD: &[u8] = b"frama-config-transfer-v1";
const MIN_PASSPHRASE_CHARS: usize = 6;
const SENSITIVE_QUERY_KEYS: &[&str] = &[
    "api_key",
    "access_token",
    "x-emby-token",
    "x-plex-token",
    "authx",
    "token",
    "password",
    "pw",
    "secret",
    "sig",
    "signature",
    "key",
];

#[derive(Debug, Serialize, Deserialize)]
struct EncryptedConfigEnvelope {
    v: u32,
    kdf: String,
    iter: u32,
    cipher: String,
    salt_b64: String,
    nonce_b64: String,
    ciphertext_b64: String,
}

/// Strict allowlisted pure-configuration snapshot for LAN/cross-device migration.
/// Intentionally omits all tokens, passwords, signing secrets, device IDs, and offline queues.
#[derive(Debug, Clone, Serialize, Deserialize)]
struct PureConfigSnapshot {
    schema_version: u32,
    exported_at: i64,
    profile_name: String,
    preferences: PurePreferencesPayload,
    servers: Vec<PureServerBookmark>,
}

fn default_enable_ass_libass() -> bool {
    true
}

fn default_enable_local_media_relay() -> bool {
    true
}

fn default_auto_check_update() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PurePreferencesPayload {
    default_buffer_preset: String,
    auto_play_next_episode: bool,
    auto_skip_intro: bool,
    subtitle_scale: f32,
    subtitle_bottom_padding: f32,
    subtitle_style_preset: String,
    #[serde(default = "default_enable_ass_libass")]
    enable_ass_libass: bool,
    #[serde(default = "default_enable_local_media_relay")]
    enable_local_media_relay: bool,
    #[serde(default)]
    enable_auto_frame_rate: bool,
    #[serde(default = "default_auto_check_update")]
    auto_check_update: bool,
    update_source_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PureServerBookmark {
    server_kind: String,
    name: String,
    base_url: String,
    username: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    proxy_url: Option<String>,
    endpoints: Vec<PureEndpointBookmark>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PureEndpointBookmark {
    label: String,
    base_url: String,
}

fn validate_passphrase(passphrase: &str) -> Result<&str, CoreError> {
    let trimmed = passphrase.trim();
    if trimmed.chars().count() < MIN_PASSPHRASE_CHARS {
        return Err(CoreError::InvalidInput {
            detail: format!("迁移口令至少需要 {MIN_PASSPHRASE_CHARS} 位字符"),
        });
    }
    Ok(trimmed)
}

/// Sanitize a server/route URL for pure-config transfer: strips query/fragment and
/// strictly rejects embedded URL credentials (`user:pass@host`).
fn sanitize_transfer_server_url(raw: &str) -> Result<String, CoreError> {
    let mut parsed = normalize_base_url(raw)?;
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(CoreError::InvalidInput {
            detail: "纯配置迁移拒绝包含 URL 用户名/密码凭据的地址".to_string(),
        });
    }
    parsed.set_query(None);
    parsed.set_fragment(None);
    Ok(parsed.to_string())
}

/// Sanitize optional `update_source_url`: reject embedded userinfo and any sensitive query keys.
fn sanitize_transfer_update_source(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    let mut parsed = Url::parse(trimmed).ok()?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return None;
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return None;
    }
    if parsed.query_pairs().any(|(k, _)| {
        let lower = k.to_ascii_lowercase();
        SENSITIVE_QUERY_KEYS.iter().any(|s| *s == lower)
    }) {
        return None;
    }
    parsed.set_fragment(None);
    Some(parsed.to_string())
}

#[cfg(test)]
pub(crate) fn inspect_decrypted_snapshot_json(
    payload: &str,
    passphrase: &str,
) -> Result<String, CoreError> {
    let snap = open_snapshot(payload, passphrase)?;
    serde_json::to_string(&snap).map_err(|e| CoreError::InvalidInput {
        detail: e.to_string(),
    })
}

#[cfg(test)]
pub(crate) fn seal_raw_snapshot_json_for_test(
    raw_json: &str,
    passphrase: &str,
) -> Result<String, CoreError> {
    let snap: PureConfigSnapshot =
        serde_json::from_str(raw_json).map_err(|e| CoreError::InvalidInput {
            detail: e.to_string(),
        })?;
    seal_snapshot(&snap, passphrase)
}

fn derive_key(passphrase: &str, salt: &[u8], iterations: u32) -> [u8; 32] {
    let mut key = [0u8; 32];
    pbkdf2_hmac::<Sha256>(passphrase.as_bytes(), salt, iterations, &mut key);
    key
}

fn seal_snapshot(snapshot: &PureConfigSnapshot, passphrase: &str) -> Result<String, CoreError> {
    let clean_pass = validate_passphrase(passphrase)?;
    let plaintext = serde_json::to_vec(snapshot).map_err(|e| CoreError::InvalidInput {
        detail: format!("配置序列化失败：{e}"),
    })?;

    let mut salt = [0u8; 16];
    let mut nonce_bytes = [0u8; 24];
    OsRng.fill_bytes(&mut salt);
    OsRng.fill_bytes(&mut nonce_bytes);

    let key = derive_key(clean_pass, &salt, CONFIG_KDF_ITERATIONS);
    let cipher = XChaCha20Poly1305::new((&key).into());
    let ciphertext = cipher
        .encrypt(
            XNonce::from_slice(&nonce_bytes),
            Payload {
                msg: &plaintext,
                aad: CONFIG_AAD,
            },
        )
        .map_err(|_| CoreError::InvalidInput {
            detail: "配置加密失败".to_string(),
        })?;

    let envelope = EncryptedConfigEnvelope {
        v: CONFIG_ENVELOPE_VERSION,
        kdf: CONFIG_KDF_ID.to_string(),
        iter: CONFIG_KDF_ITERATIONS,
        cipher: CONFIG_CIPHER_ID.to_string(),
        salt_b64: URL_SAFE_NO_PAD.encode(salt),
        nonce_b64: URL_SAFE_NO_PAD.encode(nonce_bytes),
        ciphertext_b64: URL_SAFE_NO_PAD.encode(ciphertext),
    };
    let envelope_json = serde_json::to_vec(&envelope).map_err(|e| CoreError::InvalidInput {
        detail: format!("加密信封序列化失败：{e}"),
    })?;
    Ok(format!(
        "{CONFIG_PAYLOAD_PREFIX}{}",
        URL_SAFE_NO_PAD.encode(envelope_json)
    ))
}

fn open_snapshot(payload: &str, passphrase: &str) -> Result<PureConfigSnapshot, CoreError> {
    let clean_pass = validate_passphrase(passphrase)?;
    let trimmed = payload.trim();
    let encoded =
        trimmed
            .strip_prefix(CONFIG_PAYLOAD_PREFIX)
            .ok_or_else(|| CoreError::InvalidInput {
                detail: "配置包格式无效（缺少 FRAMA-CFG-V1 前缀）".to_string(),
            })?;
    let envelope_bytes = URL_SAFE_NO_PAD
        .decode(encoded)
        .map_err(|_| CoreError::InvalidInput {
            detail: "配置包 Base64 解码失败".to_string(),
        })?;
    let envelope: EncryptedConfigEnvelope =
        serde_json::from_slice(&envelope_bytes).map_err(|_| CoreError::InvalidInput {
            detail: "配置包信封结构损坏".to_string(),
        })?;

    if envelope.v != CONFIG_ENVELOPE_VERSION
        || envelope.kdf != CONFIG_KDF_ID
        || envelope.cipher != CONFIG_CIPHER_ID
        || !(10_000..=1_000_000).contains(&envelope.iter)
    {
        return Err(CoreError::InvalidInput {
            detail: "不支持的配置包加密版本或参数".to_string(),
        });
    }

    let salt = URL_SAFE_NO_PAD
        .decode(&envelope.salt_b64)
        .map_err(|_| CoreError::InvalidInput {
            detail: "配置包盐值损坏".to_string(),
        })?;
    let nonce_bytes =
        URL_SAFE_NO_PAD
            .decode(&envelope.nonce_b64)
            .map_err(|_| CoreError::InvalidInput {
                detail: "配置包随机数损坏".to_string(),
            })?;
    let ciphertext = URL_SAFE_NO_PAD
        .decode(&envelope.ciphertext_b64)
        .map_err(|_| CoreError::InvalidInput {
            detail: "配置包密文损坏".to_string(),
        })?;
    if salt.len() != 16 || nonce_bytes.len() != 24 {
        return Err(CoreError::InvalidInput {
            detail: "配置包加密头长度非法".to_string(),
        });
    }

    let key = derive_key(clean_pass, &salt, envelope.iter);
    let cipher = XChaCha20Poly1305::new((&key).into());
    let plaintext = cipher
        .decrypt(
            XNonce::from_slice(&nonce_bytes),
            Payload {
                msg: &ciphertext,
                aad: CONFIG_AAD,
            },
        )
        .map_err(|_| CoreError::InvalidInput {
            detail: "配置包解密失败：口令错误或数据已被篡改".to_string(),
        })?;

    let snapshot: PureConfigSnapshot =
        serde_json::from_slice(&plaintext).map_err(|_| CoreError::InvalidInput {
            detail: "配置包明文结构无效".to_string(),
        })?;
    if snapshot.schema_version != CONFIG_ENVELOPE_VERSION {
        return Err(CoreError::InvalidInput {
            detail: "不支持的配置快照版本".to_string(),
        });
    }
    Ok(snapshot)
}

impl EmbyCore {
    /// Export an authenticated, passphrase-encrypted pure configuration bundle from a single
    /// consistent SQLite read transaction for the active profile (zero cross-profile tearing).
    /// Explicitly excludes access tokens, passwords, signing secrets, and device identifiers.
    pub(crate) async fn export_encrypted_config_impl(
        &self,
        passphrase: String,
    ) -> Result<String, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let store_snap = self
            .store
            .run(|db| {
                db.export_profile_transfer_snapshot(
                    PROFILE_PREFERENCE_KEYS,
                    SETTING_UPDATE_SOURCE_URL,
                )
            })
            .await?;
        let prefs = preferences_from_snapshot(&store_snap.settings);

        let mut bookmarks = Vec::with_capacity(store_snap.servers.len());
        for (srv, endpoints) in store_snap.servers {
            let Ok(clean_primary) = sanitize_transfer_server_url(&srv.base_url) else {
                continue;
            };
            let routes = endpoints
                .into_iter()
                .filter_map(|ep| {
                    let clean_url = sanitize_transfer_server_url(&ep.base_url).ok()?;
                    Some(PureEndpointBookmark {
                        label: ep.label,
                        base_url: clean_url,
                    })
                })
                .collect();
            let clean_proxy = srv
                .proxy_url
                .as_deref()
                .and_then(|p| emby_api::normalize_http_proxy_url(p).ok());
            bookmarks.push(PureServerBookmark {
                server_kind: srv.server_type,
                name: srv.name,
                base_url: clean_primary,
                username: srv.username,
                proxy_url: clean_proxy,
                endpoints: routes,
            });
        }

        let snapshot = PureConfigSnapshot {
            schema_version: CONFIG_ENVELOPE_VERSION,
            exported_at: now_epoch_secs(),
            profile_name: store_snap.profile.name,
            preferences: PurePreferencesPayload {
                default_buffer_preset: prefs.default_buffer_preset,
                auto_play_next_episode: prefs.auto_play_next_episode,
                auto_skip_intro: prefs.auto_skip_intro,
                subtitle_scale: prefs.subtitle_scale,
                subtitle_bottom_padding: prefs.subtitle_bottom_padding,
                subtitle_style_preset: prefs.subtitle_style_preset,
                enable_ass_libass: prefs.enable_ass_libass,
                enable_local_media_relay: prefs.enable_local_media_relay,
                enable_auto_frame_rate: prefs.enable_auto_frame_rate,
                auto_check_update: prefs.auto_check_update,
                update_source_url: sanitize_transfer_update_source(
                    prefs.update_source_url.as_deref(),
                ),
            },
            servers: bookmarks,
        };
        seal_snapshot(&snapshot, &passphrase)
    }

    /// Decrypt and apply a pure configuration bundle to the active profile within one atomic
    /// SQLite write transaction:
    /// - Captures a single consistent snapshot of the target profile and its servers.
    /// - Verifies the target profile is still active inside the write transaction before committing.
    /// - Applies playback & subtitle preferences atomically without overwriting existing `update_source_url`.
    /// - Strictly parses backend kind and merges extra route URLs ONLY on an unambiguous
    ///   `(server_kind, clean_base_url, non-empty username)` single match without touching tokens.
    pub(crate) async fn import_encrypted_config_impl(
        &self,
        payload: String,
        passphrase: String,
    ) -> Result<ConfigImportReport, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let (report, _) = self
            .import_encrypted_config_with_proxy_policy(payload, passphrase, false)
            .await?;
        Ok(report)
    }

    pub(crate) async fn import_encrypted_config_for_apple_impl(
        &self,
        payload: String,
        passphrase: String,
    ) -> Result<AppleConfigImportReport, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let (report, stripped_tv_proxy_count) = self
            .import_encrypted_config_with_proxy_policy(payload, passphrase, true)
            .await?;
        Ok(AppleConfigImportReport {
            source_profile_name: report.source_profile_name,
            preferences_applied: report.preferences_applied,
            merged_route_count: report.merged_route_count,
            stripped_tv_proxy_count,
            pending_servers: report.pending_servers,
        })
    }

    async fn import_encrypted_config_with_proxy_policy(
        &self,
        payload: String,
        passphrase: String,
        strip_tv_proxies: bool,
    ) -> Result<(ConfigImportReport, u32), CoreError> {
        // Capture target profile BEFORE PBKDF2 key derivation/decryption so switching profiles
        // during decryption cannot silently redirect import into the newly active profile (P1-04).
        let target_profile_id = self.store.run(|db| db.get_active_profile()).await?.id;
        let snapshot = open_snapshot(&payload, &passphrase)?;
        let pid_for_snap = target_profile_id.clone();
        let target_snap = self
            .store
            .run(move |db| {
                db.export_profile_transfer_snapshot_for_profile(
                    &pid_for_snap,
                    PROFILE_PREFERENCE_KEYS,
                    SETTING_UPDATE_SOURCE_URL,
                )
            })
            .await?;

        let normalized_prefs = normalize_app_preferences(AppPreferences {
            default_buffer_preset: snapshot.preferences.default_buffer_preset,
            auto_play_next_episode: snapshot.preferences.auto_play_next_episode,
            auto_skip_intro: snapshot.preferences.auto_skip_intro,
            subtitle_scale: snapshot.preferences.subtitle_scale,
            subtitle_bottom_padding: snapshot.preferences.subtitle_bottom_padding,
            subtitle_style_preset: snapshot.preferences.subtitle_style_preset,
            enable_ass_libass: snapshot.preferences.enable_ass_libass,
            enable_local_media_relay: snapshot.preferences.enable_local_media_relay,
            enable_auto_frame_rate: snapshot.preferences.enable_auto_frame_rate,
            auto_check_update: snapshot.preferences.auto_check_update,
            update_source_url: None,
        })?;
        let fallback_update_source =
            sanitize_transfer_update_source(snapshot.preferences.update_source_url.as_deref());

        let mut endpoint_merges: Vec<EndpointMergeCandidate> = Vec::new();
        let mut proxy_merges: Vec<(String, String)> = Vec::new();
        let mut pending_servers = Vec::new();
        let mut stripped_tv_proxy_count: u32 = 0;

        for bm in snapshot.servers {
            let Some(kind) = ServerKind::try_from_storage_key(&bm.server_kind) else {
                // Unknown backend kind must not silently collapse to Emby.
                continue;
            };
            let Ok(norm_primary_str) = sanitize_transfer_server_url(&bm.base_url) else {
                continue;
            };
            // Strict proxy validation on import: reject invalid proxy URLs outright instead of
            // silently dropping them to direct networking.
            let validated_bm_proxy =
                crate::proxy::normalize_optional_proxy_input(bm.proxy_url.as_deref())?;
            let clean_bm_proxy = if strip_tv_proxies {
                if validated_bm_proxy.is_some() {
                    stripped_tv_proxy_count = stripped_tv_proxy_count.saturating_add(1);
                }
                None
            } else {
                validated_bm_proxy
            };

            let clean_username = bm.username.trim();
            let matching_servers: Vec<_> = if clean_username.is_empty() {
                Vec::new()
            } else {
                target_snap
                    .servers
                    .iter()
                    .filter(|(srv, _)| {
                        if ServerKind::from_storage_key(&srv.server_type) != kind {
                            return false;
                        }
                        let srv_norm = sanitize_transfer_server_url(&srv.base_url)
                            .unwrap_or_else(|_| srv.base_url.clone());
                        srv_norm == norm_primary_str
                            && srv.username.trim().eq_ignore_ascii_case(clean_username)
                    })
                    .collect()
            };

            if matching_servers.len() == 1 {
                let (existing, current_routes) = matching_servers[0];
                if let Some(import_proxy) = clean_bm_proxy {
                    // Non-destructive: only queue proxy fill when the local server is currently direct.
                    if existing.proxy_url.is_none()
                        && !proxy_merges.iter().any(|(sid, _)| sid == &existing.id)
                    {
                        proxy_merges.push((existing.id.clone(), import_proxy));
                    }
                }
                for ep in &bm.endpoints {
                    let Ok(ep_str) = sanitize_transfer_server_url(&ep.base_url) else {
                        continue;
                    };
                    if !current_routes.iter().any(|r| r.base_url == ep_str)
                        && !endpoint_merges
                            .iter()
                            .any(|m| m.server_id == existing.id && m.base_url == ep_str)
                    {
                        let host_fallback = Url::parse(&ep_str)
                            .ok()
                            .and_then(|u| u.host_str().map(str::to_string))
                            .unwrap_or_else(|| "导入线路".to_string());
                        let label = if ep.label.trim().is_empty() {
                            host_fallback
                        } else {
                            ep.label.trim().to_string()
                        };
                        endpoint_merges.push(EndpointMergeCandidate {
                            server_id: existing.id.clone(),
                            label,
                            base_url: ep_str,
                        });
                    }
                }
            } else {
                let mut valid_endpoints = Vec::new();
                for ep in &bm.endpoints {
                    if let Ok(s) = sanitize_transfer_server_url(&ep.base_url) {
                        if !valid_endpoints.contains(&s) {
                            valid_endpoints.push(s);
                        }
                    }
                }
                if !valid_endpoints.contains(&norm_primary_str) {
                    valid_endpoints.insert(0, norm_primary_str.clone());
                }
                pending_servers.push(ImportedServerHint {
                    server_kind: kind,
                    name: bm.name,
                    base_url: norm_primary_str,
                    username: clean_username.to_string(),
                    proxy_url: clean_bm_proxy,
                    endpoint_urls: valid_endpoints,
                });
            }
        }

        let now = now_epoch_secs();
        let enable_relay_after = normalized_prefs.enable_local_media_relay;
        let merged_route_count = self
            .store
            .run(move |db| {
                let auto_next = if normalized_prefs.auto_play_next_episode {
                    "true"
                } else {
                    "false"
                };
                let auto_skip = if normalized_prefs.auto_skip_intro {
                    "true"
                } else {
                    "false"
                };
                let sub_scale = format!("{:.2}", normalized_prefs.subtitle_scale);
                let sub_bottom = format!("{:.2}", normalized_prefs.subtitle_bottom_padding);
                let enable_libass = if normalized_prefs.enable_ass_libass {
                    "true"
                } else {
                    "false"
                };
                let enable_relay = if normalized_prefs.enable_local_media_relay {
                    "true"
                } else {
                    "false"
                };
                let enable_afr = if normalized_prefs.enable_auto_frame_rate {
                    "true"
                } else {
                    "false"
                };
                let auto_check_update = if normalized_prefs.auto_check_update {
                    "true"
                } else {
                    "false"
                };
                let pref_entries = [
                    (
                        SETTING_BUFFER_PRESET,
                        normalized_prefs.default_buffer_preset.as_str(),
                    ),
                    (SETTING_AUTO_PLAY_NEXT, auto_next),
                    (SETTING_AUTO_SKIP_INTRO, auto_skip),
                    (SETTING_SUBTITLE_SCALE, sub_scale.as_str()),
                    (SETTING_SUBTITLE_BOTTOM, sub_bottom.as_str()),
                    (
                        SETTING_SUBTITLE_STYLE,
                        normalized_prefs.subtitle_style_preset.as_str(),
                    ),
                    (SETTING_ENABLE_ASS_LIBASS, enable_libass),
                    (SETTING_ENABLE_LOCAL_MEDIA_RELAY, enable_relay),
                    (SETTING_ENABLE_AUTO_FRAME_RATE, enable_afr),
                    (SETTING_AUTO_CHECK_UPDATE, auto_check_update),
                ];

                db.import_profile_transfer_in_tx(
                    &target_profile_id,
                    &pref_entries,
                    SETTING_UPDATE_SOURCE_URL,
                    fallback_update_source.as_deref(),
                    &endpoint_merges,
                    &proxy_merges,
                    now,
                )
            })
            .await?;
        if !enable_relay_after {
            self.media_relay.revoke_all();
        }

        Ok((
            ConfigImportReport {
                source_profile_name: snapshot.profile_name,
                preferences_applied: true,
                merged_route_count,
                pending_servers,
            },
            stripped_tv_proxy_count,
        ))
    }
}
