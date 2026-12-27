# Frama 帧影 · 系统架构总览

> **项目名称**：**Frama 帧影** · 为大屏幕而生的全端播放器
> **仓库与协议**：`https://github.com/Luis-suarez/frama`（Public / `MPL-2.0`）
> **Android 包名**：`io.github.luissuarez.frama` ｜ **主视觉图标**：[frama-concept-c.svg](../assets/icons/frama-concept-c.svg)

---

## 1. 目标硬件画像与演进边界

### 1.1 Android TV 首要真机目标

| 设备 | 芯片与架构 | 系统与关键 ABI | 内存/存储 | 适配重点 |
| :--- | :--- | :--- | :--- | :--- |
| **索尼 75X9500H** | MediaTek MT5895/MT5893 | Android 9/10（API 28/29）<br>**用户态多为 32 位（`armeabi-v7a`）** | 3 GB / 16 GB | 必须支持 `minSdk=28` 与 `armeabi-v7a`；严控海报图内存与重组开销防 OOM |
| **TCL 85T7K** | MediaTek MT9653/MT5879 | Android 11/12（API 30/31）<br>**国行实测用户态亦为 32 位（`armeabi-v7a`）** | 4 GB / 32 GB+ | 85 寸 MiniLED；保障 4K HDR/DV 走 MediaCodec 硬解与高码率缓冲；APK 必须含 `armeabi-v7a` |

### 1.2 版本路线与公测范围红线

| 阶段 | 目标平台 | 核心交付 | 明确不做（防蔓延） |
| :--- | :--- | :--- | :--- |
| **首发阶段（`v0.1.0` Android TV 公测）** | Android TV（CMP `androidTarget()` 起步） | Emby / Jellyfin / Plex / 飞牛四服统一接入、局域网扫码配服（暗曜石 H5）、精工影院大屏 UI（6 列零重组海报墙 / 2×5 媒体库速览）、多用户空间隔离与 LAN 加密迁移、离线进度 Compare-And-Guard、片头尾跳过/字幕音频偏移/外挂字幕搜索、`Media3 + libass` 特效字幕（保 4K HDR/DV）、双代 AFR 自动帧率匹配、设备能力探针与本地脱敏播放失败采样、白名单 Rust `frama-proxy` 本地媒体中继、按账号独立无密码 HTTP 代理、正式签名与 OTA `SHA256SUMS` 强校验 | `libmpv` 双核、弹幕、聚合搜索、网盘/本地扫库刮削、手机/桌面/Apple UI |
| **近期演进（Android TV 深化）** | Android TV | 依托已落地的脱敏诊断采样收集 ≥100 真实失败样本，达门槛后条件式评估 `libmpv` 容灾核（4 步串行换核、32 位互斥）；社区四服实战加固；按需扩展代理能力（如认证代理 / SOCKS5）、可选独立线程弹幕与可选 E2EE 纯配置同步（媒体服进度仍以服务端为真源） | 样本未达门槛前不合入默认 `libmpv`；24 个月内不做 WebDAV / 115 / AList 扫库刮削与插件市场 |
| **稳定里程碑（Android TV 正式版）** | Android TV | 多轮双真机长稳压测、异常自愈与性能收敛，达成 Android TV 正式稳定里程碑 | 不偏离本地/私人影院播放器核心边界 |
| **远期规划（单端闭环全端扩展）** | 全端扩展 | ① **Android 手机/平板**（复用 `:shared-domain`/`:shared-state`）；② **Apple 统一原生 SwiftUI**（`macOS + iOS/iPadOS` 优先落地，`tvOS` 预留壳层待真机/社区验证后发布）；③ **Windows** 降级为 PoC 选项（W1/W3 裁决） | 绝不并行多端铺摊子；Windows 不硬扛 Swing Airspace |

---

## 2. 双轨全端总体架构

采用 **「Rust Core（确定性业务单一事实源）+ 双轨前端（CMP 覆盖 Android/Windows + SwiftUI 覆盖 Apple 全系）+ 各端原生播放管线」**：

