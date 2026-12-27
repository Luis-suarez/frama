#!/usr/bin/env bash
set -euo pipefail

# Links MPVKit 1.1.1 non-GPL static XCFramework slices into a true Mach-O dynamic shared library
# (`MH_DYLIB`) packaged as `apple/Artifacts/FramaMpvDynamic.xcframework` (`FramaMpvDynamic.framework`).
#
# Why this exists:
# 1. Satisfies LGPL-2.1 & LGPL-3.0 §4(d)(1) (Shared Library Mechanism) on macOS by keeping 0 bytes
#    of LGPL multimedia archives statically linked inside `FramaMac`. End users can freely replace
#    `Frama.app/Contents/Frameworks/FramaMpvDynamic.framework` and re-sign the app.
# 2. Keeps iOS / iPadOS App Store FairPlay targets completely free of LGPL-3.0 (`gmp` / `nettle`)
#    code (iOS / iPadOS uses our standalone pure LGPL-2.1 `FramaFFmpegDynamic.xcframework` +
#    `AVSampleBufferDisplayLayer` + `AVPictureInPictureController` pipeline with zero GPL/LGPL-3.0).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APPLE_DIR="${ROOT_DIR}/apple"
OUT_XCFW="${APPLE_DIR}/Artifacts/FramaMpvDynamic.xcframework"

# Ensure MPVKit 1.1.1 artifacts exist (pinned to immutable commit revision + SwiftPM binaryTarget SHA-256 verification)
MPVKIT_VERSION="1.1.1"
MPVKIT_REVISION="a92e5605ec66108cb9d11ec8e5d9165feba0b255"
ARTIFACTS_DIR="${APPLE_DIR}/.build/artifacts/mpvkit"
if [[ ! -d "${ARTIFACTS_DIR}/Libmpv" ]]; then
  echo "==> Resolving pinned MPVKit ${MPVKIT_VERSION} (${MPVKIT_REVISION}) via locked Package.resolved"
  RESOLVE_TMP="$(mktemp -d "${TMPDIR:-/tmp}/frama-mpvkit-resolve.XXXXXX")"
  cat > "${RESOLVE_TMP}/Package.swift" <<RESOLVE_PKG
// swift-tools-version: 5.10
import PackageDescription
let package = Package(
    name: "MPVKitResolver",
    platforms: [.macOS(.v14)],
    dependencies: [.package(url: "https://github.com/mpvkit/MPVKit.git", exact: "${MPVKIT_VERSION}")],
    targets: []
)
RESOLVE_PKG
  cat > "${RESOLVE_TMP}/Package.resolved" <<RESOLVE_LOCK
{
  "pins" : [
    {
      "identity" : "mpvkit",
      "kind" : "remoteSourceControl",
      "location" : "https://github.com/mpvkit/MPVKit.git",
      "state" : {
        "revision" : "${MPVKIT_REVISION}",
        "version" : "${MPVKIT_VERSION}"
      }
    }
  ],
  "version" : 2
}
RESOLVE_LOCK
  swift package --package-path "${RESOLVE_TMP}" --scratch-path "${APPLE_DIR}/.build" resolve --force-resolved-versions
  rm -rf "${RESOLVE_TMP}"
fi

# Strictly non-GPL slice list (excludes all *-GPL and Libsmbclient slices)
NON_GPL_LIBS=(
  Libmpv
  Libuchardet
  Libbluray
  Libluajit
  Libavcodec
  Libavdevice
  Libavfilter
  Libavformat
  Libavutil
  Libswresample
  Libswscale
  Libssl
  Libcrypto
  Libass
  Libfreetype
  Libfribidi
  Libharfbuzz
  MoltenVK
  Libshaderc_combined
  lcms2
  Libplacebo
  Libdovi
  Libunibreak
  gmp
  nettle
  hogweed
  gnutls
  Libdav1d
  Libuavs3d
)

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/frama-mpv-dylib.XXXXXX")"
trap 'rm -rf "${WORK_DIR}"' EXIT

