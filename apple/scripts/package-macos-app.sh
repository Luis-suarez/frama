#!/usr/bin/env bash
set -euo pipefail

# Build and package Frama.app (macOS 14+ native SwiftUI + LGPL MPVKit dynamic frameworks + Sparkle 2)
# and create a notarization-ready compressed DMG image (apple/dist/Frama-<version>-macOS.dmg).
#
# Usage:
#   ./apple/scripts/package-macos-app.sh                                     # release Universal Frama.app + DMG
#   ./apple/scripts/package-macos-app.sh --release --all-archs --tag v0.2.0-rc.1  # also emit arm64/x86_64/universal release DMGs + SHA256SUMS-macOS.txt
#   ./apple/scripts/package-macos-app.sh --debug                             # fast debug build + signed Frama.app + DMG

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APPLE_DIR="${ROOT_DIR}/apple"
DIST_DIR="${APPLE_DIR}/dist"
VERSION="0.2.0"
RELEASE_TAG=""
CONFIG="release"
SKIP_RUST=0
ALL_ARCHS=0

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
    --all-archs)
      ALL_ARCHS=1
      shift
      ;;
    --tag)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "ERROR: --tag requires a non-empty release tag (e.g. v0.2.0-rc.1)" >&2
        exit 1
      fi
      RELEASE_TAG="$2"
      shift 2
      ;;
    *)
      echo "ERROR: Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

if [[ -z "${RELEASE_TAG}" ]]; then
  RELEASE_TAG="v${VERSION}"
fi
if [[ "${ALL_ARCHS}" -eq 1 && "${CONFIG}" != "release" ]]; then
  echo "ERROR: --all-archs requires --release build mode" >&2
  exit 1
fi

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

