# Frama 帧影 · 全局高频避坑速查卡

> 仅收录**跨模块或高破坏力**的真实工程坑；单端细节避坑归入对应 `docs/specs/*.md` 末节。
> 规则：所有条目必须归类到 `##` 章节下，严禁在首个 `##` 前裸插列表；总行数硬上限 160 行。

---

## 硬件与构建坑

- **索尼 75X9500H / TCL 85T7K 32 位用户态 ABI 陷阱**：两台主力电视虽然 SoC 物理核心均为 64 位 ARM，但实测 Android 用户态均为 32 位（`armeabi-v7a,armeabi`）。Rust `cargo-ndk` 构建**必须**包含 `armeabi-v7a`（配合 `arm64-v8a` 供 Apple Silicon 模拟器、`x86_64` 供 x86 模拟器），仅编 `arm64-v8a` 会导致无法安装或闪退。
- **国行 TCL 电视禁止 `adb install` 静默直装**：实测 TCL `tcl_mt5879_cn`（Android 11）执行 `adb install` 会在约 40s 后报 `INSTALL_FAILED_VERIFICATION_FAILURE`；需改用 `adb push <apk> /storage/emulated/0/Download/` + 广播 `file:///storage/emulated/0/Download/<apk>` 刷新 MediaStore（用 `/sdcard/` 软链会报 `AccessDeniedException`）。另实测当贝市场后台会按 `versionCode` 与 `versionName` 双重清理“不高于已装版本”的安装包（例如已装 `0.1.0-rc1` 时可能把不高于它的包误判清理），递增发包必须同时递增 `versionCode` 且确保 `versionName` 按字典序与主版本号均严格大于已装版本（如升至 `0.1.1`）。
- **索尼 75X9500H 低内存与实时模糊陷阱**：3 GB 内存 + Android 9/10 上 `Modifier.blur` 在 API < 31 无真硬件渲染模糊且极易掉帧；海报墙必须强制给 Emby 图片 URL 拼 `maxWidth=360`（背景 `maxWidth=1280`），Coil 内存缓存限制在堆内存 15%～20%，UI 统一用半透明渐变遮罩替代实时模糊。
- **ARM64 Linux 主机与 Android NDK 架构错配**：Google 官方 Android NDK / `aapt2` 仅提供 `linux/x86_64`（不含 `linux/aarch64`）。ARM64 Linux 主机仅做 Rust 原生编译测试与 Python 门禁检查，Android NDK 交叉编译与 APK 打包统一交给 GitHub Actions（`ubuntu-latest`）或本地开发机。
- **`cargo-ndk` 3.5+/4.x 必须在具体 `cdylib` crate 目录运行**：在虚拟 Workspace 根目录运行 `cargo ndk` 会直接报错；必须在 `core/crates/emby-core` 目录配合 `--platform 28` 执行，且单 ABI 调试时应同时向 Gradle 传 `-Pframa.abis=<abi>` 防止打入缺少 `libemby_core.so` 的其他 ABI。
- **索尼国行 BRAVIA ADB 远控与自带九宫格输入法（`SIMEService`）陷阱**：索尼国行电视软键盘不响应 `adb shell input tap` 触控坐标，仅响应 `KEYCODE_DPAD_*`；且每次弹出均重置为中文九宫格拼音模式，直接执行 `adb shell input text` 输入 IP/端口时数字会被拼音候选栏劫持（只留下标点）。ADB 自动化输入数字前须先按 D-pad 切至 `123` 数字模式（或省略 `http://` 直接输入 `host:port` 由核心自动补齐）；另退回索尼原生桌面（`com.sony.dtv.tvx`）时受 `FLAG_SECURE` 限制 `screencap` 输出 0 字节，无人值守远控前仍须严格静音并在收尾 `KEYCODE_SLEEP` 息屏。

---

## 跨语言与架构边界坑

