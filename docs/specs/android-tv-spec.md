# Android TV 与 CMP 前端工程规范

> Status: active

本规范约束 `shared-ui/`（CMP `commonMain` + `androidMain`）与 `android-tv/` 壳层的分层边界、播放引擎抽象、硬件调优、精工影院大屏 UI 与遥控器交互规范。

---

## 1. 模块分层与隔离红线

* **`shared-ui/src/commonMain`（纯跨端层）**：
  * 存放纯 Kotlin 领域模型、`EmbyRepository` 接口、`PlayerEngine` 接口、影院深色主题 Token（`FramaTheme`）、统一图标（`FramaIcons`，光学线宽 `0.078w`）、双环焦点原语（`cinemaDualRingFocusFrame`）、静态零动画骨架屏与 TV 全流程页面（连接、首页、媒体库总览、媒体库网格、搜索、详情、演职员、设置、全屏播放器、加载与恢复态）。
  * **严禁** `import uniffi.*`、`import android.*`、`import androidx.media3.*`、`import androidx.tv.*` 或引用 `SurfaceView`。
* **`shared-ui/src/androidMain`（Android 平台适配层）**：
  * 唯一允许接触 `uniffi.emby_core.*`（JNA 绑定）的层，通过 `RustEmbyRepository` 实现 `EmbyRepository` 向上隔离；
  * 承载 `Media3PlayerEngine`（以及后续双核 `MpvPlayerEngine`）、`Media3VideoViewport`（`SurfaceView` 宿主）、`AndroidFrameRateController`（双代 AFR 刷新率匹配与还原护栏）、`AndroidDeviceCapabilityProbe`（硬件解码/HDR/刷新率/内存档位探测）、`EmbyOriginSafeHttp`（同源四服鉴权头注入与跨源 302 剥离）、`FramaImageLoader`（Coil 3 低内存治理）、`AndroidNetworkMonitor`、`AndroidAppUpdater`（SHA-256 校验与 `FileProvider` 安装）。
* **`android-tv/`（TV 应用启动壳）**：
  * 固定 `applicationId = "io.github.luissuarez.frama"`，`minSdk = 28`，版本号以 `android-tv/build.gradle.kts` + `BuildConfig.VERSION_NAME` 为唯一真源；
  * 承载 `LEANBACK_LAUNCHER` 清单、基于 [frama-concept-c.svg](../../assets/icons/frama-concept-c.svg) 导出的图标与 TV Banner、`MainActivity` 及手动轻量依赖装配（不用反射型 DI 拖慢老电视冷启动）。

---

## 2. 播放引擎抽象与硬件调优

### 2.1 `PlayerEngine` 纯 Kotlin 抽象（为后续双核铺路）

```kotlin
// shared-ui/src/commonMain（零 Android SDK 依赖）
interface PlayerEngine {
    val state: StateFlow<PlayerUiState> // 低频传输态、倍速、缓冲预设、解码器、错误
    val progress: StateFlow<PlayerProgressState> // 高频 500ms 进度与缓冲，仅由底栏/跳过组件订阅
    val tracks: StateFlow<TrackCatalog> // 视频/音频/字幕轨道列表

    fun load(plan: PlaybackPlan, startPositionMs: Long)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun setSpeed(speed: Float)
    fun selectAudioTrack(trackId: String)
    fun selectSubtitleTrack(trackId: String?) // null = 关闭字幕
    fun setSubtitleStyle(style: SubtitleAppearance)
    fun setSubtitleOffsetMs(offsetMs: Long) // -10s ~ +10s 实时偏移，切新片自动归零
    fun setAudioOffsetMs(offsetMs: Long)    // -500ms ~ +500ms 音画时钟微调，切新片自动归零
    fun setBufferPreset(preset: BufferPreset)
    fun setAutoFrameRateEnabled(enabled: Boolean) // 默认关闭，退播/息屏/关开关必恢复原刷新率
    fun release()
}
```

