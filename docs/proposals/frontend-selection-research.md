# Frama 帧影 · 多端播放器前端选型深度调研报告（历史归档）

> Status: proposal
> 说明：本文件为立项期的 20+ 同类产品前端调研归档。已敲定的现网架构契约以 [../architecture.md](../architecture.md) 与 [../specs/android-tv-spec.md](../specs/android-tv-spec.md) 为准。

---

## 一、 同类主流产品前端技术栈全景调研

下面汇总了目前 Emby / Jellyfin / Plex / 综合流媒体圈内口碑和活跃度最高的 **20+ 款代表产品**，按前端架构路线归类：

### 1. 各端原生 UI + 共享核心 / 独立开发派（体验天花板）

| 产品 | 支持平台 | 前端 UI 技术栈 | 播放内核 | 核心观察 |
| :--- | :--- | :--- | :--- | :--- |
| **Stremio**（开源） | Win / Mac / Linux / Android / Android TV / iOS / Web | **Rust `stremio-core` 共享核心** + **Qt (桌面)** + **React (Web)** + **Kotlin / Compose (Android TV)** | `mpv` / `libVLC` / `ExoPlayer` | 最贴近 Frama 思路的开源标杆：核心全在 Rust，前端按平台各取最优 |
| **Infuse**（商业） | iOS / iPadOS / macOS / tvOS / visionOS | **纯苹果原生（Swift / Obj-C / Metal）** | 深度魔改 FFmpeg + VideoToolbox | 放弃安卓和 Windows，把苹果生态做到极致 |
| **VidHub**（商业） | iOS / macOS / tvOS / Android / Android TV | **苹果原生 + 安卓原生分栈适配** | FFmpeg / mpv + 原生硬解（AVFoundation / Media3） | 商业团队靠人力分端维护，缺 Windows |
| **VLC**（开源） | 全平台 | **C/C++ `LibVLC` 核心** + **各端原生 UI**（Kotlin / Swift / Qt） | `LibVLC` | 跨端只共享 C/C++ 核心，UI 坚持各端原生 |
| **Jellyfin 官方**（开源） | Android TV / Apple / Desktop / Web | **分端独立**：Android TV 用 **Kotlin (Leanback/Compose)**，Apple 用 **SwiftUI (`Swiftfin`)**，桌面用 **C++/Qt 套 Web (`JMP`)** | Android TV 用 `Media3`，Swiftfin 用 `VLCKit`，桌面用 `mpv` | 开源社区也承认 TV 端不能靠 WebView 混过去 |
| **AfuseKt / AfuseKtV** | Android / Android TV | **Kotlin + Jetpack Compose** | `ExoPlayer` / `mpv` | 安卓与 TV 端原生质感极佳 |
| **Yamby** | Android / 平板 | **Kotlin / Material 3** | `ExoPlayer` / `mpv` | 轻量、响应极快 |
| **ChaiChaiEmbyTV**（开源） | Android TV | **Kotlin + Jetpack Compose for TV** | `Media3 (ExoPlayer)` + FFmpeg 扩展 | 个人开发者靠原生 Compose 很快做出丝滑遥控器体验 |
| **IINA / SenPlayer / Forward** | 苹果生态 | **Swift / AppKit / SwiftUI** | `libmpv` / `KSPlayer` | 苹果端全部转向 SwiftUI |

### 2. Flutter 单一跨端派（单人/小团队多端效率最高）

| 产品 | 支持平台 | 前端 UI 技术栈 | 播放内核 | 核心观察 |
| :--- | :--- | :--- | :--- | :--- |
| **Fladder**（开源） | Android / iOS / Win / Mac / Linux / Web / TV | **Flutter (Dart)** | `media_kit` (`libmpv`) | 目前最火的开源全端 Jellyfin 前端 |
| **Plezy**（开源） | Android / iOS / Win / Mac / Linux / TV | **Flutter (Dart)** | `media_kit` (`libmpv`) | 支持 Plex / Emby / Jellyfin，跨端一致性强 |
| **Moonfin**（开源） | Mobile / Desktop / Android TV / 智能电视 | **Flutter (`Moonfin-Core`)** + 智能电视单独 Web/BrighterScript | `mpv` / 原生桥接 | 核心端用 Flutter，但 Tizen/webOS/Roku 仍要单写壳 |
| **Kazumi**（开源） | Android / Win / Mac / Linux / iOS | **Flutter (Dart)** | `media_kit` (`libmpv` + Anime4K) | 证明了 Flutter + `libmpv` 在桌面与手机上的高生产力 |
| **iPlay**（开源） | Android / iOS / Win / Mac / Xbox | **Flutter (Dart)** + 原生桥接 | `mpv` / 原生 | 多端覆盖面广 |