- **UniFFI 生成代码不能直接放进 CMP `commonMain`**：官方 `uniffi-bindgen` 生成的 Kotlin 绑定依赖 JVM/Android 专属 JNA（`net.java.dev.jna`）。若直接从 `commonMain` 引用，未来一旦接入非 JVM 目标立即编译失败；必须在 `commonMain` 定义纯 Kotlin 接口，将 UniFFI 适配严格锁在 `androidMain` / `desktopMain`。
- **UniFFI Error 枚举字段严禁命名为 `message`**：Rust `#[derive(uniffi::Error)]` 变体若使用字段名 `message`，生成 Kotlin `Exception` 子类时会与 `override val message` 冲突导致编译报错；统一命名为 `detail`。
- **`strip = true` 会导致 `uniffi-bindgen --library` 静默跳过生成**：Release 配置开启 `strip = true` 压缩 `.so` 体积时会裁掉元数据符号，导致 `uniffi-bindgen` 退出码 0 却不生成 `.kt`。`core/scripts/build-android.sh` 必须从未 strip 的宿主 `target/debug/libemby_core.{so,dylib}` 提取元数据并断言目标 `.kt` 存在。
- **严禁将播放器传输状态机塞进 Rust 或逐帧跨 FFI**：缓冲态、每秒进度条、长按 Seek 预览的真实状态源在原生播放器内部。强行经由 UniFFI 回调同步给 Rust 再反向驱动 UI 会引发双状态源竞态和掉帧；仅低频业务事件（10～15 秒进度节流、暂停/拖动结束/退出）跨 FFI。
- **CMP Desktop 视频视口 Airspace 冲突**：Windows CMP 底层跑在 Swing/AWT + Skiko 上，`SwingPanel` 嵌原生 `libmpv` 窗口会盖死上层透明 Compose OSD；离屏纹理拷贝又易丢真 HDR。启动 Windows 端前必须先做 1～2 天最小叠层 PoC，不可直接照搬 Android `AndroidView` 思维。
- **跨语言动态请求签名必须字节级对齐（飞牛 `authx`）**：Rust Core（API 请求）与 Kotlin `EmbyOriginSafeHttp`（媒体直链与海报图）两端均需签发飞牛 0.9+ `authx` 时，必须统一使用 13 位毫秒级时间戳、6 位随机 `nonce`、`X-Trim-Client-Version: 640` 以及 `md5(prefix_pathname_nonce_ts_md5(sortedQueryOrBody)_apiKey)`（空 query/body 也须取 `md5("")`），并在两端共享同一组确定性 MD5 测试向量。
- **飞牛影视 0.9+ 真实协议差异坑**：`loginByPassword` 位于 `/v/api/v2/user/loginByPassword`（`channel: v2` 为路径前缀而非 Query 参数，打到 `/v1/` 会报 `code=-1: Invalid Params`），且 80 端口常 302 跳转至同主机 `:5666`；登录只返回 `token`，须追加调 `/v/api/v1/{user,server}/info` 取真实身份；详情页 `genres` 为整数 ID 数组、`posters`/`backdrops`/`is_watched`/`is_favorite` 与列表字段不同；真实多文件与音视频轨道位于 `GET /v/api/v1/stream/list/:guid` 且 `is_default`/`is_external` 为整数 `0/1`；搜索参数为 `q` 且 `data` 为裸数组。
- **飞牛首页分集泄漏、假 Emby 背景 404、`ancestor_guid` 与 `tags` `code=-4` 陷阱**：`/v/api/v1/item/list` 顶层列表必须传 `exclude_grouped_video: 1` 与数组 `tags.type`（如 `["TV"]`）并在响应层过滤分集，且严禁在 `tags` 中传 `watched`/`favorite`/`min_year`/`max_year`（飞牛 0.9+ 实测直接报 `code=-4: Internal Error`，未看/年代过滤须在 Rust 层执行、收藏走 `/v/api/v1/favorite/list`）；非 Emby/Jellyfin 后端缺背景图时严禁拼造 `/Items/{id}/Images/Backdrop/0` 404 URL 阻断前端回退海报；电影/剧集严禁把媒体库 `ancestor_guid` 写入 `series_id`，且 `/season/list` 回退 `/item/list` 时必须严格过滤非 `Season` 项以免污染选集上下文。

---

## Emby 协议与播放链路坑

