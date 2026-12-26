use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use axum::{
    extract::{Form, Path, State},
    http::StatusCode,
    response::Html,
    routing::get,
    Router,
};
use rand::RngCore;
use serde::Deserialize;
use thiserror::Error;
use tokio::net::TcpListener;
use tokio::sync::oneshot;

const DEFAULT_TTL_SECS: u64 = 300;
const PAIR_FORM_TEMPLATE: &str = include_str!("../templates/pair.html");

fn escape_html(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(ch),
        }
    }
    out
}

fn render_status_page(title: &str, message: &str, accent_hex: &str, show_back: bool) -> String {
    let safe_title = escape_html(title);
    let safe_msg = escape_html(message);
    let back_block = if show_back {
        r#"<button class="btn" type="button" onclick="history.back()">返回修改</button>"#
    } else {
        ""
    };
    format!(
        r#"<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<meta name="color-scheme" content="dark" />
<title>Frama 帧影 · {safe_title}</title>
<style>
*{{box-sizing:border-box;}}
body{{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:24px;background:#070709;color:#F4F4F8;font-family:-apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif;}}
.card{{width:100%;max-width:400px;background:#111116;border:1px solid rgba(255,255,255,0.12);border-radius:18px;padding:26px 22px;text-align:center;}}
.dot{{width:12px;height:12px;border-radius:50%;background:{accent_hex};margin:0 auto 14px;}}
h1{{margin:0 0 10px;font-size:19px;line-height:1.3;}}
p{{margin:0;color:#A1A1B0;font-size:14px;line-height:1.6;}}
.btn{{margin-top:20px;width:100%;padding:12px 16px;border:none;border-radius:999px;background:#FFFFFF;color:#08080A;font-size:15px;font-weight:700;cursor:pointer;}}
</style>
</head>
<body>
<div class="card">
  <div class="dot"></div>
  <h1>{safe_title}</h1>
  <p>{safe_msg}</p>
  {back_block}
</div>
</body>
</html>"#
    )
}

#[derive(Debug, Error)]
pub enum PairingError {
    #[error("failed to bind local pairing port: {0}")]
    BindFailed(String),

    #[error("invalid LAN IP address: {0}")]
    InvalidLanIp(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairingSubmission {
    pub server_kind: String,
    pub server_url: String,
    pub username: String,
    pub password: String,
    pub display_name: Option<String>,
    pub proxy_url: Option<String>,
}

#[derive(Debug, Clone)]
pub struct PairingInfo {
    pub pair_url: String,
    pub token: String,
    pub port: u16,
    pub expires_in_secs: u64,
}

#[derive(Clone)]
struct AppState {
    expected_token: String,
    expires_at: Instant,
    submission: Arc<Mutex<Option<PairingSubmission>>>,
    consumed: Arc<std::sync::atomic::AtomicBool>,
}

#[derive(Deserialize)]
struct PairFormInput {
    #[serde(default = "default_server_kind")]
    server_kind: String,
    server_url: String,
    #[serde(default)]
    username: String,
    #[serde(default)]
    password: String,
    #[serde(default)]
    display_name: String,
    #[serde(default)]
    proxy_url: String,
}

fn default_server_kind() -> String {
    "emby".to_string()
}

fn normalize_server_kind(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "jellyfin" => "jellyfin".to_string(),
        "plex" => "plex".to_string(),
        "fnos" | "feiniu" | "trim" => "fnos".to_string(),
        _ => "emby".to_string(),
    }
}

pub struct PairingHandle {
    pub info: PairingInfo,
    submission: Arc<Mutex<Option<PairingSubmission>>>,
    shutdown_tx: Option<oneshot::Sender<()>>,
}

impl PairingHandle {
    pub fn poll_result(&self, token: &str) -> Option<PairingSubmission> {
        if token != self.info.token {
            return None;
        }
        self.submission.lock().ok().and_then(|mut slot| slot.take())
    }

    pub fn stop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

impl Drop for PairingHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

fn generate_token() -> String {
    let mut bytes = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut bytes);
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub async fn start_lan_pairing(lan_ip: &str) -> Result<PairingHandle, PairingError> {
    start_lan_pairing_on(lan_ip, "0.0.0.0:0", DEFAULT_TTL_SECS).await
}

async fn start_lan_pairing_on(
    lan_ip: &str,
    bind_addr: &str,
    ttl_secs: u64,
) -> Result<PairingHandle, PairingError> {
    let clean_ip = lan_ip.trim();
    if clean_ip.is_empty() || clean_ip.contains('/') || clean_ip.contains(' ') {
        return Err(PairingError::InvalidLanIp(lan_ip.to_string()));
    }

    let listener = TcpListener::bind(bind_addr)
        .await
        .map_err(|e| PairingError::BindFailed(e.to_string()))?;
    let local_addr: SocketAddr = listener
        .local_addr()
        .map_err(|e| PairingError::BindFailed(e.to_string()))?;

    let token = generate_token();
    let submission = Arc::new(Mutex::new(None));
    let consumed = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let state = AppState {
        expected_token: token.clone(),
        expires_at: Instant::now() + Duration::from_secs(ttl_secs),
        submission: Arc::clone(&submission),
        consumed,
    };

    let router = Router::new()
        .route("/pair/{token}", get(render_form).post(submit_form))
        .with_state(state);

    let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
    tokio::spawn(async move {
        let graceful = async move {
            tokio::select! {
                _ = shutdown_rx => {},
                _ = tokio::time::sleep(Duration::from_secs(ttl_secs)) => {},
            }
        };
        let _ = axum::serve(listener, router)
            .with_graceful_shutdown(graceful)
            .await;
    });

    let pair_url = format!("http://{clean_ip}:{}/pair/{token}", local_addr.port());
    Ok(PairingHandle {
        info: PairingInfo {
            pair_url,
            token,
            port: local_addr.port(),
            expires_in_secs: ttl_secs,
        },
        submission,
        shutdown_tx: Some(shutdown_tx),
    })
}

async fn render_form(
    Path(token): Path<String>,
    State(state): State<AppState>,
) -> (StatusCode, Html<String>) {
    if token != state.expected_token || Instant::now() > state.expires_at {
        return (
            StatusCode::NOT_FOUND,
            Html(render_status_page(
                "配对链接已失效",
                "本次扫码会话已过期或无效，请在电视端点击「刷新二维码」后重新扫码。",
                "#F5C542",
                false,
            )),
        );
    }
    let html = PAIR_FORM_TEMPLATE.replace("__PAIR_TOKEN__", &escape_html(&token));
    (StatusCode::OK, Html(html))
}

async fn submit_form(
    Path(token): Path<String>,
    State(state): State<AppState>,
    Form(form): Form<PairFormInput>,
) -> (StatusCode, Html<String>) {
    if token != state.expected_token || Instant::now() > state.expires_at {
        return (
            StatusCode::NOT_FOUND,
            Html(render_status_page(
                "配对链接已失效",
                "本次扫码会话已过期，请在电视端点击「刷新二维码」后重新扫码。",
                "#F5C542",
                false,
            )),
        );
    }
    let server_kind = normalize_server_kind(&form.server_kind);
    let server_url = form.server_url.trim().to_string();
    let username = form.username.trim().to_string();
    if server_url.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Html(render_status_page(
                "请填写服务器地址",
                "服务器地址不能为空，请返回补充完整的 http:// 或 https:// 地址后重新提交。",
                "#FF6B6B",
                true,
            )),
        );
    }
    if server_kind != "plex" && username.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Html(render_status_page(
                "请填写登录账号",
                "用户名不能为空，请返回填写账号信息后重新提交。",
                "#FF6B6B",
                true,
            )),
        );
    }
    if server_kind == "plex" && form.password.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Html(render_status_page(
                "请填写 Plex Token",
                "Plex 连接需要填写 X-Plex-Token，请返回补充后重新提交。",
                "#FF6B6B",
                true,
            )),
        );
    }
    let display_name = form.display_name.trim().to_string();
    let proxy_url = form.proxy_url.trim().to_string();
    let submission = PairingSubmission {
        server_kind,
        server_url,
        username,
        password: form.password,
        display_name: if display_name.is_empty() {
            None
        } else {
            Some(display_name)
        },
        proxy_url: if proxy_url.is_empty() {
            None
        } else {
            Some(proxy_url)
        },
    };
    if state
        .consumed
        .swap(true, std::sync::atomic::Ordering::SeqCst)
    {
        return (
            StatusCode::CONFLICT,
            Html(render_status_page(
                "该二维码已使用",
                "配对信息已发送到电视端，一次性链接已自动关闭。如需重新配置，请在电视端点击「刷新二维码」。",
                "#F5C542",
                false,
            )),
        );
    }
    if let Ok(mut slot) = state.submission.lock() {
        *slot = Some(submission);
    }
    (
        StatusCode::OK,
        Html(render_status_page(
            "已发送至电视端",
            "Frama 正在电视端自动验证并登录服务器，请抬头查看电视屏幕。本页面可直接关闭。",
            "#4ADE80",
            false,
        )),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn lan_pairing_accepts_form_and_returns_once() {
        let mut handle = start_lan_pairing_on("127.0.0.1", "127.0.0.1:0", 30)
            .await
            .unwrap();
        assert!(handle.poll_result(&handle.info.token).is_none());

        let client = reqwest::Client::new();
        let get_resp = client.get(&handle.info.pair_url).send().await.unwrap();
        assert_eq!(get_resp.status(), StatusCode::OK);
        let form_html = get_resp.text().await.unwrap();
        assert!(form_html.contains(r#"name="server_kind""#));
        assert!(form_html.contains(r#"name="display_name""#));
        assert!(form_html.contains(r#"name="proxy_url""#));

        // 400 validation error preserves history.back() so user can edit without rescanning
        let bad_resp = client
            .post(&handle.info.pair_url)
            .form(&[
                ("server_kind", "emby"),
                ("server_url", ""),
                ("username", "alice"),
            ])
            .send()
            .await
            .unwrap();
        assert_eq!(bad_resp.status(), StatusCode::BAD_REQUEST);
        assert!(bad_resp.text().await.unwrap().contains("history.back()"));

        let post_resp = client
            .post(&handle.info.pair_url)
            .form(&[
                ("server_kind", "jellyfin"),
                ("server_url", "https://emby.test:8096"),
                ("username", "alice"),
                ("password", "secret"),
                ("display_name", "Home"),
                ("proxy_url", "http://192.168.1.10:7890"),
            ])
            .send()
            .await
            .unwrap();
        assert_eq!(post_resp.status(), StatusCode::OK);
        let ok_html = post_resp.text().await.unwrap();
        assert!(!ok_html.contains("history.back()"));

        // Second submission hits 409 Conflict with clean obsidian status page
        let conflict_resp = client
            .post(&handle.info.pair_url)
            .form(&[
                ("server_kind", "emby"),
                ("server_url", "https://emby.test:8096"),
                ("username", "alice"),
                ("password", "secret"),
            ])
            .send()
            .await
            .unwrap();
        assert_eq!(conflict_resp.status(), StatusCode::CONFLICT);

        // Wrong token hits 404 Not Found with clean obsidian status page
        let invalid_url = handle
            .info
            .pair_url
            .replace(&handle.info.token, "expired-token");
        let not_found_resp = client.get(&invalid_url).send().await.unwrap();
        assert_eq!(not_found_resp.status(), StatusCode::NOT_FOUND);

        let result = handle.poll_result(&handle.info.token).unwrap();
        assert_eq!(result.server_kind, "jellyfin");
        assert_eq!(result.server_url, "https://emby.test:8096");
        assert_eq!(result.username, "alice");
        assert_eq!(result.display_name.as_deref(), Some("Home"));
        assert_eq!(
            result.proxy_url.as_deref(),
            Some("http://192.168.1.10:7890")
        );
        // Consumed once
        assert!(handle.poll_result(&handle.info.token).is_none());

        handle.stop();
    }
}
