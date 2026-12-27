# Frama 帧影 · 工程协作总则（Single Source of Truth）

> 本文件是人工与所有 AI Agent（Antigravity / Codex / Claude / Cursor / Copilot / Gemini）共用的**唯一规范真源**。
> 本地多工具适配文件由 `make dev-tools`（[scripts/setup-dev-tools.py](scripts/setup-dev-tools.py)）自动生成并被 `.gitignore` 忽略；**严禁手改生成文件或将 `.claude/` / `.codex/` / `.cursor/` / `CLAUDE.md` / `GEMINI.md` 提交入库**。

---

## 1. 规范精准路由表（禁止全量通读）

修改代码前，**按改动路径只读对应规范**，并在开工说明中列出**实际已读取的文件路径**（严禁仅看目录或链接就宣称已读）：

| 改动范围 | 必读规范（`Status: active`） |
| :--- | :--- |
| 全局架构、模块边界、跨端分工、里程碑 | [docs/architecture.md](docs/architecture.md)、[docs/pitfalls.md](docs/pitfalls.md) |
| `core/`（Rust Core、Emby API、SQLite、扫码配服、UniFFI） | [docs/specs/rust-core-spec.md](docs/specs/rust-core-spec.md)、[docs/pitfalls.md](docs/pitfalls.md) |
| `shared-ui/`、`android-tv/`（CMP UI、D-pad 焦点、Media3 播放、真机性能） | [docs/specs/android-tv-spec.md](docs/specs/android-tv-spec.md)、[docs/pitfalls.md](docs/pitfalls.md) |
| `apple/`（macOS + iOS/iPadOS 原生 SwiftUI、FramaCoreKit、FramaPlayerKit LGPL） | [docs/specs/apple-native-spec.md](docs/specs/apple-native-spec.md)、[docs/pitfalls.md](docs/pitfalls.md) |
| `docs/`、`AGENTS.md`、`scripts/`、`Makefile` | [docs/README.md](docs/README.md)、[scripts/check-docs-layout.py](scripts/check-docs-layout.py) |

> `docs/proposals/` 存放调研报告与未落地提案（`> Status: proposal`），已由 `.cursorindexingignore` 排除后台索引，**不得作为现网实现契约**。

---

## 2. 协作 7 守则

1. **方案先行**：编写非琐碎功能代码前，先给出简明方案与改动文件清单，确认后再动工。
2. **明确验收与失败条件**：任何实施计划必须同时写清**可验证的验收标准**和**明确失败条件**。
3. **需求模糊先澄清**：遇到会实质影响架构或用户体验的歧义，先问关键问题，不靠臆测硬写。
4. **原子变更不留半成品**：按独立职责拆分原子提交；涉及跨文件联动的重构或契约变更一次完成，不留损坏的中间态。
5. **Bug 修复先写复现测试**：修 Bug 必须先补能稳定复现该问题的单测，再修复至测试通过。
6. **交付附边缘案例与验证**：完成后列出关键边缘案例、实际执行的验证命令与结果（未跑过的验证绝不宣称通过）。
7. **纠错即沉淀**：被纠正或踩实真机坑后，把教训精炼写入对应规范的「高频避坑」或 [docs/pitfalls.md](docs/pitfalls.md)，不堆零散过程报告。

---

## 3. 本地命令并发、分级验收与资源护栏

本项目同时包含重型 **Rust (`cargo`)** 与 **Kotlin / Gradle (CMP)** 工具链，必须遵守以下资源与验收约束，避免 CPU 打满/OOM 或盲目跑模拟器拖慢迭代：