- **Emby 服风控与封号陷阱**：严禁客户端后台全库扫库、严禁并发预拉未点击影片详情、单服图片并发控制在 4～6 以内；所有请求必须规范携带 `X-Emby-Authorization`，切勿使用空 UA 或冒充其他客户端。
- **302 网盘直链跨协议跳转失败**：许多 Emby 公益/商业服的视频流会从 HTTPS 302 跳转到 HTTP 或第三方网盘域名。Media3 HTTP 数据源必须显式开启 `allowCrossProtocolRedirects = true`，并调大连接/读取超时（15s / 20s）。
- **Rust 本地回环流式中继必须禁用自动 gzip 解压且不设总超时**：`reqwest` 开启全局 `gzip` feature 时，中继专用客户端必须通过 `emby-api` 统一构造器显式设 `.no_gzip()`、`Accept-Encoding: identity`、`.redirect(Policy::none())` 且不设总 `.timeout()`（仅保留连接/读超时），否则上游压缩解包会破坏 `Content-Length`/`Content-Range` 导致 Seek 报错，长片也会在总超时点被中途掐断。
- **4K 片源 DTS / TrueHD / EAC3 静音**：电视自带解码器常不支持次世代多声道音轨导致有画无声。Android TV 端必须集成 Media3 FFmpeg 音频扩展，不支持直通时自动软解为多声道 PCM 输出。
- **凭据泄漏到日志与 URL**：Emby / Jellyfin / Plex / 飞牛的认证凭据严禁明文拼入图片或播放 URL（避免进入 Coil 磁盘缓存键、Media3 异常或日志）。所有 `X-Emby-Token`、`X-Plex-Token`、`authx` 与 `Authorization` 统一由同源 HTTP 拦截器按需注入、跨源 302 严格剥离，且全链路日志与错误消息必须覆盖四服敏感参数脱敏。
- **公益 Emby / Cuvee 网关非标准 JSON 响应**：部分自研 Emby 兼容后端（如 `IsCuveeServer: true`）会在 `Genres`/`MediaSources`/`UserData` 返回显式 `null`、`ImageTags` 为空时返回 `[]`、数字字段返回负数/浮点/字符串、或 `Items/Latest` 返回 `{"Items": [...]}` 包装对象。禁止在 `emby-api` 直接使用 `resp.json()`（会隐藏真实报错为黑盒 `error decoding response body`），必须用 `resp.bytes()` + `serde_json::from_slice` 配合容错反序列化并输出脱敏后的端点级诊断错误。
- **Emby 列表接口默认省略或反代裁剪评分与年份**：`Items/Latest`、`Items/Resume`、`Users/{userId}/Items` 默认只返回精简字段，且严禁在 `Fields=` 中混入非 `ItemFields` 枚举值 `UserData`（须改传 `EnableUserData=true`，详情 `/Users/{uid}/Items/{id}` 省略 `Fields=` 以取完整 DTO，列表遇严格服 HTTP 400 自动降级至兼容字段集）；同时保留 `Items/Latest` 整批缺评分时单次降级查询与 SQLite `item_rating_cache`（支持 Episode 按 `series_id` 继承父剧集评分），严禁为补评分批量预拉详情接口。
- **ISO 光盘镜像无法通过原始 Byte-Range 直播**：Media3 无法解包原始 `.iso`（ISO9660/UDF），必须集成 `media3-exoplayer-hls`，对 Emby/Jellyfin 在 `DeviceProfile` 声明 HLS `TranscodingProfiles` 走 `TranscodingUrl`（剥离同源 `api_key`），对飞牛 `.iso` 调 `POST /v/api/v1/play/play` 协商 HLS 流并在同源 `/v/media/` 附带 `Cookie: Trim-MC-token=<token>`（跨源 302 严格剥离）；服务端未提供 HLS 时须显式报 `UnsupportedMedia` 提示，严禁把原始 `/media/range/` 喂给播放器。
- **播放进度上报并发乱序、网关丢弃与退出缓存滞后**：`Start`、`Progress`、`Stopped` 若并行发出可能导致 `Stopped` 早于 `Start` 到达；部分公益服/反代还会因缺少 `X-Emby-Token` 忽略进度上报或存在读库缓存延迟。所有认证请求须同时附带 `X-Emby-Authorization` 与 `X-Emby-Token`，退出播放必须串行 `awaitFinalization()`，并在本地 SQLite `local_playback_progress` 维持短期新鲜进度保护（服务端追平 ±5s 自动清理）防止退回详情/首页时时间戳倒退。
- **Media3 `SubtitleView` 字幕样式不生效（ASS 定位 + PGS 位图 + 底栏锁死）**：`SubtitleView` 默认启用内嵌样式且保留 ASS `cue.line` 绝对坐标、对 PGS/VobSub 位图 `Cue` 完全忽略 `CaptionStyleCompat` 与字号缩放，同时若控栏展开把 `controlsOverlayLift` 锁死在固定高位会掩盖「偏低/标准/偏高」切换。必须锁定 `VIEW_TYPE_CANVAS`、文本 `Cue` 用全新干净 `Cue.Builder` 清零所有内嵌坐标与 Span、位图 `Cue` 独立执行缩放/位移/黑底/暖黄染色，并在右侧调样式面板打开时将底栏抬升归零。
- **`Media3 + libass`（`ass-media`）R8 反射崩溃、空帧陷阱、HDR 降级与 32 位 OOM 陷阱**：`ass-media` 的 `AssMatroskaExtractor` 通过反射读取 `MatroskaExtractor.extractorOutput` 与 `subtitleSample` 且 AAR 未自带混淆规则，Release R8 必补 `-keepclassmembers` 否则播 MKV 闪退；`assHandler.init(exo)` **必须早于** `exo.setVideoSurfaceView(...)` 且同步已有 `SurfaceView` 尺寸，否则 `AssHandler` 错过 `onSurfaceSizeChanged` 会在 `updateTrack()` 把 `(-1, -1)` 传入 `ass_set_frame_size` 导致全屏无字；渲染模式必须锁定 `OVERLAY_CANVAS` 贴合 `AspectRatioFrameLayout`（严禁用 `EFFECTS_*` 劫持 4K HDR/DV `SurfaceView`）；`AssHandlerConfig` 默认 `cacheSize=128MB` 且无像素上限，32 位/3GB 电视须限 `32MB / 1080p` 并在每次切集/重载 `load()` 时释放重建 `AssHandler` 回收 MKV 内封字体 native 内存。
- **Android TV 音轨直通导致倍速失效**：TCL 等电视在 AC3/EAC3/DTS 硬件直通（Passthrough）或固件 `AudioTrackPlaybackParams` 下会静默忽略 `PlaybackParameters.speed`；`DefaultAudioSink` 需强制 `setEnableAudioTrackPlaybackParams(false)` 使用 Media3 内置 Sonic 变速，且在倍速 ≠ `1.0x` 且检测到编码直通时无缝切换 PCM 软解续播。
- **OTA 跨源 302 阻断与缺摘要静默放行陷阱**：GitHub Releases 下载 `SHA256SUMS.txt` 必然 302 跳转至 `objects.githubusercontent.com`；若复用禁跨源重定向的媒体服 REST 客户端并静默吞错、且更新器在 `expectedSha256 == null` 时返回 `true`，会导致官方源 OTA 校验事实失效。OTA 拉取必须走独立无凭据公网 HTTP 客户端，且下载前/校验期均须强制要求合法 64 位 SHA-256（缺摘要一律拒装）。
- **多线路测速与切线未验身引发 Token 泄漏**：候选线路测速与 `select_server_endpoint` 在未核验远端 `server_id` / `machineIdentifier` 一致前严禁发送任何认证 Token（尤其 Plex `/identity` 必须无 Token 请求）；手动测速须执行 60s 冷却防风控，且不同 Plex 账号须使用 `plex.tv` 不可变 `user_id` 或 Token 指纹作为主键，严禁落回共享 `"Plex 用户"` 导致覆盖串号。
- **部分 Emby 反代网关屏蔽 `ParentId` 筛选/年代与 `DatePlayed` 排序**：实测部分严格缓存反代对带 `ParentId` 的列表查询会忽略 `Filters=IsFavorite`、`IsUnplayed`、`Years`/`MinPremiereDate` 甚至把 `DatePlayed` 退化为上映年份，且 `get_favorite_items` 仅查 `Movie,Series,BoxSet` 不含 `Episode`。列表查询须在 `emby_query.rs` 对结果做 4 重自检兜底（`AncestorIds` 重试 → 全局收藏/本库 `Items/Resume` 合并与剧集竖版海报补全 → 基于 `ProductionYear DESC` 的 O(log N) 二分年代探针）；单集详情收藏应直接操作父剧 `seriesId` 并配合首页短窗口乐观保护防反代缓存闪回。

