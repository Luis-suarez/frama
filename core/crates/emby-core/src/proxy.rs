use emby_api::{client::normalize_base_url, normalize_http_proxy_url, EmbyClient};
use emby_store::ServerRecord;

use crate::backends;
use crate::mappers::now_epoch_secs;
use crate::routing::{expected_remote_server_id, server_identity_matches};
use crate::types::{CoreError, EndpointProbeResult, ServerKind, ServerProfile};
use crate::EmbyCore;

/// Normalize an optional Phase-1 HTTP proxy URL input (`None` / blank -> `None`).
pub(crate) fn normalize_optional_proxy_input(
    raw: Option<&str>,
) -> Result<Option<String>, CoreError> {
    let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    Ok(Some(normalize_http_proxy_url(trimmed)?))
}

impl EmbyCore {
    pub(crate) fn api_for_server(&self, server: &ServerRecord) -> Result<EmbyClient, CoreError> {
        Ok(self.api.for_proxy(server.proxy_url.as_deref())?)
    }

    pub(crate) fn api_for_optional_proxy(
        &self,
        proxy_url: Option<&str>,
    ) -> Result<EmbyClient, CoreError> {
        let normalized = normalize_optional_proxy_input(proxy_url)?;
        Ok(self.api.for_proxy(normalized.as_deref())?)
    }

    /// Update (or clear when `None`/blank) the dedicated HTTP proxy for `server_id` strictly within
    /// the currently active profile, then revoke ONLY that server's active relay handles and cached
    /// item details so stale connections never outlive the proxy change (P2-4).
    pub(crate) async fn update_server_proxy_impl(
        &self,
        server_id: String,
        proxy_url: Option<String>,
    ) -> Result<ServerProfile, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let clean_sid = server_id.trim();
        if clean_sid.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "server_id 不能为空".to_string(),
            });
        }
        let normalized_proxy = normalize_optional_proxy_input(proxy_url.as_deref())?;
        let sid_owned = clean_sid.to_string();
        let proxy_for_store = normalized_proxy.clone();
        let now = now_epoch_secs();
        let updated = self
            .store
            .run(move |db| {
                let active_profile_id = db.get_active_profile()?.id;
                db.update_server_proxy_in_profile(
                    &active_profile_id,
                    &sid_owned,
                    proxy_for_store.as_deref(),
                    now,
                )
            })
            .await?;

        self.media_relay.revoke_server(&updated.id);
        if let Ok(mut cache) = self.recent_item_details.lock() {
            cache.retain(|(sid, _), _| sid != &updated.id);
        }
        Ok(ServerProfile::from(updated))
    }

    /// Probe connectivity to `server_id`'s active URL using the candidate `proxy_url` (or direct
    /// when `None`/blank) WITHOUT mutating persisted server configuration (P1-3).
    /// Fails closed when the candidate proxy is unreachable (never silently falls back to direct).
    pub(crate) async fn test_server_proxy_impl(
        &self,
        server_id: String,
        proxy_url: Option<String>,
    ) -> Result<EndpointProbeResult, CoreError> {
        let clean_sid = server_id.trim();
        if clean_sid.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "server_id 不能为空".to_string(),
            });
        }
        let normalized_proxy = normalize_optional_proxy_input(proxy_url.as_deref())?;
        let sid_owned = clean_sid.to_string();
        let server = self
            .store
            .run(move |db| {
                let pid = db.get_active_profile()?.id;
                db.get_server_by_id_in_profile(&pid, &sid_owned)
            })
            .await?
            .ok_or_else(|| CoreError::InvalidInput {
                detail: format!("server not found in active profile: {clean_sid}"),
            })?;

        let kind = ServerKind::from_storage_key(&server.server_type);
        let base_url = normalize_base_url(&server.base_url)?;
        let probe_api = self.api.for_proxy(normalized_proxy.as_deref())?;
        let expected_id = expected_remote_server_id(&server.id, kind);
        let label = normalized_proxy
            .as_deref()
            .map(|p| format!("HTTP 代理 {p}"))
            .unwrap_or_else(|| "直连".to_string());

        match backends::probe_unauthenticated_endpoint(&probe_api, kind, &base_url).await {
            Ok((info, rtt_ms)) => {
                let matched = server_identity_matches(kind, &expected_id, &info.id);
                Ok(EndpointProbeResult {
                    label,
                    base_url: server.base_url,
                    reachable: matched,
                    latency_ms: Some(rtt_ms),
                    server_id_matched: matched,
                    error_detail: if matched {
                        None
                    } else {
                        Some("目标服务器身份不匹配".to_string())
                    },
                })
            }
            Err(err) => Ok(EndpointProbeResult {
                label,
                base_url: server.base_url,
                reachable: false,
                latency_ms: None,
                server_id_matched: false,
                error_detail: Some(err.to_string()),
            }),
        }
    }
}
