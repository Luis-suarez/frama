# Changelog

All notable changes to **Frama 帧影** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.1] - 2026-12-26

### Added
- **Automatic Startup Update Prompt & Top-Bar Badge**:
  - Silently checks for new releases 4 seconds after Home loads (12-hour success cooldown, never blocks cold start, never interrupts playback, and stays silent offline).
  - Lights up a subtle gold dot on the top-bar **设置** tab when an update is available, and displays a focus-locked obsidian prompt (`立即更新 / 稍后提醒 / 忽略此版本`, with top-priority `BACK` interception) on first discovery of each new version.
  - Added **启动时自动检查更新** toggle in Settings → **离线与关于** (enabled by default).
- **Official Tokyo OTA Mirror with Automatic GitHub Failover**:
  - Defaults to the official OCI Tokyo static manifest (inline per-APK `sha256` in a single request, zero GitHub API rate-limiting) with seamless fallback to GitHub Releases whenever the mirror is unreachable or incomplete.
  - Added automated release mirror sync workflow (`.github/workflows/publish-ota-mirror.yml`) triggered strictly on published non-prerelease GitHub Releases, independently re-verifying SHA-256 and signing certificate fingerprints before atomically updating `latest.json`.

### Fixed
- Registered bundled `LICENSE` and `THIRD_PARTY_NOTICES.md` APK assets via the AGP 8 Variant API (`addGeneratedSourceDirectory`) to eliminate Gradle 8 implicit-dependency errors on Release `lintVital` tasks.
- Updated release signing verification to support Android SDK Build-Tools 37+ `apksigner` certificate digest labels while validating every signer certificate against the pinned release fingerprint.

## [0.1.0] - 2026-12-26 (Public Preview)

### Added
- **Unified 4-Server Media Support**:
  - **Emby** (verified extensively on 32-bit low-memory & 4K HDR Android TVs), **Jellyfin**, **Plex** (including 4-digit PIN auth), and **fnOS / 飞牛影视** (web-client protocol compatibility).
  - Multi-profile local family isolation (`emby-store` SQLite WAL + `XChaCha20-Poly1305` at-rest credential encryption), LAN QR-code pairing with obsidian mobile H5, and PBKDF2/XChaCha20 encrypted config transfer.
  - Per-server multi-route probing with identity verification & 60s cooldown, plus per-account passwordless HTTP proxy with fail-closed routing.
- **10-Foot Living-Room TV UI & D-pad Navigation**:
  - Frameless floating top bar, dynamic full-bleed home stage with shelf scroll/focus memory, 2×5 full-screen library hub preview (zero-request reuse for top libraries + 240ms debounced on-demand load), 6-column zero-recompose poster wall, full-bleed episode detail backdrop, and single-white-focus remote ergonomics.
- **High-Spec Playback & Subtitle Pipeline**:
  - Media3 (ExoPlayer) hardware decoding + FFmpeg audio extension (DTS / TrueHD / EAC3 software PCM fallback & Sonic playback speed), `ass-media` (`libass`) complex ASS/SSA overlay preserving 4K HDR/DV `SurfaceView`, PGS bitmap scaling/tinting, real-time audio (`±500ms`) & subtitle (`±10s`) offsets, online remote subtitle search/download (Emby/Jellyfin), per-series intro/outro skip persistence, and ISO HLS playback.
  - Local loopback streaming relay (`frama-proxy`) with cross-origin 302 credential stripping and per-session isolated HTTP/2 pooling.
  - Dual-generation Auto Frame Rate (AFR) matching (Android 9/10 & Android 11+), device hardware capability probe, and redacted local playback failure diagnostics.
  - Offline playback progress queue with Compare-And-Guard reconciliation and SHA-256 verified in-app OTA updates.

### Known Limitations
- Prebuilt Android TV APKs bundle `org.jellyfin.media3:media3-ffmpeg-decoder` (GPL-3.0) and statically linked `FriBidi` (LGPL-2.1); see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- Per-account proxy currently supports passwordless HTTP proxies (`http://host:port`) only.
- Jellyfin, Plex, and fnOS integrations are in public beta; fnOS relies on web-client protocol compatibility rather than an official public API.