---

## TV 遥控器焦点与大屏布局坑

- **表单页延迟 `requestFocus()` 会触发 Android TV 自动弹软键盘**：若 `LaunchedEffect(Unit)` 先等待异步 IO 再请求按钮焦点，首帧尚未锁焦时焦点系统会默认落到页面内的 `OutlinedTextField` 上并拉起半屏软键盘遮挡二维码/内容；进入含输入框的 TV 页面必须在首帧立刻把焦点锁到安全按钮并显式 `keyboardController?.hide()`，再异步加载数据。
- **全出血首页 Hero 与 `LazyColumn` 同列会导致首行聚焦撞顶栏**：若把不可聚焦的顶部 Hero 标题放作 `LazyColumn` 第 0 项，首行海报获焦触发 Compose `BringIntoView` 自动上滚会把 Hero 标题顶进悬浮顶栏发生重影；应采用「固定上层全出血剧照/标题舞台 + 下层独立视口 `LazyColumn`」分离结构。
- **首页左右滑动抖动掉帧与最右侧裁切**：在 32 位 4K 电视上，若焦点状态读取在顶层、对 1280px 剧照不做防抖、在重组期读取 `animateFloatAsState` 驱动 `.scale()`、且聚焦时增删 `.border()`，左右键会引发整页重组与抖动；此外水平 `BringIntoViewSpec` 若仅贴紧 `containerSize` 滚动而未预留右侧过扫描 + `1.05x` 放大余量，最右侧最后一张卡会展示不全。必须状态隔离 + 220ms 剧照防抖 + `graphicsLayer` 缩放 + 固定 `border` 槽位，并在水平 `BringIntoViewSpec` 预留左右安全边距（如左 `48dp` / 右 `64dp`）配合加宽 `contentPadding.end`（`76dp`）。
- **Compose `LazyGridState.scrollToItem` 骨架屏死锁与 `LaunchedEffect` Key 自取消**：在 `loading == true`（`LazyVerticalGrid` 尚未挂载）时调用 `gridState.scrollToItem(0, 0)` 会永久挂起卡死骨架屏；另若在 `LaunchedEffect(pendingFlag)` 内部立即将 `pendingFlag = false`，协程会在完成 `requestFocus()` 前自我取消导致详情返回丢失焦点。滚顶必须在 `!loading` 后执行，焦点恢复改用单调递增 `focusRestoreNonce` 配合 `withFrameNanos {}` 帧后确认。
- **Compose 单行 `OutlinedTextField` 吞掉 TV 方向键与索尼自动弹 IME 劫持**：Material3 `OutlinedTextField` 即使设 `singleLine = true` 仍会默认消费 `DPAD_DOWN`/`DPAD_UP`，且实测索尼 BRAVIA Android 10 在可编辑输入框获焦瞬间就会拉起半屏系统软键盘拦截所有方向键（绕过 App 层 `onPreviewKeyEvent`）；设置页等非登录表单输入框必须统一采用 `readOnly = !editing` 配合 `tvConfirmToEditTextField`（仅按确认键激活编辑弹键盘，D-pad 路过不弹键盘且四向畅行），登录表单则统一挂载 `tvSingleLineDpadNavigation`。
- **Compose 默认居中 `BringIntoView` 导致顶对齐打断与首屏标题被裁切**：在首页纵向货架中，对可见行提前 `requestFocus()` 会触发默认 `BringIntoView` 打断 `animateScrollToItem(row, 0)` 留下上一行残留文字；在详情页首屏聚焦底部「立即播放」会把上方片名与海报顶出屏幕上沿。首页货架外层须用 `ZeroBringIntoViewSpec` + `.clipToBounds()` 交由 `moveVertically()` 统一控制，详情页则接入边界安全 `BringIntoViewSpec` 并在首屏聚焦后锁顶 `scrollToItem(0, 0)`。
- **网格页顶层读取焦点索引引发左右移动 57% 掉帧、禁用按钮撤焦与弹窗 Back 穿透**：在 `LibraryScreen` 顶层读取 `focusedIndex` 渲染计数文本，左右键会触发 7 列网格全部 28 张海报全量重组（索尼 75X9500H 实测 Janky 57.14% → 拆出 `@Stable LibraryFocusTracker` 局部计数 + `VerticalBringIntoViewSpec` + 固定 `FontWeight` 后降至 **0.00% / p99=16ms**）；另 `CinemaActionButton` 请求期若传 `clickable(enabled = false)` 会被 Compose 撤销焦点导致回弹，须保持 `clickable(enabled = true)` 仅在回调内拦截；所有浮窗/下拉菜单须向 `FramaApp` 的 `backPressEvents` 注册优先返回拦截，播放器进度条则通过 `focusProperties { canFocus = seekBarFocusedByState }` 杜绝呼出底栏时的首焦抢跑。
- **Android TV 输入法吞掉首次 `BACK` 导致搜索框卡死与无法重唤键盘**：在索尼 Android 10 中文九宫格 IME 弹出后，用户按首次 `BACK` 由系统 IME 直接拦截收起软键盘，Compose 层收不到该 `BACK`，导致 `editingQuery` 仍为 `true`；若此时 `DPAD_RIGHT` 仅在 `!editingQuery` 放行，或为了极简 UI 删掉了紧邻搜索框的显式「搜索」按钮，光标停在末尾（`007|`）后将无处脱困。必须始终保留显式「搜索」按钮、允许光标到达文本末尾时按 `DPAD_RIGHT` 直接退出编辑态并移焦右侧，并在 `CENTER` 上无条件重调 `keyboardController?.show()`。
- **未挂载的 `LazyGridState.scrollToItem` 导致协程死锁**：若列表因 `loading/searching == true` 处于骨架屏分支而未挂载 `LazyVerticalGrid`，在其 `searching = false` 之前调用挂起函数 `gridState.scrollToItem(0, 0)` 会永久阻塞在 `waitForFirstLayout()`，导致界面永远卡在「加载中/搜索中」；须在 `finally` 先切换 `searching = false` 挂载网格后，再由 `LaunchedEffect` 异步滚回顶部。
- **TV 骨架屏无限动画与连接页 1 秒倒计时触发整页重组**：3 GB 低内存电视在冷启动与切服阶段主线程本就高负载，给骨架屏叠加 `rememberInfiniteTransition` 或在父页顶层每秒更新 300s 二维码倒计时会引发显著掉帧；骨架屏必须保持纯静态，倒计时/时钟/预计结束时间必须隔离在最小叶子 Composable 内部局部刷新。
- **Compose 1.7+ `.clickable().focusable()` 双重 `FocusTarget` 幽灵焦点陷阱（索尼实测）**：Compose 1.7 的 `Modifier.clickable` 内部已自带 `FocusableNode`，若在其后再叠加 `.focusable()` 并配合 `onFocusChanged { it.isFocused }`，从外部调用 `FocusRequester.requestFocus()`（如按 `BACK` 回顶栏）时焦点可能落入内层 `.focusable()` 导致外层 `isFocused == false`（顶栏不亮纯白胶囊且 `DPAD_CENTER` 失灵），须按需移除 `.clickable()` 后多余的 `.focusable()` 并统一读取 `it.isFocused || it.hasFocus`；同时严禁在非聚焦容器 `Box/Column` 上裸挂 `.focusProperties { canFocus = ... }`，弹窗锁焦应由弹窗自身拦截水平逃逸按键与返回键。
- **低内存 32 位 TV 网格切焦零重组与单层裁剪优化（索尼 75X9500H 实测）**：在 6 列海报墙快速左右切焦时，若海报卡在 Composable 作用域直接读取 `focused` 驱动焦框/字色/缩放动画并叠加 `.graphicsLayer { scale } + .clip(RoundedCornerShape)` 双层 `GraphicsLayerNode`，每次切焦会触发旧/新 2 棵完整卡片子树（含 `AsyncImage`）重组并导致掉帧率飙升至 `20%+`；改为在 `drawWithContent` / `graphicsLayer { alpha / scale / shape / clip = true }` 中延迟读取 `State<Boolean>` 与 `Animatable`，配合普通 `HashMap` 存 `FocusRequester` 并固定顶栏元信息槽位宽度（`weight(1f)`），实测 20 次纯水平移动掉帧率由 `20.63%` 降至 `4.17%`（P95 `16ms` 满 60 FPS）。
- **设置页「网络代理」宽输入框 `DPAD_DOWN` 偏移与卸载飞焦陷阱**：满宽代理 `OutlinedTextField` 的几何中心正对下方三键最右侧的破坏性按钮「恢复直连」，直接按 `DPAD_DOWN` 会偏右落到该按钮，且点击清除后按钮即刻卸载消失引发焦点跳回顶栏；须通过 `tvConfirmToEditTextField(..., downTarget = proxyTestFocus)` 与 `focusProperties { down = proxyTestFocus }` 锁定向下首焦至「测试连接」，并在清除成功后先 `proxyTestFocus.requestFocus()` 再清空草稿。
