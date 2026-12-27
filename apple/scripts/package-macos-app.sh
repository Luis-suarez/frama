#!/usr/bin/env bash
set -euo pipefail

# Build and package Frama.app (macOS 14+ native SwiftUI + LGPL MPVKit dynamic frameworks + Sparkle 2)
# and create a notarization-ready compressed DMG image (apple/dist/Frama-<version>-macOS.dmg).
#
# Usage:
#   ./apple/scripts/package-macos-app.sh             # release build + signed Frama.app + DMG
#   ./apple/scripts/package-macos-app.sh --debug     # fast debug build + signed Frama.app + DMG

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APPLE_DIR="${ROOT_DIR}/apple"
DIST_DIR="${APPLE_DIR}/dist"
VERSION="0.2.0"
CONFIG="release"
SKIP_RUST=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug)
      CONFIG="debug"
      shift
      ;;
    --release)
      CONFIG="release"
      shift
      ;;
    --skip-rust)
      SKIP_RUST=1
      shift
      ;;
    *)
      echo "ERROR: Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

echo "==> [1/6] Ensuring EmbyCoreFFI & FramaMpvDynamic (MH_DYLIB) XCFrameworks are up to date (${CONFIG})"
if [[ "${SKIP_RUST}" -eq 1 && -d "${APPLE_DIR}/Artifacts/EmbyCoreFFI.xcframework" ]]; then
  echo "    Reusing existing EmbyCoreFFI.xcframework (--skip-rust)"
else
  RUST_SLICE_FLAG="--macos-only"
  if xcrun --sdk iphoneos --show-sdk-path >/dev/null 2>&1; then
    RUST_SLICE_FLAG=""
  fi
  if [[ "${CONFIG}" == "release" ]]; then
    "${ROOT_DIR}/core/scripts/build-apple.sh" --release ${RUST_SLICE_FLAG}
  else
    "${ROOT_DIR}/core/scripts/build-apple.sh" --debug ${RUST_SLICE_FLAG}
  fi
fi

if [[ ! -d "${APPLE_DIR}/Artifacts/FramaMpvDynamic.xcframework" ]]; then
  "${APPLE_DIR}/scripts/build-mpv-dynamic-xcframework.sh"
fi

echo "==> [2/6] Building FramaMac (${CONFIG}) via SwiftPM"
UNIVERSAL_EXEC_WORK=""
if [[ "${CONFIG}" == "release" ]]; then
  # Isolate arm64 & x86_64 scratch directories under `.build/` so Swift Build (Xcode 26/27+) never overwrites
  # `.build/out/Products/Release/FramaMac` across architecture builds AND preserves incremental cache!
  ARM64_SCRATCH="${APPLE_DIR}/.build/release-arm64"
  X86_SCRATCH="${APPLE_DIR}/.build/release-x86_64"
  UNIVERSAL_EXEC_WORK="$(mktemp -d "${TMPDIR:-/tmp}/frama-universal-bin.XXXXXX")"
  swift build --package-path "${APPLE_DIR}" --scratch-path "${ARM64_SCRATCH}" -c release --triple arm64-apple-macosx14.0 --product FramaMac
  ARM64_BIN_DIR="$(swift build --package-path "${APPLE_DIR}" --scratch-path "${ARM64_SCRATCH}" -c release --triple arm64-apple-macosx14.0 --show-bin-path)"
  cp "${ARM64_BIN_DIR}/FramaMac" "${UNIVERSAL_EXEC_WORK}/FramaMac-arm64"

  swift build --package-path "${APPLE_DIR}" --scratch-path "${X86_SCRATCH}" -c release --triple x86_64-apple-macosx14.0 --product FramaMac
  X86_BIN_DIR="$(swift build --package-path "${APPLE_DIR}" --scratch-path "${X86_SCRATCH}" -c release --triple x86_64-apple-macosx14.0 --show-bin-path)"
  cp "${X86_BIN_DIR}/FramaMac" "${UNIVERSAL_EXEC_WORK}/FramaMac-x86_64"

  BIN_DIR="${ARM64_BIN_DIR}"
  EXEC_PATH="${UNIVERSAL_EXEC_WORK}/FramaMac"
  lipo -create "${UNIVERSAL_EXEC_WORK}/FramaMac-arm64" "${UNIVERSAL_EXEC_WORK}/FramaMac-x86_64" -output "${EXEC_PATH}"
else
  swift build --package-path "${APPLE_DIR}" -c debug --product FramaMac
  BIN_DIR="$(swift build --package-path "${APPLE_DIR}" -c debug --show-bin-path)"
  EXEC_PATH="${BIN_DIR}/FramaMac"
