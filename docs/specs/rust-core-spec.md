# Rust Core 工程规范（`emby-core`）

> Status: active

本规范约束 `core/` 下所有 Rust Workspace Crate 的模块边界、四服协议实现（Emby / Jellyfin / Plex / 飞牛影视）、UniFFI 导出契约、存储迁移与脱敏红线。

---

## 1. Workspace Crate 划分与构建优化

```text
core/
├── Cargo.toml                  # Workspace version 0.1.0; release: opt-level="z", lto=true, strip=true
├── deny.toml                   # MPL-2.0 依赖许可白名单真源（配合 scripts/check-rust-licenses.py 在 make lint 强检）
├── crates/
│   ├── emby-api/               # 多后端协议客户端与 DTO（Emby/Jellyfin client.rs、plex.rs、fnos.rs；唯一允许构造 reqwest::Client，含流式中继构造器）
│   ├── emby-store/             # SQLite（rusqlite bundled）WAL 单写者 DB Actor、XChaCha20-Poly1305 凭据静态加密、Schema V14 幂等迁移、多用户 Profile 隔离、多服/多线路/按账号独立 HTTP 代理、评分缓存、播放选轨记忆、按剧集自定义片头尾、本地脱敏播放失败样本库、本地新鲜进度保护与离线队列
│   ├── lan-pairing/            # 临时局域网扫码配置 HTTP 服务（axum，支持四服表单与一次性原子消费，用完即关）
│   ├── frama-proxy/            # 极简白名单 Rust 本地回环媒体中继（仅 127.0.0.1:0 懒启动、GET/HEAD /r/{grant_token} 及 HLS .m3u8 清单子分片重写、零字节缓存流式透传、四服同源动态签名、跨源 302 剥离与单会话 IP 隔离 HTTP/2 复用）
│   └── emby-core/              # 对外 Facade（lib.rs）与模块化子包（types/capabilities/diagnostics/mappers/backends/{MediaProvider Trait,emby,plex,fnos}/playback/playback_extras/playback_sync/proxy/reconcile/routing/transfer/session）及四服脱敏 Golden Fixtures 一致性套件（tests/provider_conformance.rs），非测试单文件严格 < 1,000 行
└── scripts/
    ├── build-android.sh        # cargo-ndk 编译 armeabi-v7a / arm64-v8a / x86_64 + 从未 strip 宿主库生成 Kotlin 绑定
    └── build-apple.sh          # 编译 macOS Universal (+ 可选 iOS/Simulator/tvOS) staticlib 组装 EmbyCoreFFI.xcframework 与 Swift 绑定
```

* **TLS 与体积约束**：`reqwest` 必须使用 `rustls-tls-webpki-roots`（**禁用 OpenSSL**）；单 ABI `.so` 体积控制在约 3～4.6 MB。
* **统一 HTTP 客户端红线**：除 `emby-api/src/client.rs` 与 `emby-api/src/http.rs` 外，禁止在其他 crate 中裸调 `reqwest::Client::new()` 或 `reqwest::get(...)`。所有请求统一注入超时、302 策略与后端对应认证头，且**不将凭据明文拼入图片/播放 URL**。

---

## 2. 四大影视服务器协议契约

| 后端类型 | 认证与请求头 | 核心端点与关键适配 |
| :--- | :--- | :--- |
| **Emby** | `X-Emby-Authorization: MediaBrowser ...` + `X-Emby-Token` | `/System/Info/Public`、`/Users/AuthenticateByName`、`/Users/{uid}/Views`、`/Items/Resume`、`/Items/Latest`、`/Users/{uid}/Items`（显式请求 `CommunityRating,CriticRating,ProductionYear,PremiereDate`）、`/Items/{id}/PlaybackInfo`、`/Sessions/Playing(/Progress|/Stopped)`；容错反序列化兼容 Cuvee 等非标 JSON |
| **Jellyfin** | `Authorization: MediaBrowser ...` + `X-Emby-Token` | 与 Emby 共享核心模型与 REST 路由，兼容 Jellyfin 登录与直连流路径差异 |
| **Plex** | `X-Plex-Token` + `X-Plex-Client-Identifier` + `Accept: application/json` | 支持 `plex.tv/api/v2/pins` **4 位 PIN 快捷授权**与服务器发现；`/library/sections` 分类浏览与排序筛选、`/hubs/continueWatching`、`/photo/:/transcode` 缩放海报、`:/timeline` 进度回传；每次起播生成唯一随机 `play_session_id`，媒体/海报 URL 严禁明文夹带 `X-Plex-Token` |
| **飞牛影视（fnOS）** | 13 位毫秒 MD5 动态签名 `authx`（`prefix + pathname + nonce + ts + md5(queryOrBody) + apiKey`）+ `X-Trim-Client-Version: 640` + Token | 支持同主机 80→5666 安全重定向解析；`/v/api/v2/user/loginByPassword`（SHA-256，404 回退 `/v/api/v1/login`）+ `/v/api/v1/{user,server}/info`、`/v/api/v1/mediadb/list`、`/v/api/v1/item/list`、`/v/api/v1/stream/list/:guid`（多版本源与 `0/1` 轨道字段）、`/v/api/v1/media/range/:guid`、`/v/api/v1/search/list?q=`、`/v/api/v1/favorite/list` 与 `/v/api/v1/play/record`；Rust 与 Kotlin `EmbyOriginSafeHttp` 共享确定性 MD5 测试向量 |

