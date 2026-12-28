#!/usr/bin/env bash
set -euo pipefail

# Production compliance & App Store / Notarization gatekeeper for Apple native artifacts:
# 1. Verifies Info.plist & PrivacyInfo.xcprivacy syntax and required API reason declarations.
# 2. Verifies Frama.app dynamic linkage contains ZERO Homebrew / /usr/local / /opt/homebrew leaks.
# 3. Audits every embedded binary & dynamic framework for ZERO `--enable-gpl` / `--enable-nonfree` contamination.
# 4. Verifies code signature integrity (`codesign --verify --deep --strict`) and DMG SHA-256 manifest.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APPLE_DIR="${ROOT_DIR}/apple"
APP_DIR="${APPLE_DIR}/dist/Frama.app"
MACOS_ONLY=0
IOS_APP_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --macos-only)
      MACOS_ONLY=1
      shift
      ;;
    --ios-app)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "FAIL: --ios-app requires a path to built iOS .app bundle" >&2
        exit 1
      fi
      IOS_APP_DIR="$2"
      shift 2
      ;;
    *)
      echo "FAIL: Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

echo "==> [Compliance 1/6] Linting Info.plist, PrivacyInfo.xcprivacy, Entitlements, UTIs & App Store keys"
for plist_file in \
  "${APPLE_DIR}/Resources/macOS/Info.plist" \
  "${APPLE_DIR}/Resources/macOS/PrivacyInfo.xcprivacy" \
  "${APPLE_DIR}/Resources/macOS/FramaMac.entitlements" \
  "${APPLE_DIR}/Resources/iOS/Info.plist" \
  "${APPLE_DIR}/Resources/iOS/PrivacyInfo.xcprivacy" \
  "${APPLE_DIR}/Resources/iOS/FramaiOS.entitlements"; do
  if [[ ! -f "${plist_file}" ]]; then
    echo "FAIL: Missing required plist/privacy/entitlements manifest: ${plist_file}" >&2
    exit 1
  fi
  plutil -lint "${plist_file}" >/dev/null
done

python3 - "${APPLE_DIR}" <<'PY'
import base64, pathlib, plistlib, struct, sys

apple_dir = pathlib.Path(sys.argv[1])
mac_info = plistlib.loads((apple_dir / "Resources/macOS/Info.plist").read_bytes())
ios_info = plistlib.loads((apple_dir / "Resources/iOS/Info.plist").read_bytes())
mac_ent = plistlib.loads((apple_dir / "Resources/macOS/FramaMac.entitlements").read_bytes())
ios_ent = plistlib.loads((apple_dir / "Resources/iOS/FramaiOS.entitlements").read_bytes())
project_yml = (apple_dir / "project.yml").read_text(encoding="utf-8")

ed_key_b64 = mac_info.get("SUPublicEDKey", "")
assert ed_key_b64, "FAIL: macOS Info.plist missing SUPublicEDKey"
raw_ed = base64.b64decode(ed_key_b64, validate=True)
assert len(raw_ed) == 32, f"FAIL: SUPublicEDKey must decode to 32 bytes, got {len(raw_ed)}"
p_ed = (1 << 255) - 19
d_ed = (-121665 * pow(121666, p_ed - 2, p_ed)) % p_ed
y_ed = int.from_bytes(raw_ed, "little") & ((1 << 255) - 1)
assert 1 < y_ed < p_ed, "FAIL: SUPublicEDKey y-coordinate out of canonical Ed25519 range"
u_ed = (y_ed * y_ed - 1) % p_ed
v_ed = (d_ed * y_ed * y_ed + 1) % p_ed
x2_ed = (u_ed * pow(v_ed, p_ed - 2, p_ed)) % p_ed
assert x2_ed == 0 or pow(x2_ed, (p_ed - 1) // 2, p_ed) == 1, (
    "FAIL: SUPublicEDKey is NOT a valid point on the Ed25519 curve (Sparkle EdDSA verification would fail)"
)

