#!/usr/bin/env bash
set -euo pipefail

# Generates canonical macOS (.icns, Apple HIG squircle margin + shadow) and iOS/iPadOS (1024x1024 24-bit RGB no-alpha PNG)
# app icons directly from the repository's single source of truth: assets/icons/frama-concept-c.svg.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APPLE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPO_ROOT="$(cd "${APPLE_DIR}/.." && pwd)"
SVG_SRC="${REPO_ROOT}/assets/icons/frama-concept-c.svg"
IOS_OUT="${APPLE_DIR}/Resources/iOS/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"
MAC_OUT="${APPLE_DIR}/Resources/macOS/AppIcon.icns"

if [[ ! -f "${SVG_SRC}" ]]; then
  echo "error: Missing canonical icon SVG at ${SVG_SRC}" >&2
  exit 1
fi

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/frama-icons.XXXXXX")"
trap 'rm -rf "${TMP_DIR}"' EXIT

echo "==> [Icons 1/3] Rendering official assets/icons/frama-concept-c.svg at 1024x1024 via QuickLook"
qlmanage -t -s 1024 -o "${TMP_DIR}" "${SVG_SRC}" >/dev/null 2>&1
RAW_PNG="${TMP_DIR}/frama-concept-c.svg.png"
if [[ ! -f "${RAW_PNG}" ]]; then
  echo "error: QuickLook failed to render ${SVG_SRC}" >&2
  exit 1
fi

ICONSET_DIR="${TMP_DIR}/AppIcon.iconset"
mkdir -p "${ICONSET_DIR}"

echo "==> [Icons 2/3] Compositing 24-bit RGB iOS AppIcon-1024.png & macOS HIG Squircle iconset"
swift - "${RAW_PNG}" "${IOS_OUT}" "${ICONSET_DIR}" <<'SWIFT'
import AppKit
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let args = CommandLine.arguments
let srcPath = args[1]
let iosOutPath = args[2]
let iconsetDir = args[3]

guard let srcSource = CGImageSourceCreateWithURL(URL(fileURLWithPath: srcPath) as CFURL, nil),
      let srcCG = CGImageSourceCreateImageAtIndex(srcSource, 0, nil)
else {
    fputs("error: Failed to load rendered SVG PNG\n", stderr)
    exit(1)
}

func writePNG(_ image: CGImage, to path: String, opaqueRGB: Bool = false) {
    let url = URL(fileURLWithPath: path) as CFURL
    guard let dest = CGImageDestinationCreateWithURL(url, UTType.png.identifier as CFString, 1, nil) else {
        fputs("error: Failed to create PNG destination \(path)\n", stderr)
        exit(1)
    }
    if opaqueRGB {
        // Re-encode strictly as 24-bit RGB (no alpha channel) for App Store iOS AppIcon compliance
        let w = image.width
        let h = image.height
        let cs = CGColorSpace(name: CGColorSpace.sRGB)!
        guard let ctx = CGContext(
            data: nil,
            width: w,
            height: h,
            bitsPerComponent: 8,
            bytesPerRow: w * 4,
            space: cs,
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
        ) else {
            fputs("error: Failed to allocate RGB context\n", stderr)
            exit(1)
        }
        ctx.setFillColor(red: 0x12 / 255.0, green: 0x11 / 255.0, blue: 0x12 / 255.0, alpha: 1.0)
        ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
        ctx.interpolationQuality = .high
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
        guard let opaqueCG = ctx.makeImage() else { exit(1) }
        CGImageDestinationAddImage(dest, opaqueCG, nil)
    } else {
        CGImageDestinationAddImage(dest, image, nil)
    }
    guard CGImageDestinationFinalize(dest) else {
        fputs("error: Failed to finalize PNG \(path)\n", stderr)
        exit(1)
    }
}

// 1. iOS / iPadOS 1024x1024 Full-Bleed 24-bit RGB (No Alpha, No Rounded Corners — iOS applies squircle mask)
let srgb = CGColorSpace(name: CGColorSpace.sRGB)!
guard let iosCtx = CGContext(
    data: nil,
    width: 1024,
    height: 1024,
    bitsPerComponent: 8,
    bytesPerRow: 1024 * 4,
    space: srgb,
    bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
) else { exit(1) }
iosCtx.setFillColor(red: 0x12 / 255.0, green: 0x11 / 255.0, blue: 0x12 / 255.0, alpha: 1.0)
iosCtx.fill(CGRect(x: 0, y: 0, width: 1024, height: 1024))
iosCtx.interpolationQuality = .high
iosCtx.draw(srcCG, in: CGRect(x: 0, y: 0, width: 1024, height: 1024))
guard let iosCG = iosCtx.makeImage() else { exit(1) }
writePNG(iosCG, to: iosOutPath, opaqueRGB: true)

