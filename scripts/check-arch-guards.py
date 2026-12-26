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
    "/v/api/v1/mediadb/list",
    "/v/api/v1/item/list",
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
    r"(?:\b(?:tracing|log)::(?:trace|debug|info|warn|error)!|\b(?:println|eprintln)!|\bLog\.(?:v|d|i|w|e)\s*\(|\bprintln\s*\()"
)
SENSITIVE_IDENT_RE = re.compile(
    r"\b(?:api_key|access_token|x_plex_token|x_emby_token|authx|auth_extra|fnosSigningSecret|password|passwd|secret_token)\b",
    re.IGNORECASE,
)
REDACTION_HINT_RE = re.compile(r"\b(?:redact|redacted|mask|masked|sanitize|sanitized)\w*", re.IGNORECASE)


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

    # Rule 4: no-unredacted-secret-logs
    source_globs = (
        (root / "core" / "crates", "*.rs", True),
        (root / "shared-domain", "*.kt", False),
        (root / "shared-state", "*.kt", False),
        (root / "shared-ui", "*.kt", False),
        (root / "android-tv", "*.kt", False),
    )
    for base_dir, pattern, is_rust in source_globs:
        if not base_dir.is_dir():
            continue
        for src_file in sorted(base_dir.rglob(pattern)):
            rel = src_file.relative_to(root).as_posix()
            if (is_rust and _is_rust_test_path(rel)) or (not is_rust and _is_kotlin_test_path(rel)):
                continue
            if _is_allowed("no-unredacted-secret-logs", rel):
                continue
            text = src_file.read_text(encoding="utf-8")
            for line_no, line in _iter_non_comment_lines(text, stop_at_cfg_test=is_rust):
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