find_macos_slice() {
  local lib_name="$1"
  local candidate
  candidate="$(find "${ARTIFACTS_DIR}/${lib_name}" \( -path "*macos-arm64_x86_64/${lib_name}.framework/${lib_name}" -o -path "*macos-arm64_x86_64/lib${lib_name}.a" \) | head -n 1)"
  if [[ -z "${candidate}" || ! -e "${candidate}" ]]; then
    echo "ERROR: Missing macOS slice for ${lib_name} under ${ARTIFACTS_DIR}/${lib_name}" >&2
    exit 1
  fi
  echo "${candidate}"
}

MPV_HDR_DIR="$(find "${ARTIFACTS_DIR}/Libmpv" -path "*macos-arm64_x86_64/Libmpv.framework/Headers" | head -n 1)"

# Build exact symbol export list: only export `mpv_*` and `avutil_configuration` / `av_version_info`
EXPORTS_FILE="${WORK_DIR}/exports.sym"
cat > "${EXPORTS_FILE}" <<'EOF'
_avutil_configuration
_av_version_info
_mpv_*
EOF

ARCH_DYLIBS=()
for arch in arm64 x86_64; do
  echo "==> Linking true MH_DYLIB FramaMpvDynamic (${arch}) from 29 non-GPL libraries"
  ARCHIVE_INPUTS=()
  for lib in "${NON_GPL_LIBS[@]}"; do
    slice_path="$(find_macos_slice "${lib}")"
    thin_ar="${WORK_DIR}/${lib}_${arch}.a"
    lipo "${slice_path}" -thin "${arch}" -output "${thin_ar}"
    ARCHIVE_INPUTS+=("${thin_ar}")
  done

  STUB_SWIFT="${WORK_DIR}/stub.swift"
  echo "// FramaMpvDynamic anchor" > "${STUB_SWIFT}"

  OUT_ARCH_DYLIB="${WORK_DIR}/FramaMpvDynamic_${arch}.dylib"
  xcrun --sdk macosx swiftc \
    -target "${arch}-apple-macos14.0" \
    -emit-library \
    "${STUB_SWIFT}" \
    -Xlinker -install_name -Xlinker "@rpath/FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic" \
    -Xlinker -current_version -Xlinker "1.1.1" \
    -Xlinker -compatibility_version -Xlinker "1.0.0" \
    -Xlinker -exported_symbols_list -Xlinker "${EXPORTS_FILE}" \
    -Xlinker -force_load -Xlinker "${WORK_DIR}/Libmpv_${arch}.a" \
    -Xlinker -force_load -Xlinker "${WORK_DIR}/Libavutil_${arch}.a" \
    "${ARCHIVE_INPUTS[@]}" \
    -framework AVFoundation \
    -framework AppKit \
    -framework AudioToolbox \
    -framework Cocoa \
    -framework CoreAudio \
    -framework CoreFoundation \
    -framework CoreGraphics \
    -framework CoreMedia \
    -framework CoreServices \
    -framework CoreText \
    -framework CoreVideo \
    -framework IOKit \
    -framework IOSurface \
    -framework MediaPlayer \
    -framework Metal \
    -framework QuartzCore \
    -framework Security \
    -framework SystemConfiguration \
    -framework VideoToolbox \
    -lbz2 -liconv -lexpat -lresolv -lxml2 -lz -lc++ \
    -o "${OUT_ARCH_DYLIB}"

  ARCH_DYLIBS+=("${OUT_ARCH_DYLIB}")
done

SLICE_DIR="${WORK_DIR}/Emitted/macos-arm64_x86_64"
FW_DIR="${SLICE_DIR}/FramaMpvDynamic.framework"
mkdir -p "${FW_DIR}/Versions/A/Headers" "${FW_DIR}/Versions/A/Modules" "${FW_DIR}/Versions/A/Resources"

lipo -create "${ARCH_DYLIBS[@]}" -output "${FW_DIR}/Versions/A/FramaMpvDynamic"
chmod +x "${FW_DIR}/Versions/A/FramaMpvDynamic"

