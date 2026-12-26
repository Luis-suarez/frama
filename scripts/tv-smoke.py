#!/usr/bin/env python3
"""Zero-dependency muted remote ADB smoke tester for Frama Android TV devices.

Designed for quiet, unattended L3 checks on real TVs (e.g. Sony 75X9500H over LAN /
Tailscale / WireGuard) while the TV stays in standby most of the day:
  1. Optionally send Wake-on-LAN magic packet (--mac) and connect via private-network ADB.
  2. Wake display, capture current media volume, and IMMEDIATELY mute stream 3 BEFORE launching.
  3. Optionally install an APK, clear logcat, cold-start Frama, run lightweight D-pad smoke keys,
     and collect logcat fatal checks, dumpsys meminfo (PSS), dumpsys gfxinfo (jank), and screenshots.
  4. In a guaranteed finally block: stop the app, restore prior media volume, and send KEYCODE_SLEEP.

Zero third-party dependencies (Python stdlib + local `adb` binary only).
"""

from __future__ import annotations

import argparse
import dataclasses
import ipaddress
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Callable

PACKAGE_NAME = "io.github.luissuarez.frama"
MAIN_ACTIVITY = f"{PACKAGE_NAME}/{PACKAGE_NAME}.tv.MainActivity"
DEFAULT_ADB_PORT = 5555
DEFAULT_DPAD_KEYS = ("DPAD_DOWN", "DPAD_RIGHT", "DPAD_RIGHT", "DPAD_LEFT", "DPAD_UP")

# Tailscale / Carrier-Grade NAT private VPN range (RFC 6598).
TAILSCALE_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10")

VOLUME_GET_RE = re.compile(r"volume\s+is\s+(\d+)(?:\s+in\s+range\s+\[(\d+)\.\.(\d+)\])?", re.IGNORECASE)
TOTAL_TIME_RE = re.compile(r"^\s*TotalTime:\s*(\d+)\s*$", re.MULTILINE)
WAIT_TIME_RE = re.compile(r"^\s*WaitTime:\s*(\d+)\s*$", re.MULTILINE)
TOTAL_PSS_RE = re.compile(r"^\s*TOTAL\s+PSS:\s*(\d+)", re.MULTILINE)
TOTAL_ROW_RE = re.compile(r"^\s*TOTAL:\s*(\d+)", re.MULTILINE)
NATIVE_HEAP_RE = re.compile(r"^\s*Native\s+Heap\s+(\d+)", re.MULTILINE)
GRAPHICS_RE = re.compile(r"^\s*Graphics\s+(\d+)", re.MULTILINE)
TOTAL_FRAMES_RE = re.compile(r"Total\s+frames\s+rendered:\s*(\d+)", re.IGNORECASE)
JANKY_FRAMES_RE = re.compile(r"Janky\s+frames:\s*(\d+)\s*\(([\d.]+)%\)", re.IGNORECASE)
P95_FRAME_RE = re.compile(r"95th\s+percentile:\s*(\d+)ms", re.IGNORECASE)
P99_FRAME_RE = re.compile(r"99th\s+percentile:\s*(\d+)ms", re.IGNORECASE)

SECRET_QUERY_RE = re.compile(
    r"(?i)([?&](?:api_key|x-emby-token|x-plex-token|authx|token|password)=)([^&\s\"']+)"
)
SECRET_HEADER_RE = re.compile(
    r"(?i)((?:x-emby-token|x-plex-token|authorization|authx)\s*[:=]\s*)([^\r\n]+)"
)
PAIR_TOKEN_RE = re.compile(r"(/pair/)([A-Za-z0-9._~-]+)")


@dataclasses.dataclass(frozen=True)
class CommandResult:
    returncode: int
    stdout: str
    stderr: str


@dataclasses.dataclass(frozen=True)
class SmokeReport:
    serial: str
    passed: bool
    fatal_hits: list[str]
    warnings: list[str]
    cold_start_ms: int | None
    wait_time_ms: int | None
    total_pss_mb: float | None
    native_heap_mb: float | None
    graphics_mb: float | None
    total_frames: int | None
    janky_frames: int | None
    janky_percent: float | None
    p95_frame_ms: int | None
    p99_frame_ms: int | None
    muted_before_launch: bool
    previous_volume: int | None
    slept_after_run: bool
    artifacts_dir: str


