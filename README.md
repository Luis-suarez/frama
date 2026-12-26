<div align="center">

<img src="assets/icons/frama-concept-c.svg" width="120" height="120" alt="Frama Logo" />

# Frama 帧影

**为大屏幕而生的全端私人影院播放器**<br />
*A cross-platform media player crafted for the big screen.*

[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-brightgreen.svg)](LICENSE)
[![CI](https://github.com/Luis-suarez/frama/actions/workflows/ci.yml/badge.svg)](https://github.com/Luis-suarez/frama/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Luis-suarez/frama?include_prereleases&label=Release)](https://github.com/Luis-suarez/frama/releases)

</div>

---

## 项目简介

**Frama 帧影**是一款开源（源码 `MPL-2.0`）的现代全端私人影院播放器，面向 **Emby、Jellyfin、Plex 与飞牛影视（fnOS）** 四大媒体服务器。项目从客厅大屏电视 10-foot 遥控器体验出发，兼顾 32 位低内存老电视流畅度与旗舰屏 4K HDR / 高码率直连播放表现，并以 Rust Core 为单一确定性业务事实源逐步扩展至多平台。

> **当前阶段（`v0.1.0` 公测首发）**：Emby 核心链路已在 32 位低内存电视与 4K HDR 旗舰电视上完成多轮实测；Jellyfin、Plex（含 4 位 PIN 快捷授权）与飞牛影视（fnOS）已完成协议接入与端到端自动化验证，欢迎在真实服务器与各类电视设备上体验并提交 Issue 反馈。

---

## 界面预览（Android TV 实机实拍）

<table>
  <tr>
    <td width="50%">
      <img src="assets/screenshots/home.jpg" alt="Frama 首页全出血剧照舞台与海报货架" />
      <p align="center"><b>首页大画幅剧照舞台与极简漂浮顶栏</b></p>
    </td>
    <td width="50%">
      <img src="assets/screenshots/libraries-hub.jpg" alt="Frama 媒体库 2×5 满屏速览" />
      <p align="center"><b>媒体库总览（左目录轨 + 右 2×5 满屏速览）</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="assets/screenshots/detail.jpg" alt="Frama 全出血宽银幕详情页与分集演职员" />
      <p align="center"><b>全出血宽银幕详情页、选集与演职员</b></p>
    </td>
    <td width="50%">
      <img src="assets/screenshots/player.jpg" alt="Frama 播放器控栏与规格信息" />
      <p align="center"><b>极简频次分层播控栏、规格徽章与预计结束时间</b></p>
    </td>
  </tr>
</table>

> *注：以上实拍截图中的影视海报、剧照与画面版权归各自原权利人所有，仅作客户端界面展示用途，不包含在项目源码的 MPL-2.0 授权范围内。*

---

## 核心特性（`v0.1.0`）

- **四大影视服务器统一接入与多成员隔离**
  - 同时管理多个 **Emby / Jellyfin / Plex（支持 4 位 PIN 快捷授权）/ 飞牛影视（fnOS）** 账号，顶栏一键快切服务器；
  - 本地家庭成员空间物理隔离，凭据以 `XChaCha20-Poly1305` 静态加密落盘；
  - 内置手机局域网扫码一键配对（暗曜石 H5）与局域网加密配置迁移（零凭据导出）。
- **客厅影院大屏视觉与 10-foot 遥控器体验**
  - 无框漂浮顶栏、全站 10-foot 舒适字号、严格 2:3 海报墙与右上角暗金评分角标、内绘双环纯白单焦点秩序；
  - 首页动态比例大画幅舞台 + 定行停靠货架与滚动记忆，媒体库总览支持 **2×5 满屏速览**（前 6 库零请求复用，第 7+ 库 240ms 防抖按需加载）；
  - 媒体库 **6 列满行零重组海报墙**（32 位 3 GB 老电视实测 P95 16ms 满 60 FPS）、进详情返回原位原焦恢复与单集全出血背景平铺。
- **高规格播放、特效字幕、独立代理与高频播控**
  - `Media3 (ExoPlayer)` 硬件直连 + `FFmpeg` 音频扩展（DTS / TrueHD / EAC3 自动软解防无声、Sonic 变速）+ `ass-media (libass)` 特效字幕覆盖层（保 4K HDR / 杜比视界直出，支持实时降级切回标准渲染）+ 蓝光 PGS 位图缩放染色 + ISO HLS 播放；
  - 默认启用白名单 Rust 本地回环媒体中继（`frama-proxy`，单会话 IP 隔离 HTTP/2 复用与 302 跨源凭据自动剥离），支持**按账号独立无密码 HTTP 代理**（Fail-Closed，绝不回退直连）；
  - 双代 **AFR 自动帧率匹配**（Android 9/10 & 11+）、设备硬件能力探针与本地脱敏播放失败诊断、按剧集自定义片头尾跳过、音画/字幕偏移微调、外挂字幕在线搜索热重载、断网离线进度 Compare-And-Guard 队列与 `SHA256SUMS` 强校验应用内 OTA 更新。

---

## 四服能力与已知限制

| 能力项 | Emby | Jellyfin | Plex | 飞牛影视（fnOS） |
| :--- | :---: | :---: | :---: | :---: |
| 账号密码登录 / 4 位 PIN 授权 | 密码 | 密码 | 4 位 PIN | 密码 |
| 多线路测速 / 按账号独立无密码 HTTP 代理 | ✅ | ✅ | ✅ | ✅ |
| 收藏行、收藏筛选与收藏切换 | ✅ | ✅ | — | ✅ |
| 合集筛选（BoxSet） | ✅ | ✅ | — | — |
| 演职员作品 / 年代筛选 / 只看未看 / 标记已看 | ✅ | ✅ | ✅ | ✅ |
| 章节与片头片尾自动识别 | ✅ | ✅ | ✅ | 手动自定义 |
| 多版本选源与外挂字幕加载 | ✅ | ✅ | ✅ | ✅ |
| 远程外挂字幕在线搜索下载 | ✅ | ✅ | — | — |
| 当前验证状态 | 双真机多轮验证 | 自动化 + 公测 | 自动化 + 公测 | 自动化 + 公测 |

> **说明**：
> - 飞牛影视（fnOS）官方暂无公开第三方 API 契约，当前接入基于其 Web 前端客户端协议兼容实现，随 fnOS 版本迭代可能需要跟进适配。
> - 按账号独立代理当前仅支持无密码 HTTP 代理（`http://host:port`），不支持带用户名/密码或 SOCKS5。

---

## 下载与安装（Android TV）

- **系统要求**：Android TV 9.0+（`minSdk = 28`）
- **下载地址**：前往 [GitHub Releases](https://github.com/Luis-suarez/frama/releases) 下载对应安装包与 `SHA256SUMS.txt`：
  - **`armeabi-v7a`**：主流 32 位用户态电视首选（体积最小；注意**许多 64 位芯片电视出厂系统仍为 32 位用户态**，如参考验证机型 Sony 75X9500H、国行 TCL 85T7K）。
  - **`arm64-v8a`**：64 位用户态 Android TV 盒子/电视（如 Shield TV、Apple Silicon Mac Android TV 模拟器）。
  - **`x86_64`**：64 位 x86 Android TV 模拟器 / `x86_64` Android TV 设备。
  - **`universal`**：包含全部三架构，不确定电视 ABI 时直接安装此包即可。
- **快速配服**：打开应用后直接用手机扫描电视屏幕左侧二维码，在同一局域网内完成服务器信息录入；Plex 用户可直接点击 4 位 PIN 码授权登录。

---

## 核心架构

采用 **「Rust Core（确定性业务单一事实源）+ 双轨前端 + 各端原生播放管线」** 架构：

| 模块 / 阵营 | 技术选型 | 定位与职责 |
| :--- | :--- | :--- |
| **共享内核（Core）** | **Rust (`core/`) + UniFFI** | Emby / Jellyfin / Plex / 飞牛四服协议适配、302 直链安全解析、`frama-proxy` 流式中继、SQLite WAL 加密持久化与离线队列、局域网扫码配服与全链路凭据脱敏 |
| **Android / Windows 阵营** | **Compose Multiplatform (CMP)** | 首发交付 Android TV（覆盖 `armeabi-v7a` + `arm64-v8a` + `x86_64`），领域模型与状态机下沉至 `:shared-domain` / `:shared-state`，后续平滑扩展 Android 手机与 Windows |
| **Apple 阵营（全端扩展）** | **统一原生 SwiftUI + KSPlayer / MPVKit** | 原生 SwiftUI（`macOS + iOS/iPadOS` 优先，`tvOS` 预留壳层待真机验证），直连 UniFFI Swift 绑定，LGPL 构建、零 JRE、原生 Metal/EDR HDR |
| **播放内核** | **Media3 (ExoPlayer) + FFmpeg + `libass`** | 通过抽象 `PlayerEngine` 接口解耦 UI 与内核；帧级音画同步、字幕渲染与传输态严格留在各端原生层；未来按真实失败样本门槛条件式评估 `libmpv` 容灾核 |

---

## 演进路线图（Roadmap）

- [x] **首发阶段（`v0.1.0` Android TV 公测）**
  - Emby / Jellyfin / Plex / 飞牛影视四服统一接入 + 局域网暗曜石 H5 扫码配服与加密配置迁移 + 家庭多成员隔离与离线进度保护 + 客厅影院大屏视觉（6 列零重组海报墙 / 2×5 媒体库速览）+ 片头尾跳过 / 字幕与音画偏移 / 外挂字幕搜索 + `Media3` 原生硬解（`FFmpeg` 音频软解 + `libass` 特效字幕 + 白名单 `frama-proxy` 本地媒体中继 + 按账号独立 HTTP 代理）+ 双代 AFR 自动帧率匹配与脱敏诊断采样 + 32 位老电视深度内存治理与 `SHA256SUMS` 强校验 OTA
- [ ] **近期演进（Android TV 深化与稳定收敛）**
  - 收集 ≥100 条真实播放失败样本并条件式评估 `libmpv` 容灾核（4 步串行换核、32 位互斥）、社区四服实战加固、按需扩展代理能力（如认证代理 / SOCKS5）/ 可选独立线程弹幕 / 可选 E2EE 纯配置同步（不引入网盘扫库刮削），并通过多轮双真机长稳压测收敛至 Android TV 正式稳定版
- [ ] **远期规划（单端闭环全端扩展）**
  - ① Android 手机/平板（CMP 共享领域与状态层）；② Apple 统一原生 SwiftUI（`macOS + iOS/iPadOS` 优先落地，`tvOS` 预留外壳待真机/社区验证后发布）；③ Windows PoC 裁决（优先 W3 规避 Airspace）

---

## 从源码构建与本地测试

### 环境依赖
- **Rust**（`stable`，含 `rustfmt` / `clippy`）+ Android 目标三元组 + `cargo-ndk`：
  ```bash
  rustup target add armv7-linux-androideabi aarch64-linux-android x86_64-linux-android
  cargo install cargo-ndk --locked
  ```
- **JDK 17**、**Android SDK（API 35）**、**Android NDK** 与 **Python 3**

### 构建与验证步骤

```bash
# 1. 编译 Rust 原生 .so 并生成 UniFFI Kotlin 绑定（执行 Gradle Android 任务前必跑）
./core/scripts/build-android.sh --debug               # 全 3 ABI
# 或单 ABI 快速本地调试：./core/scripts/build-android.sh --debug --abi arm64-v8a

# 2. 运行文档拓扑、架构守卫、Rust 许可白名单与全量 Rust / 脚本单测
make lint && make test

# 3. 运行 Kotlin / Android 单测并打包 Debug APK（单 ABI 需附带 -Pframa.abis=<abi>）
./gradlew :shared-domain:jvmTest :shared-state:jvmTest :shared-ui:testDebugUnitTest :android-tv:assembleDebug
```

> 本地未配置 `keystore.properties` 时，`:android-tv:assembleRelease` 会自动回退 Android Debug 签名便于本地验证 R8 混淆；更多规范详见 [CONTRIBUTING.md](CONTRIBUTING.md) 与 [AGENTS.md](AGENTS.md)。

---

## 文档与社区资源

- 🧭 [文档总导航](docs/README.md) ｜ 🤖 [工程协作总则（AGENTS.md）](AGENTS.md) ｜ 📝 [更新日志（CHANGELOG）](CHANGELOG.md)
- 📐 [系统架构总览](docs/architecture.md) ｜ ⚠️ [全局高频避坑](docs/pitfalls.md)
- 🦀 [Rust Core 工程规范](docs/specs/rust-core-spec.md) ｜ 📺 [Android TV & CMP 工程规范](docs/specs/android-tv-spec.md)
- 🤝 [贡献指南（CONTRIBUTING）](CONTRIBUTING.md) ｜ 🔒 [安全漏洞披露（SECURITY）](SECURITY.md) ｜ 📄 [第三方开源许可（THIRD_PARTY_NOTICES）](THIRD_PARTY_NOTICES.md)

---

## 开源协议与致谢

- **仓库源码许可**：本项目源代码遵循 [Mozilla Public License 2.0 (`MPL-2.0`)](LICENSE) 开源。
- **预构建 Android TV APK 组合分发声明**：GitHub Releases 发布的预构建 Android TV APK 内置了 `org.jellyfin.media3:media3-ffmpeg-decoder`（`GPL-3.0`）以及静态内嵌 `FriBidi`（`LGPL-2.1`）的 `ass-media`，因此该二进制发行版依据 **`MPL-2.0 §3.3` 与 `GPL-3.0`** 条款分发。完整依赖清单、上游固定版本源码链接及重编译/重链接指引见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- **致谢**：感谢 [AndroidX Media3](https://github.com/androidx/media)、[Jellyfin](https://github.com/jellyfin/jellyfin-androidx-media)、[libass-android (ass-media)](https://github.com/peerless2012/libass-android) / [libass](https://github.com/libass/libass)、[UniFFI](https://github.com/mozilla/uniffi-rs)、[Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform) 与 [Coil](https://github.com/coil-kt/coil) 等优秀开源项目。