// 2. macOS 1024x1024 HIG Icon (824x824 continuous rounded squircle centered on 1024x1024 transparent canvas + subtle drop shadow)
func makeMacMaster1024() -> CGImage {
    guard let ctx = CGContext(
        data: nil,
        width: 1024,
        height: 1024,
        bitsPerComponent: 8,
        bytesPerRow: 1024 * 4,
        space: srgb,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else { exit(1) }
    ctx.clear(CGRect(x: 0, y: 0, width: 1024, height: 1024))
    ctx.interpolationQuality = .high

    let inset: CGFloat = 100.0
    let bodyRect = CGRect(x: inset, y: inset, width: 1024.0 - inset * 2.0, height: 1024.0 - inset * 2.0)
    let cornerRadius: CGFloat = 185.0
    let squircle = CGPath(roundedRect: bodyRect, cornerWidth: cornerRadius, cornerHeight: cornerRadius, transform: nil)

    // Soft macOS Dock drop shadow
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -18), blur: 32, color: CGColor(red: 0, green: 0, blue: 0, alpha: 0.42))
    ctx.addPath(squircle)
    ctx.setFillColor(red: 0x12 / 255.0, green: 0x11 / 255.0, blue: 0x12 / 255.0, alpha: 1.0)
    ctx.fillPath()
    ctx.restoreGState()

    // Clip official frama-concept-c.svg artwork inside squircle
    ctx.saveGState()
    ctx.addPath(squircle)
    ctx.clip()
    ctx.draw(srcCG, in: bodyRect)
    ctx.restoreGState()

    // Crisp 1.5px subtle obsidian glass rim highlight
    ctx.saveGState()
    let rimRect = bodyRect.insetBy(dx: 0.75, dy: 0.75)
    let rimPath = CGPath(roundedRect: rimRect, cornerWidth: cornerRadius - 0.75, cornerHeight: cornerRadius - 0.75, transform: nil)
    ctx.addPath(rimPath)
    ctx.setStrokeColor(red: 1.0, green: 1.0, blue: 1.0, alpha: 0.14)
    ctx.setLineWidth(1.5)
    ctx.strokePath()
    ctx.restoreGState()

    guard let out = ctx.makeImage() else { exit(1) }
    return out
}

let macMaster = makeMacMaster1024()
let specs: [(String, Int)] = [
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
    guard let ctx = CGContext(
        data: nil,
        width: px,
        height: px,
        bitsPerComponent: 8,
        bytesPerRow: px * 4,
        space: srgb,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else { exit(1) }
    ctx.clear(CGRect(x: 0, y: 0, width: px, height: px))
    ctx.interpolationQuality = .high
    ctx.draw(macMaster, in: CGRect(x: 0, y: 0, width: px, height: px))
    guard let scaled = ctx.makeImage() else { exit(1) }
    writePNG(scaled, to: "\(iconsetDir)/\(name)")
}
SWIFT

# Strip alpha strictly via Python zlib/IHDR check if ImageIO kept RGBA padding, guaranteeing color_type == 2 (24-bit RGB)
python3 - "${IOS_OUT}" <<'PY'
import struct, sys, zlib

path = sys.argv[1]
with open(path, "rb") as f:
    data = f.read()
assert data[:8] == b"\x89PNG\r\n\x1a\n"
pos = 8
w = h = bd = ct = 0
idat = bytearray()
while pos < len(data):
    ln = struct.unpack(">I", data[pos:pos+4])[0]
    ctype = data[pos+4:pos+8]
    chunk = data[pos+8:pos+8+ln]
    pos += 12 + ln
    if ctype == b"IHDR":
        w, h, bd, ct = struct.unpack(">IIBB", chunk[:10])
    elif ctype == b"IDAT":
        idat.extend(chunk)
    elif ctype == b"IEND":
        break

if ct != 2:
    # Convert RGBA/RGBX to pure 24-bit RGB (color_type = 2)
    bpp = 4 if ct == 6 else 3
    raw = zlib.decompress(bytes(idat))
    stride = w * bpp
    recon = bytearray(w * h * bpp)
    def paeth(a, b, c):
        p = a + b - c
        pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
        return a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
    idx = 0
    for y in range(h):
        ft = raw[idx]; idx += 1
        row_off = y * stride
        prev_off = (y - 1) * stride
        for x in range(stride):
            val = raw[idx]; idx += 1
            a = recon[row_off + x - bpp] if x >= bpp else 0
            b = recon[prev_off + x] if y > 0 else 0
            c = recon[row_off + x - bpp] if (y > 0 and x >= bpp) else 0
            if ft == 0: recon[row_off + x] = val
            elif ft == 1: recon[row_off + x] = (val + a) & 0xff
            elif ft == 2: recon[row_off + x] = (val + b) & 0xff
            elif ft == 3: recon[row_off + x] = (val + ((a + b) >> 1)) & 0xff
            elif ft == 4: recon[row_off + x] = (val + paeth(a, b, c)) & 0xff
    rgb_rows = bytearray()
    for y in range(h):
        rgb_rows.append(0)
        row_off = y * stride
        for x in range(w):
            p = row_off + x * bpp
            rgb_rows.extend(recon[p:p+3])
    def make_chunk(tag, payload):
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", zlib.crc32(tag + payload) & 0xffffffff)
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    out = b"\x89PNG\r\n\x1a\n" + make_chunk(b"IHDR", ihdr) + make_chunk(b"IDAT", zlib.compress(bytes(rgb_rows), 9)) + make_chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(out)
    print(f"Converted {path} -> {w}x{h} pure 24-bit RGB (color_type=2)")
else:
    print(f"Verified {path}: {w}x{h} pure 24-bit RGB (color_type=2)")
PY

echo "==> [Icons 3/3] Packing macOS AppIcon.icns via iconutil"
iconutil -c icns "${ICONSET_DIR}" -o "${MAC_OUT}"
cp "${ICONSET_DIR}/icon_512x512@2x.png" "/tmp/frama-icon-check/mac-icon-1024-preview.png"
echo "==> Done: ${IOS_OUT} & ${MAC_OUT}"