# Verify it is genuinely a dynamically linked shared library with ZERO GPL/nonfree configure flags
if ! file "${FW_DIR}/Versions/A/FramaMpvDynamic" | grep -q "dynamically linked shared library"; then
  echo "ERROR: FramaMpvDynamic is not a dynamically linked shared library!" >&2
  exit 1
fi
GPL_NEEDLE="--enable""-gpl"
NONFREE_NEEDLE="--enable""-nonfree"
if strings -a "${FW_DIR}/Versions/A/FramaMpvDynamic" | grep -F -e "${GPL_NEEDLE}" -e "${NONFREE_NEEDLE}" -q; then
  echo "ERROR: Forbidden GPL/nonfree configure flag detected in FramaMpvDynamic!" >&2
  exit 1
fi

mkdir -p "${FW_DIR}/Versions/A/Headers/mpv"
cp "${MPV_HDR_DIR}/mpv/client.h" "${FW_DIR}/Versions/A/Headers/mpv/client.h"
sed 's|#include <mpv/client.h>|#include "client.h"|g' "${MPV_HDR_DIR}/mpv/render.h" > "${FW_DIR}/Versions/A/Headers/mpv/render.h"

cat > "${FW_DIR}/Versions/A/Headers/FramaMpvDynamic.h" <<'EOF'
#pragma once
#include "mpv/client.h"
#include "mpv/render.h"

#ifdef __cplusplus
extern "C" {
#endif
const char *avutil_configuration(void);
const char *av_version_info(void);
#ifdef __cplusplus
}
#endif
EOF

cat > "${FW_DIR}/Versions/A/Modules/module.modulemap" <<'EOF'
framework module FramaMpvDynamic {
    umbrella header "FramaMpvDynamic.h"
    export *
}
EOF

cat > "${FW_DIR}/Versions/A/Resources/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key>
    <string>FramaMpvDynamic</string>
    <key>CFBundleIdentifier</key>
    <string>io.github.luissuarez.frama.mpv-dynamic</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>FramaMpvDynamic</string>
    <key>CFBundlePackageType</key>
    <string>FMWK</string>
    <key>CFBundleShortVersionString</key>
    <string>1.1.1</string>
    <key>CFBundleVersion</key>
    <string>111</string>
    <key>LSMinimumSystemVersion</key>
    <string>14.0</string>
</dict>
</plist>
EOF

cp "${APPLE_DIR}/Resources/FrameworkPrivacyInfo.xcprivacy" "${FW_DIR}/Versions/A/Resources/PrivacyInfo.xcprivacy"

(
  cd "${FW_DIR}/Versions"
  ln -s A Current
  cd "${FW_DIR}"
  ln -s Versions/Current/FramaMpvDynamic FramaMpvDynamic
  ln -s Versions/Current/Headers Headers
  ln -s Versions/Current/Modules Modules
  ln -s Versions/Current/Resources Resources
)

cat > "${WORK_DIR}/Emitted/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>AvailableLibraries</key>
  <array>
    <dict>
      <key>BinaryPath</key>
      <string>FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic</string>
      <key>LibraryIdentifier</key>
      <string>macos-arm64_x86_64</string>
      <key>LibraryPath</key>
      <string>FramaMpvDynamic.framework</string>
      <key>SupportedArchitectures</key>
      <array>
        <string>arm64</string>
        <string>x86_64</string>
      </array>
      <key>SupportedPlatform</key>
      <string>macos</string>
    </dict>
  </array>
  <key>CFBundlePackageType</key>
  <string>XFWK</string>
  <key>XCFrameworkFormatVersion</key>
  <string>1.0</string>
</dict>
</plist>
EOF
plutil -lint "${WORK_DIR}/Emitted/Info.plist" >/dev/null

mkdir -p "$(dirname "${OUT_XCFW}")"
rm -rf "${OUT_XCFW}"
mv "${WORK_DIR}/Emitted" "${OUT_XCFW}"

echo "==> Built true Universal MH_DYLIB XCFramework: ${OUT_XCFW}"
file "${OUT_XCFW}/macos-arm64_x86_64/FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic"