assert "Luis-suarez/frama" in mac_info.get("SUFeedURL", ""), "FAIL: macOS SUFeedURL must reference canonical Luis-suarez/frama repo"
assert mac_info.get("ITSAppUsesNonExemptEncryption") is False, "FAIL: macOS missing ITSAppUsesNonExemptEncryption=false"
assert ios_info.get("ITSAppUsesNonExemptEncryption") is False, "FAIL: iOS missing ITSAppUsesNonExemptEncryption=false"
assert ios_info.get("NSFaceIDUsageDescription", "").strip(), "FAIL: iOS Info.plist missing NSFaceIDUsageDescription required for LocalAuthentication"
assert "_http._tcp" not in mac_info.get("NSBonjourServices", []), "FAIL: macOS NSBonjourServices must not request generic _http._tcp"
assert "_http._tcp" not in ios_info.get("NSBonjourServices", []), "FAIL: iOS NSBonjourServices must not request generic _http._tcp"
assert mac_ent.get("com.apple.security.network.server") is True, "FAIL: FramaMac.entitlements must allow local frama-proxy loopback bind"
assert not (apple_dir / "Resources/macOS/FramaMac.AppStore.entitlements").exists(), (
    "FAIL: Stale FramaMac.AppStore.entitlements must not exist (macOS distribution is locked to Developer ID Notarized DMG + Sparkle 2)"
)
assert "AppStore:" not in project_yml, "FAIL: project.yml must not declare half-baked macOS AppStore config linking Sparkle"
assert "ENABLE_HARDENED_RUNTIME: YES" in project_yml, "FAIL: apple/project.yml FramaMac must set ENABLE_HARDENED_RUNTIME: YES (not misspelled HARDENED_RUNTIME)"
assert ios_info.get("LSSupportsOpeningDocumentsInPlace") is True, "FAIL: iOS Info.plist must set LSSupportsOpeningDocumentsInPlace=true to prevent Documents/Inbox bloat"
for label, info_dict in [("macOS", mac_info), ("iOS", ios_info)]:
    exported_utis = [u.get("UTTypeIdentifier") for u in info_dict.get("UTExportedTypeDeclarations", [])]
    assert "io.github.luissuarez.frama.backup" in exported_utis, (
        f"FAIL: {label} Info.plist must export io.github.luissuarez.frama.backup (.frama) UTI"
    )
    imported_utis = [u.get("UTTypeIdentifier") for u in info_dict.get("UTImportedTypeDeclarations", [])]
    assert "io.github.luissuarez.frama.sub-ass" in imported_utis and "io.github.luissuarez.frama.sub-srt" in imported_utis, (
        f"FAIL: {label} Info.plist must declare precise subtitle UTIs (io.github.luissuarez.frama.sub-ass & sub-srt)"
    )
    doc_types = info_dict.get("CFBundleDocumentTypes", [])
    has_movie_doc = any(
        "public.movie" in doc_type.get("LSItemContentTypes", [])
        for doc_type in doc_types
    )
    assert has_movie_doc, f"FAIL: {label} CFBundleDocumentTypes must declare local video types (public.movie)"
    for doc_type in doc_types:
        content_types = doc_type.get("LSItemContentTypes", [])
        assert "public.data" not in content_types, (
            f"FAIL: {label} CFBundleDocumentTypes must NEVER claim wildcard public.data"
        )
assert "Sparkle" in project_yml and "Artifacts/FramaMpvDynamic.xcframework" in project_yml, (
    "FAIL: apple/project.yml FramaMac target must embed both Sparkle and FramaMpvDynamic.xcframework"
)
assert "Artifacts/FramaFFmpegDynamic.xcframework" in project_yml, (
    "FAIL: apple/project.yml FramaiOS target must embed pure LGPL-2.1 FramaFFmpegDynamic.xcframework"
)
assert (apple_dir / "Resources/macOS/AppIcon.icns").is_file(), (
    "FAIL: Missing checked-in apple/Resources/macOS/AppIcon.icns required for Xcode archive ITMS-90236"
)
assert "com.apple.developer.networking.multicast" not in ios_ent, "FAIL: FramaiOS.entitlements must not include restricted multicast entitlement"