* **状态机归属**：播放器传输态（`BUFFERING / READY / PLAYING / PAUSED`）、Surface 生命周期、每秒进度条刷新、字幕渲染与长按快进预览留在 `PlayerEngine` / UI 层；由 `PlaybackSessionController` 按 10～15 秒节流及暂停/拖动结束/退出时向 `EmbyRepository` 串行上报低频业务事件。
* **Media3 实现**：`Media3PlayerEngine`（`ExoPlayer` + `DefaultRenderersFactory` + **Media3 FFmpeg 音频扩展** + **`ass-media` `libass` 复杂 ASS 覆盖层** + **`MediaSession`** 硬件播控联动），经由 `AndroidSurfaceViewportHost` 接口与 `Media3VideoViewport` 解耦（不强转具体引擎类，为双核铺路）；不支持硬件直通的 DTS / DTS-HD / TrueHD / EAC3 自动软解为多声道 PCM；`DefaultAudioSink` 关闭 `AudioTrackPlaybackParams` 走 Sonic 变速，倍速 ≠ `1.0x` 且命中直通时无缝切换 PCM 续播；ASS/SSA 字幕（含外挂 `.ass` 与 MKV 内封字体）默认采用 `AssRenderType.OVERLAY_CANVAS` 置于 `AspectRatioFrameLayout` 独立叠层（**严禁走 `EFFECTS_*` 劫持 4K HDR/DV 硬解 `SurfaceView`**），按 32 位/内存分层限额并在字幕面板支持一键降级回标准 `SubtitleView`；通过 `ForwardingRenderer` 包装 `TextRenderer` 与 `OffsettableAssRenderer`（`±10s` 实时偏移 + 350ms 防抖原位同步，通吃内封文本/ASS/PGS/外挂字幕）及音频 `MediaClock`（`±500ms` 音画时钟微调，兼容直通与软解且切新片自动归零）；普通字幕强制 `VIEW_TYPE_CANVAS` 独立处理文本与 PGS 位图样式缩放/位移/染色。

### 2.2 双真机专项调优（索尼 75X9500H & TCL 85T7K）

1. **三档 `DefaultLoadControl` 缓冲预设与快速起播/快进调优**：
   * **标准（索尼 75X9500H 默认）**：目标缓冲约 64 MB，前向 15s～45s，后退缓冲 10s，起播 1.0s，恢复 3.0s（防 3 GB 内存 OOM）；
   * **高码率防抖（TCL 85T7K 推荐）**：按进程 `largeHeap` 与物理内存双重自适应封顶（TCL 4 GB 可达 192 MB / 后退 15s，索尼 3 GB 安全封顶 96 MB / 后退 10s），前向 30s～90s，起播 1.2s，恢复 6.0s（治跨网与晚高峰抖动）；
   * **极速起播**：起播 0.75s，前向 12s～30s，后退缓冲 10s，适合高速直连服；
   * **关键帧快速 Seek 与防抖合并**：`ExoPlayer` 默认启用 `SeekParameters.CLOSEST_SYNC`（字幕偏移原位重刷临时切 `EXACT` 保画面不跳帧）；`setBackBuffer(..., retainBackBufferFromKeyframe = true)` 让 `-10s` 回退直击内存零重连；缓冲窗口外连续按键按 260ms 防抖合并为单次网络 Seek。
2. **网络与 302 跨源安全**：默认启用 Rust `frama-proxy` 本地回环媒体中继（仅 `127.0.0.1:0` 懒启动、白名单 `/r/{grant_token}`、纯流式零缓存转发），当主视频与全部外挂字幕均命中合法回环句柄时，`Media3PlayerEngine` 的 `OkHttpDataSource` 保持零源站凭据，四服同源动态认证（含飞牛 13 位毫秒 `authx`）、跨源 302 剥离、5 分钟目标缓存与**单会话按已验证 IP 集合隔离的 HTTP/2 多路复用/短连接池（每跳实时 DNS 校验、吊销即刻清空、跨会话零共享）**全部收拢在 Rust Core 内部；支持按账号独立配置无密码 HTTP 代理（直连保留完整三层目标 DNS/IP 校验，代理模式将远端 DNS 与出口路由委托给受信任代理但仍强制保留跨源鉴权剥离、字面量受限地址拦截与严格禁止故障直连）；Android 图片加载经 `EmbyOriginSafeHttp.createImageCallFactory` 对单次请求原子冻结不可变 `ServerAuthContext`（含认证与 `proxyUrl`）防切服并发串线，本机回环始终强制 `NO_PROXY`；设置页保留一键关闭本地中继回退至 `EmbyOriginSafeHttp` 直连（同样遵循账号绑定代理、9 类敏感头跨源剥离与 5 分钟 302 缓存）。
3. **内存与图片治理**：应用声明 `android:largeHeap="true"` 释放 4K 视频缓冲堆空间，同时 Coil 3 内存缓存强制加绝对上限（32 位/低内存设备 12% 且硬顶 **32 MB** 配合 `RGB_565`；64 位设备 15% 且硬顶 **48 MB**），磁盘缓存上限 **150 MB**；海报 URL 强制带 `maxWidth=360`（背景 `1280`）；**严禁在 TV 列表和浮层使用实时 `Modifier.blur`**（统一用半透明深色渐变遮罩）。
4. **双代 AFR 自动帧率匹配与硬件能力诊断**：`AutoFrameRateMatcher` 位于 `shared-domain`（纯 Kotlin，严格锁定当前物理分辨率，精确匹配 > 整数倍 > 24Hz 影院近邻，绝不降分辨率换刷新率）；Android 11+（TCL 85T7K）采用 `ExoPlayer.setVideoChangeFrameRateStrategy` + `Surface.setFrameRate` 无缝优先，Android 9/10（索尼 75X9500H）采用 `Window.attributes.preferredDisplayModeId` 并在首次切换前记录 `originalModeId`，退播、`detachViews`、关闭开关及 `MainActivity.onStop` 强制还原原刷新率；`Media3PlayerEngine` 播放出错时按错误码分层脱敏写入 Rust Core 本地样本库，并在设置页「离线与关于」展示设备硬件能力矩阵与一键清空入口。

