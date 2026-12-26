# Changelog

All notable changes to **Frama 帧影** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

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