* **风控与图片缩放红线**：严禁后台全库扫库或批量预拉未点击影片详情；列表分页默认 `Limit=36`（对齐 TV 6 列满 6 行）；Emby `Items/Latest` 整批缺评分时最多发单次标准 `/Users/{uid}/Items?SortBy=DateCreated` 兜底，并结合 SQLite `item_rating_cache` 本地回填（含继续观看单集继承父剧集缓存评分）；海报 URL 强制携带缩放参数（海报 `maxWidth=360`，背景 `maxWidth=1280`）。

---

## 3. UniFFI 导出契约与状态机归属

`EmbyCore`（`#[uniffi::export(async_runtime = "tokio")]`）对外提供以下能力分组：

1. **版本、能力矩阵、脱敏与鉴权上下文**：`core_version()`、`get_backend_capabilities(server_kind)`（四服 4 层真实能力矩阵，供 UI 诚实显隐收藏/合集/PIN 等能力）、`validate_tv_proxy_url`、`redact_diagnostic_text` / `redact_diagnostic_url`、`verify_server`、`start_plex_pin_auth` / `poll_plex_pin_auth`、`get_active_server_auth_context`（供原生图片/播放层同源注入请求头）及 Apple 系统网络构造函数 `new_apple_with_managed_credential_key`。
2. **多用户空间、多服与多线路/独立代理管理**：`list_profiles`、`create_profile`、`switch_profile`、`delete_profile`（本地家庭成员空间隔离）；`list_servers`、`add_and_login_server`、`switch_active_server`、`remove_server`、`list_server_endpoints`、`add_server_endpoint`、`remove_server_endpoint`、`probe_server_endpoints`（手动串行+60s 冷却）、`select_server_endpoint`、`update_server_proxy`、`test_server_proxy`（TV 端支持按账号独立无密码 HTTP 代理且严格 Fail-Closed，Apple 端统一跟随系统网络栈）。
3. **局域网扫码配服与反向推 TV**：`start_lan_pairing`、`poll_lan_pairing_result`、`stop_lan_pairing`（TV 配对页随机端口 + 5 分钟一次性 token + 原子单次消费）以及 `push_server_to_lan_tv`（手机/Mac 局域网直连反向推送四服配置与可选 TV 专用代理至客厅电视）。
4. **浏览、筛选、搜索与交互**：`get_library_views`、`get_home_data`、`get_library_items`（含类型/年代/排序/升降序/只看未看）、`get_item_detail`、`get_seasons`、`get_episodes`、`get_person_items`、`search_items`、`set_item_played`、`set_item_favorite`。
5. **播放解析与业务会话**：`get_episode_playback_context`、`resolve_playback`（复用 15s 内新鲜详情缓存免去重复详情 RTT，停播/标记已看/收藏/下字幕立即失效；直连流与默认开启的 `frama-proxy` 本地回环句柄 `relay_stream_url`/`relay_url`、多版本源、内封/外挂字幕、版本源/音轨/字幕记忆恢复、按剧集自定义片头片尾安全合并与时长缓存）、`revoke_playback_relay`（退出/切源即刻吊销会话句柄并清空会话连接池，切服/切成员自动全局吊销）、`save_playback_selection`（单影片精确 + 剧集跨集继承持久化）、`save_series_skip_preference`（按剧集/影片持久化自定义片头结束与片尾时长）、`search_remote_subtitles` / `download_remote_subtitle`（Emby/Jellyfin 远程外挂字幕搜下，受 `supports_remote_subtitle_search` 能力矩阵严格拦截）、`report_playback_event`、`flush_offline_playback_events`、`get_offline_queue_count`。
6. **应用偏好、加密配置迁移、诊断统计与更新检查**：`get_app_preferences`、`save_app_preferences`（含 `enable_auto_frame_rate` 默认 `false`、`auto_check_update` 默认 `true`）、`export_encrypted_config`、`import_encrypted_config` / `import_encrypted_config_for_apple`（PBKDF2-HMAC-SHA256 + XChaCha20-Poly1305 纯配置加密包，零 Token/密码/device_id，Apple 导入自动剥离 TV 代理）、`record_playback_failure_sample` / `get_playback_diagnostics_summary` / `clear_playback_failure_samples`（全脱敏本地失败样本统计，上限 500 条，100 条作为未来引擎评估阈值）、`check_app_update`（默认走 OCI 东京官方加速静态清单并支持内联 `assets[].sha256` 单次请求，异常/缺摘要自动无缝回退 GitHub Releases）、`check_app_update_auto`（受 `auto_check_update` 开关与 12 小时成功冷却保护）与 `dismiss_app_update`（忽略指定版本直至发布更高版本）。

