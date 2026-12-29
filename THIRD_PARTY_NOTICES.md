# Third-Party Licenses & Notices

## License Boundary: Source Code vs. Prebuilt Android TV & Android Mobile APKs

- **Frama Source Code** in this repository is licensed under the **Mozilla Public License 2.0 (`MPL-2.0`)** — see [LICENSE](LICENSE).
- **Prebuilt Android TV & Android Mobile APKs** published via GitHub Releases combine Frama's MPL-2.0 source code with `org.jellyfin.media3:media3-ffmpeg-decoder` (distributed under **GNU GPL v3.0**) and `ass-media` / `libass-android` (whose native `libass.so` statically bundles **FriBidi 1.0.16** under **GNU LGPL v2.1**).
- Accordingly, under **MPL-2.0 Section 3.3 (Distribution of a Larger Work)**, the combined prebuilt Android TV and Android Mobile APK binaries are distributed under **GPL-3.0** (while Frama's own source files remain available under **MPL-2.0**). Pinned upstream source repositories and rebuild/relink instructions are documented below.

---

## Android / Kotlin Runtime Dependencies

| Component | Version | License | Pinned Upstream Source / Notes |
| :--- | :--- | :--- | :--- |
| **Jellyfin AndroidX Media3 FFmpeg Decoder** (`org.jellyfin.media3:media3-ffmpeg-decoder`) | `1.8.0+1` | **GPL-3.0** | https://github.com/jellyfin/jellyfin-androidx-media/tree/v1.8.0%2B1 (statically linked FFmpeg built from pinned upstream submodule; full license: https://www.gnu.org/licenses/gpl-3.0.txt) |
| **AndroidX Media3** (`exoplayer`, `exoplayer-hls`, `datasource-okhttp`, `session`, `ui`) | `1.8.0` | Apache-2.0 | https://github.com/androidx/media/tree/1.8.0 |
| **ass-media / ass-kt** (`io.github.peerless2012:ass-media`, upstream `libass-android`) | `0.5.1` | MIT (wrappers) + bundled native libraries | https://github.com/peerless2012/libass-android/tree/v0.5.1 (Copyright (c) peerless2012, MIT)<br>Native libraries live in transitive artifact `io.github.peerless2012:ass-kt:0.5.1` (`libass.so` statically links):<br>• **libass** (ISC): https://github.com/libass/libass<br>• **FriBidi 1.0.16** (**LGPL-2.1**): https://github.com/fribidi/fribidi/tree/v1.0.16 (full license: https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt)<br>• **HarfBuzz** (MIT): https://github.com/harfbuzz/harfbuzz<br>• **FreeType** (FTL / GPLv2): https://freetype.org<br>• **libunibreak** (zlib): https://github.com/adah1972/libunibreak<br>• **fontconfig** (MIT / HPND): https://gitlab.freedesktop.org/fontconfig/fontconfig<br>• **Expat** (MIT, Copyright Thai Open Source Software Center Ltd, Clark Cooper & Expat maintainers): https://github.com/libexpat/libexpat (pinned in `libass-android v0.5.1` submodule) |
| **Java Native Access (JNA)** (`net.java.dev.jna:jna`) | `5.18.1` | **Apache-2.0** (dual-licensed `Apache-2.0 OR LGPL-2.1-or-later`; Frama elects Apache-2.0) | https://github.com/java-native-access/jna/tree/5.18.1 |
| **JetBrains Compose Multiplatform** | `1.8.0` | Apache-2.0 | https://github.com/JetBrains/compose-multiplatform |
| **Kotlin & kotlinx.coroutines** | `2.1.20` / `1.10.1` | Apache-2.0 | https://github.com/JetBrains/kotlin |
| **AndroidX Core KTX / Activity Compose / Lifecycle** | `1.15.0` / `1.10.1` / `2.8.7` | Apache-2.0 | https://android.googlesource.com/platform/frameworks/support |
| **AndroidX Compose Material 3 & WindowSizeClass** (`material3`, `material3-window-size-class`) | `1.3.2` | Apache-2.0 | https://android.googlesource.com/platform/frameworks/support |
| **AndroidX Browser (Chrome Custom Tabs)** (`androidx.browser:browser`) | `1.8.0` | Apache-2.0 | https://android.googlesource.com/platform/frameworks/support (Android mobile Plex OAuth) |
| **AndroidX CameraX** (`camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view`) | `1.4.2` | Apache-2.0 | https://android.googlesource.com/platform/frameworks/support (Android mobile TV QR pairing scanner) |
| **ZXing Core** (`com.google.zxing:core`) | `3.5.3` | Apache-2.0 | https://github.com/zxing/zxing (Pure-Java QR decoder for TV pairing scanner, zero proprietary Play Services) |
| **Coil 3** (`coil-compose`, `coil-network-okhttp`) | `3.2.0` | Apache-2.0 | https://github.com/coil-kt/coil |
| **OkHttp** | `4.12.0` | Apache-2.0 | https://github.com/square/okhttp |

### Rebuilding & Relinking Copyleft Native Components

To modify and relink `media3-ffmpeg-decoder` (`libffmpegJNI.so`) or `libass-android` / `FriBidi` (`libass.so`) into Frama's Android TV or Android Mobile APK:

1. **Clone the pinned upstream repository with all recursive submodules**:
   ```bash
   # Jellyfin Media3 FFmpeg decoder (GPL-3.0)
   git clone --recursive --branch v1.8.0+1 https://github.com/jellyfin/jellyfin-androidx-media.git

   # libass-android / ass-media (bundles FriBidi LGPL-2.1, libass, HarfBuzz, FreeType, libunibreak, fontconfig)
   git clone --recursive --branch v0.5.1 https://github.com/peerless2012/libass-android.git
   ```
2. **Apply modifications & publish replacement artifact(s) to Maven Local (recommended)**:
   - Note that `io.github.peerless2012:ass-media:0.5.1` contains Java/Kotlin wrapper classes only (`0` `.so` files) and depends transitively on `io.github.peerless2012:ass-kt:0.5.1` (which ships all `libass.so` / `libasskt.so` native binaries) plus `androidx.media3:media3-effect`.
   - Build and publish the modified `media3-ffmpeg-decoder` or `ass-kt` (and `ass-media`) AARs via `./gradlew publishToMavenLocal`, then prepend `mavenLocal()` to `dependencyResolutionManagement.repositories` in [settings.gradle.kts](settings.gradle.kts) so Gradle resolves your rebuilt artifact with full transitive metadata intact.
   - If you prefer direct local AAR files instead of `mavenLocal()`, exclude the upstream `io.github.peerless2012:ass-kt` module from `libs.ass.media` in [shared-ui/build.gradle.kts](shared-ui/build.gradle.kts) and add `files("/path/to/ass-kt-custom.aar")` while keeping `libs.ass.media` (and its `media3-effect` dependency) intact.
3. **Rebuild the Frama Android TV / Android Mobile APKs from source** (see [CONTRIBUTING.md](CONTRIBUTING.md); the build automatically bundles both `LICENSE` and `THIRD_PARTY_NOTICES.md` into `assets/licenses/` inside each APK):
   ```bash
   ./core/scripts/build-android.sh
   ./gradlew :android-tv:assembleRelease :android-mobile:assembleRelease
   ```

---

## Apple Native Runtime Dependencies (`apple/` — macOS + iOS / iPadOS)

For Apple distributions, Frama **strictly prohibits `--enable-gpl`** and enforces a strict platform compliance split:
- **macOS Notarized DMG & Sparkle Distribution**: Links all LGPL/permissive multimedia libraries exclusively through a single replaceable **`MH_DYLIB` dynamic shared framework** (`Frama.app/Contents/Frameworks/FramaMpvDynamic.framework`, built via `apple/scripts/build-mpv-dynamic-xcframework.sh` with 0 bytes statically linked into `FramaMac`), satisfying **LGPL-2.1 §6(b) & LGPL-3.0 §4(d)(1) (Shared Library Mechanism)**.
- **iOS / iPadOS App Store & TestFlight Distribution**: Does **NOT** link `FramaMpvDynamic` (zero `gmp` / `nettle` / `gnutls` / LGPL-3.0 code and zero third-party TLS/crypto libraries inside FairPlay packages); instead dynamically links **`FramaFFmpegDynamic.framework`** — a clean, reproducible **pure LGPL-2.1** build of **FFmpeg 7.1.1** (`--disable-gpl --disable-version3 --disable-nonfree --disable-gnutls --disable-openssl --disable-gmp`, built from official upstream source via `apple/scripts/build-ios-ffmpeg-lgpl21.sh`) paired with Apple native `VideoToolbox`, `AVSampleBufferDisplayLayer`, `AVSampleBufferAudioRenderer`, and `AVPictureInPictureController`.

| Component | Version | License | Upstream Source & Platform Scope |
| :--- | :--- | :--- | :--- |
| **FramaFFmpegDynamic** (`FFmpeg` `libavformat`, `libavcodec`, `libavutil`, `libswresample`, `libswscale` — pure LGPL-2.1, no TLS/crypto) | `7.1.1` | **LGPL-2.1-or-later** (iOS / iPadOS dynamic `MH_DYLIB` `.framework`; 0 GPL, 0 LGPL-3.0) | https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz (`SHA-256: 733984395e0dbbe5c046abda2dc49a5544e7e0e1e2366bba849222ae9e3a03b1`) — reproducible build via `apple/scripts/build-ios-ffmpeg-lgpl21.sh` |
| **FramaMpvDynamic** (from `MPVKit` non-GPL product; `*-GPL` & `Libsmbclient` excluded) | `1.1.1` | **LGPL-2.1-or-later / LGPL-3.0-or-later** (macOS replaceable `MH_DYLIB` `.framework` only) | https://github.com/mpvkit/MPVKit/tree/1.1.1 — verified via `avutil_configuration()` & Mach-O audit (`otool -L`) |
| **FFmpeg** (`libavcodec`, `libavdevice`, `libavfilter`, `libavformat`, `libavutil`, `libswresample`, `libswscale`) | `8.0` | **LGPL-2.1-or-later / LGPL-3.0-or-later** (macOS dynamic framework only) | https://git.ffmpeg.org/ffmpeg.git — VideoToolbox & AudioToolbox hardware-accelerated build |
| **libmpv** | `0.40+` | **LGPL-2.1-or-later** (macOS dynamic framework only) | https://github.com/mpv-player/mpv |
| **libplacebo** & **libdovi** | `7.387.0` / `3.3.2` | **LGPL-2.1-or-later** / **MIT** (macOS dynamic framework only) | https://code.videolan.org/videolan/libplacebo & https://github.com/quietvoid/dovi_tool |
| **GnuTLS** / **GMP** / **Nettle** / **Hogweed** | `3.8.11` / `6.3.0` / `3.10` | **LGPL-2.1-or-later** / **LGPL-3.0-or-later** (macOS dynamic framework only; excluded on iOS) | https://gitlab.com/gnutls/gnutls & https://gmplib.org |
| **OpenSSL** (`libssl`, `libcrypto`) | `3.3.5` | **Apache-2.0** (macOS dynamic framework only) | https://github.com/openssl/openssl |
| **libbluray** & **uchardet** | `1.3.4` / `0.0.8` | **LGPL-2.1-or-later** / **MPL-1.1** (macOS dynamic framework only) | https://code.videolan.org/videolan/libbluray |
| **libass** / **HarfBuzz** / **FriBidi** / **FreeType** / **libunibreak** | `0.17.5` | **ISC** / **MIT** / **LGPL-2.1-or-later** / **FTL** / **zlib** (macOS dynamic framework only) | https://github.com/libass/libass |
| **dav1d** / **uavs3d** / **Little-CMS 2** / **LuaJIT** | `1.5.3` / `1.2` / `2.17.0` / `2.1` | **BSD-2-Clause** / **BSD-3-Clause** / **MIT** / **MIT** (macOS dynamic framework only) | https://code.videolan.org/videolan/dav1d & https://github.com/uavs3/uavs3d |
| **MoltenVK** & **shaderc** | `1.4.2` / `2025.5.0` | **Apache-2.0** (macOS dynamic framework only) | https://github.com/KhronosGroup/MoltenVK |
| **Sparkle** (macOS only; excluded on iOS/iPadOS) | `2.11.1` | **MIT** | https://github.com/sparkle-project/Sparkle/tree/2.11.1 (EdDSA-verified macOS appcast updater) |

To replace or relink `FramaMpvDynamic.framework` with a user-modified LGPL `libmpv` / `FFmpeg` build on macOS, overwrite `Frama.app/Contents/Frameworks/FramaMpvDynamic.framework` with a compatible `MH_DYLIB` exporting `mpv_*` and `avutil_configuration`, then re-sign via `codesign --force --sign - Frama.app/Contents/Frameworks/FramaMpvDynamic.framework && codesign --force --sign - Frama.app`.

---

## Rust Core Dependencies (`core/`)

All transitive Rust crates in [core/Cargo.lock](core/Cargo.lock) are enforced in CI via [core/deny.toml](core/deny.toml) and [scripts/check-rust-licenses.py](scripts/check-rust-licenses.py) to use **MPL-2.0** or permissive licenses only (zero GPL/AGPL-only Rust crates). Key crates include:

| Crate | License | Purpose |
| :--- | :--- | :--- |
| `uniffi` | MPL-2.0 | Rust ↔ Kotlin / Swift FFI bindings |
| `tokio` / `axum` / `hyper` | MIT | Async runtime & local LAN pairing / media relay servers |
| `reqwest` / `rustls` / `webpki-roots` | MIT / Apache-2.0 / ISC / MPL-2.0 | TLS & HTTP client |
| `rusqlite` (bundled SQLite) | MIT / Public Domain | Local SQLite WAL persistence |
| `chacha20poly1305` / `pbkdf2` / `sha2` / `md-5` / `hmac` | MIT / Apache-2.0 | Credential encryption, config transfer & protocol digests |
| `ring` | ISC / OpenSSL / MIT (composite) | Cryptographic primitives via `rustls` |
| `encoding_rs` | Apache-2.0 / MIT / BSD-3-Clause | Text encoding utilities |
| `serde` / `serde_json` / `url` | MIT / Apache-2.0 | Protocol serialization & URL handling |

---

## Full License Texts & Bundled Notices

Both [LICENSE](LICENSE) and this `THIRD_PARTY_NOTICES.md` file are bundled inside every released distribution artifact:
- **Android TV / Android Mobile APKs**: `assets/licenses/` alongside preserved `META-INF/AL2.0` and `META-INF/LGPL2.1` notices.
- **macOS App & DMG**: `Frama.app/Contents/Resources/` alongside the embedded `FramaMpvDynamic.framework` and `Sparkle.framework` notices.
- **iOS / iPadOS App**: `Frama.app/` main bundle root alongside the in-app "开源许可与第三方声明" viewer and `FramaFFmpegDynamic.framework` (pure LGPL-2.1) notice.

- **MPL-2.0**: [LICENSE](LICENSE)
- **Apache-2.0**: https://www.apache.org/licenses/LICENSE-2.0
- **GNU GPL v3.0**: https://www.gnu.org/licenses/gpl-3.0.txt
- **GNU LGPL v2.1**: https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt
- **MIT (Expat / libass-android / HarfBuzz)**: https://opensource.org/license/mit
- **ISC (libass)**: https://opensource.org/license/isc-license-txt
