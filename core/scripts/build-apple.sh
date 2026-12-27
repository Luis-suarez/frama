#!/usr/bin/env bash
set -euo pipefail

# Build Rust emby-core static libraries for Apple native platforms (macOS Universal arm64 + x86_64,
# plus iOS / iOS Simulator / optional tvOS when corresponding Apple SDKs are installed),
# generate UniFFI Swift bindings, and assemble apple/Artifacts/EmbyCoreFFI.xcframework.
#
# Usage:
#   ./core/scripts/build-apple.sh                    # release, macOS Universal + auto-detected iOS SDKs
#   ./core/scripts/build-apple.sh --debug            # debug build for faster local iteration
#   ./core/scripts/build-apple.sh --macos-only       # build macOS slice(s) only (works with CommandLineTools)
#   ./core/scripts/build-apple.sh --with-tvos        # also include tvOS slices if AppleTVOS.sdk is installed

if [[ -d "${HOME}/.cargo/bin" ]]; then
  export PATH="${HOME}/.cargo/bin:${PATH}"
fi
if [[ -z "${DEVELOPER_DIR:-}" && -d "/Applications/Xcode.app/Contents/Developer" ]]; then
  export DEVELOPER_DIR="/Applications/Xcode.app/Contents/Developer"
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CORE_DIR="${ROOT_DIR}/core"
APPLE_DIR="${ROOT_DIR}/apple"
XCFW_OUT="${APPLE_DIR}/Artifacts/EmbyCoreFFI.xcframework"
SWIFT_GEN_OUT="${APPLE_DIR}/Sources/FramaCoreKit/Generated"

PROFILE="release"
MACOS_ONLY=0
WITH_TVOS=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug)
      PROFILE="debug"
      shift
      ;;
    --release)
      PROFILE="release"
      shift
      ;;
    --macos-only)
      MACOS_ONLY=1
      shift
      ;;
    --with-tvos)
      WITH_TVOS=1
      shift
      ;;
    -h|--help)
      echo "Usage: $0 [--debug|--release] [--macos-only] [--with-tvos]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "ERROR: build-apple.sh must be executed on macOS (Darwin)." >&2
  exit 1
fi

CARGO_FLAGS=()
PROFILE_DIR="debug"
if [[ "${PROFILE}" == "release" ]]; then
  CARGO_FLAGS+=(--release)
  PROFILE_DIR="release"
fi

TARGET_ROOT="${CARGO_TARGET_DIR:-${CORE_DIR}/target}"

has_rust_target() {
  local t="$1"
  if command -v rustup >/dev/null 2>&1; then
    rustup target list --installed 2>/dev/null | grep -qx "${t}"
  else
    [[ "${t}" == "aarch64-apple-darwin" || "${t}" == "x86_64-apple-darwin" ]]
  fi
}

ensure_rust_target() {
  local t="$1"
  if ! has_rust_target "${t}"; then
    if command -v rustup >/dev/null 2>&1; then
      echo "==> Installing missing Rust target: ${t}"
      rustup target add "${t}"
    else
      echo "ERROR: Missing Rust target ${t} and rustup is unavailable." >&2
      exit 1
    fi
  fi
}

has_apple_sdk() {
  local sdk="$1"
  xcrun --sdk "${sdk}" --show-sdk-path >/dev/null 2>&1
}