* **状态机边界**：选源容灾、默认音轨/字幕语言策略、10～15 秒节流上报、离线队列合并补发与本地短期新鲜进度保护归 Rust Core；传输态、音画同步、字幕渲染与逐秒进度条留在原生播放器层。
* **错误契约**：全链路使用强类型 `CoreError`（字段命名 `detail`，禁名 `message`），生产代码禁止随意 `.unwrap()` / `.expect()`。

---

## 4. 存储迁移、配置校验与凭据脱敏

1. **SQLite 幂等迁移与单写者 DB Actor（`SCHEMA_VERSION = 14`）**：`emby-store` 在专职 OS 线程（`frama-db-actor`）独占 WAL 连接（禁止在 Tokio worker 线程同步持有 `Mutex<Connection>`，退出时排空写队列后安全关闭），使用 `PRAGMA user_version` 管理 `V1→V14` 前向增量迁移，历史迁移脚本只增不改；V13 新增设备级 `playback_failure_samples` 表（仅记录白名单字段，严禁落盘 URL、凭据、文件路径或片名），V14 新增 `servers.proxy_url` 支持按服务器/账号独立无密码 HTTP 代理（默认空串走直连，配置导入不静默覆盖已有代理）。
2. **凭据静态加密与老电视自愈**：`servers.access_token` / `auth_extra` 通过 `EmbyCore::new_with_managed_credential_key` 传入的 32 字节主密钥以 `XChaCha20-Poly1305`（`enc:v1:` + `(server_id, column)` AAD）加密落盘；已密封加密库严禁无密钥打开、明文降级或未知前缀注入，空白密钥一律拒收 `InvalidInput`；首次旧明文库升级自动执行 `PRAGMA secure_delete = ON` + `VACUUM` + `PRAGMA wal_checkpoint(TRUNCATE)`（带持久化断点续清标记）彻底消除磁盘与 WAL 明文残留；Android 侧 `AndroidCredentialKeyProvider` 严格区分瞬时 Keystore/I/O 故障（保留现场、绝不轮换）与永久 KEK 失效（回读校验升级、跨实例目录锁原子替换），Rust 侧恢复前交叉校验全部有效密文（canary 单点损坏绝不误清空健康服务器），仅在 0 条可解且平台确认永久轮换（`key_rotated = true`）时执行受控书签保留重置。
3. **全链路凭据脱敏**：日志、错误返回、调试摘要与 URL 诊断必须剥离或掩码 `AccessToken`、`X-Emby-Token`、`X-Plex-Token`、`authx`、`token`、`password`、`api_key=` 参数及 `/pair/<token>`、`/r/<grant_token>` 路径句柄；测试夹具严禁出现真实账号或私有服 Token。
4. **跨端鉴权隔离**：Rust Core 返回不含明文 Token 的媒体/海报 URL 与 `ServerAuthContext`，由原生侧同源拦截器在请求源站时按需注入对应鉴权头、跨源 302 跳转时严格剥离。

---

## 5. 高频避坑

- **禁止在媒体服模式下引入客户端扫库/刮削**：扫描与刮削仅允许在未来独立 WebDAV / OpenList / 本地文件源模块中引入。
- **302 重定向防泄漏认证头**：跨域名 302 跳转至网盘 CDN 时，切勿把源站 `Authorization`、`X-Emby-Token`、`X-Plex-Token` 或 `authx` 透传给第三方域名。
- **离线进度补发防乱序与防覆盖（Compare-And-Guard）**：离线队列补发前须按 `(server_id, item_id)` 去重查询远端当前进度快照；若远端已标完播（且本地未接近完播）或远端进度领先超过 15 秒，必须跳过上报并清理本地过时记录，绝不覆盖另一台设备的更新进度；远端查询临时失败则保守留队重试，退出播放时串行等待 `Stopped` 落盘。
- **Rust 依赖许可零 Copyleft 红线**：`core/deny.toml` 锁定 `MPL-2.0` 与 Permissive 许可白名单，由 `scripts/check-rust-licenses.py`（`make license-check` / `make lint`）在本地与 CI 零依赖强检全量传递依赖，严禁引入 GPL/AGPL-only Crate。
- **禁止直接 `resp.json()` 解析外部网关响应**：须先 `resp.bytes()` 再经 `serde_json::from_slice` 配合容错反序列化并输出脱敏端点级错误，兼容非标 Emby / 飞牛 JSON 响应。