fi
if [[ ! -x "${EXEC_PATH}" ]]; then
  chmod +x "${EXEC_PATH}" 2>/dev/null || true
fi
if [[ ! -f "${EXEC_PATH}" ]]; then
  echo "ERROR: Built executable missing at ${EXEC_PATH}" >&2
  exit 1
fi

echo "==> [3/6] Assembling canonical Frama.app bundle"
APP_DIR="${DIST_DIR}/Frama.app"
CONTENTS_DIR="${APP_DIR}/Contents"
MACOS_DIR="${CONTENTS_DIR}/MacOS"
FRAMEWORKS_DIR="${CONTENTS_DIR}/Frameworks"
RESOURCES_DIR="${CONTENTS_DIR}/Resources"

rm -rf "${APP_DIR}"
mkdir -p "${MACOS_DIR}" "${FRAMEWORKS_DIR}" "${RESOURCES_DIR}"

cp "${EXEC_PATH}" "${MACOS_DIR}/FramaMac"
chmod +x "${MACOS_DIR}/FramaMac"

cp "${APPLE_DIR}/Resources/macOS/Info.plist" "${CONTENTS_DIR}/Info.plist"
cp "${APPLE_DIR}/Resources/macOS/PrivacyInfo.xcprivacy" "${RESOURCES_DIR}/PrivacyInfo.xcprivacy"
cp "${ROOT_DIR}/LICENSE" "${RESOURCES_DIR}/LICENSE"
cp "${ROOT_DIR}/THIRD_PARTY_NOTICES.md" "${RESOURCES_DIR}/THIRD_PARTY_NOTICES.md"
printf "APPL????" > "${CONTENTS_DIR}/PkgInfo"

# Copy SwiftPM resource bundles (e.g. FramaApple_FramaSharedUI.bundle)
while IFS= read -r -d '' bundle_path; do
  cp -R "${bundle_path}" "${RESOURCES_DIR}/"
done < <(find "${BIN_DIR}" -maxdepth 1 -name "*.bundle" -print0)

# Embed canonical checked-in AppIcon.icns (or synthesize unified warm-amber Ribbon 'F' iconset if absent)
ICON_WORK="$(mktemp -d "${TMPDIR:-/tmp}/frama-iconset.XXXXXX")"
trap 'rm -rf "${ICON_WORK}" "${UNIVERSAL_EXEC_WORK}"' EXIT

if [[ -s "${APPLE_DIR}/Resources/macOS/AppIcon.icns" ]]; then
  cp "${APPLE_DIR}/Resources/macOS/AppIcon.icns" "${RESOURCES_DIR}/AppIcon.icns"
else
  ICONSET_DIR="${ICON_WORK}/AppIcon.iconset"
  mkdir -p "${ICONSET_DIR}"

  swift - "${ICONSET_DIR}" <<'SWIFT'
import AppKit
import Foundation

let outDir = URL(fileURLWithPath: CommandLine.arguments[1])
let specs: [(String, CGFloat)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

for (name, px) in specs {
    let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil,
        pixelsWide: Int(px),
        pixelsHigh: Int(px),
        bitsPerSample: 8,
        samplesPerPixel: 4,
        hasAlpha: true,
        isPlanar: false,
        colorSpaceName: .deviceRGB,
        bytesPerRow: 0,
        bitsPerPixel: 0
    )!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)

    let rect = NSRect(x: 0, y: 0, width: px, height: px)
    let bgPath = NSBezierPath(roundedRect: rect.insetBy(dx: px * 0.04, dy: px * 0.04), xRadius: px * 0.22, yRadius: px * 0.22)
    let grad = NSGradient(colors: [
        NSColor(calibratedRed: 0.14, green: 0.13, blue: 0.18, alpha: 1.0),
        NSColor(calibratedRed: 0.03, green: 0.03, blue: 0.05, alpha: 1.0),
    ])!
    grad.draw(in: bgPath, angle: -55)

    NSColor(calibratedRed: 1.0, green: 1.0, blue: 1.0, alpha: 0.20).setStroke()
    bgPath.lineWidth = max(1.0, px * 0.018)
    bgPath.stroke()

    let r = px * 0.06
    let ribbonGrad = NSGradient(colors: [
        NSColor(calibratedRed: 1.00, green: 0.80, blue: 0.34, alpha: 1.0),
        NSColor(calibratedRed: 0.98, green: 0.45, blue: 0.32, alpha: 1.0),
        NSColor(calibratedRed: 0.92, green: 0.28, blue: 0.44, alpha: 1.0),
    ])!
    let stem = NSBezierPath(roundedRect: NSRect(x: px * 0.27, y: px * 0.21, width: px * 0.15, height: px * 0.58), xRadius: r, yRadius: r)
    ribbonGrad.draw(in: stem, angle: -45)
    let topBar = NSBezierPath(roundedRect: NSRect(x: px * 0.27, y: px * 0.645, width: px * 0.47, height: px * 0.145), xRadius: r, yRadius: r)
    ribbonGrad.draw(in: topBar, angle: -15)
    let midBar = NSBezierPath(roundedRect: NSRect(x: px * 0.46, y: px * 0.415, width: px * 0.24, height: px * 0.135), xRadius: r * 0.9, yRadius: r * 0.9)
    NSColor(calibratedRed: 0.98, green: 0.98, blue: 1.0, alpha: 0.95).setFill()
    midBar.fill()

    NSGraphicsContext.restoreGraphicsState()
    if let png = rep.representation(using: .png, properties: [:]) {
        try png.write(to: outDir.appendingPathComponent(name))
    }
}
SWIFT

  if command -v iconutil >/dev/null 2>&1; then
    iconutil -c icns "${ICONSET_DIR}" -o "${APPLE_DIR}/Resources/macOS/AppIcon.icns"
    cp "${APPLE_DIR}/Resources/macOS/AppIcon.icns" "${RESOURCES_DIR}/AppIcon.icns"
  fi
