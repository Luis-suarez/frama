# Apple 全端原生工程规范（`macOS + iOS / iPadOS`）

> Status: active

本规范约束 `apple/` 下统一原生 SwiftUI 工程（`FramaCoreKit` / `FramaPlayerKit` / `FramaSharedUI` / `FramaMac` / `FramaiOS` 及 `FramaTVStub` 预留壳）的模块边界、LGPL 合规构建、去 TV 化产品契约与安全红线。

---

## 1. 模块分层与目录拓扑

```text
apple/
├── Package.swift                 # Swift 6 统一包清单（FramaCoreKit / FramaPlayerKit / FramaSharedUI / FramaMac）
├── project.yml                   # XcodeGen 真源（生成 FramaApple.xcodeproj：FramaMac / FramaiOS / FramaTVStub）
├── Artifacts/
│   └── EmbyCoreFFI.xcframework/  # core/scripts/build-apple.sh 产出的多架构 Rust Core 静态库与 C FFI 头
├── Sources/
│   ├── FramaCoreKit/             # UniFFI Swift 生成绑定、Actor 线程安全客户端、Keychain 主密钥、同源图片缓存、Bonjour 发现与脱敏器
│   ├── FramaPlayerKit/           # PlayerEngine 契约：macOS 为 FramaMpvDynamic (LGPL MH_DYLIB · Metal/EDR + libass)，iOS 为 FramaFFmpegDynamic (纯 LGPL-2.1 MH_DYLIB) + 原生 AVSampleBufferDisplayLayer/AudioRenderer (4K HDR/DV + MKV + 全格式 PiP)
│   ├── FramaSharedUI/            # Obsidian Cinema 设计系统、@MainActor 协调器（GenerationToken 防竞态）与共享自适应 SwiftUI 视图
│   ├── FramaMac/                 # macOS 14+ 原生桌面壳（沉浸式标题栏、菜单快捷键、Float on Top、拖拽字幕、防休眠、Sparkle 2）
│   ├── FramaiOS/                 # iOS / iPadOS 17+ 原生移动壳（16:9 竖屏伴随/横屏影院/iPad 分栏、手势、PiP、AirPlay、灵动岛、扫码推 TV）
│   └── FramaTVStub/              # tvOS 17+ 预留薄壳（仅保留协议挂载点，待真机 HDR/DV/AFR 验证前不铺设业务 UI）
├── Resources/
│   ├── macOS/                    # Info.plist、FramaMac.entitlements、PrivacyInfo.xcprivacy、AppIcon
│   └── iOS/                      # Info.plist、FramaiOS.entitlements、PrivacyInfo.xcprivacy、LaunchScreen
├── Tests/
│   ├── FramaCoreKitTests/        # UniFFI 桥接、Keychain 密封、四服契约、脱敏、TV 代理剥离与推 TV 互通单测
│   ├── FramaPlayerKitTests/      # 零 --enable-gpl 二进制断言、4K HDR10+ASS+多音轨 MKV 硬解、倍速、截帧与 10 轮退播零泄漏单测
│   └── FramaSharedUITests/       # 儿童模式四重隔离、异步竞态 GenerationToken、快捷键防误触与多视口 2x 渲染快照测试
└── scripts/
    ├── package-macos-app.sh      # 构建签名 Frama.app（内嵌 LGPL 动态 Frameworks + Sparkle + PrivacyInfo）与公证级 DMG
    └── verify-apple-compliance.sh # 核验二进制零 GPL 标志、动态库 rpath、Info.plist、PrivacyInfo.xcprivacy 与签名完整性
```

---

## 2. 开源与 App Store 合规生死线