icon_path = apple_dir / "Resources/iOS/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"
assert icon_path.is_file(), "FAIL: Missing iOS 1024x1024 AppIcon"
icon_blob = icon_path.read_bytes()
assert icon_blob[:8] == b"\x89PNG\r\n\x1a\n" and icon_blob[12:16] == b"IHDR", "FAIL: Invalid PNG header in AppIcon-1024.png"
icon_w, icon_h, bit_depth, color_type = struct.unpack(">IIBB", icon_blob[16:26])
assert (icon_w, icon_h) == (1024, 1024), f"FAIL: AppIcon-1024.png must be 1024x1024, got {icon_w}x{icon_h}"
assert bit_depth == 8 and color_type == 2, (
    f"FAIL: AppIcon-1024.png must be 24-bit RGB without alpha (color_type=2) to pass ITMS-90717, got bit_depth={bit_depth}, color_type={color_type}"
)

assert (apple_dir / "Resources/iOS/Assets.xcassets/ObsidianBackground.colorset/Contents.json").is_file(), "FAIL: Missing iOS ObsidianBackground colorset"

for label, priv_rel in [("macOS", "Resources/macOS/PrivacyInfo.xcprivacy"), ("iOS", "Resources/iOS/PrivacyInfo.xcprivacy")]:
    priv = plistlib.loads((apple_dir / priv_rel).read_bytes())
    ts_reasons = []
    for entry in priv.get("NSPrivacyAccessedAPITypes", []):
        if entry.get("NSPrivacyAccessedAPIType") == "NSPrivacyAccessedAPICategoryFileTimestamp":
            ts_reasons.extend(entry.get("NSPrivacyAccessedAPITypeReasons", []))
    assert "C617.1" in ts_reasons and "3B52.1" in ts_reasons, (
        f"FAIL: {label} PrivacyInfo.xcprivacy FileTimestamp reasons must declare both C617.1 and 3B52.1, got {ts_reasons}"
    )
PY

if [[ ! -d "${APP_DIR}" ]]; then
  echo "ERROR: ${APP_DIR} not found. Run ./apple/scripts/package-macos-app.sh first." >&2
  exit 1
fi

echo "==> [Compliance 2/6] Verifying embedded PrivacyInfo, LICENSE, Resources Bundle & THIRD_PARTY_NOTICES in Frama.app"
if grep -rn "Bundle\.module" "${APPLE_DIR}/Sources/FramaSharedUI" | grep -vE ":[0-9]+:[[:space:]]*//" >/dev/null; then
  echo "FAIL: Raw SwiftPM Bundle.module usage detected in FramaSharedUI (crashes in sandboxed macOS .app; use FramaSharedResources.bundle instead)" >&2
  exit 1
fi
for required_res in \
  "${APP_DIR}/Contents/Info.plist" \
  "${APP_DIR}/Contents/Resources/PrivacyInfo.xcprivacy" \
  "${APP_DIR}/Contents/Frameworks/FramaMpvDynamic.framework/Versions/A/Resources/PrivacyInfo.xcprivacy" \
  "${APP_DIR}/Contents/Resources/LICENSE" \
  "${APP_DIR}/Contents/Resources/THIRD_PARTY_NOTICES.md"; do
  if [[ ! -s "${required_res}" ]]; then
    echo "FAIL: Missing required bundle resource: ${required_res}" >&2
    exit 1
  fi