CommandRunner = Callable[[list[str], float], CommandResult]
BinaryRunner = Callable[[list[str], float], tuple[int, bytes, str]]


def _default_run_cmd(cmd: list[str], timeout: float = 30.0) -> CommandResult:
    proc = subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        check=False,
    )
    return CommandResult(proc.returncode, proc.stdout, proc.stderr)


def _default_run_bin(cmd: list[str], timeout: float = 20.0) -> tuple[int, bytes, str]:
    proc = subprocess.run(
        cmd,
        capture_output=True,
        timeout=timeout,
        check=False,
    )
    return proc.returncode, proc.stdout, proc.stderr.decode("utf-8", errors="replace")


def redact_log_text(text: str) -> str:
    redacted = SECRET_QUERY_RE.sub(r"\1<REDACTED>", text)
    redacted = SECRET_HEADER_RE.sub(r"\1<REDACTED>", redacted)
    redacted = PAIR_TOKEN_RE.sub(r"\1<REDACTED>", redacted)
    return redacted


def is_private_or_vpn_host(host: str) -> bool:
    stripped = host.strip().strip("[]").lower()
    if not stripped:
        return False
    if stripped in {"localhost"} or stripped.endswith((".local", ".lan", ".home", ".ts.net")):
        return True
    try:
        addr = ipaddress.ip_address(stripped)
    except ValueError:
        # Hostnames without private suffixes are treated as non-private unless explicitly allowed.
        return False
    if addr.is_private or addr.is_loopback or addr.is_link_local:
        return True
    if isinstance(addr, ipaddress.IPv4Address) and addr in TAILSCALE_CGNAT_NET:
        return True
    return False


def normalize_target(raw_target: str, *, allow_public_target: bool = False) -> tuple[str, str]:
    """Return (host, host:port) after validating that ADB target is on a private/VPN network."""
    target = raw_target.strip()
    if not target:
        raise ValueError("Empty TV target. Pass --target <private-ip[:5555]> or set FRAMA_TV_TARGET.")
    if "://" in target:
        raise ValueError(f"Target must be host[:port], not a URL: {target}")

    if target.startswith("["):
        if "]" not in target:
            raise ValueError(f"Malformed IPv6 target: {target}")
        bracket_end = target.index("]")
        host = target[1:bracket_end]
        rest = target[bracket_end + 1 :]
        if rest == "":
            port = DEFAULT_ADB_PORT
        elif rest.startswith(":") and rest[1:].isdigit():
            port = int(rest[1:])
        else:
            raise ValueError(f"Invalid port in target: {target}")
        formatted = f"[{host}]:{port}"
    else:
        colon_count = target.count(":")
        if colon_count == 0:
            host = target
            port = DEFAULT_ADB_PORT
            formatted = f"{host}:{port}"
        elif colon_count == 1:
            host, port_str = target.split(":", 1)
            if not port_str.isdigit():
                raise ValueError(f"Invalid port in target: {target}")
            port = int(port_str)
            formatted = f"{host}:{port}"
        else:
            # Bare IPv6 address without brackets
            host = target
            port = DEFAULT_ADB_PORT
            formatted = f"[{host}]:{port}"

    if not (1 <= port <= 65535):
        raise ValueError(f"Port out of range (1..65535): {port}")

    if not allow_public_target and not is_private_or_vpn_host(host):
        raise ValueError(
            f"Refusing non-private ADB target '{host}'. Never expose TV ADB port 5555 to the public Internet; "
            "connect over LAN, Tailscale, or WireGuard (or pass --allow-public-target to override)."
        )
    return host, formatted


def build_wol_packet(mac_address: str) -> bytes:
    cleaned = re.sub(r"[:\-\s]", "", mac_address.strip())
    if len(cleaned) != 12 or not re.fullmatch(r"[0-9a-fA-F]{12}", cleaned):
        raise ValueError(f"Invalid MAC address for WoL: '{mac_address}' (expected AA:BB:CC:DD:EE:FF)")
    mac_bytes = bytes.fromhex(cleaned)
    return b"\xff" * 6 + mac_bytes * 16


