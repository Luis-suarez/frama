#!/usr/bin/env bash
set -euo pipefail

# Build Rust emby-core shared libraries for Android TV (32-bit armeabi-v7a for
# mainstream Android TV devices such as reference Sony 75X9500H & TCL 85T7K,
# 64-bit arm64-v8a for 64-bit TVs / Apple Silicon AVD, and x86_64 for x86 emulators)
# and generate UniFFI Kotlin bindings.
#
# Usage:
#   ./core/scripts/build-android.sh                        # release, all 3 ABIs (CI default)
#   ./core/scripts/build-android.sh --debug                # debug, all 3 ABIs
#   ./core/scripts/build-android.sh --debug --abi arm64-v8a # fast local debug for Apple Silicon AVD

# Ensure rustup/cargo binaries are discoverable even when invoked from GUI IDEs (IntelliJ IDEA).
if [[ -d "${HOME}/.cargo/bin" ]]; then
  export PATH="${HOME}/.cargo/bin:${PATH}"
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CORE_DIR="${ROOT_DIR}/core"
JNI_OUT="${ROOT_DIR}/android-tv/src/main/jniLibs"
KOTLIN_OUT="${ROOT_DIR}/shared-ui/src/androidMain/kotlin"

PROFILE="release"
ABIS=()

is_valid_abi() {
  case "$1" in
    armeabi-v7a|arm64-v8a|x86_64) return 0 ;;
    *) return 1 ;;
  esac
}

