# Frama 帧影 · 文档导航

> 本仓库采用**极简活文档拓扑**：每份活跃文档严格控制行数上限，由 `make docs-lint`（[scripts/check-docs-layout.py](../scripts/check-docs-layout.py)）强制校验目录结构、状态头、行数上限、全仓零死链与退役术语反污染。

---

## 权威文档地图

| 文档 | 状态 | 行数上限 | 定位 |
| :--- | :--- | :---: | :--- |
| [AGENTS.md](../AGENTS.md) | 权威入口 | — | 人工与 AI 共用规范总入口、路由表、协作 7 守则与红线 |
| [architecture.md](architecture.md) | 活跃架构 | 220 行 | 目标硬件画像、双轨全端架构、状态机拆分、视口现实与目录结构 |
| [pitfalls.md](pitfalls.md) | 活跃避坑 | 160 行 | 跨模块高频避坑速查卡（按 `##` 分章归类） |
| [specs/rust-core-spec.md](specs/rust-core-spec.md) | `active` | 260 行 | Rust Core Workspace、Emby API、UniFFI 边界、扫码配服与脱敏规范 |
| [specs/android-tv-spec.md](specs/android-tv-spec.md) | `active` | 260 行 | CMP 模块分层、`PlayerEngine`、Media3 硬件调优、10-foot TV UI 与遥控器规范 |
| [specs/apple-native-spec.md](specs/apple-native-spec.md) | `active` | 260 行 | Apple 全端原生 SwiftUI 分层、LGPL `MPVKit` Metal/EDR 播放核、去 TV 化与商店合规规范 |
| [proposals/frontend-selection-research.md](proposals/frontend-selection-research.md) | `proposal` | — | 20+ 同类多端播放器前端选型调研归档（历史背景，非现网契约） |

---

## 维护约定

1. **禁止在 `docs/` 下随意新建散落文件**：所有新增规范必须放入 `docs/specs/`、标注 `> Status: active` 并在 `AGENTS.md` 路由表登记；未落地草案一律放 `docs/proposals/` 并标注 `> Status: proposal`。
2. **变更同步校验**：编辑文档或迁移架构后执行 `make docs-lint`；同步本地多 IDE 规则执行 `make dev-tools`。
3. **历史追溯**：精简或合并文档前的完整历史记录保留在版本控制记录中。