fi

echo "==> [4/6] Embedding replaceable MH_DYLIB FramaMpvDynamic.framework & Sparkle.framework"
MPV_DYNAMIC_SRC="${APPLE_DIR}/Artifacts/FramaMpvDynamic.xcframework/macos-arm64_x86_64/FramaMpvDynamic.framework"
if [[ ! -d "${MPV_DYNAMIC_SRC}" ]]; then
  echo "ERROR: Missing FramaMpvDynamic.framework at ${MPV_DYNAMIC_SRC}" >&2
  exit 1
fi
cp -R "${MPV_DYNAMIC_SRC}" "${FRAMEWORKS_DIR}/"

while IFS= read -r -d '' fw_path; do
  fw_name="$(basename "${fw_path}" .framework)"
  if [[ "${fw_name}" == "FramaMpvDynamic" ]]; then
    continue
  fi
  fw_bin="${fw_path}/${fw_name}"
  if [[ -e "${fw_bin}" ]] && file -L "${fw_bin}" | grep -q "dynamically linked shared library"; then
    cp -R "${fw_path}" "${FRAMEWORKS_DIR}/"
  fi
done < <(find "${BIN_DIR}" -maxdepth 1 -name "*.framework" -print0)

# Per Sparkle 2 sandboxing guide: apps that already hold `com.apple.security.network.client`
# remove `Downloader.xpc` and sign nested Sparkle helpers inside-out WITHOUT `--deep`.
if [[ -d "${FRAMEWORKS_DIR}/Sparkle.framework/Versions/B/XPCServices/Downloader.xpc" ]]; then
  rm -rf "${FRAMEWORKS_DIR}/Sparkle.framework/Versions/B/XPCServices/Downloader.xpc"
fi

# Ensure FramaMpvDynamic.framework carries its own minimal framework PrivacyInfo.xcprivacy (`[C-P1-02]`:
# NEVER overwrite with main app's UserDefaults/DiskSpace declarations) and strip build-time headers/modules!
if [[ -d "${FRAMEWORKS_DIR}/FramaMpvDynamic.framework/Versions/A/Resources" ]]; then
  cp "${APPLE_DIR}/Resources/FrameworkPrivacyInfo.xcprivacy" \
    "${FRAMEWORKS_DIR}/FramaMpvDynamic.framework/Versions/A/Resources/PrivacyInfo.xcprivacy"
fi
for embedded_fw in "${FRAMEWORKS_DIR}"/*.framework; do
  [[ -d "${embedded_fw}" ]] || continue
  rm -rf \
    "${embedded_fw}/Headers" \
    "${embedded_fw}/PrivateHeaders" \
    "${embedded_fw}/Modules" \
    "${embedded_fw}"/Versions/*/Headers \
    "${embedded_fw}"/Versions/*/PrivateHeaders \
    "${embedded_fw}"/Versions/*/Modules
done

if ! otool -l "${MACOS_DIR}/FramaMac" | grep -q "@executable_path/../Frameworks"; then
  install_name_tool -add_rpath "@executable_path/../Frameworks" "${MACOS_DIR}/FramaMac" 2>/dev/null || true