---

## 3. 精工影院大屏 UI 与遥控器规范

### 3.1 信息架构与核心页面（`960×540dp` 精工基线）

1. **连接与扫码配对页**：支持 Emby / Jellyfin / Plex（保留 4 位 PIN 快捷授权按钮）/ 飞牛影视四服切换；左栏局域网扫码配对带隔离 300s 倒计时（零整页每秒重组），右栏专属 HTTP 代理默认折叠为带实时摘要的高级胶囊（预填或代理报错自动展开），全输入框挂载 `tvConfirmToEditTextField` 防误弹 IME，并维持 `outerVerticalPadding >= 27dp` 与单成员 960dp 内联错误横幅；手机端扫码 H5（`core/crates/lan-pairing/templates/pair.html`）采用暗曜石四服卡片与折叠高级项（含 `display_name`/`proxy_url`）并统一 `200/400/404/409` 响应页（`400` 保留 `history.back()`，`200` 禁重复提交）。
2. **顶部无框漂浮导航壳（`TvNavShell`）**：总高 `60dp`（`padding-top = 24dp` 严守过扫描线，`TopBarInset = 64dp`），中央 4 项极简导航选中态绘底部柔金线（获焦纯白胶囊隐藏金线，「设置」在检测到新版本时亮起 `6dp` 琥珀金圆点），右上切服弹窗打开时冻结底层焦点；全屏严格执行**唯一纯白焦点**与 `>= 12sp` 信息正文铁律（装饰评分角标允许 `11sp`）。
3. **首页（`HomeScreen`）与媒体库总览（`LibrariesHubScreen`）**：首页采用 `BoxWithConstraints` 动态比例大画幅舞台（220ms 剧照防抖）+ 下层 `LazyColumn`（`ZeroBringIntoViewSpec` + `moveVertically()`）；继续观看卡按确认进详情、按实体 `KEYCODE_MEDIA_PLAY / PLAY_PAUSE` 快捷续播（`AppScreen.Player.returnTo: AppScreen` 退播直返首页并静默刷新）；海报卡 `114×171dp`（严格 2:3）+ 双环 `drawWithContent` 焦点（`1.035x`）；媒体库总览采用左 `232dp` 可滚目录轨 + 右 **2×5 满屏 10 张严格 2:3 海报墙**（前 6 库零请求复用 `latestSections`，第 7+ 库在遥控器停顿 `240ms` 防抖后单次按需加载 `limit = 10` 并回填真实片数、快速划过自动取消协程，加载期静态骨架、空库暗曜石兜底）。
4. **媒体库（`LibraryScreen`）**：固定 **6 列满行严格 2:3**（`LibraryGridColumns = 6`、`LibraryPageSize = 36`、`columnGap = 18dp` → 单卡 `131×196.5dp`、`PosterFocusScale = 1.035x`、`rowGap = 10dp`、`top = 6dp`，两整行底边收于 `513dp < 516dp` 零裁切越界）；卡片仅保留单行片名，聚焦元信息（序号/年份/类型/评分）由隔离 `LibraryFocusTracker` 局部渲染于顶栏防整页重组；顶栏维持 3~4 枚紧凑胶囊上限（`筛选` / `排序` / `只看未看` + 条件 `重置`），弹窗打开冻结底层焦点。
5. **详情 / 演职员 / 搜索 / 设置 / 恢复页**：详情页采用全出血宽银幕布局（单集按自身 `backdropUrl` → 父剧集 `backdropUrl` → 单集 16:9 剧照全出血平铺并移除大屏暗场径向色带，纯电影缺 `backdropUrl` 自动切至右侧 `168×252dp` 竖海报专用版式防拉伸糊屏），多版本源收纳入模态浮窗，严守 `supportsFavoriteToggle`/`supportsPlayedToggle` 门控与单行 CTA 防折行，加载态用静态 `DetailCinemaSkeleton`；演职员页升级左 `230dp` 档案卡 + 右 4 列画廊（带 `8dp` 焦点边距与 `PersonBrowseSessionState` 位置记忆）；搜索页**强制保留显式「搜索」按钮**守住 Sony IME `→` 脱困路径，空态零请求复用 5 列 2:3 速览，结果区 6 列网格按 `BACK` 回搜索框不清空词；设置页动态传入 `deviceCapabilities` 精准显示 `96/192 MB` 缓冲封顶，代理输入框向下显式锁焦至「测试连接」防误触「恢复直连」，「离线与关于」提供「启动时自动检查更新」开关（首页首帧稳定 4s 后静默检查、12h 冷却、播放态绝不打扰，新版本首次弹出锁焦黑曜石提示卡并支持立即更新/稍后提醒/忽略此版本且优先拦截 `BACK`），成功反馈走右下 2.5s `CinemaSuccessToast`、错误常驻对应卡片内；启动恢复页对 `bootstrapError` 经 `redactSensitiveText` 脱敏。
6. **全屏播放器页（`PlayerScreen`）**：底部控栏频次分层为 4~5 枚清爽胶囊（`[选集]` / `音轨` / `字幕` / `倍速` / `更多`），低频 `片头尾` / `版本源`（`supportsMultiVersionSources` 门控）/ `缓冲` 聚合于「更多」且错误页保留 `openPanel(SOURCE)` 直达；右上时钟隔离每 10s 计算「预计 HH:mm 结束」（零顶层订阅 `progress`），3 行顶栏使 `PlayerTopBanner` 下移至 `110dp`；右侧 `280×320dp` 浮卡完整保留音画同步、5 档字幕偏移、在线搜语言栏、片头尾微调与选集顶置「下一集」。

