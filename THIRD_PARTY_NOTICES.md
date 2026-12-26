# Third-Party Licenses & Notices

## License Boundary: Source Code vs. Prebuilt Android TV APKs

- **Frama Source Code** in this repository is licensed under the **Mozilla Public License 2.0 (`MPL-2.0`)** — see [LICENSE](LICENSE).
- **Prebuilt Android TV APKs** published via GitHub Releases combine Frama's MPL-2.0 source code with `org.jellyfin.media3:media3-ffmpeg-decoder` (distributed under **GNU GPL v3.0**) and `ass-media` / `libass-android` (whose native `libass.so` statically bundles **FriBidi 1.0.16** under **GNU LGPL v2.1**).
- Accordingly, under **MPL-2.0 Section 3.3 (Distribution of a Larger Work)**, the combined prebuilt Android TV APK binaries are distributed under **GPL-3.0** (while Frama's own source files remain available under **MPL-2.0**). Pinned upstream source repositories and rebuild/relink instructions are documented below.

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
| **AndroidX Core KTX / Activity Compose** | `1.15.0` / `1.10.1` | Apache-2.0 | https://android.googlesource.com/platform/frameworks/support |
| **Coil 3** (`coil-compose`, `coil-network-okhttp`) | `3.2.0` | Apache-2.0 | https://github.com/coil-kt/coil |
| **OkHttp** | `4.12.0` | Apache-2.0 | https://github.com/square/okhttp |

### Rebuilding & Relinking Copyleft Native Components

To modify and relink `media3-ffmpeg-decoder` (`libffmpegJNI.so`) or `libass-android` / `FriBidi` (`libass.so`) into Frama's Android TV APK:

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
3. **Rebuild the Frama APK from source** (see [CONTRIBUTING.md](CONTRIBUTING.md); the build automatically bundles both `LICENSE` and `THIRD_PARTY_NOTICES.md` into `assets/licenses/` inside the APK):
   ```bash
   ./core/scripts/build-android.sh
   ./gradlew :android-tv:assembleRelease
   ```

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

Both [LICENSE](LICENSE) and this `THIRD_PARTY_NOTICES.md` file are bundled inside every released Android TV APK under `assets/licenses/` alongside preserved `META-INF/AL2.0` and `META-INF/LGPL2.1` notices.

- **MPL-2.0**: [LICENSE](LICENSE)
- **Apache-2.0**: https://www.apache.org/licenses/LICENSE-2.0
- **GNU GPL v3.0**: https://www.gnu.org/licenses/gpl-3.0.txt
- **GNU LGPL v2.1**: https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt
- **MIT (Expat / libass-android / HarfBuzz)**: https://opensource.org/license/mit
- **ISC (libass)**: https://opensource.org/license/isc-license-txt