done
SHARED_UI_RES_BUNDLE="${APP_DIR}/Contents/Resources/FramaApple_FramaSharedUI.bundle"
if [[ ! -s "${SHARED_UI_RES_BUNDLE}/poster-desert.jpg" && ! -s "${SHARED_UI_RES_BUNDLE}/Contents/Resources/poster-desert.jpg" ]]; then
  echo "FAIL: Missing required poster-desert.jpg inside ${SHARED_UI_RES_BUNDLE}" >&2
  exit 1
fi
plutil -lint "${APP_DIR}/Contents/Frameworks/FramaMpvDynamic.framework/Versions/A/Resources/PrivacyInfo.xcprivacy" >/dev/null
python3 - "${APP_DIR}/Contents/Frameworks/FramaMpvDynamic.framework/Versions/A/Resources/PrivacyInfo.xcprivacy" "${APPLE_DIR}/Artifacts/FramaFFmpegDynamic.xcframework/ios-arm64/FramaFFmpegDynamic.framework/PrivacyInfo.xcprivacy" "${APPLE_DIR}/Artifacts/FramaFFmpegDynamic.xcframework/ios-arm64_x86_64-simulator/FramaFFmpegDynamic.framework/PrivacyInfo.xcprivacy" <<'PY'
import pathlib, plistlib, sys

for arg in sys.argv[1:]:
    p = pathlib.Path(arg)
    if not p.is_file():
        continue
    data = plistlib.loads(p.read_bytes())
    apis = {item["NSPrivacyAccessedAPIType"]: set(item.get("NSPrivacyAccessedAPITypeReasons", [])) for item in data.get("NSPrivacyAccessedAPITypes", [])}
    forbidden_cats = {"NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPICategoryDiskSpace"}
    leaked = forbidden_cats.intersection(apis.keys())
    if leaked:
        raise SystemExit(f"FAIL: Framework {p} must NOT declare host-app-only privacy categories: {sorted(leaked)}")
    ts_reasons = apis.get("NSPrivacyAccessedAPICategoryFileTimestamp", set())
    if not {"C617.1", "3B52.1"}.issubset(ts_reasons):
        raise SystemExit(f"FAIL: Framework {p} FileTimestamp reasons missing C617.1/3B52.1: {ts_reasons}")
    boot_reasons = apis.get("NSPrivacyAccessedAPICategorySystemBootTime", set())
    if "35F9.1" not in boot_reasons:
        raise SystemExit(f"FAIL: Framework {p} SystemBootTime reason missing 35F9.1: {boot_reasons}")