1. **全量测试独占执行**：运行全量 `cargo test`、`./gradlew check` 或 `make ci` 时，严禁同时并行启动其他编译、Lint 或重型测试进程。
2. **构建与检查最多 2 路并发**：任何时候（含子代理与后台任务）严禁叠加 ≥ 3 个重型构建/编译/静态检查进程。
3. **局部优先、收尾全量**：开发迭代期仅运行改动 crate / 模块的定向测试；提交与收尾前必须运行全量 `make lint && make test`。
4. **三级分级验收矩阵（不搞“每次修改必跑模拟器”）**：
   * **L1 静检 + 单测（每次提交必跑）**：文档/规范、CI/脚本、纯 Rust 协议/SQLite/业务逻辑、纯 Kotlin 领域模型与状态机改动 → 执行 `make ci` + 定向 `./gradlew :shared-ui:testDebugUnitTest`，**无需启动模拟器**。
   * **L2 单 ABI 模拟器冒烟（命中边界再跑）**：改动 Compose 布局/D-pad 焦点/弹窗抽屉、`Media3PlayerEngine`/网络拦截/OTA 平台胶水层、升级 Media3/Compose/JNA 等运行时依赖、变更 UniFFI 导出签名，或一组功能收尾准备发版前 → 用单 ABI Debug 构建（`./core/scripts/build-android.sh --debug --abi <host-abi>` + `-Pframa.abis=<host-abi>`）在 Android TV AVD 跑核心链路冒烟。
   * **L3 双真机实测（仅发版前或硬件专项改动）**：发公测/正式 Tag、改动 R8 混淆/32 位 ABI/OTA 安装、或改动音视频解码/倍速/缓冲/低内存性能 → 全 ABI Release 包结合 `make tv-smoke`（[scripts/tv-smoke.py](scripts/tv-smoke.py)，远程唤醒前强制静音、测完恢复音量并自动息屏）与代表性 32 位低内存 TV / 4K HDR TV（参考验证机型：索尼 75X9500H / TCL 85T7K）2 分钟人工音画抽检；**严禁将电视 ADB `5555` 端口直接映射到公网**（仅允许局域网或 Tailscale/WireGuard 等私网隧道）。
5. **运行环境分工**：ARM64 Linux 主机（`linux/aarch64`）负责本地文档/架构守卫与 `core/` 原生 `cargo` 编译测试；Android NDK 三架构 `.so` 交叉编译与 CMP APK 打包由 GitHub Actions（`ubuntu-latest` `x86_64`）或本地开发机完成。

---

## 4. 不可逾越的架构与安全红线

以下红线由 [scripts/check-arch-guards.py](scripts/check-arch-guards.py) 和 [scripts/check-docs-layout.py](scripts/check-docs-layout.py) 在 `make lint` 与 CI 中强制拦截：

1. **`commonMain` 纯净性**：`shared-ui/src/commonMain/` **严禁**出现 `import uniffi.`、`import android.`、`import androidx.media3.`、`import androidx.tv.` 或 `SurfaceView`。UniFFI JNA 适配层严格封装在 `androidMain`（及未来 `desktopMain`）。
2. **网络访问单向经由 Rust Core**：`shared-ui/` 与 `android-tv/` 严禁绕过 `EmbyRepository` 直接拼接 Emby API 端点发起 HTTP 请求。
3. **状态机精准拆分**：业务级播放会话与策略状态机（选源、默认轨策略、10～15 秒节流上报、离线队列）归 Rust Core；播放器传输态、帧级音画同步、字幕渲染、每秒进度条与长按 Seek 预览必须留在各端原生 `PlayerEngine` / UI 层，**严禁高频逐帧跨 UniFFI**。
4. **Rust 统一 HTTP 客户端**：除 `emby-api` 统一客户端构造模块外，严禁在业务 crate 中裸调 `reqwest::Client::new()` 或 `reqwest::get(...)`，所有请求必须携带规范 `X-Emby-Authorization`、超时与 302 策略。
5. **全链路凭据脱敏**：严禁在日志、错误消息、崩溃上报或测试夹具中明文输出 Emby Token、密码或含 `api_key=` 的原始 URL。
6. **Emby 风控友好**：严禁后台全库扫库或批量预拉未点击页面的详情；海报图 URL 必须强制携带 `maxWidth` 缩放参数。

---

## 5. 开源协作与提交规范

* **开源协议**：全仓遵循 `MPL-2.0`（[LICENSE](LICENSE)），包名锁定 `io.github.luissuarez.frama`。
* **分支与提交**：以 `main` 为主干，采用短特性分支与 **Conventional Commits**（`feat:` / `fix:` / `docs:` / `refactor:` / `chore:` / `ci:` / `test:`）。
* **提交前自检**：修改文档或架构后必跑 `make docs-lint`；修改源码后必跑 `make lint && make test`。
