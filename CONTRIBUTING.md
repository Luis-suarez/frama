# Contributing to Frama

Thank you for your interest in contributing to **Frama 帧影**!

Before submitting code or documentation changes, please review [AGENTS.md](AGENTS.md) for the repository's architecture boundaries, coding guardrails, and commit conventions.

## Prerequisites

- **Rust** (`stable`, with `rustfmt` & `clippy`) and Android targets:
  ```bash
  rustup target add armv7-linux-androideabi aarch64-linux-android x86_64-linux-android
  cargo install cargo-ndk --locked
  ```
- **JDK 17**
- **Android SDK (API 35)** and **Android NDK** (set `ANDROID_HOME` / `ANDROID_NDK_HOME` or `local.properties`)
- **Python 3** (stdlib only, for guardrail scripts)

## First-Time Build & Local Tests

1. Build Rust native `.so` libraries and generate UniFFI Kotlin bindings (**required before running Gradle Android tasks**):
   ```bash
   # All 3 Android ABIs (armeabi-v7a, arm64-v8a, x86_64):
   ./core/scripts/build-android.sh --debug

   # Or a single ABI for fast local emulator iteration:
   ./core/scripts/build-android.sh --debug --abi arm64-v8a
   ```
2. Run the full static & Rust test gate:
   ```bash
   make lint && make test
   ```
3. Run Kotlin / Android unit tests and assemble the Android TV APK:
   ```bash
   ./gradlew :shared-domain:jvmTest :shared-state:jvmTest :shared-ui:testDebugUnitTest :android-tv:assembleDebug
   # If you built a single ABI above, pass -Pframa.abis=arm64-v8a
   ```

> Release builds without a local `keystore.properties` automatically fall back to Android debug signing so contributors can test R8 shrinking locally.

## Architecture & Commit Guardrails

- **No platform leakage in `commonMain`**: `shared-ui/src/commonMain/` must never import `uniffi.*`, `android.*`, `androidx.media3.*`, `androidx.tv.*`, or `SurfaceView`.
- **Single HTTP/API path**: all media-server REST traffic flows through Rust Core (`emby-api` / `emby-core`).
- **Do not commit generated AI/IDE files**: `CLAUDE.md`, `GEMINI.md`, `.cursor/`, `.claude/`, `.codex/` are generated locally via `make dev-tools` and gitignored.
- **Conventional Commits**: use prefixes such as `feat:`, `fix:`, `docs:`, `refactor:`, `perf:`, `test:`, `ci:`, `chore:`.
- **Bug fixes**: include a failing regression test before applying the fix.

## License

Contributions to Frama source code are licensed under the [Mozilla Public License 2.0](LICENSE).