```mermaid
flowchart TB
    subgraph CMP["CMP 阵营（Android TV 起步 → Android 手机 / Windows）"]
        DomainState["shared-domain + shared-state<br/>(纯 Kotlin 领域契约 / 播放器接口 / 会话与多用户状态机，零 Compose/Android)"]
        CommonUI["shared-ui / commonMain<br/>(设计系统 / D-pad 焦点 / 页面)"]
        DomainState --> CommonUI
        subgraph ATV["androidMain + android-tv 壳（首发）"]
            ATVShell["MainActivity / Leanback / Coil 3 限额 / UniFFI JNA 适配层"]
            M3["主力核: Media3PlayerEngine (ExoPlayer + FFmpeg + libass)"]
            MPV["条件容灾核: MpvPlayerEngine (达样本门槛后按需评估)"]
            ATVShell --> M3
            ATVShell -.-> MPV
        end
        WinDesk["远期 PoC: desktopMain (Windows / Linux)<br/>优先 W3 (mpv 自绘 OSD) 规避 Airspace"]
        CommonUI --> ATVShell
        CommonUI -.-> WinDesk
    end

    subgraph Apple["Apple 阵营（全端扩展：macOS + iOS/iPadOS 优先，tvOS 预留壳层）"]
        AppleUI["SwiftUI (macOS / iOS / tvOS)<br/>macOS: FramaMpvDynamic (LGPL MH_DYLIB · Metal/EDR + libass)<br/>iOS/iPadOS: FramaFFmpegDynamic (LGPL-2.1 · VideoToolbox + AVSampleBufferDisplayLayer)"]
    end

    subgraph Bridge["跨语言绑定层（严禁 commonMain 依赖 JNA）"]
        UniFFIJNA["UniFFI Kotlin (JNA)<br/>仅在 androidMain / desktopMain 适配"]
        UniFFISwift["UniFFI Swift 原生绑定"]
    end

    subgraph Core["Rust Core Workspace (core/)"]
        API["emby-api (reqwest + rustls)"]
        CoreFacade["emby-core (业务会话 / 四服适配 / 策略状态机)"]
        Store["emby-store (SQLite WAL + 静态加密 + 离线队列)"]
        Proxy["frama-proxy (白名单本地回环流式中继)"]
        Pair["lan-pairing (局域网扫码 HTTP)"]
        CoreFacade --> API
        CoreFacade --> Store
        CoreFacade --> Proxy
        CoreFacade --> Pair
    end

    ATVShell --> UniFFIJNA
    WinDesk -.-> UniFFIJNA
    AppleUI -.-> UniFFISwift
    UniFFIJNA --> CoreFacade
    UniFFISwift --> CoreFacade
```

### 2.1 关键架构公理

1. **首版即 CMP 起步，零 Android 运行时损耗**：Android 走原生 ART（不带 JRE），共享 UI 写在 `commonMain`，后续扩手机与 Windows 无需二次迁移。
2. **Apple 全系采用统一原生 SwiftUI**：统一工程拆分为 `FramaCoreKit`（UniFFI Swift）+ `FramaPlayerKit`（macOS `FramaMpvDynamic` LGPL 动态库 / iOS `FramaFFmpegDynamic` LGPL-2.1 + `VideoToolbox` + `AVSampleBufferDisplayLayer`）+ `FramaSharedUI` + 平台薄壳，一次性消灭 macOS 打包 JRE 与 CMP Desktop 叠层/HDR 难题；按真机可测闭环优先落地 `macOS + iOS/iPadOS`（Rust Tier 1/2），`tvOS`（Tier 3）预留外壳待真机/社区实测 DV/HDR/AFR 后发布。
3. **状态机精准拆分**：业务级播放会话与策略状态机（选源容灾、默认轨规则、10～15 秒节流上报、离线重试、自动下一集）放 Rust Core；播放器传输态（`BUFFERING/PLAYING`）、帧级音画同步、字幕渲染、每秒进度条与长按 Seek 预览必须留在原生 `PlayerEngine` / UI 层。
4. **UniFFI JNA 严格隔离**：官方 `uniffi-bindgen` 生成的 Kotlin 代码依赖 JVM/Android 专属 JNA，`commonMain` 只定义纯 Kotlin 接口与模型，严禁 `import uniffi.*`。
5. **视频字节流绝不经过 Rust FFI**：Rust Core 解析出直连 URL 与轨道元数据后，由原生播放器直接拉流硬解。

---

## 3. 跨端视频视口现实与桌面预期

**视频视口不是简单 `expect/actual`，而是全项目难度最高的核心工程模块：**