build_static_target() {
  local rust_target="$1"
  local deploy_env_var="$2"
  local deploy_min="$3"
  ensure_rust_target "${rust_target}"
  echo "==> Building emby-core staticlib (${PROFILE}) for ${rust_target} (${deploy_env_var}=${deploy_min})"
  (
    cd "${CORE_DIR}"
    if [[ "${PROFILE}" == "release" ]]; then
      REMAP_FLAGS="--remap-path-prefix=${HOME}=/Users/builder"
      if [[ -n "${CARGO_HOME:-}" ]]; then
        REMAP_FLAGS="${REMAP_FLAGS} --remap-path-prefix=${CARGO_HOME}=/cargo"
      fi
      REMAP_FLAGS="${REMAP_FLAGS} --remap-path-prefix=${ROOT_DIR}=/frama"
      env "${deploy_env_var}=${deploy_min}" \
        RUSTFLAGS="${RUSTFLAGS:+${RUSTFLAGS} }${REMAP_FLAGS}" \
        cargo build -p emby-core --lib --target "${rust_target}" "${CARGO_FLAGS[@]}"
    else
      env "${deploy_env_var}=${deploy_min}" \
        cargo build -p emby-core --lib --target "${rust_target}"
    fi
  )
  local out_lib="${TARGET_ROOT}/${rust_target}/${PROFILE_DIR}/libemby_core.a"
  if [[ ! -s "${out_lib}" ]]; then
    echo "ERROR: Static library missing after build: ${out_lib}" >&2
    exit 1
  fi
}

STAGE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/frama-apple-build.XXXXXX")"
trap 'rm -rf "${STAGE_DIR}"' EXIT
STAGE_SWIFT="${STAGE_DIR}/swift"
STAGE_HEADERS="${STAGE_DIR}/headers"
STAGE_ISOLATED="${STAGE_DIR}/isolated"
STAGE_SLICES="${STAGE_DIR}/slices"
STAGE_XCFW="${STAGE_DIR}/EmbyCoreFFI.xcframework"
STAGE_EXPORTS="${STAGE_DIR}/uniffi_exports.txt"
mkdir -p "${STAGE_SWIFT}" "${STAGE_HEADERS}" "${STAGE_ISOLATED}" "${STAGE_SLICES}"

# 1. Build unstripped host dylib & generate UniFFI Swift bindings + C FFI symbol allowlist
echo "==> Building unstripped host libemby_core.dylib for UniFFI Swift binding generation"
(
  cd "${CORE_DIR}"
  cargo build -p emby-core --lib
)
HOST_DYLIB="${TARGET_ROOT}/debug/libemby_core.dylib"
if [[ ! -s "${HOST_DYLIB}" ]]; then
  echo "ERROR: Unstripped host dylib missing: ${HOST_DYLIB}" >&2
  exit 1
fi

echo "==> Generating UniFFI Swift bindings"
(
  cd "${CORE_DIR}"
  cargo run -p emby-core --features bindgen-cli --bin uniffi-bindgen -- \
    generate \
    --library "${HOST_DYLIB}" \
    --language swift \
    --out-dir "${STAGE_SWIFT}"
)

for req_gen in "emby_core.swift" "emby_coreFFI.h" "emby_coreFFI.modulemap"; do
  if [[ ! -s "${STAGE_SWIFT}/${req_gen}" ]]; then
    echo "ERROR: Expected UniFFI output missing: ${STAGE_SWIFT}/${req_gen}" >&2
    exit 1
  fi
done

cp "${STAGE_SWIFT}/emby_coreFFI.h" "${STAGE_HEADERS}/emby_coreFFI.h"
cp "${STAGE_SWIFT}/emby_coreFFI.modulemap" "${STAGE_HEADERS}/module.modulemap"

# Extract exact UniFFI C ABI export allowlist so Mach-O single-object prelinking hides
# internal Rust std symbols (e.g. _rust_eh_personality), avoiding duplicate-symbol collisions
# with other Rust-backed static frameworks such as MPVKit's Libdovi.framework.
python3 - "${STAGE_HEADERS}/emby_coreFFI.h" "${STAGE_EXPORTS}" <<'PY'
import pathlib, re, sys

hdr_text = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
symbols = sorted({
    "_" + m.group(1)
    for m in re.finditer(r"\b((?:uniffi|ffi)_[A-Za-z0-9_]+)\s*\(", hdr_text)
})
if not symbols:
    raise SystemExit("ERROR: Failed to extract any UniFFI C ABI symbols from emby_coreFFI.h")