print("    Verified embedded framework PrivacyInfo.xcprivacy manifests: strictly minimal (zero UserDefaults/DiskSpace leakage).")
PY
for fw_dir in "${APP_DIR}/Contents/Frameworks"/*.framework; do
  [[ -d "${fw_dir}" ]] || continue
  for forbidden_sub in Headers PrivateHeaders Modules Versions/A/Headers Versions/A/PrivateHeaders Versions/A/Modules Versions/B/Headers Versions/B/PrivateHeaders Versions/B/Modules; do
    if [[ -e "${fw_dir}/${forbidden_sub}" ]]; then
      echo "FAIL: Embedded framework still contains build-time headers/modules: ${fw_dir}/${forbidden_sub}" >&2
      exit 1
    fi
  done
done

echo "==> [Compliance 3/6] Auditing Mach-O dynamic linkage (true MH_DYLIB FramaMpvDynamic + zero Homebrew leaks)"
OTOOL_OUT="$(otool -L "${APP_DIR}/Contents/MacOS/FramaMac")"
if echo "${OTOOL_OUT}" | grep -E "(/opt/homebrew|/usr/local)" >/dev/null; then
  echo "FAIL: Host Homebrew / /usr/local library leak detected in FramaMac:" >&2
  echo "${OTOOL_OUT}" >&2
  exit 1
fi
LEAKED_RPATHS="$(otool -l "${APP_DIR}/Contents/MacOS/FramaMac" | awk '/cmd LC_RPATH/{flag=1;next} flag && $1=="path"{print $2; flag=0}' | grep -E '^(/Applications/Xcode|/Users/)' || true)"
if [[ -n "${LEAKED_RPATHS}" ]]; then
  echo "FAIL: Host build-machine absolute LC_RPATH leaked in FramaMac:" >&2
  echo "${LEAKED_RPATHS}" >&2
  exit 1
fi
if ! echo "${OTOOL_OUT}" | grep -q "@rpath/FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic"; then
  echo "FAIL: FramaMac is NOT dynamically linked against @rpath/FramaMpvDynamic.framework (LGPL shared library mechanism violated):" >&2
  echo "${OTOOL_OUT}" >&2
  exit 1
fi
MPV_BUNDLED="${APP_DIR}/Contents/Frameworks/FramaMpvDynamic.framework/Versions/A/FramaMpvDynamic"
if [[ ! -f "${MPV_BUNDLED}" ]] || ! file "${MPV_BUNDLED}" | grep -q "dynamically linked shared library"; then
  echo "FAIL: Bundled FramaMpvDynamic is missing or not an MH_DYLIB shared library" >&2
  exit 1
fi

echo "==> [Compliance 4/6] Auditing all embedded Mach-O binaries for ZERO --enable-gpl contamination"
python3 - "${APP_DIR}" <<'PY'
import pathlib, subprocess, sys

app_dir = pathlib.Path(sys.argv[1])
forbidden_tokens = [
    b"--enable-gpl",
    b"--enable-nonfree",
    b"--enable-libx264",
    b"--enable-libx265",
    b"--enable-libxvid",
]

checked = 0
for candidate in app_dir.rglob("*"):
    if not candidate.is_file() or candidate.is_symlink():
        continue
    try:
        head = candidate.read_bytes()[:4]
    except OSError:
        continue
    # Mach-O magic numbers (MH_MAGIC_64, MH_CIGAM_64, FAT_MAGIC, FAT_CIGAM)
    if head not in (
        b"\xcf\xfa\xed\xfe",
        b"\xfe\xed\xfa\xcf",
        b"\xca\xfe\xba\xbe",
        b"\xbe\xba\xfe\xca",
    ):
        continue
    blob = candidate.read_bytes()
    checked += 1
    for tok in forbidden_tokens:
        if tok in blob:
            raise SystemExit(
                f"FAIL: Forbidden GPL build token {tok.decode()} found inside {candidate}"
            )

if checked == 0:
    raise SystemExit("FAIL: No Mach-O binaries inspected inside Frama.app")
print(f"    Verified {checked} Mach-O binaries inside Frama.app: ZERO GPL flags found.")
PY

if [[ "${MACOS_ONLY}" -eq 1 ]]; then
  echo "==> [Compliance 5/6] Skipping iOS FramaFFmpegDynamic.xcframework audit (--macos-only)"
else
echo "==> [Compliance 5/6] Auditing iOS App Store FramaFFmpegDynamic.xcframework (Pure LGPL-2.1, ZERO GPL / LGPL-3.0 / External TLS)"
IOS_FFMPEG_XCFW="${APPLE_DIR}/Artifacts/FramaFFmpegDynamic.xcframework"
if [[ ! -d "${IOS_FFMPEG_XCFW}" ]]; then
  echo "FAIL: Missing ${IOS_FFMPEG_XCFW}. Run ./apple/scripts/build-ios-ffmpeg-lgpl21.sh first." >&2
  exit 1
fi
for slice_id in ios-arm64 ios-arm64_x86_64-simulator; do
  SLICE_FW="${IOS_FFMPEG_XCFW}/${slice_id}/FramaFFmpegDynamic.framework"
  SLICE_BIN="${SLICE_FW}/FramaFFmpegDynamic"
  if [[ ! -f "${SLICE_BIN}" ]] || ! file "${SLICE_BIN}" | grep -q "dynamically linked shared library"; then
    echo "FAIL: ${SLICE_BIN} is missing or not a true MH_DYLIB shared library" >&2
    exit 1
  fi
  if otool -L "${SLICE_BIN}" | grep -E "(/opt/homebrew|/usr/local)" >/dev/null; then
    echo "FAIL: Host Homebrew / /usr/local leak in ${SLICE_BIN}" >&2
    otool -L "${SLICE_BIN}" >&2
    exit 1
  fi
  plutil -lint "${SLICE_FW}/Info.plist" >/dev/null
  plutil -lint "${SLICE_FW}/PrivacyInfo.xcprivacy" >/dev/null
done
python3 - "${IOS_FFMPEG_XCFW}" <<'PY'
import pathlib, sys

root = pathlib.Path(sys.argv[1])
forbidden = [
    b"--enable-gpl",
    b"--enable-version3",
    b"--enable-nonfree",
    b"--enable-gnutls",
    b"--enable-openssl",
    b"--enable-gmp",
    b"--enable-libx264",
    b"--enable-libx265",
    b"--enable-libsmbclient",
]
for rel in [
    "ios-arm64/FramaFFmpegDynamic.framework/FramaFFmpegDynamic",
    "ios-arm64_x86_64-simulator/FramaFFmpegDynamic.framework/FramaFFmpegDynamic",
]:
    p = root / rel
    blob = p.read_bytes()
    for tok in forbidden:
        if tok in blob:
            raise SystemExit(f"FAIL: Forbidden App Store token {tok.decode()} inside {p}")
    if b"--disable-gpl" not in blob or b"--disable-version3" not in blob:
        raise SystemExit(f"FAIL: Missing explicit --disable-gpl / --disable-version3 markers inside {p}")
print("    Verified 2 iOS FramaFFmpegDynamic MH_DYLIB slices: Pure LGPL-2.1 (0 GPL, 0 LGPL-3.0, 0 external TLS).")
PY
fi

echo "==> [Compliance 6/6] Verifying PrivacyInfo Required-Reason APIs, code signature & DMG SHA-256 checksum"
for pinfo in "${APPLE_DIR}/Resources/iOS/PrivacyInfo.xcprivacy" "${APPLE_DIR}/Resources/macOS/PrivacyInfo.xcprivacy"; do
  plutil -lint "${pinfo}" >/dev/null
  if ! grep -q "85F4.1" "${pinfo}"; then
    echo "FAIL: Missing DiskSpace Required Reason API code 85F4.1 in ${pinfo}" >&2
    exit 1
  fi
done
if grep -q -- '--preserve-metadata=identifier,entitlements --timestamp=none' "${APPLE_DIR}/project.yml"; then
  echo "FAIL: project.yml strips signing timestamp on non-adhoc Apple Distribution iOS frameworks" >&2
  exit 1
fi
if [[ -n "${IOS_APP_DIR}" ]]; then
  if [[ ! -d "${IOS_APP_DIR}" ]]; then
    echo "FAIL: --ios-app bundle directory not found: ${IOS_APP_DIR}" >&2
    exit 1
  fi
  echo "==> [Compliance iOS App Audit] Inspecting ${IOS_APP_DIR}"
  IOS_BIN="${IOS_APP_DIR}/FramaiOS"
  if [[ ! -f "${IOS_BIN}" ]]; then
    echo "FAIL: Missing FramaiOS binary inside ${IOS_APP_DIR}" >&2
    exit 1
  fi
  IOS_OTOOL="$(otool -L "${IOS_BIN}")"
  if echo "${IOS_OTOOL}" | grep -E "(Sparkle|FramaMpvDynamic|/opt/homebrew|/usr/local)" >/dev/null; then
    echo "FAIL: Forbidden linkage in FramaiOS binary:" >&2
    echo "${IOS_OTOOL}" >&2
    exit 1
  fi
  IOS_RPATHS="$(otool -l "${IOS_BIN}" | awk '/cmd LC_RPATH/{f=2;next} f>0{f--; if(/path /) print $2}')"
  if echo "${IOS_RPATHS}" | grep -E "^(/Users/|/opt/|/usr/local|/Applications/Xcode|/var/)" >/dev/null; then
    echo "FAIL: Host absolute LC_RPATH leaked in FramaiOS binary:" >&2
    echo "${IOS_RPATHS}" >&2
    exit 1
  fi
  for req_ios in PrivacyInfo.xcprivacy LICENSE THIRD_PARTY_NOTICES.md; do
    if [[ ! -f "${IOS_APP_DIR}/${req_ios}" ]]; then
      echo "FAIL: Missing required App Store compliance resource ${req_ios} in ${IOS_APP_DIR}" >&2
      exit 1
    fi
  done
  IOS_FF_BIN="${IOS_APP_DIR}/Frameworks/FramaFFmpegDynamic.framework/FramaFFmpegDynamic"
  if [[ ! -f "${IOS_FF_BIN}" ]]; then
    echo "FAIL: Missing embedded FramaFFmpegDynamic.framework binary in ${IOS_APP_DIR}" >&2
    exit 1
  fi
  if strings "${IOS_FF_BIN}" | grep -E "(--enable-gpl|--enable-nonfree|--enable-version3|libx264|libx265|libmbedtls|libssl|libcrypto|libgnutls)" >/dev/null; then
    echo "FAIL: Forbidden GPL/LGPL-3.0/external-TLS symbol detected in embedded ${IOS_FF_BIN}" >&2
    exit 1
  fi
  IOS_FF_PINFO="${IOS_APP_DIR}/Frameworks/FramaFFmpegDynamic.framework/PrivacyInfo.xcprivacy"
  if [[ ! -f "${IOS_FF_PINFO}" ]]; then
    echo "FAIL: Missing PrivacyInfo.xcprivacy inside embedded FramaFFmpegDynamic.framework" >&2
    exit 1
  fi
  plutil -lint "${IOS_FF_PINFO}" >/dev/null
  for ios_fw in "${IOS_APP_DIR}/Frameworks"/*.framework; do
    [[ -d "${ios_fw}" ]] || continue
    fw_name="$(basename "${ios_fw}" .framework)"
    if [[ -f "${ios_fw}/${fw_name}" ]]; then
      fw_rpaths="$(otool -l "${ios_fw}/${fw_name}" | awk '/cmd LC_RPATH/{f=2;next} f>0{f--; if(/path /) print $2}')"
      if echo "${fw_rpaths}" | grep -E "^(/Users/|/opt/|/usr/local|/Applications/Xcode|/var/)" >/dev/null; then
        echo "FAIL: Host absolute LC_RPATH leaked in embedded iOS framework ${ios_fw}:" >&2
        echo "${fw_rpaths}" >&2
        exit 1
      fi
    fi
    for forbidden_sub in Headers PrivateHeaders Modules; do
      if [[ -e "${ios_fw}/${forbidden_sub}" ]]; then
        echo "FAIL: Embedded iOS framework still contains ${forbidden_sub}: ${ios_fw}/${forbidden_sub}" >&2
        exit 1
      fi
    done
  done
  plutil -lint "${IOS_APP_DIR}/PrivacyInfo.xcprivacy" >/dev/null
  echo "    Verified FramaiOS binary + FramaFFmpegDynamic.framework (0 host LC_RPATH, pure LGPL-2.1, PrivacyInfo valid)."
fi
codesign --verify --deep --strict "${APP_DIR}"
(
  cd "${APPLE_DIR}/dist"
  shasum -a 256 -c SHA256SUMS.txt
)

echo "==> ALL APPLE COMPLIANCE & PACKAGING CHECKS PASSED."