| 阵营 | 播放内核与核心难点 | 验证与落地策略 |
| :--- | :--- | :--- |
| **Android TV / Android** | 当前主力核 `Media3` + FFmpeg 音频扩展 + `libass` 覆盖层；后续视分层失败样本达门槛后条件式评估 `libmpv` 容灾核 | 首版直接通过 `SurfaceView` 原生零叠层损耗落地；严禁将 HDR/DV 切给 `libmpv` |
| **Windows（PoC 选项）** | 必须接 `libmpv`；需处理 **Swing/AWT (`SwingPanel`) 与 Skiko Compose 透明 OSD 的 Airspace 图层穿透冲突**，且需接受 `jlink` JRE 体积（约 60～120 MB） | 从架构承诺降级为 **PoC 选项**：2 天验证 W1（透明顶层 OSD），不达标即切 **W3（Compose 浏览 + mpv 自绘 OSD）** |
| **Apple 全系** | `macOS` 采用独立可替换 `MH_DYLIB` `FramaMpvDynamic`（LGPL `libmpv` + Metal/EDR HDR + `libass`）；`iOS / iPadOS` 采用纯净 LGPL-2.1 `FramaFFmpegDynamic`（零 GPL / LGPL-3.0 / 外置 TLS）+ 原生 `VideoToolbox` + `AVSampleBufferDisplayLayer` / `AVSampleBufferAudioRenderer`（4K HDR10/HLG/Dolby Vision + 全格式 MKV 原生 PiP） | 先真机闭环交付 `macOS + iOS/iPadOS`（复用 70%～85% 底座），`tvOS` 预留壳层待真机验证后发布 |

---

## 4. Monorepo 目录拓扑

```text
frama/
├── AGENTS.md                        # 单一规范真源（make dev-tools 分发至各本地 IDE）
├── Makefile                         # 统一门禁入口（dev-tools / docs-lint / arch-check / lint / test / ci）
├── LICENSE                          # MPL-2.0
├── assets/icons/frama-concept-c.svg # 锁定主视觉图标
├── docs/                            # 极简活文档（见 docs/README.md）
├── scripts/                         # 零依赖工程守卫与运维脚本（setup-dev-tools / check-docs-layout / check-arch-guards / check-rust-licenses / serve-lan-ota / tv-smoke）
├── core/                            # Rust Workspace（emby-api / emby-store / frama-proxy / lan-pairing / emby-core）
├── shared-domain/                   # 纯 KMP 领域模型、EmbyRepository、PlayerEngine 与 OTA 契约（零 Compose/Android）
├── shared-state/                    # 纯 KMP 跨形态状态机（PlaybackSessionController、多用户/加密迁移协调器）
├── shared-ui/                       # CMP 共享 UI（commonMain Compose）与 androidMain 平台胶水层（UniFFI/Media3）
├── android-tv/                      # Android TV 启动壳（io.github.luissuarez.frama）
├── apple/                           # Apple 统一原生工程（FramaCoreKit / FramaPlayerKit / FramaSharedUI / FramaMac / FramaiOS）
└── .github/workflows/               # CI：Rust 交叉编译 + Android TV APK 与 Apple 原生构建打包流水线
```

---

## 5. 早期交付里程碑与开源合规

* **M1（链路打通）**：`emby-core` 登录与 Views + `cargo-ndk` 三架构 `.so` + `shared-ui(commonMain)` ↔ `androidMain(UniFFI)` ↔ `android-tv` + GitHub Actions 首次产包。
* **M2（最早真机播放）**：`Media3PlayerEngine` 起播/选轨/字幕/进度回传，无线 ADB 装入 TCL 85T7K 与索尼 75X9500H 实测。
* **M3（完整 TV 体验）**：局域网扫码配服、完整 6 页流程、多服切换、缓冲档位、原装遥控器全流程打磨。
* **M4（`v0.1.0` 公测首发）**：接入 Jellyfin / Plex / 飞牛四服、精工影院大屏视觉与 6 列零重组海报墙、双代 AFR 与本地脱敏诊断采样、按账号独立 HTTP 代理、断网重试与离线进度补发、正式签名防呆与自动化发版。
* **开源协议与组合分发**：仓库源码遵循 **`MPL-2.0`**（[LICENSE](../LICENSE)，文件级弱传染：核心源码修改须回馈开源，同时天然兼容 Apple App Store 且无需强制 CLA）。当前预构建 Android TV APK 因集成 `org.jellyfin.media3:media3-ffmpeg-decoder`（`GPL-3.0`）及静态内嵌 `FriBidi`（`LGPL-2.1`），其二进制发行版依 `MPL-2.0 §3.3`（Secondary License）与 `GPL-3.0` 条款分发，第三方许可与源码获取方式详见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)；未来 Apple App Store 分发时底层多媒体库强制采用 **LGPL / MIT / BSD** 构建（禁用 `--enable-gpl`）。