1. **零 `--enable-gpl` 与双端精确 LGPL 机制**：
   - `macOS`：通过 `apple/scripts/build-mpv-dynamic-xcframework.sh` 将 `MPVKit 1.1.1` 的 29 个非 GPL 切片重新链接为真正的 Universal `MH_DYLIB` 动态共享库 `FramaMpvDynamic.framework`（嵌入 `Frama.app/Contents/Frameworks/`），主可执行文件 `FramaMac` 内含 **0 字节**静态 LGPL 代码并允许终端用户自由替换该动态库后重签名，满足 LGPL-2.1 与 LGPL-3.0（`gmp`/`nettle`）§4(d)(1) Shared Library 条款。
   - `iOS / iPadOS`（App Store FairPlay 合规轨）：**严禁链接** `FramaMpvDynamic` 或任何含 GPL / LGPL-3.0（`gmp`/`nettle`/`gnutls`）/ 第三方加密库的二进制切片；通过 `apple/scripts/build-ios-ffmpeg-lgpl21.sh` 从官方 FFmpeg 7.1.1 源码交叉编译纯净 **LGPL-2.1** 动态库 `FramaFFmpegDynamic.xcframework`（`--disable-gpl --disable-version3 --disable-nonfree --disable-gnutls --disable-openssl --disable-gmp`，所有外部 HTTPS/鉴权/302 由 Rust Core `frama-proxy` 本地回环处理），配合苹果原生 `AVSampleBufferDisplayLayer`（VideoToolbox 硬件直通 4K HDR10/HLG/Dolby Vision `dvh1` 与全格式 MKV 原生 PiP）及 `AVSampleBufferAudioRenderer`（DTS/TrueHD/EAC3/AAC/FLAC 硬件时钟同步与 0.5x~3.0x 变速不变调）。
   - **App Store 出口加密合规备案**：虽然 iOS FFmpeg 禁用了一切外部 TLS/加密，但静态链接的 `EmbyCoreFFI.xcframework` 内含公开开源的 `rustls`、`XChaCha20-Poly1305` 与 `PBKDF2-HMAC-SHA256`（用于 HTTPS 与 `.frama` 加密备份）；首次提审 App Store 前须按 **EAR §742.15(b)** 向 BIS/NSA 提交公开可用开源加密软件 TSU 一次性通告邮件，完成备案后方可声明免除出口合规审批（`ITSAppUsesNonExemptEncryption = false`）。
   - 全链路**严禁**引入 `MPVKit-GPL`、`Libmpv-GPL`、`Libavcodec-GPL`、`Libsmbclient` 或任何 `--enable-gpl` 构建；由 `scripts/check-arch-guards.py`、`verify-apple-compliance.sh` 与运行时 `avutil_configuration()` 三重拦截。
2. **分发机制平台双轨锁死**：
   - `iOS / iPadOS`（App Store & TestFlight FairPlay 合规轨）：**严禁**实现任何应用内二进制热更新，**严禁**链接 `Sparkle` 或 `FramaMpvDynamic`；声明 `NSFaceIDUsageDescription`、24-bit 无 Alpha `AppIcon-1024.png`（`color_type = 2`），且所有离线媒体缓存目录与落盘文件必须设置 `URLResourceValues.isExcludedFromBackup = true`（App Store Guideline 2.5.1）。
   - `macOS`（Developer ID 公证 Universal DMG + Sparkle 2 直发轨）：明确采用 Apple 公证签名的 Universal `.dmg` 与 `Sparkle 2`（合法曲线公钥 `SUPublicEDKey` EdDSA + SHA-256 强校验）分发，内嵌独立可替换 `MH_DYLIB` `FramaMpvDynamic.framework`；源码级以 `#if canImport(Sparkle) && !FRAMA_MAC_APP_STORE` 隔离更新框架，不混杂半成品 Mac App Store 配置。
3. **隐私清单与自定义备份文件类型**：双端均内置完备 `PrivacyInfo.xcprivacy`（`NSPrivacyTracking = false`）、导出 `.frama` 加密备份专属 UTI `io.github.luissuarez.frama.backup` 及第三方开源许可归属。

---

## 3. 去 TV 化产品契约与架构边界

1. **网络单向经由 Rust Core**：`FramaSharedUI`、`FramaMac`、`FramaiOS` 与 `FramaPlayerKit` **严禁**绕过 `FramaCoreKit` 直接拼接 Emby / Jellyfin / Plex / 飞牛 REST 路径；海报与背景图必须经 `OriginSafeImageLoader` 强制携带 `maxWidth=360` / `maxWidth=1280`，同源按需注入认证头、跨源 `302` 严格剥离。
2. **跟随系统网络（零 App 内代理）**：Apple 全端不提供按服务器独立代理 UI，统一走系统网络栈与分流工具；导入源自 Android TV 的 `.frama` / `FRAMA-CFG-V1:` 迁移包时必须调用 `import_encrypted_config_for_apple` 自动剥离 TV 局域网代理；仅在「向客厅 Android TV 推送配置」向导中可选附带经 `validate_tv_proxy_url` 校验的 TV 专用无密码 HTTP 代理。
3. **原生配服与反向推 TV**：严禁在 Mac / iPhone / iPad 上展示配服二维码让自己扫；首推原生直填表单（支持 iCloud Keychain 自动填充）+ `NWBrowser` Bonjour 局域网发现 + 剪贴板智能解析 + `ASWebAuthenticationSession` Plex OAuth + 调用 `push_server_to_lan_tv` 向客厅 Android TV `lan-pairing` 端点一键推送服务器配置。
4. **个人空间与儿童模式四重隔离**：默认「个人空间」（常态顶栏不展示冗余空间徽章），开启「儿童模式」后顶栏显式提示家长保护，并在片库浏览、全局搜索、离线缓存、Now Playing / 灵动岛及历史导航栈执行严格访问门禁隔离。