def derive_wol_broadcasts(host: str | None, explicit_broadcast: str | None) -> list[str]:
    targets: list[str] = []
    if explicit_broadcast:
        targets.append(explicit_broadcast)
    else:
        targets.append("255.255.255.255")
        if host:
            try:
                addr = ipaddress.ip_address(host.strip().strip("[]"))
                if isinstance(addr, ipaddress.IPv4Address) and addr.is_private:
                    subnet_bcast = str(ipaddress.IPv4Network(f"{addr}/24", strict=False).broadcast_address)
                    if subnet_bcast not in targets:
                        targets.append(subnet_bcast)
            except ValueError:
                pass
    return targets


def send_wol_packet(
    mac_address: str,
    *,
    host: str | None = None,
    broadcast: str | None = None,
    port: int = 9,
) -> list[str]:
    packet = build_wol_packet(mac_address)
    destinations = derive_wol_broadcasts(host, broadcast)
    sent: list[str] = []
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for dest in destinations:
            try:
                sock.sendto(packet, (dest, port))
                sent.append(f"{dest}:{port}")
            except OSError:
                continue
    if not sent:
        raise RuntimeError(f"Failed to send WoL magic packet to any broadcast destination: {destinations}")
    return sent


def parse_media_volume(output: str) -> int | None:
    match = VOLUME_GET_RE.search(output)
    if not match:
        return None
    return int(match.group(1))


def parse_start_metrics(output: str) -> tuple[int | None, int | None]:
    total_match = TOTAL_TIME_RE.search(output)
    wait_match = WAIT_TIME_RE.search(output)
    return (
        int(total_match.group(1)) if total_match else None,
        int(wait_match.group(1)) if wait_match else None,
    )


def parse_meminfo(output: str) -> tuple[float | None, float | None, float | None]:
    pss_match = TOTAL_PSS_RE.search(output) or TOTAL_ROW_RE.search(output)
    native_match = NATIVE_HEAP_RE.search(output)
    graphics_match = GRAPHICS_RE.search(output)

    def _kb_to_mb(match: re.Match[str] | None) -> float | None:
        return round(int(match.group(1)) / 1024.0, 1) if match else None

    return _kb_to_mb(pss_match), _kb_to_mb(native_match), _kb_to_mb(graphics_match)


def parse_gfxinfo(output: str) -> tuple[int | None, int | None, float | None, int | None, int | None]:
    total_match = TOTAL_FRAMES_RE.search(output)
    janky_match = JANKY_FRAMES_RE.search(output)
    p95_match = P95_FRAME_RE.search(output)
    p99_match = P99_FRAME_RE.search(output)
    return (
        int(total_match.group(1)) if total_match else None,
        int(janky_match.group(1)) if janky_match else None,
        float(janky_match.group(2)) if janky_match else None,
        int(p95_match.group(1)) if p95_match else None,
        int(p99_match.group(1)) if p99_match else None,
    )


def detect_fatal_log_lines(logcat_text: str, package_name: str = PACKAGE_NAME) -> list[str]:
    """Return deduplicated redacted fatal crash/linkage/ANR lines relevant to Frama."""
    hits: list[str] = []
    seen: set[str] = set()
    lines = logcat_text.splitlines()
    for idx, raw_line in enumerate(lines):
        matched = False
        if "FATAL EXCEPTION" in raw_line:
            # AndroidRuntime always prints `Process: <pkg>, PID: ...` right after FATAL EXCEPTION.
            forward = "\n".join(lines[idx : min(len(lines), idx + 3)])
            if package_name in forward:
                matched = True
        elif any(
            marker in raw_line
            for marker in ("UnsatisfiedLinkError", "NoSuchMethodError", "NoClassDefFoundError")
        ):
            # Look back to the enclosing Process line (stopping at any prior FATAL EXCEPTION boundary)
            # and forward a few stack lines for package/native-lib symbols.
            start = idx
            while start > max(0, idx - 3) and "FATAL EXCEPTION" not in lines[start - 1]:
                start -= 1
            block = "\n".join(lines[start : min(len(lines), idx + 4)])
            if package_name in block or "libemby_core" in block or "libjnidispatch" in block:
                matched = True
        elif f"ANR in {package_name}" in raw_line:
            matched = True
        elif "Fatal signal" in raw_line or "SIGSEGV" in raw_line:
            forward = "\n".join(lines[idx : min(len(lines), idx + 4)])
            if package_name in forward or "libemby_core" in forward or "libjnidispatch" in forward:
                matched = True

        if matched:
            cleaned = redact_log_text(raw_line.strip())
            if cleaned and cleaned not in seen:
                seen.add(cleaned)
                hits.append(cleaned)
    return hits