### 3.2 遥控器 D-pad 按键约定

| 场景 | 按键 | 行为 |
| :--- | :--- | :--- |
| 全局 | 方向键 | 严格网格对齐移动焦点，不丢焦、不越界；单行 `OutlinedTextField` 统一挂载 `tvSingleLineDpadNavigation` 防止吞掉上下方向键 |
| 全局 | 返回键 | 优先关闭浮窗/弹窗；内容区返回顶栏；首页二次按返回退出 |
| 播放中（无浮层） | 确认键 | 暂停/播放并短暂展示 OSD（3 秒无操作自动隐藏） |
| 播放中（无浮层） | 左/右键 | 单击快退/快进 **10 秒**；缓冲窗口内松手立即 Seek，缓冲外连按 260ms 防抖合并；长按线性加速预览 |
| 播放中（无浮层） | 上/下键或菜单键 | 呼出底部统一控栏（5 秒无操作自动收起），按确认键进入右侧 `280dp` 独立悬浮卡片 |
| 播放器右侧卡片内 | 上/下/确认/返回 | 上下选择选项、确认键生效并记忆（字幕外观内左右切换分段），返回/菜单键退回底部控栏 |

---

## 4. 三级分级验收与远程无扰冒烟约定

为平衡迭代效率与真机可靠性，Android TV 变更严格执行 [AGENTS.md](../../AGENTS.md) 定义的三级分级验收，不要求每次纯逻辑/文档改动都启动模拟器：