add_abi_unique() {
  local candidate="$1"
  if ! is_valid_abi "${candidate}"; then
    echo "ERROR: Invalid ABI '${candidate}'. Allowed ABIs: armeabi-v7a, arm64-v8a, x86_64" >&2
    exit 1
  fi
  local existing
  for existing in "${ABIS[@]+"${ABIS[@]}"}"; do
    if [[ "${existing}" == "${candidate}" ]]; then
      return 0
    fi
  done
  ABIS+=("${candidate}")
}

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
    --abi)
      if [[ $# -lt 2 || -z "$2" || "$2" == -* ]]; then
        echo "ERROR: --abi requires a valid value (armeabi-v7a, arm64-v8a, x86_64)" >&2
        exit 1
      fi
      raw_abis="$2"
      if [[ "${raw_abis}" == ,* || "${raw_abis}" == *, || "${raw_abis}" == *,,* ]]; then
        echo "ERROR: --abi contains empty segment in '${raw_abis}'" >&2
        exit 1
      fi
      IFS=',' read -r -a parsed_abis <<< "${raw_abis}"
      for abi in "${parsed_abis[@]}"; do
        add_abi_unique "${abi}"
      done
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--debug|--release] [--abi <abi>[,<abi>...]]"
      echo "Allowed ABIs: armeabi-v7a, arm64-v8a, x86_64"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

if [[ ${#ABIS[@]} -eq 0 ]]; then
  ABIS=("armeabi-v7a" "arm64-v8a" "x86_64")
fi

CARGO_FLAGS=()
if [[ "${PROFILE}" == "release" ]]; then
  CARGO_FLAGS+=(--release)
fi

if ! command -v cargo-ndk >/dev/null 2>&1; then
  echo "ERROR: cargo-ndk is required. Install via: cargo install cargo-ndk --locked" >&2
  exit 1
fi

abi_to_rust_target() {
  case "$1" in
    armeabi-v7a) echo "armv7-linux-androideabi" ;;
    arm64-v8a) echo "aarch64-linux-android" ;;
    x86_64) echo "x86_64-linux-android" ;;
  esac
}

if command -v rustup >/dev/null 2>&1; then
  INSTALLED_TARGETS="$(rustup target list --installed 2>/dev/null || true)"
  if [[ -n "${INSTALLED_TARGETS}" ]]; then
    MISSING_TARGETS=()
    for abi in "${ABIS[@]}"; do
      rust_target="$(abi_to_rust_target "${abi}")"
      if ! printf '%s\n' "${INSTALLED_TARGETS}" | grep -qx "${rust_target}"; then
        MISSING_TARGETS+=("${rust_target}")
      fi
    done
    if [[ ${#MISSING_TARGETS[@]} -gt 0 ]]; then
      echo "ERROR: Missing Rust Android target(s): ${MISSING_TARGETS[*]}" >&2
      echo "Install via: rustup target add ${MISSING_TARGETS[*]}" >&2
      exit 1
    fi
  fi
fi

is_valid_ndk() {
  local dir="$1"
  [[ -n "${dir}" && -d "${dir}" && -f "${dir}/source.properties" && -d "${dir}/toolchains/llvm/prebuilt" ]]
}

read_sdk_from_local_properties() {
  local props="${ROOT_DIR}/local.properties"
  [[ -f "${props}" ]] || return 1
  local line raw val
  line="$(tr -d '\r' < "${props}" | grep -E '^[[:space:]]*sdk\.dir[[:space:]]*=' | tail -n 1 || true)"
  [[ -n "${line}" ]] || return 1
  raw="${line#*=}"
  # Trim leading/trailing unescaped whitespace and unescape Java .properties sequences.
  val="$(printf '%s' "${raw}" | sed -E 's/^[[:space:]]+//; s/[[:space:]]+$//; s/\\([ :\\=])/\1/g')"
  if [[ -n "${val}" && -d "${val}" ]]; then
    printf '%s\n' "${val}"
    return 0
  fi
  return 1
}

discover_sdk_dirs() {
  local prop_sdk
  for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [[ -n "${candidate}" && -d "${candidate}" ]]; then
      printf '%s\n' "${candidate}"
    fi
  done
  if prop_sdk="$(read_sdk_from_local_properties)"; then
    printf '%s\n' "${prop_sdk}"
  fi
  for candidate in "${HOME}/Library/Android/sdk" "${HOME}/Android/Sdk" "/usr/local/lib/android/sdk"; do
    if [[ -d "${candidate}" ]]; then
      printf '%s\n' "${candidate}"
    fi
  done
}

resolve_ndk_home() {
  local env_candidate
  for env_candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_LATEST_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
    if [[ -n "${env_candidate}" ]]; then
      if is_valid_ndk "${env_candidate}"; then
        printf '%s\n' "${env_candidate}"
        return 0
      else
        echo "WARN: Ignoring incomplete NDK path '${env_candidate}', falling back to SDK discovery" >&2
      fi
    fi
  done

  local sdk_dir valid_ndks=() candidate
  while IFS= read -r sdk_dir; do
    [[ -d "${sdk_dir}/ndk" ]] || continue
    while IFS= read -r candidate; do
      if is_valid_ndk "${candidate}"; then
        valid_ndks+=("${candidate}")
      fi
    done < <(find "${sdk_dir}/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null)
    if [[ ${#valid_ndks[@]} -gt 0 ]]; then
      if printf '1.0\n2.0\n' | sort -V >/dev/null 2>&1; then
        printf '%s\n' "${valid_ndks[@]}" | sort -V | tail -n 1
      else
        printf '%s\n' "${valid_ndks[@]}" | sort | tail -n 1
      fi
      return 0
    fi
  done < <(discover_sdk_dirs)

  return 1
}

RESOLVED_NDK="$(resolve_ndk_home || true)"
if ! is_valid_ndk "${RESOLVED_NDK}"; then
  echo "ERROR: Valid Android NDK not found (missing source.properties or toolchains/llvm/prebuilt). Set ANDROID_NDK_HOME or install NDK via sdkmanager." >&2
  exit 1
fi
export ANDROID_NDK_HOME="${RESOLVED_NDK}"
echo "==> Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"

STAGE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/frama-android-build.XXXXXX")"
trap 'rm -rf "${STAGE_DIR}"' EXIT
STAGE_JNI="${STAGE_DIR}/jniLibs"
STAGE_KOTLIN="${STAGE_DIR}/kotlin"
mkdir -p "${STAGE_JNI}" "${STAGE_KOTLIN}"

NDK_TARGET_ARGS=()
for abi in "${ABIS[@]}"; do
  NDK_TARGET_ARGS+=(--target "${abi}")
done

echo "==> Building libemby_core.so (${PROFILE}) for ${ABIS[*]}"
(
  # Run from the concrete cdylib crate directory (cargo-ndk fails on virtual workspace manifests).
  cd "${CORE_DIR}/crates/emby-core"
  # Strip host absolute paths from release native libraries while preserving 16 KB ELF alignment
  # on 64-bit Android targets (matching core/.cargo/config.toml).
  if [[ "${PROFILE}" == "release" ]]; then
    # rustc applies the LAST matching --remap-path-prefix rule; place more specific prefixes last.
    REMAP_FLAGS="--remap-path-prefix=${HOME}=/home/builder"
    if [[ -n "${CARGO_HOME:-}" ]]; then
      REMAP_FLAGS="${REMAP_FLAGS} --remap-path-prefix=${CARGO_HOME}=/cargo"
    fi
    REMAP_FLAGS="${REMAP_FLAGS} --remap-path-prefix=${ROOT_DIR}=/frama"
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="${CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS:+${CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS} }${REMAP_FLAGS}"
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:--C link-arg=-Wl,-z,max-page-size=16384} ${REMAP_FLAGS}"
    export CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="${CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS:--C link-arg=-Wl,-z,max-page-size=16384} ${REMAP_FLAGS}"
  fi
  cargo ndk \
    "${NDK_TARGET_ARGS[@]}" \
    --platform 28 \
    --output-dir "${STAGE_JNI}" \
    build --lib ${CARGO_FLAGS[@]+"${CARGO_FLAGS[@]}"}
)

for abi in "${ABIS[@]}"; do
  if [[ ! -s "${STAGE_JNI}/${abi}/libemby_core.so" ]]; then
    echo "ERROR: Expected native library missing or empty: ${STAGE_JNI}/${abi}/libemby_core.so" >&2
    exit 1
  fi
done

echo "==> Building unstripped host lib for UniFFI metadata extraction"
(
  cd "${CORE_DIR}"
  cargo build -p emby-core --lib
)

TARGET_ROOT="${CARGO_TARGET_DIR:-${CORE_DIR}/target}"
case "$(uname -s)" in
  Darwin)
    HOST_LIB="${TARGET_ROOT}/debug/libemby_core.dylib"
    ;;
  MINGW*|MSYS*|CYGWIN*)
    HOST_LIB="${TARGET_ROOT}/debug/emby_core.dll"
    ;;
  *)
    HOST_LIB="${TARGET_ROOT}/debug/libemby_core.so"
    ;;
esac
if [[ ! -s "${HOST_LIB}" ]]; then
  echo "ERROR: Host library missing for UniFFI metadata extraction: ${HOST_LIB}" >&2
  exit 1
fi

echo "==> Generating UniFFI Kotlin bindings into staging directory"
(
  cd "${CORE_DIR}"
  cargo run -p emby-core --features bindgen-cli --bin uniffi-bindgen -- \
    generate \
    --library "${HOST_LIB}" \
    --language kotlin \
    --out-dir "${STAGE_KOTLIN}" \
    --no-format
)

if [[ ! -s "${STAGE_KOTLIN}/uniffi/emby_core/emby_core.kt" ]]; then
  echo "ERROR: UniFFI Kotlin binding generation failed (missing emby_core.kt)" >&2
  exit 1
fi

# Atomic replacement of managed outputs only after every build & validation step succeeds.
mkdir -p "${JNI_OUT}" "${KOTLIN_OUT}/uniffi"
for managed_abi in armeabi-v7a arm64-v8a x86_64; do
  rm -f "${JNI_OUT}/${managed_abi}/libemby_core.so"
done
for abi in "${ABIS[@]}"; do
  mkdir -p "${JNI_OUT}/${abi}"
  mv "${STAGE_JNI}/${abi}/libemby_core.so" "${JNI_OUT}/${abi}/libemby_core.so"
done

rm -rf "${KOTLIN_OUT}/uniffi/emby_core"
mv "${STAGE_KOTLIN}/uniffi/emby_core" "${KOTLIN_OUT}/uniffi/emby_core"

echo "==> Android native artifacts ready:"
for abi in "${ABIS[@]}"; do
  test -s "${JNI_OUT}/${abi}/libemby_core.so"
  ls -lh "${JNI_OUT}/${abi}/libemby_core.so"
done
test -s "${KOTLIN_OUT}/uniffi/emby_core/emby_core.kt"
ls -lh "${KOTLIN_OUT}/uniffi/emby_core/emby_core.kt"

if [[ ${#ABIS[@]} -lt 3 ]]; then
  ABI_CSV="$(IFS=','; echo "${ABIS[*]}")"
  echo "NOTE: Partial ABI build (${ABI_CSV}). Pass -Pframa.abis=${ABI_CSV} to ./gradlew so APK ABI filters stay aligned."
fi