class TvSmokeSession:
    def __init__(
        self,
        *,
        adb_bin: str,
        serial: str,
        runner: CommandRunner = _default_run_cmd,
        bin_runner: BinaryRunner = _default_run_bin,
        sleep_fn: Callable[[float], None] = time.sleep,
    ) -> None:
        self.adb_bin = adb_bin
        self.serial = serial
        self.runner = runner
        self.bin_runner = bin_runner
        self.sleep_fn = sleep_fn

    def adb(self, *args: str, timeout: float = 30.0) -> CommandResult:
        return self.runner([self.adb_bin, "-s", self.serial, *args], timeout)

    def shell(self, *args: str, timeout: float = 30.0) -> CommandResult:
        return self.adb("shell", *args, timeout=timeout)

    def get_media_volume(self) -> int | None:
        for cmd in (
            ("media", "volume", "--stream", "3", "--get"),
            ("cmd", "media_session", "volume", "--stream", "3", "--get"),
        ):
            res = self.shell(*cmd, timeout=10.0)
            if res.returncode == 0:
                vol = parse_media_volume(res.stdout + "\n" + res.stderr)
                if vol is not None:
                    return vol
        return None

    def set_media_volume(self, level: int) -> bool:
        for cmd in (
            ("media", "volume", "--stream", "3", "--set", str(level)),
            ("cmd", "media_session", "volume", "--stream", "3", "--set", str(level)),
        ):
            res = self.shell(*cmd, timeout=10.0)
            if res.returncode == 0:
                return True
        return False

    def mute_media(self) -> tuple[bool, int | None]:
        prev_volume = self.get_media_volume()
        if self.set_media_volume(0):
            return True, prev_volume
        fallback = self.shell("input", "keyevent", "KEYCODE_VOLUME_MUTE", timeout=10.0)
        return fallback.returncode == 0, prev_volume

    def capture_screenshot(self, dest_path: Path) -> bool:
        rc, data, _ = self.bin_runner(
            [self.adb_bin, "-s", self.serial, "exec-out", "screencap", "-p"],
            20.0,
        )
        if rc == 0 and data.startswith(b"\x89PNG\r\n\x1a\n"):
            dest_path.write_bytes(data)
            return True
        return False