fi
# Strip build-machine absolute Xcode / user-home LC_RPATH entries from Universal binary (`[C9-P2-01]`)
while IFS= read -r abs_rpath; do
  [[ -n "${abs_rpath}" ]] || continue
  install_name_tool -delete_rpath "${abs_rpath}" "${MACOS_DIR}/FramaMac" 2>/dev/null || true
done < <(otool -l "${MACOS_DIR}/FramaMac" | awk '/cmd LC_RPATH/{flag=1;next} flag && $1=="path"{print $2; flag=0}' | grep -E '^(/Applications/Xcode|/Users/)' | sort -u)

echo "==> [5/6] Signing Frama.app inside-out (Zero --deep corruption, Notarization & Hardened Runtime ready)"
SIGN_IDENTITY="${APPLE_DEVELOPER_ID_APP:--}"
ENTITLEMENTS="${APPLE_DIR}/Resources/macOS/FramaMac.entitlements"

sign_component() {
  local target_path="$1"
  if [[ $# -ge 2 && -n "$2" ]]; then
    if [[ "${SIGN_IDENTITY}" == "-" ]]; then
      codesign --force --entitlements "$2" --sign - "${target_path}"
    else
      codesign --force --options runtime --timestamp --entitlements "$2" --sign "${SIGN_IDENTITY}" "${target_path}"
    fi
  else
    if [[ "${SIGN_IDENTITY}" == "-" ]]; then
      codesign --force --sign - "${target_path}"
    else
      codesign --force --options runtime --timestamp --sign "${SIGN_IDENTITY}" "${target_path}"
    fi
  fi
}

sign_sparkle_helper() {
  local target_path="$1"
  if [[ "${SIGN_IDENTITY}" == "-" ]]; then
    codesign --force --preserve-metadata=identifier --sign - "${target_path}"
  else
    codesign --force --options runtime --timestamp --preserve-metadata=identifier --sign "${SIGN_IDENTITY}" "${target_path}"
  fi
}

if [[ -d "${FRAMEWORKS_DIR}/Sparkle.framework" ]]; then
  SPARKLE_VER="${FRAMEWORKS_DIR}/Sparkle.framework/Versions/B"
  [[ -d "${SPARKLE_VER}/XPCServices/Installer.xpc" ]] && sign_sparkle_helper "${SPARKLE_VER}/XPCServices/Installer.xpc"
  [[ -f "${SPARKLE_VER}/Autoupdate" ]] && sign_sparkle_helper "${SPARKLE_VER}/Autoupdate"
  [[ -d "${SPARKLE_VER}/Updater.app" ]] && sign_sparkle_helper "${SPARKLE_VER}/Updater.app"
  sign_component "${FRAMEWORKS_DIR}/Sparkle.framework"
fi

for fw in "${FRAMEWORKS_DIR}"/*.framework; do
  [[ -d "${fw}" && "$(basename "${fw}")" != "Sparkle.framework" ]] && sign_component "${fw}"
done

sign_component "${MACOS_DIR}/FramaMac" "${ENTITLEMENTS}"
sign_component "${APP_DIR}" "${ENTITLEMENTS}"

echo "==> [6/6] Packaging notarization-ready DMG image"
DMG_STAGING="${ICON_WORK}/dmg_root"
mkdir -p "${DMG_STAGING}"
cp -R "${APP_DIR}" "${DMG_STAGING}/Frama.app"
ln -s /Applications "${DMG_STAGING}/Applications"

DMG_OUT="${DIST_DIR}/Frama-${VERSION}-macOS.dmg"
rm -f "${DMG_OUT}"
hdiutil create \
  -volname "Frama 帧影 ${VERSION}" \
  -srcfolder "${DMG_STAGING}" \
  -ov \
  -format UDZO \
  "${DMG_OUT}" >/dev/null

if [[ "${SIGN_IDENTITY}" != "-" ]]; then
  codesign --force --timestamp --sign "${SIGN_IDENTITY}" "${DMG_OUT}"
fi

SHA256_SUM="$(shasum -a 256 "${DMG_OUT}" | awk '{print $1}')"
echo "${SHA256_SUM}  $(basename "${DMG_OUT}")" > "${DIST_DIR}/SHA256SUMS.txt"

echo "==> Packaging complete:"
echo "    App Bundle : ${APP_DIR}"
echo "    DMG Image  : ${DMG_OUT}"
echo "    SHA-256    : ${SHA256_SUM}"