### 3. React Native 跨端派（前车之鉴：TV 大屏翻车重灾区）

| 产品 | 支持平台 | 前端 UI 技术栈 | 播放内核 | 核心观察 |
| :--- | :--- | :--- | :--- | :--- |
| **Plex（2025 统一重写版）** | iOS / Android / Android TV / Fire TV / tvOS | **React Native** | 原生播放器桥接 | 行业著名反面教材：2025 年重写后在手机和 TV 上因海报网格滚动掉帧、起播黑屏、焦点卡顿遭到大量差评 |
| **Streamyfin**（开源） | iOS / Android / Android TV | **React Native + Expo (TS)** | `MPVKit` + Android TV `ExoPlayer` | 手机端体验不错，但 TV 端仍需针对性接入原生播放器与焦点补丁 |

### 4. WebView / Qt / 纯 Rust 桌面派

| 产品 | 支持平台 | 前端 UI 技术栈 | 播放内核 | 核心观察 |
| :--- | :--- | :--- | :--- | :--- |
| **Emby Official Theater** | 全端（含 LG webOS / 三星 Tizen） | **HTML5 / Web UI** + 各端原生壳 | 原生解码器 / `mpv` | 兼容老电视系统无敌，但动画质感和焦点手感明显偏“网页味” |
| **Kodi**（开源） | 全平台 | **C++ 自绘 UI 引擎** | 自研 VideoPlayer (FFmpeg) | 强但架构极重，不适合个人现代项目模仿 |
| **Tsukimi / JellyPilot / Tiny Player**（开源） | Linux / Windows / macOS | **Rust (`GTK4-rs` / `iced` / `GPUI`)** | `mpv` / GStreamer | 纯 Rust UI 目前只活在桌面端，无一例成功打通手机与 TV |

---

## 二、 候选方案横向对比与选型结论

| 对比维度 | **方案 1（最终定案）：V1 直接 CMP 起步（Android TV / 手机 / Windows）+ Apple 统一 SwiftUI（tvOS / iOS / macOS）** | **方案 2：Flutter（全程单代码库）** | **方案 3：各端全原生**（Compose + SwiftUI + Rust/Qt） | **方案 4：React Native / WebView** |
| :--- | :--- | :--- | :--- | :--- |
| **Android TV 遥控器 D-pad 焦点** | ⭐⭐⭐⭐⭐ 亲儿子（`FocusRequester` / `focusGroup` / `onPreviewKeyEvent`） | ⭐⭐⭐ 需大量手写 2D 空间焦点与恢复逻辑 | ⭐⭐⭐⭐⭐ 亲儿子 | ⭐⭐ 快速按方向键易丢焦、掉帧 |
| **索尼 75X9500H（3GB/Android 9）流畅度** | ⭐⭐⭐⭐⭐ 原生 ART + Baseline Profiles，无 JRE 开销 | ⭐⭐⭐ 较吃内存，Android 9 上需回退 Skia | ⭐⭐⭐⭐⭐ 最优 | ⭐⭐ JS 线程 + 桥接开销大 |
| **视频硬解 / HDR / 杜比视界融合** | ⭐⭐⭐⭐⭐ Android 用原生 `SurfaceView + Media3/mpv`；Apple 全系走原生 `SwiftUI + KSPlayer/MPVKit` Metal/EDR；仅 Windows 桌面需处理 `libmpv` 叠层 | ⭐⭐⭐ Texture/PlatformView 叠层与 DV/字幕坑较多 | ⭐⭐⭐⭐⭐ 最优 | ⭐⭐⭐ 需桥接原生模块 |
| **多端 UI 复用与桌面代价** | ⭐⭐⭐⭐ 两套高质量 UI 覆盖全 6 端（Windows 需打包精简 JRE 约 60～120 MB） | ⭐⭐⭐⭐⭐ 5 端 UI 复用 90%+（仍缺 Apple TV） | ⭐ 维护 3～4 套界面 | ⭐⭐⭐⭐ 复用高但 TV/桌面体验差 |
| **Apple 生态（tvOS / iOS / macOS）** | ⭐⭐⭐⭐⭐ 统一原生 SwiftUI + UniFFI Swift 绑定，完美避开 macOS JRE 与 CMP Desktop 叠层坑 | ❌ 官方不支持 tvOS | ⭐⭐⭐⭐⭐ SwiftUI 原生 | ⭐⭐⭐ `react-native-tvos` 边缘化 |

最终落地决策已写入 [../architecture.md](../architecture.md)。
