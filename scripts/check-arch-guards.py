#!/usr/bin/env python3
"""Static architecture boundary & security guardrail checker for Frama.

Enforces the 4 non-negotiable Frama redlines:
  1. commonmain-purity: no UniFFI JNA, Android SDK, Media3, tv-material, or SurfaceView in commonMain.
  2. ui-no-direct-emby-http: UI / Android TV Kotlin code must not call Emby REST endpoints directly.
  3. rust-single-http-client: Rust business crates must not instantiate raw reqwest clients outside emby-api.
  4. no-unredacted-secret-logs: production Rust/Kotlin log calls must not print raw tokens/passwords/api_key.

Zero third-party dependencies (Python stdlib only).
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

# Explicit per-rule allowlist (keep empty; every temporary exception must document why).
ALLOWLIST: dict[str, set[str]] = {
    "commonmain-purity": set(),
    "domain-state-no-ui": set(),
    "ui-no-direct-emby-http": set(),
    "apple-ui-no-direct-media-http": set(),
    "apple-no-gpl-contamination": set(),
    "apple-ios-no-hot-update": set(),
    "rust-single-http-client": set(),
    "no-unredacted-secret-logs": set(),
}

COMMONMAIN_FORBIDDEN = (
    (re.compile(r"\bimport\s+uniffi\."), "UniFFI JNA import forbidden in commonMain (isolate in androidMain/desktopMain)"),
    (re.compile(r"\bimport\s+android\."), "Android SDK import forbidden in commonMain"),
    (re.compile(r"\bimport\s+androidx\.media3\."), "Media3 import forbidden in commonMain"),
    (re.compile(r"\bimport\s+androidx\.tv\."), "Android-only androidx.tv import forbidden in commonMain"),
    (re.compile(r"\bSurfaceView\b"), "Android SurfaceView reference forbidden in commonMain"),
)

DOMAIN_STATE_UI_FORBIDDEN = (
    (re.compile(r"\bimport\s+androidx\.compose\."), "Compose UI import forbidden in :shared-domain/:shared-state"),
    (re.compile(r"\bimport\s+coil3\."), "Coil UI image import forbidden in :shared-domain/:shared-state"),
)

EMBY_REST_PATHS = (
    "/Users/AuthenticateByName",
    "/System/Info/Public",
    "/Items/Resume",
    "/Items/Latest",
    "/PlaybackInfo",
    "/Sessions/Playing",
    "/library/sections",
    "/hubs/continueWatching",
    "/v/api/v1/user/loginByPassword",
    "/v/api/v2/user/loginByPassword",
    "/v/api/v1/mediadb/list",
    "/v/api/v1/item/list",
    "plex.tv/api/v2/pins",
)

APPLE_GPL_FORBIDDEN_PATTERNS = (
    (re.compile(r"\bMPVKit-GPL\b"), "GPL MPVKit product forbidden in Apple build (use LGPL MPVKit only)"),
    (re.compile(r"\b_MPVKit-GPL\b"), "GPL _MPVKit-GPL target forbidden in Apple build"),
    (re.compile(r"\b_FFmpeg-GPL\b"), "GPL _FFmpeg-GPL target forbidden in Apple build"),
    (re.compile(r"\bLib(?:mpv|avcodec|avdevice|avfilter|avformat|avutil|swresample|swscale)-GPL\b"), "GPL XCFramework binary forbidden in Apple build"),
    (re.compile(r"\bLibsmbclient\b"), "GPLv3 Libsmbclient forbidden in Apple build"),
    (re.compile(r"--enable-gpl\b"), "--enable-gpl build flag forbidden in Apple build"),
)

APPLE_IOS_HOT_UPDATE_PATTERNS = (
    (re.compile(r"itms-services://\?action=download-manifest", re.IGNORECASE), "In-app enterprise IPA OTA manifest install forbidden on iOS"),
    (re.compile(r"\bdlopen\s*\("), "Dynamic binary code loading (dlopen) forbidden in FramaiOS shell"),
)

RUST_RAW_REQWEST_PATTERNS = (
    re.compile(r"\breqwest::Client::new\s*\("),
    re.compile(r"\breqwest::Client::builder\s*\("),
    re.compile(r"\breqwest::ClientBuilder::new\s*\("),
    re.compile(r"\breqwest::get\s*\("),
)
RUST_HTTP_CLIENT_ALLOWED_FILES = {
    "core/crates/emby-api/src/client.rs",
    "core/crates/emby-api/src/http.rs",
}

LOG_CALL_RE = re.compile(
    r"(?:\b(?:tracing|log)::(?:trace|debug|info|warn|error)!|\b(?:println|eprintln)!|\bLog\.(?:v|d|i|w|e)\s*\(|\bprintln\s*\(|\bprint\s*\(|\bNSLog\s*\(|\bos_log\s*\(|\b(?:logger|log)\.(?:trace|debug|info|notice|warning|error|critical|fault)\s*\()"
)
SENSITIVE_IDENT_RE = re.compile(
    r"\b(?:api_key|access_token|x_plex_token|x_emby_token|authx|auth_extra|fnosSigningSecret|fnos_signing_secret|authorizationHeader|authorization_header|password|passwd|secret_token)\b",
    re.IGNORECASE,
)
REDACTION_HINT_RE = re.compile(
    r"(?:\b(?:redact|redacted|mask|masked|sanitize|sanitized)\w*|privacy:\s*\.private)",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class Violation:
    rule: str
    rel_path: str
    line_no: int
    message: str

    def format(self) -> str:
        return f"[{self.rule}] {self.rel_path}:{self.line_no}: {self.message}"


def _is_kotlin_test_path(rel_posix: str) -> bool:
    parts = set(rel_posix.split("/"))
    return bool(parts & {"test", "androidTest", "commonTest", "desktopTest"}) or rel_posix.endswith("Test.kt")


def _is_rust_test_path(rel_posix: str) -> bool:
    parts = set(rel_posix.split("/"))
    return "tests" in parts or rel_posix.endswith("_test.rs")


def _iter_non_comment_lines(text: str, *, stop_at_cfg_test: bool = False) -> list[tuple[int, str]]:
    """Return (1-based line_no, code_without_block_or_line_comments)."""
    result: list[tuple[int, str]] = []
    in_block_comment = False
    for idx, raw_line in enumerate(text.splitlines(), start=1):
        if stop_at_cfg_test and re.match(r"^\s*#\[\s*cfg\s*\(\s*test\s*\)\s*\]", raw_line):
            break
        line = raw_line
        cleaned_chars: list[str] = []
        in_string = False
        i = 0
        n = len(line)
        while i < n:
            if in_block_comment:
                if line[i : i + 2] == "*/":
                    in_block_comment = False
                    i += 2
                else:
                    i += 1
                continue
            if in_string:
                if line[i] == "\\" and i + 1 < n:
                    cleaned_chars.append(line[i : i + 2])
                    i += 2
                    continue
                if line[i] == '"':
                    in_string = False
                cleaned_chars.append(line[i])
                i += 1
                continue
            if line[i] == '"':
                in_string = True
                cleaned_chars.append(line[i])
                i += 1
                continue
            if line[i : i + 2] == "/*":
                in_block_comment = True
                i += 2
                continue
            if line[i : i + 2] == "//":
                break
            cleaned_chars.append(line[i])
            i += 1
        cleaned = "".join(cleaned_chars)
        if cleaned.strip():
            result.append((idx, cleaned))
    return result


def _is_swift_test_path(rel_posix: str) -> bool:
    parts = set(rel_posix.split("/"))
    return "Tests" in parts or rel_posix.endswith("Tests.swift")


def _iter_non_hash_comment_lines(text: str) -> list[tuple[int, str]]:
    out: list[tuple[int, str]] = []
    for idx, raw_line in enumerate(text.splitlines(), start=1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        out.append((idx, raw_line))
    return out


def _is_allowed(rule: str, rel_posix: str) -> bool:
    return rel_posix in ALLOWLIST.get(rule, set())


def check_repo(root: Path) -> list[Violation]:
    violations: list[Violation] = []

    # Rule 1: commonmain-purity (shared-domain, shared-state, shared-ui)
    for mod_name in ("shared-domain", "shared-state", "shared-ui"):
        common_main_dir = root / mod_name / "src" / "commonMain"
        if not common_main_dir.is_dir():
            continue
        for kt_file in sorted(common_main_dir.rglob("*.kt")):
            rel = kt_file.relative_to(root).as_posix()
            text = kt_file.read_text(encoding="utf-8")
            lines = _iter_non_comment_lines(text)
            if not _is_allowed("commonmain-purity", rel):
                for line_no, line in lines:
                    for pattern, msg in COMMONMAIN_FORBIDDEN:
                        if pattern.search(line):
                            violations.append(Violation("commonmain-purity", rel, line_no, msg))
            if mod_name in {"shared-domain", "shared-state"} and not _is_allowed("domain-state-no-ui", rel):
                for line_no, line in lines:
                    for pattern, msg in DOMAIN_STATE_UI_FORBIDDEN:
                        if pattern.search(line):
                            violations.append(Violation("domain-state-no-ui", rel, line_no, msg))

    # Rule 2: ui-no-direct-emby-http
    for kotlin_root in (
        root / "shared-domain",
        root / "shared-state",
        root / "shared-ui",
        root / "android-tv",
        root / "android-mobile",
    ):
        if not kotlin_root.is_dir():
            continue
        for kt_file in sorted(kotlin_root.rglob("*.kt")):
            rel = kt_file.relative_to(root).as_posix()
            if _is_kotlin_test_path(rel) or _is_allowed("ui-no-direct-emby-http", rel):
                continue
            text = kt_file.read_text(encoding="utf-8")
            for line_no, line in _iter_non_comment_lines(text):
                for endpoint in EMBY_REST_PATHS:
                    if endpoint in line:
                        violations.append(
                            Violation(
                                "ui-no-direct-emby-http",
                                rel,
                                line_no,
                                f"Direct Emby REST endpoint '{endpoint}' forbidden in Kotlin UI layer; route via Rust EmbyRepository",
                            )
                        )

    # Rule 2b: apple-ui-no-direct-media-http, apple-no-gpl-contamination, apple-ios-no-hot-update
    apple_root = root / "apple"
    if apple_root.is_dir():
        for apple_ui_dir in (
            apple_root / "Sources" / "FramaSharedUI",
            apple_root / "Sources" / "FramaMac",
            apple_root / "Sources" / "FramaiOS",
            apple_root / "Sources" / "FramaTVStub",
            apple_root / "Sources" / "FramaPlayerKit",
        ):
            if not apple_ui_dir.is_dir():
                continue
            for swift_file in sorted(apple_ui_dir.rglob("*.swift")):
                rel = swift_file.relative_to(root).as_posix()
                if _is_swift_test_path(rel) or _is_allowed("apple-ui-no-direct-media-http", rel):
                    continue
                text = swift_file.read_text(encoding="utf-8")
                for line_no, line in _iter_non_comment_lines(text):
                    for endpoint in EMBY_REST_PATHS:
                        if endpoint in line:
                            violations.append(
                                Violation(
                                    "apple-ui-no-direct-media-http",
                                    rel,
                                    line_no,
                                    f"Direct media server endpoint '{endpoint}' forbidden in Swift UI/Player layer; route via FramaCoreKit",
                                )
                            )

        for ios_scan_dir in (
            apple_root / "Sources" / "FramaiOS",
            apple_root / "Sources" / "FramaTVStub",
            apple_root / "Sources" / "FramaCoreKit",
            apple_root / "Sources" / "FramaPlayerKit",
            apple_root / "Sources" / "FramaSharedUI",
        ):
            if not ios_scan_dir.is_dir():
                continue
            for swift_file in sorted(ios_scan_dir.rglob("*.swift")):
                rel = swift_file.relative_to(root).as_posix()
                if _is_swift_test_path(rel) or _is_allowed("apple-ios-no-hot-update", rel):
                    continue
                text = swift_file.read_text(encoding="utf-8")
                for line_no, line in _iter_non_comment_lines(text):
                    for pattern, msg in APPLE_IOS_HOT_UPDATE_PATTERNS:
                        if pattern.search(line):
                            violations.append(Violation("apple-ios-no-hot-update", rel, line_no, msg))

        gpl_scan_files: list[tuple[Path, bool]] = []
        for manifest_name, is_hash in (("Package.swift", False), ("project.yml", True)):
            mp = apple_root / manifest_name
            if mp.is_file():
                gpl_scan_files.append((mp, is_hash))
        apple_scripts_dir = apple_root / "scripts"
        if apple_scripts_dir.is_dir():
            for sh_file in sorted(apple_scripts_dir.rglob("*.sh")):
                if sh_file.name == "verify-apple-compliance.sh":
                    continue
                gpl_scan_files.append((sh_file, True))
        apple_sources_dir = apple_root / "Sources"
        if apple_sources_dir.is_dir():
            for swift_file in sorted(apple_sources_dir.rglob("*.swift")):
                gpl_scan_files.append((swift_file, False))
        for scan_path, is_hash in gpl_scan_files:
            rel = scan_path.relative_to(root).as_posix()
            if _is_allowed("apple-no-gpl-contamination", rel):
                continue
            text = scan_path.read_text(encoding="utf-8")
            lines = _iter_non_hash_comment_lines(text) if is_hash else _iter_non_comment_lines(text)
            for line_no, line in lines:
                for pattern, msg in APPLE_GPL_FORBIDDEN_PATTERNS:
                    if pattern.search(line):
                        violations.append(Violation("apple-no-gpl-contamination", rel, line_no, msg))

    # Rule 3: rust-single-http-client
    rust_crates_dir = root / "core" / "crates"
    if rust_crates_dir.is_dir():
        for rs_file in sorted(rust_crates_dir.rglob("*.rs")):
            rel = rs_file.relative_to(root).as_posix()
            if (
                rel in RUST_HTTP_CLIENT_ALLOWED_FILES
                or _is_rust_test_path(rel)
                or _is_allowed("rust-single-http-client", rel)
            ):
                continue
            text = rs_file.read_text(encoding="utf-8")
            for line_no, line in _iter_non_comment_lines(text, stop_at_cfg_test=True):
                for pattern in RUST_RAW_REQWEST_PATTERNS:
                    if pattern.search(line):
                        violations.append(
                            Violation(
                                "rust-single-http-client",
                                rel,
                                line_no,
                                "Raw reqwest client construction forbidden outside emby-api unified client",
                            )
                        )

    # Rule 3b: emby-core non-test source files (including subdirectories) must remain strictly < 1,000 lines
    emby_core_src = root / "core" / "crates" / "emby-core" / "src"
    if emby_core_src.is_dir():
        for rs_file in sorted(emby_core_src.rglob("*.rs")):
            rel = rs_file.relative_to(root).as_posix()
            if (
                rs_file.name == "tests.rs"
                or rs_file.name.endswith("_tests.rs")
                or rs_file.name.endswith("_test.rs")
                or _is_rust_test_path(rel)
                or _is_allowed("emby-core-max-file-lines", rel)
            ):
                continue
            line_count = len(rs_file.read_text(encoding="utf-8").splitlines())
            if line_count >= 1000:
                violations.append(
                    Violation(
                        "emby-core-max-file-lines",
                        rel,
                        line_count,
                        f"emby-core non-test file has {line_count} lines (must be strictly < 1000)",
                    )
                )

    # Rule 4: no-unredacted-secret-logs
    source_globs = (
        (root / "core" / "crates", "*.rs", "rust"),
        (root / "shared-domain", "*.kt", "kotlin"),
        (root / "shared-state", "*.kt", "kotlin"),
        (root / "shared-ui", "*.kt", "kotlin"),
        (root / "android-tv", "*.kt", "kotlin"),
        (root / "android-mobile", "*.kt", "kotlin"),
        (root / "apple" / "Sources", "*.swift", "swift"),
    )
    for base_dir, pattern, lang in source_globs:
        if not base_dir.is_dir():
            continue
        for src_file in sorted(base_dir.rglob(pattern)):
            rel = src_file.relative_to(root).as_posix()
            is_test = (
                (lang == "rust" and _is_rust_test_path(rel))
                or (lang == "kotlin" and _is_kotlin_test_path(rel))
                or (lang == "swift" and _is_swift_test_path(rel))
            )
            if is_test or _is_allowed("no-unredacted-secret-logs", rel):
                continue
            text = src_file.read_text(encoding="utf-8")
            for line_no, line in _iter_non_comment_lines(text, stop_at_cfg_test=(lang == "rust")):
                if (
                    LOG_CALL_RE.search(line)
                    and SENSITIVE_IDENT_RE.search(line)
                    and not REDACTION_HINT_RE.search(line)
                ):
                    violations.append(
                        Violation(
                            "no-unredacted-secret-logs",
                            rel,
                            line_no,
                            "Potential unredacted secret/token/api_key in log output; redact before logging",
                        )
                    )

    return violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check Frama static architecture & security guardrails")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root directory.",
    )
    args = parser.parse_args(argv)
    violations = check_repo(args.root.resolve())
    if violations:
        print("arch-check FAILED:", file=sys.stderr)
        for v in violations:
            print(f"  - {v.format()}", file=sys.stderr)
        return 1
    print("arch-check PASSED: 0 architecture or secret-logging violations.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