---

## 4. 播放管线、轻透视觉与交互铁律

1. **状态机精准拆分**：选源记忆、10～15 秒节流上报、离线队列 `Compare-And-Guard` 与跨集连播上下文归 `FramaCoreKit`；帧级传输态、Metal EDR（`CAMetalLayer.wantsExtendedDynamicRangeContent = true`）、`libass` 字幕渲染、逐秒进度条、音量/亮度手势留在 `FramaPlayerKit` 与原生视图层，严禁逐帧跨 UniFFI。
2. **轻透影院播控规范**：唤出播控时画面中央 60%–70% 保持 `0%` 遮罩；上下边缘采用轻柔指数渐变（顶 ≤ `0.50`、底 ≤ `0.62`）配合双层文字暗投影，确保落日/雪地高光画面清晰可读；iPhone 横屏与 iPad 播控抽屉收敛为右侧 `~304pt` 圆角液态毛玻璃浮卡（四边留空，含分季「选集」）。
3. **原生键鼠、手势与防误触**：
   - `macOS`：完整菜单栏与快捷键（`Space`、`←/→`、`↑/↓`、`F`、`M`、`H` 纯净态、`⌘K` Spotlight、`⌘N` 添加服、`⌘,` 设置、`⌘S` 无损截帧），当焦点位于任何文本输入框或 IME 组合态时**严禁**误触播放快捷键；播放时持 `IOPMAssertion` 防显示器休眠，暂停/退播即刻释放。
   - `iOS / iPadOS`：全部交互热区 ≥ `44×44pt`；iPhone 竖屏采用上方 `16:9` 视频 + 下方选集/音轨伴随面板，横屏切换无边影院并避让灵动岛安全区；支持左滑亮度、右滑音量、双击 `±10s`、长按 `2.0x` 临时快播、防误触锁屏、PiP、AirPlay、后台仅音频听剧与 5G 蜂窝画质三档保护。

---

## 5. 高频避坑