pathlib.Path(sys.argv[2]).write_text("\n".join(symbols) + "\n", encoding="utf-8")
PY

isolate_staticlib_symbols() {
  local rust_target="$1"
  local clang_target="$2"
  local sdk_name="$3"
  local raw_lib="${TARGET_ROOT}/${rust_target}/${PROFILE_DIR}/libemby_core.a"
  local prelinked_obj="${STAGE_ISOLATED}/${rust_target}_master.o"
  local isolated_lib="${STAGE_ISOLATED}/${rust_target}_libemby_core.a"

  echo "==> Isolating Mach-O global symbols for ${rust_target} (${clang_target}, sdk=${sdk_name})"
  xcrun --sdk "${sdk_name}" clang \
    -target "${clang_target}" \
    -r -nostdlib \
    "-Wl,-exported_symbols_list,${STAGE_EXPORTS}" \
    -Wl,-all_load \
    "${raw_lib}" \
    -o "${prelinked_obj}"
  libtool -static -o "${isolated_lib}" "${prelinked_obj}"
}

# 2. Build & symbol-isolate macOS Universal slice (arm64 + x86_64)
build_static_target "aarch64-apple-darwin" "MACOSX_DEPLOYMENT_TARGET" "14.0"
isolate_staticlib_symbols "aarch64-apple-darwin" "arm64-apple-macos14.0" "macosx"
MACOS_LIBS=("${STAGE_ISOLATED}/aarch64-apple-darwin_libemby_core.a")
MACOS_ARCHS_PLIST="<string>arm64</string>"

if command -v rustup >/dev/null 2>&1; then
  build_static_target "x86_64-apple-darwin" "MACOSX_DEPLOYMENT_TARGET" "14.0"
  isolate_staticlib_symbols "x86_64-apple-darwin" "x86_64-apple-macos14.0" "macosx"
  MACOS_LIBS+=("${STAGE_ISOLATED}/x86_64-apple-darwin_libemby_core.a")
  MACOS_ARCHS_PLIST="<string>arm64</string><string>x86_64</string>"
  MACOS_SLICE_ID="macos-arm64_x86_64"
else
  MACOS_SLICE_ID="macos-arm64"
fi

