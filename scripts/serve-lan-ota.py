#!/usr/bin/env python3
"""Zero-dependency LAN OTA server for Frama Android TV in-app self-updates.

Serves `/update.json` (with version, SHA-256, byte size, release notes, and APK URL)
and `/<apk-filename>` over the local Wi-Fi/Ethernet network so TVs can update in 1 second
directly inside Frama (stored in private cacheDir/updates/, immune to Dangbei cleanup).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import socket
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_APK = REPO_ROOT / "android-tv/build/outputs/apk/release/android-tv-release.apk"
GRADLE_FILE = REPO_ROOT / "android-tv/build.gradle.kts"


def read_gradle_version(gradle_path: Path = GRADLE_FILE) -> str:
    if not gradle_path.is_file():
        return "0.0.0"
    content = gradle_path.read_text(encoding="utf-8")
    match = re.search(r'versionName\s*=\s*"([^"]+)"', content)
    return match.group(1).strip() if match else "0.0.0"


def compute_sha256(file_path: Path) -> str:
    digest = hashlib.sha256()
    with file_path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def is_private_lan_ip(ip: str) -> bool:
    if ip.startswith("192.168.") or ip.startswith("10."):
        return True
    if ip.startswith("172."):
        parts = ip.split(".")
        if len(parts) == 4 and parts[1].isdigit() and 16 <= int(parts[1]) <= 31:
            return True
    return False


def detect_lan_ip() -> str:
    # Prefer physical macOS/Linux LAN interfaces first to bypass proxy TUN (e.g. 198.18.x.x).
    for iface in ("en0", "en1", "en2", "eth0", "wlan0"):
        try:
            out = subprocess.check_output(
                ["ipconfig", "getifaddr", iface],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=1,
            ).strip()
            if out and is_private_lan_ip(out):
                return out
        except (OSError, subprocess.SubprocessError):
            pass

    candidates: list[str] = []
    for probe in ("192.168.1.1", "10.0.0.1", "223.5.5.5", "8.8.8.8"):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.connect((probe, 80))
            ip = sock.getsockname()[0]
            if ip and not ip.startswith("127.") and not ip.startswith("198.18.") and ip not in candidates:
                candidates.append(ip)
        except OSError:
            pass
        finally:
            sock.close()
    for ip in candidates:
        if is_private_lan_ip(ip):
            return ip
    return candidates[0] if candidates else "127.0.0.1"


def build_manifest(
    version: str,
    apk_filename: str,
    sha256: str,
    size_bytes: int,
    notes: str,
) -> dict[str, object]:
    return {
        "version": version,
        "apk_url": f"/{apk_filename}",
        "sha256": sha256,
        "size_bytes": size_bytes,
        "notes": notes,
    }


def make_handler(apk_path: Path, apk_filename: str, manifest: dict[str, object]) -> type[BaseHTTPRequestHandler]:
    manifest_bytes = json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8")

    class LanOtaHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args: object) -> None:
            sys.stdout.write(f"[LAN-OTA] {self.address_string()} - {fmt % args}\n")
            sys.stdout.flush()

        def do_GET(self) -> None:
            path = urlparse(self.path).path
            if path in ("/", "/update.json", "/latest.json"):
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(manifest_bytes)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(manifest_bytes)
                return

            if path == f"/{apk_filename}":
                size = apk_path.stat().st_size
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Disposition", f'attachment; filename="{apk_filename}"')
                self.send_header("Content-Length", str(size))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                with apk_path.open("rb") as fh:
                    while True:
                        chunk = fh.read(256 * 1024)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                return

            self.send_response(404)
            self.end_headers()

    return LanOtaHandler


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Serve local Frama APK for LAN in-app TV updates")
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK, help="Path to built APK file")
    parser.add_argument("--port", type=int, default=18899, help="HTTP port to bind (default: 18899)")
    parser.add_argument("--host", default="0.0.0.0", help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--version", default=None, help="Override version string (defaults to build.gradle.kts)")
    parser.add_argument("--notes", default="局域网高速直推新版（含 SHA-256 完整性校验）", help="Release notes text")
    args = parser.parse_args(argv)

    apk_path: Path = args.apk.resolve()
    if not apk_path.is_file():
        sys.stderr.write(f"ERROR: APK not found: {apk_path}\n")
        sys.stderr.write("Build first with: ./gradlew :android-tv:assembleRelease -Pframa.abis=armeabi-v7a,arm64-v8a\n")
        return 1

    version = (args.version or read_gradle_version()).strip()
    apk_filename = f"frama-{version}.apk"
    sha256 = compute_sha256(apk_path)
    size_bytes = apk_path.stat().st_size
    manifest = build_manifest(
        version=version,
        apk_filename=apk_filename,
        sha256=sha256,
        size_bytes=size_bytes,
        notes=args.notes,
    )

    lan_ip = detect_lan_ip()
    server = ThreadingHTTPServer((args.host, args.port), make_handler(apk_path, apk_filename, manifest))
    actual_port = server.server_address[1]
    print("=" * 64)
    print(f"Frama 局域网 OTA 更新服务已启动（v{version} · {size_bytes / (1024 * 1024):.1f} MB）")
    print(f"在电视「设置 → 离线与关于 → 更新源」填入并保存：")
    print(f"  http://{lan_ip}:{actual_port}/update.json")
    print(f"SHA-256: {sha256}")
    print("按 Ctrl+C 停止服务。")
    print("=" * 64)
    sys.stdout.flush()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止局域网 OTA 服务。")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