- **禁止链接系统或 Homebrew GPL 版 `ffmpeg`/`libmpv`**：Homebrew 默认编译含 `--enable-gpl` 与 `libx264/libx265`，打包或链接将直接触发 App Store 与 `MPL-2.0` 合规违例。
- **异步切服/切季/搜索竞态**：所有跨 Actor 异步加载必须绑定单调递增 `GenerationToken` 并在 `Task.isCancelled` 或旧代次返回时直接丢弃，严禁旧服务器响应覆盖新空间视图。
- **退播资源彻底释放与防主队列死锁**：关闭播放窗或切集前必须串行发出最终进度上报、吊销 `revoke_playback_relay` 本地回环句柄、释放 `IOPMAssertion` 并先注销 `mpv_set_wakeup_callback(handle, nil, nil)` 再调用 `mpv_terminate_destroy`；**严禁**在 `@MainActor` 主线程上通过 `secondaryQueue.sync { mpv_terminate_destroy(handle) }` 阻塞等待，否则 `libmpv` macOS 后端清理时向 `dispatch_get_main_queue()` 同步派发会引发双向死锁。
- **Rust `staticlib` 与 `Libdovi` 符号隔离**：构建 `EmbyCoreFFI.xcframework` 时必须对各架构 `libemby_core.a` 执行 `clang -r -nostdlib -Wl,-exported_symbols_list` 单对象预链接，仅暴露 `_uniffi_*`/`_ffi_*`，防止与 `Libdovi.framework` 产生 `_rust_eh_personality` 冲突。
- **`libmpv` 字幕投影别名与小窗图形字幕护栏**：`libmpv` 中 `--sub-shadow-color` 即 `--sub-back-color` 别名，非底框态严禁设为 `#00000000` 否则阴影完全透明消失；macOS 迷你小窗通过 `sub-visibility=no` 切换 SwiftUI 文本字幕时，必须按 codec 排除 PGS / VobSub / DVB 图形字幕防止小窗字幕消失。
- **iOS `FFmpegSampleBufferBackend` 非零续播、故障态与预卷帧**：初始起播 `startPositionSec > 0.25s` 执行 `performDemuxSeekLocked(..., flushDecodeSide: false)` 必须同步更新 `decodeSerial = currentSerial`（否则所有包因 serial 不匹配被静默丢弃黑屏）；收到 `.failed` 后必须传 `notifyState: false` 防止滞后 `.paused` 覆盖错误恢复面板；DV Passthrough `DoNotDisplay` 预卷帧严禁计入起表帧数。
- **Xcode 27 Swift Build 打包产物隔离**：使用 `--scratch-path` 隔离构建产物并在 `package-macos-app.sh` 中用 `install_name_tool -delete_rpath` 剥离编译机 `/Applications/Xcode` 与 `/Users/` 绝对 `LC_RPATH`；`VStack` 滚动监听必须挂在 `.background(...)` 中避免 0 高 `GeometryReader` 引入顶部 `spacing` 黑带。
- **`XcodeGen` 严禁用顶层 `info:` / `entitlements:` 指向手写文件**：`project.yml` 顶层 `info:` 与 `entitlements:` 会在 `xcodegen generate` 时用默认模板覆盖磁盘文件；必须改在 `settings.base` 下通过 `INFOPLIST_FILE` 与 `CODE_SIGN_ENTITLEMENTS` 只读引用。
- **`libmpv` C 回调 UAF 与旋屏 `wid` 悬空指针陷阱**：传入 `mpv_set_wakeup_callback` 的桥接对象必须通过 `Unmanaged.passRetained`（+1 引用）持有，并在 `mpv_set_wakeup_callback(handle, nil, nil)` 与 `mpv_terminate_destroy(handle)` 全部完成后才能 `release()`；`wid` 必须绑定由 `MpvMetalPlayerEngine` 自身强持有的持久 `renderMetalLayer`，严禁直接传入会随 SwiftUI 视图重建释放的临时 `NSView`/`UIView` 裸地址。
- **离屏 UI 快照严禁用 `SwiftUI.ImageRenderer`**：`ImageRenderer` 不支持渲染 `ScrollView` 与 `NSViewRepresentable`（会输出黄底禁止占位图标）；自动化 2x Retina 截图必须通过离屏 `NSWindow` + `NSHostingView` + 主线程 `RunLoop` 布局刷新 + `cacheDisplay(in:to:)` 导出。
- **Sparkle 2 沙盒签名严禁使用 `codesign --deep`**：持有 `com.apple.security.network.client` 的沙盒 App 必须移除 `Sparkle.framework/.../Downloader.xpc`，并按 `Installer.xpc` → `Autoupdate` → `Updater.app` → `Sparkle.framework` → `FramaMpvDynamic.framework` → `FramaMac` → `Frama.app` 由内向外逐层签名。
- **离线大文件排除 iCloud 备份与 `.part` 断点续传**：`Application Support/Frama/OfflineCache` 根目录及每个落盘媒体/外挂字幕文件必须标记 `isExcludedFromBackup = true`，防止数 GB 影片挤爆用户 iCloud 触发 App Store 2.5.1 拒审；下载写入 `.part` 并在恢复时携带 `Range: bytes=<offset>-` 校验 `206 Partial Content`。
- **Keychain 瞬态不可用 Fail-Closed 儿童锁**：`ParentalPinVault` 必须明确区分 `errSecItemNotFound` 与受保护数据暂未解锁（`errSecInteractionNotAllowed`），遇到 Keychain 暂不可读时一律按已加锁 Fail-Closed 处理，严禁把瞬态读取失败误判为“未启用儿童锁”。
- **macOS 零后台双开 `AVPlayer` 与真实剧集直播**：macOS 常规播放只驱动 `libmpv + CAMetalLayer`，仅在用户点击画中画（PiP）时按需移交至 `AVPlayer` 并在关闭 PiP 时归还 `mpv`，避免双倍解码带宽与双音频竞争；真实媒体服首页返回 `Episode` 续播卡或直接点击未进详情的 `Series` 时，必须识别 `seriesId` 并自动拉取分集后再调用 `resolveApplePlayback`。
- **单实例 `CAMetalLayer` 代次化销毁串行门与 iOS 冷启动零抢占音频**：复用同一 `MpvMetalPlayerEngine` 快速切集时，新会话 `load()` 前必须通过带 `pendingTeardownSequence` 的 `awaitPendingShutdownIfNeeded()` 等待后台 `mpv_terminate_destroy` 彻底释放 MoltenVK/Metal Swapchain，防止新旧实例并发绑定同一 `wid`；iOS 冷启动仅允许 KVO `AVAudioSession.outputVolume` 并保持 `AVPlayer.volume == 1.0` 单位增益（配合 `MPVolumeView` 调硬件音量），严禁在未实际起播前调用 `AVAudioSession.setActive(true)` 打断后台音乐。
- **macOS 触控板自然滚动归一化、3.5mm 有线耳机拔出监听与多文件同拖排序**：`NSEvent.scrollWheel` 调音量须过滤 `event.momentumPhase != []` 惯性尾帧并乘以 `event.isDirectionInvertedFromDevice ? -1.0 : 1.0`；拔耳机自动暂停除监听 `kAudioHardwarePropertyDefaultOutputDevice` 外，还须监听当前默认设备的 `kAudioDevicePropertyDataSource`（`'hdpn'` 切换）；Finder 多文件拖入或打开须收集全部文件并按「视频 → 外挂字幕 → `.frama` 备份」排序后再顺序执行。
- **状态机正交隔离（独立异步域、零默认假片头、睡眠定时互斥）**：真实媒体服/离线分集模型默认 `introStartSec`/`introEndSec` 必须为 `nil`（仅由服务端章节或用户校准覆盖）；点击详情演职员跳片库须使用独立 `.personFilmography` 代次域，避免被新挂载的 `CinemaLibraryView.task`（`.libraryBrowse` 域）覆盖作废；睡眠定时设为「播完本集」时必须抑制片尾 5 秒连播倒计时，且音量/倍速等瞬态短 HUD 严禁重置用户已点的「看完片尾」会话标志。
- **macOS 沙盒 `.app` 严禁裸调 SwiftPM `Bundle.module`**：SwiftPM 自动生成的 `resource_bundle_accessor.swift` 仅检查 `.app` 根目录（不查 `Contents/Resources/`）与编译期绝对路径（会被 App Sandbox 拦截），直接 `SIGTRAP` 闪退；共享模块资源必须经 `FramaSharedResources.bundle` 优先查找 `Bundle.main.resourceURL`，再回退 `.app` 根与构建同级目录。
- **iOS 动态 FFmpeg Framework 的 Clang Explicit Modules 头文件与链接去重陷阱**：Xcode 16+/27 启用 Explicit Modules 扫描时，Framework `Headers/` 下的 FFmpeg 子目录头不能直接 `#include "libavutil/..."`，必须在打包脚本中重写为 `#include <FramaFFmpegDynamic/libavutil/...>`；同时 `libavcodec.a` 与 `libswscale.a` 均含内部符号 `_ff_init_half2float_tables`，构建单一大 `MH_DYLIB` 时严禁对两者同时 `-force_load`（对 `libswscale.a` 仅按需显式 `-u` 导出符号并配合 `-exported_symbols_list` 隐藏私有 `_ff_*`）。
- **iOS `AVSampleBufferDisplayLayer` 卡顿与非标片源黑屏陷阱（真机实测）**：单线程同步 `av_read_frame()` 在 4K HDR 代理流抖动下会迅速耗尽 `displayLayer` 内部队列导致持续卡顿，且 MKV 缺失真实 DTS、负 B 帧 DTS 压平或 H.264 High10 / Full-Range `yuvj420p` / 黑白 `gray8` / 隔行 / MPEG-2 / VC-1 硬塞压缩直通会触发 VideoToolbox `err=-12906` 与永久黑屏。须将网络预读（`demuxQueue`，48 MiB / 12s 有界环形缓冲）与解码入队（`decodeQueue`，严格遵守 `isReadyForMoreMediaData` 背压 + 自动 Rebuffering）解耦；除 Dolby Vision P5/P8 外默认走 `libavcodec + AV_HWDEVICE_TYPE_VIDEOTOOLBOX`（`thread_count = 1` 防帧线程抢锁）零拷贝 `CVPixelBuffer`（完整附着 BT.2020/PQ/HLG/MDCV/CLLI），对 VT 不支持的格式与运行时失败直接/熔断切换多核 CPU 软解并直出 `NV12` / `P010` / `Gray8->NV12`。