mkdir -p "${STAGE_SLICES}/${MACOS_SLICE_ID}"
if [[ ${#MACOS_LIBS[@]} -gt 1 ]]; then
  lipo -create "${MACOS_LIBS[@]}" -output "${STAGE_SLICES}/${MACOS_SLICE_ID}/libemby_core.a"
else
  cp "${MACOS_LIBS[0]}" "${STAGE_SLICES}/${MACOS_SLICE_ID}/libemby_core.a"
fi

# 3. Build & symbol-isolate iOS / tvOS slices when SDKs are available
HAS_IOS=0
if [[ "${MACOS_ONLY}" -eq 0 ]] && has_apple_sdk "iphoneos" && has_apple_sdk "iphonesimulator"; then
  HAS_IOS=1
  build_static_target "aarch64-apple-ios" "IPHONEOS_DEPLOYMENT_TARGET" "17.0"
  isolate_staticlib_symbols "aarch64-apple-ios" "arm64-apple-ios17.0" "iphoneos"

  build_static_target "aarch64-apple-ios-sim" "IPHONEOS_DEPLOYMENT_TARGET" "17.0"
  isolate_staticlib_symbols "aarch64-apple-ios-sim" "arm64-apple-ios17.0-simulator" "iphonesimulator"

  build_static_target "x86_64-apple-ios" "IPHONEOS_DEPLOYMENT_TARGET" "17.0"
  isolate_staticlib_symbols "x86_64-apple-ios" "x86_64-apple-ios17.0-simulator" "iphonesimulator"

  mkdir -p "${STAGE_SLICES}/ios-arm64" "${STAGE_SLICES}/ios-arm64_x86_64-simulator"
  cp "${STAGE_ISOLATED}/aarch64-apple-ios_libemby_core.a" "${STAGE_SLICES}/ios-arm64/libemby_core.a"
  lipo -create \
    "${STAGE_ISOLATED}/aarch64-apple-ios-sim_libemby_core.a" \
    "${STAGE_ISOLATED}/x86_64-apple-ios_libemby_core.a" \
    -output "${STAGE_SLICES}/ios-arm64_x86_64-simulator/libemby_core.a"
elif [[ "${MACOS_ONLY}" -eq 0 ]]; then
  echo "NOTE: iPhoneOS.sdk not detected (CommandLineTools-only host); packaging Universal macOS slice."
fi

HAS_TVOS=0
if [[ "${MACOS_ONLY}" -eq 0 && "${WITH_TVOS}" -eq 1 ]] && has_apple_sdk "appletvos"; then
  if rustup target list 2>/dev/null | grep -qx "aarch64-apple-tvos"; then
    HAS_TVOS=1
    build_static_target "aarch64-apple-tvos" "TVOS_DEPLOYMENT_TARGET" "17.0"
    isolate_staticlib_symbols "aarch64-apple-tvos" "arm64-apple-tvos17.0" "appletvos"
    mkdir -p "${STAGE_SLICES}/tvos-arm64"
    cp "${STAGE_ISOLATED}/aarch64-apple-tvos_libemby_core.a" "${STAGE_SLICES}/tvos-arm64/libemby_core.a"
  fi
fi

# 4. Assemble EmbyCoreFFI.xcframework (uses xcodebuild when Xcode.app is active, or canonical
#    XCFramework 1.0 bundle assembly when running on CommandLineTools-only macOS hosts)
if xcodebuild -version >/dev/null 2>&1; then
  echo "==> Assembling EmbyCoreFFI.xcframework via xcodebuild"
  XCODE_ARGS=(-create-xcframework)
  XCODE_ARGS+=(-library "${STAGE_SLICES}/${MACOS_SLICE_ID}/libemby_core.a" -headers "${STAGE_HEADERS}")
  if [[ "${HAS_IOS}" -eq 1 ]]; then
    XCODE_ARGS+=(-library "${STAGE_SLICES}/ios-arm64/libemby_core.a" -headers "${STAGE_HEADERS}")
    XCODE_ARGS+=(-library "${STAGE_SLICES}/ios-arm64_x86_64-simulator/libemby_core.a" -headers "${STAGE_HEADERS}")
  fi
  if [[ "${HAS_TVOS}" -eq 1 ]]; then
    XCODE_ARGS+=(-library "${STAGE_SLICES}/tvos-arm64/libemby_core.a" -headers "${STAGE_HEADERS}")
  fi
  XCODE_ARGS+=(-output "${STAGE_XCFW}")
  xcodebuild "${XCODE_ARGS[@]}"
else
  echo "==> Assembling canonical EmbyCoreFFI.xcframework (CommandLineTools mode)"
  mkdir -p "${STAGE_XCFW}/${MACOS_SLICE_ID}/Headers"
  cp "${STAGE_SLICES}/${MACOS_SLICE_ID}/libemby_core.a" "${STAGE_XCFW}/${MACOS_SLICE_ID}/libemby_core.a"
  cp "${STAGE_HEADERS}/emby_coreFFI.h" "${STAGE_XCFW}/${MACOS_SLICE_ID}/Headers/emby_coreFFI.h"
  cp "${STAGE_HEADERS}/module.modulemap" "${STAGE_XCFW}/${MACOS_SLICE_ID}/Headers/module.modulemap"

  IOS_PLIST_ENTRIES=""
  if [[ "${HAS_IOS}" -eq 1 ]]; then
    for sid in "ios-arm64" "ios-arm64_x86_64-simulator"; do
      mkdir -p "${STAGE_XCFW}/${sid}/Headers"
      cp "${STAGE_SLICES}/${sid}/libemby_core.a" "${STAGE_XCFW}/${sid}/libemby_core.a"
      cp "${STAGE_HEADERS}/emby_coreFFI.h" "${STAGE_XCFW}/${sid}/Headers/emby_coreFFI.h"
      cp "${STAGE_HEADERS}/module.modulemap" "${STAGE_XCFW}/${sid}/Headers/module.modulemap"
    done
    IOS_PLIST_ENTRIES='
    <dict>
      <key>BinaryPath</key>
      <string>libemby_core.a</string>
      <key>HeadersPath</key>
      <string>Headers</string>
      <key>LibraryIdentifier</key>
      <string>ios-arm64</string>
      <key>LibraryPath</key>
      <string>libemby_core.a</string>
      <key>SupportedArchitectures</key>
      <array><string>arm64</string></array>
      <key>SupportedPlatform</key>
      <string>ios</string>
    </dict>
    <dict>
      <key>BinaryPath</key>
      <string>libemby_core.a</string>
      <key>HeadersPath</key>
      <string>Headers</string>
      <key>LibraryIdentifier</key>
      <string>ios-arm64_x86_64-simulator</string>
      <key>LibraryPath</key>
      <string>libemby_core.a</string>
      <key>SupportedArchitectures</key>
      <array><string>arm64</string><string>x86_64</string></array>
      <key>SupportedPlatform</key>
      <string>ios</string>
      <key>SupportedPlatformVariant</key>
      <string>simulator</string>
    </dict>'
  fi

  cat > "${STAGE_XCFW}/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>AvailableLibraries</key>
  <array>
    <dict>
      <key>BinaryPath</key>
      <string>libemby_core.a</string>
      <key>HeadersPath</key>
      <string>Headers</string>
      <key>LibraryIdentifier</key>
      <string>${MACOS_SLICE_ID}</string>
      <key>LibraryPath</key>
      <string>libemby_core.a</string>
      <key>SupportedArchitectures</key>
      <array>${MACOS_ARCHS_PLIST}</array>
      <key>SupportedPlatform</key>
      <string>macos</string>
    </dict>${IOS_PLIST_ENTRIES}
  </array>
  <key>CFBundlePackageType</key>
  <string>XFWK</string>
  <key>XCFrameworkFormatVersion</key>
  <string>1.0</string>
</dict>
</plist>
EOF
  plutil -lint "${STAGE_XCFW}/Info.plist" >/dev/null
fi

# 5. Atomic replacement of managed Apple artifacts (with backup & rollback on failure)
mkdir -p "$(dirname "${XCFW_OUT}")" "${SWIFT_GEN_OUT}"
BACKUP_XCFW="${STAGE_DIR}/backup_xcfw"
BACKUP_SWIFT="${STAGE_DIR}/backup_emby_core.swift"
if [[ -d "${XCFW_OUT}" ]]; then
  mv "${XCFW_OUT}" "${BACKUP_XCFW}"
fi
if [[ -f "${SWIFT_GEN_OUT}/emby_core.swift" ]]; then
  cp "${SWIFT_GEN_OUT}/emby_core.swift" "${BACKUP_SWIFT}"
fi
if ! mv "${STAGE_XCFW}" "${XCFW_OUT}" || ! mv "${STAGE_SWIFT}/emby_core.swift" "${SWIFT_GEN_OUT}/emby_core.swift"; then
  rm -rf "${XCFW_OUT}"
  [[ -d "${BACKUP_XCFW}" ]] && mv "${BACKUP_XCFW}" "${XCFW_OUT}"
  [[ -f "${BACKUP_SWIFT}" ]] && mv "${BACKUP_SWIFT}" "${SWIFT_GEN_OUT}/emby_core.swift"
  echo "ERROR: Atomic replacement of Apple FFI artifacts failed; rolled back previous artifacts." >&2
  exit 1
fi

chmod +x "${BASH_SOURCE[0]}" 2>/dev/null || true

echo "==> Apple native artifacts ready:"
ls -la "${XCFW_OUT}"
ls -lh "${SWIFT_GEN_OUT}/emby_core.swift"