sign_app_bundle() {
  local bundle_path="$1"
  local frameworks_path="${bundle_path}/Contents/Frameworks"
  local exec_bin="${bundle_path}/Contents/MacOS/FramaMac"

  if [[ -d "${frameworks_path}/Sparkle.framework" ]]; then
    local sparkle_ver="${frameworks_path}/Sparkle.framework/Versions/B"
    [[ -d "${sparkle_ver}/XPCServices/Installer.xpc" ]] && sign_sparkle_helper "${sparkle_ver}/XPCServices/Installer.xpc"
    [[ -f "${sparkle_ver}/Autoupdate" ]] && sign_sparkle_helper "${sparkle_ver}/Autoupdate"
    [[ -d "${sparkle_ver}/Updater.app" ]] && sign_sparkle_helper "${sparkle_ver}/Updater.app"
    sign_component "${frameworks_path}/Sparkle.framework"
  fi

  for fw in "${frameworks_path}"/*.framework; do
    [[ -d "${fw}" && "$(basename "${fw}")" != "Sparkle.framework" ]] && sign_component "${fw}"
  done

  sign_component "${exec_bin}" "${ENTITLEMENTS}"
  sign_component "${bundle_path}" "${ENTITLEMENTS}"
}

create_signed_dmg() {
  local src_app="$1"
  local dmg_path="$2"
  local vol_name="$3"
  local stage_dir
  stage_dir="$(mktemp -d "${ICON_WORK}/dmg_stage.XXXXXX")"
  cp -R "${src_app}" "${stage_dir}/Frama.app"
  ln -s /Applications "${stage_dir}/Applications"

  rm -f "${dmg_path}"
  hdiutil create \
    -volname "${vol_name}" \
    -srcfolder "${stage_dir}" \
    -ov \
    -format UDZO \
    "${dmg_path}" >/dev/null
  rm -rf "${stage_dir}"

  if [[ "${SIGN_IDENTITY}" != "-" ]]; then
    codesign --force --timestamp --sign "${SIGN_IDENTITY}" "${dmg_path}"
  fi
}

thin_and_package_arch_dmg() {
  local src_universal_app="$1"
  local target_arch="$2"
  local out_dmg="$3"
  local vol_name="$4"
  local thin_app="${ICON_WORK}/Frama-${target_arch}.app"

  rm -rf "${thin_app}"
  cp -R "${src_universal_app}" "${thin_app}"

  while IFS= read -r -d '' bin_file; do
    if file -b "${bin_file}" | grep -q "Mach-O universal binary"; then
      if lipo -archs "${bin_file}" | tr ' ' '\n' | grep -Fxq "${target_arch}"; then
        local orig_mode
        orig_mode="$(stat -f '%Lp' "${bin_file}")"
        lipo "${bin_file}" -thin "${target_arch}" -output "${bin_file}.thin"
        mv "${bin_file}.thin" "${bin_file}"
        chmod "${orig_mode}" "${bin_file}"
      fi
    fi
  done < <(find "${thin_app}" -type f -print0)

  local actual_exec_archs actual_mpv_archs
  actual_exec_archs="$(lipo -archs "${thin_app}/Contents/MacOS/FramaMac" | xargs)"
  actual_mpv_archs="$(lipo -archs "${thin_app}/Contents/Frameworks/FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic" | xargs)"
  if [[ "${actual_exec_archs}" != "${target_arch}" || "${actual_mpv_archs}" != "${target_arch}" ]]; then
    echo "ERROR: Expected ${target_arch} thin slice, got FramaMac='${actual_exec_archs}' FramaMpvDynamic='${actual_mpv_archs}'" >&2
    exit 1
  fi

  sign_app_bundle "${thin_app}"
  codesign --verify --deep --strict "${thin_app}"
  create_signed_dmg "${thin_app}" "${out_dmg}" "${vol_name}"
  rm -rf "${thin_app}"
}

sign_app_bundle "${APP_DIR}"

echo "==> [6/6] Packaging notarization-ready DMG image"
DMG_OUT="${DIST_DIR}/Frama-${VERSION}-macOS.dmg"
create_signed_dmg "${APP_DIR}" "${DMG_OUT}" "Frama 帧影 ${VERSION}"

SHA256_SUM="$(shasum -a 256 "${DMG_OUT}" | awk '{print $1}')"
echo "${SHA256_SUM}  $(basename "${DMG_OUT}")" > "${DIST_DIR}/SHA256SUMS.txt"

if [[ "${ALL_ARCHS}" -eq 1 ]]; then
  echo "==> [6b/6] Packaging per-architecture & Universal release DMGs (${RELEASE_TAG}: arm64, x86_64, universal)"
  UNIV_ARCHS="$(lipo -archs "${MACOS_DIR}/FramaMac" | tr ' ' '\n' | sort | xargs)"
  if [[ "${UNIV_ARCHS}" != "arm64 x86_64" ]]; then
    echo "ERROR: Expected universal arm64+x86_64 FramaMac before slicing, got: ${UNIV_ARCHS}" >&2
    exit 1
  fi

  DMG_UNIV_REL="${DIST_DIR}/frama-${RELEASE_TAG}-macos-universal.dmg"
  DMG_ARM64_REL="${DIST_DIR}/frama-${RELEASE_TAG}-macos-arm64.dmg"
  DMG_X86_REL="${DIST_DIR}/frama-${RELEASE_TAG}-macos-x86_64.dmg"

  cp "${DMG_OUT}" "${DMG_UNIV_REL}"
  thin_and_package_arch_dmg "${APP_DIR}" "arm64" "${DMG_ARM64_REL}" "Frama 帧影 ${RELEASE_TAG} (Apple Silicon)"
  thin_and_package_arch_dmg "${APP_DIR}" "x86_64" "${DMG_X86_REL}" "Frama 帧影 ${RELEASE_TAG} (Intel)"

  (
    cd "${DIST_DIR}"
    shasum -a 256 \
      "$(basename "${DMG_ARM64_REL}")" \
      "$(basename "${DMG_X86_REL}")" \
      "$(basename "${DMG_UNIV_REL}")" > SHA256SUMS-macOS.txt
    shasum -a 256 -c SHA256SUMS-macOS.txt
  )
fi

echo "==> Packaging complete:"
echo "    App Bundle : ${APP_DIR}"
echo "    DMG Image  : ${DMG_OUT}"
echo "    SHA-256    : ${SHA256_SUM}"
if [[ "${ALL_ARCHS}" -eq 1 ]]; then
  echo "    Release DMGs (arm64 / x86_64 / universal):"
  ls -lh "${DIST_DIR}/frama-${RELEASE_TAG}-macos-"*.dmg
fi