def connect_adb_target(
    adb_bin: str,
    target: str,
    *,
    retries: int = 1,
    retry_delay: float = 2.0,
    runner: CommandRunner = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> None:
    last_output = ""
    attempts = max(1, retries)
    for attempt in range(1, attempts + 1):
        res = runner([adb_bin, "connect", target], 15.0)
        combined = (res.stdout + "\n" + res.stderr).strip()
        last_output = combined
        lowered = combined.lower()
        if res.returncode == 0 and ("connected to" in lowered or "already connected" in lowered):
            return
        if attempt < attempts:
            sleep_fn(retry_delay)
    raise RuntimeError(f"Failed to connect ADB to {target} after {attempts} attempt(s): {last_output}")


def run_smoke(
    *,
    serial: str,
    adb_bin: str = "adb",
    apk_path: Path | None = None,
    keys: tuple[str, ...] = DEFAULT_DPAD_KEYS,
    mute: bool = True,
    sleep_after: bool = True,
    keep_app_running: bool = False,
    settle_seconds: float = 3.0,
    key_interval_seconds: float = 0.6,
    max_pss_mb: float = 450.0,
    output_dir: Path | None = None,
    runner: CommandRunner = _default_run_cmd,
    bin_runner: BinaryRunner = _default_run_bin,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> SmokeReport:
    artifacts_root = output_dir or Path(tempfile.mkdtemp(prefix="frama-tv-smoke-"))
    artifacts_root.mkdir(parents=True, exist_ok=True)

    session = TvSmokeSession(
        adb_bin=adb_bin,
        serial=serial,
        runner=runner,
        bin_runner=bin_runner,
        sleep_fn=sleep_fn,
    )

    warnings: list[str] = []
    fatal_hits: list[str] = []
    muted_before_launch = False
    previous_volume: int | None = None
    slept_after_run = False
    cold_start_ms: int | None = None
    wait_time_ms: int | None = None
    total_pss_mb: float | None = None
    native_heap_mb: float | None = None
    graphics_mb: float | None = None
    total_frames: int | None = None
    janky_frames: int | None = None
    janky_percent: float | None = None
    p95_frame_ms: int | None = None
    p99_frame_ms: int | None = None
    launched_app = False

    try:
        # 1. Wake TV display
        wake_res = session.shell("input", "keyevent", "KEYCODE_WAKEUP", timeout=10.0)
        if wake_res.returncode != 0:
            warnings.append(f"KEYCODE_WAKEUP returned exit code {wake_res.returncode}")

        # 2. Mandatory quiet-room guard: mute media BEFORE installing or launching the app
        if mute:
            muted_before_launch, previous_volume = session.mute_media()
            if not muted_before_launch:
                warnings.append("Failed to mute media volume (stream 3) before launch.")

        # 3. Optional APK install
        if apk_path is not None:
            install_res = session.adb("install", "-r", "-d", str(apk_path), timeout=120.0)
            combined_install = (install_res.stdout + "\n" + install_res.stderr).strip()
            if install_res.returncode != 0 or "Failure" in combined_install:
                if "INSTALL_FAILED_VERIFICATION_FAILURE" in combined_install:
                    raise RuntimeError(
                        "Device blocked `adb install` (common on China-ROM TCL TVs). "
                        "Use `make tv-ota` to install via Frama in-app updater, then re-run tv-smoke without --apk."
                    )
                raise RuntimeError(f"APK install failed: {redact_log_text(combined_install)}")

        # 4. Reset app & telemetry baselines
        session.shell("am", "force-stop", PACKAGE_NAME, timeout=15.0)
        session.adb("logcat", "-c", timeout=15.0)
        session.shell("dumpsys", "gfxinfo", PACKAGE_NAME, "reset", timeout=15.0)

        # 5. Cold start Frama
        start_res = session.shell("am", "start", "-W", "-n", MAIN_ACTIVITY, timeout=30.0)
        start_out = start_res.stdout + "\n" + start_res.stderr
        if start_res.returncode != 0 or "Error:" in start_out:
            raise RuntimeError(f"Failed to launch {MAIN_ACTIVITY}: {redact_log_text(start_out.strip())}")
        launched_app = True
        cold_start_ms, wait_time_ms = parse_start_metrics(start_out)

        if settle_seconds > 0:
            sleep_fn(settle_seconds)
        session.capture_screenshot(artifacts_root / "01-launch.png")

        # 6. Lightweight D-pad traversal
        for key in keys:
            key_name = key if key.startswith("KEYCODE_") else f"KEYCODE_{key}"
            session.shell("input", "keyevent", key_name, timeout=10.0)
            if key_interval_seconds > 0:
                sleep_fn(key_interval_seconds)
        session.capture_screenshot(artifacts_root / "02-after-dpad.png")

        # 7. Telemetry snapshots
        mem_res = session.shell("dumpsys", "meminfo", PACKAGE_NAME, timeout=20.0)
        if mem_res.returncode == 0:
            (artifacts_root / "meminfo.txt").write_text(mem_res.stdout, encoding="utf-8")
            total_pss_mb, native_heap_mb, graphics_mb = parse_meminfo(mem_res.stdout)
            if total_pss_mb is not None and total_pss_mb > max_pss_mb:
                warnings.append(
                    f"TOTAL PSS {total_pss_mb:.1f} MB exceeded advisory threshold {max_pss_mb:.1f} MB "
                    "(watch closely on 32-bit 3 GB Sony 75X9500H)."
                )
        else:
            warnings.append("Failed to collect dumpsys meminfo.")

        gfx_res = session.shell("dumpsys", "gfxinfo", PACKAGE_NAME, timeout=20.0)
        if gfx_res.returncode == 0:
            (artifacts_root / "gfxinfo.txt").write_text(gfx_res.stdout, encoding="utf-8")
            total_frames, janky_frames, janky_percent, p95_frame_ms, p99_frame_ms = parse_gfxinfo(gfx_res.stdout)
        else:
            warnings.append("Failed to collect dumpsys gfxinfo.")

        log_res = session.adb("logcat", "-d", "-v", "time", timeout=30.0)
        redacted_log = redact_log_text(log_res.stdout)
        (artifacts_root / "logcat.txt").write_text(redacted_log, encoding="utf-8")
        fatal_hits = detect_fatal_log_lines(redacted_log)
    finally:
        # Always leave the living room quiet and screen off (unless opted out).
        if launched_app and not keep_app_running:
            session.shell("am", "force-stop", PACKAGE_NAME, timeout=10.0)
            session.shell("input", "keyevent", "KEYCODE_HOME", timeout=10.0)
        if mute and muted_before_launch and previous_volume is not None and previous_volume > 0:
            if not session.set_media_volume(previous_volume):
                warnings.append(f"Failed to restore previous media volume ({previous_volume}).")
        if sleep_after:
            sleep_res = session.shell("input", "keyevent", "KEYCODE_SLEEP", timeout=10.0)
            slept_after_run = sleep_res.returncode == 0

    report = SmokeReport(
        serial=serial,
        passed=(len(fatal_hits) == 0),
        fatal_hits=fatal_hits,
        warnings=warnings,
        cold_start_ms=cold_start_ms,
        wait_time_ms=wait_time_ms,
        total_pss_mb=total_pss_mb,
        native_heap_mb=native_heap_mb,
        graphics_mb=graphics_mb,
        total_frames=total_frames,
        janky_frames=janky_frames,
        janky_percent=janky_percent,
        p95_frame_ms=p95_frame_ms,
        p99_frame_ms=p99_frame_ms,
        muted_before_launch=muted_before_launch,
        previous_volume=previous_volume,
        slept_after_run=slept_after_run,
        artifacts_dir=str(artifacts_root),
    )
    (artifacts_root / "report.json").write_text(
        json.dumps(dataclasses.asdict(report), ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return report


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Run a quiet, muted ADB smoke check on a Frama Android TV device or emulator."
    )
    parser.add_argument(
        "--target",
        default=os.environ.get("FRAMA_TV_TARGET", "").strip() or None,
        help="Private-network/VPN TV address host[:5555] (or env FRAMA_TV_TARGET).",
    )
    parser.add_argument(
        "--serial",
        default=os.environ.get("FRAMA_TV_SERIAL", "").strip() or None,
        help="Already-connected ADB device serial (e.g. emulator-5554 or USB device; skips adb connect).",
    )
    parser.add_argument(
        "--mac",
        default=os.environ.get("FRAMA_TV_MAC", "").strip() or None,
        help="Optional TV MAC address (AA:BB:CC:DD:EE:FF) to send Wake-on-LAN before connecting.",
    )
    parser.add_argument(
        "--wol-broadcast",
        default=None,
        help="Optional explicit WoL broadcast IP (defaults to 255.255.255.255 + inferred /24 broadcast).",
    )
    parser.add_argument(
        "--wol-retries",
        type=int,
        default=8,
        help="ADB connect retry attempts after sending WoL (default: 8).",
    )
    parser.add_argument(
        "--apk",
        type=Path,
        default=None,
        help="Optional APK path to install before smoke check.",
    )
    parser.add_argument(
        "--keys",
        default=",".join(DEFAULT_DPAD_KEYS),
        help="Comma-separated D-pad key names to replay after launch (empty string skips keys).",
    )
    parser.add_argument(
        "--settle-seconds",
        type=float,
        default=3.0,
        help="Seconds to wait after cold start before capturing launch screenshot (default: 3.0).",
    )
    parser.add_argument(
        "--key-interval",
        type=float,
        default=0.6,
        help="Seconds between D-pad key events (default: 0.6).",
    )
    parser.add_argument(
        "--max-pss-mb",
        type=float,
        default=450.0,
        help="Advisory TOTAL PSS threshold in MB for low-RAM TVs (default: 450.0).",
    )
    parser.add_argument(
        "--no-mute",
        action="store_true",
        help="Disable automatic pre-launch media mute (NOT recommended for unattended living-room TVs).",
    )
    parser.add_argument(
        "--no-sleep",
        action="store_true",
        help="Keep TV screen awake after smoke run (useful only when sitting in front of the TV).",
    )
    parser.add_argument(
        "--keep-app",
        action="store_true",
        help="Do not force-stop Frama in the finally cleanup block.",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=None,
        help="Directory for redacted logcat, telemetry, screenshots, and report.json (default: temp dir).",
    )
    parser.add_argument(
        "--allow-public-target",
        action="store_true",
        help="Override private-network guard (NOT recommended; never expose ADB 5555 publicly).",
    )
    parser.add_argument(
        "--adb",
        default=shutil.which("adb") or "adb",
        help="Path to adb executable (default: adb in PATH).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)

    if not args.serial and not args.target:
        sys.stderr.write(
            "ERROR: Specify --target <private-ip[:5555]> (or FRAMA_TV_TARGET) or --serial <adb-serial>.\n"
        )
        return 2

    if args.apk is not None and not args.apk.is_file():
        sys.stderr.write(f"ERROR: APK not found: {args.apk}\n")
        return 2

    serial = args.serial
    if not serial:
        try:
            host, normalized_target = normalize_target(
                args.target,
                allow_public_target=args.allow_public_target,
            )
        except ValueError as exc:
            sys.stderr.write(f"ERROR: {exc}\n")
            return 2

        if args.allow_public_target and not is_private_or_vpn_host(host):
            sys.stderr.write(
                "WARN: --allow-public-target enabled. Never leave TV ADB port 5555 exposed to the public Internet.\n"
            )

        connect_retries = 1
        if args.mac:
            try:
                sent = send_wol_packet(args.mac, host=host, broadcast=args.wol_broadcast)
                print(f"[tv-smoke] Sent WoL magic packet via {', '.join(sent)}")
            except (ValueError, RuntimeError) as exc:
                sys.stderr.write(f"ERROR: {exc}\n")
                return 2
            connect_retries = max(1, args.wol_retries)
            time.sleep(3.0)

        try:
            connect_adb_target(args.adb, normalized_target, retries=connect_retries)
        except RuntimeError as exc:
            sys.stderr.write(f"ERROR: {exc}\n")
            return 1
        serial = normalized_target

    parsed_keys = tuple(k.strip() for k in args.keys.split(",") if k.strip()) if args.keys else ()
    try:
        report = run_smoke(
            serial=serial,
            adb_bin=args.adb,
            apk_path=args.apk.resolve() if args.apk else None,
            keys=parsed_keys,
            mute=not args.no_mute,
            sleep_after=not args.no_sleep,
            keep_app_running=args.keep_app,
            settle_seconds=args.settle_seconds,
            key_interval_seconds=args.key_interval,
            max_pss_mb=args.max_pss_mb,
            output_dir=args.output_dir.resolve() if args.output_dir else None,
        )
    except RuntimeError as exc:
        sys.stderr.write(f"ERROR: {exc}\n")
        return 1

    print("=" * 64)
    print(f"Frama TV Smoke Result: {'PASSED' if report.passed else 'FAILED'} ({report.serial})")
    print(
        f"  Muted before launch : {report.muted_before_launch} "
        f"(prior volume: {report.previous_volume if report.previous_volume is not None else 'unknown'})"
    )
    print(f"  Slept after run     : {report.slept_after_run}")
    print(f"  Cold start          : {report.cold_start_ms} ms (wait: {report.wait_time_ms} ms)")
    print(
        f"  Memory              : PSS={report.total_pss_mb} MB | "
        f"Native={report.native_heap_mb} MB | Graphics={report.graphics_mb} MB"
    )
    print(
        f"  Frames              : total={report.total_frames} | "
        f"janky={report.janky_frames} ({report.janky_percent}%) | "
        f"p95={report.p95_frame_ms}ms p99={report.p99_frame_ms}ms"
    )
    print(f"  Artifacts           : {report.artifacts_dir}")
    for warn in report.warnings:
        print(f"  WARN: {warn}")
    for hit in report.fatal_hits:
        print(f"  FATAL: {hit}")
    print("=" * 64)
    return 0 if report.passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