| 级别 | 触发边界 | 推荐命令 / 操作 | 重点验证项 |
| :--- | :--- | :--- | :--- |
| **L1 静检 + 单测** | 纯 Rust / Kotlin 领域状态机、格式化、文档与脚本改动 | `make ci` + `./gradlew :shared-ui:testDebugUnitTest` | 协议边界、脱敏、纯状态机与回归单测 |
| **L2 单 ABI 模拟器冒烟** | 改动 UI 布局/D-pad 焦点/抽屉、`androidMain` 平台胶水层、升级 Media3/Compose/JNA 依赖、变更 UniFFI 签名、或一组功能收尾发版前 | `./core/scripts/build-android.sh --debug --abi arm64-v8a`（x86 主机换 `x86_64`）+ `./gradlew :android-tv:installDebug -Pframa.abis=arm64-v8a` | `960×540dp` 布局/焦点走位、运行时无 `NoSuchMethodError`/`UnsatisfiedLinkError`、基础起播 |
| **L3 双真机验收** | 发公测/正式 Tag、改动 R8/ABI/OTA、或音视频解码/倍速/缓冲/低内存性能 | 全 ABI Release 包 + `make tv-smoke TV_TARGET=<内网或VPN IP>` + `make tv-ota` 2 分钟人工抽检 | 索尼 75X9500H（32 位 `armeabi-v7a` + 3 GB 内存 PSS/掉帧）与 TCL 85T7K（国行安装 + 4K HDR/DTS 音画与倍速手感） |

### 远程无扰真机冒烟规范（`scripts/tv-smoke.py`）

* **严禁公网裸露 ADB**：远程连接家里电视必须经由局域网或 Tailscale / WireGuard 等私有隧道，[scripts/tv-smoke.py](../../scripts/tv-smoke.py) 默认拒绝非私网/回环目标地址；电视平时保持熄屏待机即可，无需全天亮屏。
* **客厅无扰顺序（硬约束）**：`可选 WoL 唤醒 → adb connect → KEYCODE_WAKEUP → 记录原音量并强制媒体静音（stream 3 = 0）→ 清 logcat 并冷启动 → D-pad 巡检 + 采集 logcat/meminfo/gfxinfo/截图 → finally 兜底（强停应用 → 恢复原音量 → KEYCODE_SLEEP 息屏）`。
* **自动判 fail 条件**：logcat 命中 `FATAL EXCEPTION`、`UnsatisfiedLinkError`、`NoSuchMethodError`、`NoClassDefFoundError` 或包级 `ANR` / `Fatal signal` 时脚本以非 0 退出，输出脱敏报告与截图至临时目录（不污染仓库）。

---

## 5. 高频避坑

- **禁止在 `android-tv` 或 `shared-ui` 绕过 Rust Core 直连媒体服 REST API**：除媒体流/海报图片拉取经由 `EmbyOriginSafeHttp` 外，所有业务 API 一律经由 `EmbyRepository` 走 Rust Core。
- **遥控器长按与品牌键码差异**：兼容 `DPAD_CENTER` 与 `ENTER` 为确认键，兼容 `MENU` 与上下键呼出播放器控栏；退出播放与 `ON_STOP` 须可靠触发 `finishSession()` 串行等待 `Stopped` 落盘。
- **Compose TV 聚焦缩放切边与焦点锁死**：`LazyRow` / `LazyVerticalGrid` 内部卡片聚焦放大 `1.035x` 并采用 `drawWithContent` 内绘双环焦点框（不超出原始盒模型），仍须预留充足 `contentPadding`（网格 `top = 6dp`、影人画廊四向 `8dp`、首页右侧 `70dp`）与水平 `BringIntoViewSpec` 安全边距；浮窗/切服下拉/版本源弹窗打开时须由弹窗自身拦截水平逃逸按键与 `BACK`，严禁在非聚焦容器 `Box/Column` 上裸挂 `.focusProperties { canFocus = false }` 引发 Compose 1.7 焦点异常。
- **1080p（`960×540dp`）静态双栏页严禁无滚动硬塞**：须用 `BoxWithConstraints` 动态收敛二维码与间距，并在卡片 `padding` **外侧**挂载 `verticalScroll` 防止聚焦缩放切边。
- **严禁在包含 `LazyColumn` 的播放器抽屉外层挂载 `Modifier.height(IntrinsicSize.Min)`**：Compose `SubcomposeLayout` 不支持固有尺寸测量会直接触发运行时崩溃；左右双区等高背景/分割线应通过 `drawBehind` 配合 `heightIn(min, max)` 绘制。
