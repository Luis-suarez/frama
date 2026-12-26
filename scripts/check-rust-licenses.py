#!/usr/bin/env python3
"""Zero-dependency Rust transitive dependency license guardrail for Frama (MPL-2.0).

Reads the allowed SPDX license list directly from `core/deny.toml` (single source of truth)
and validates every crate reported by `cargo metadata --manifest-path core/Cargo.toml`
using a strict SPDX boolean expression evaluator (supports parentheses, AND, OR, legacy `/`,
and `WITH` exceptions). Blocks GPL/AGPL/LGPL-only or unlicensed crates before merge.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE_MANIFEST = ROOT / "core" / "Cargo.toml"
DENY_TOML = ROOT / "core" / "deny.toml"

TOKEN_RE = re.compile(r"\(|\)|\bAND\b|\bOR\b|/|[^\s()/]+")


def load_allowed_licenses(deny_path: Path = DENY_TOML) -> set[str]:
    """Parse `[licenses].allow = [...]` from core/deny.toml using Python stdlib only."""
    text = deny_path.read_text(encoding="utf-8")
    in_licenses = False
    in_allow = False
    allowed: set[str] = set()
    for raw_line in text.splitlines():
        line = raw_line.split("#", 1)[0].strip()
        if not line:
            continue
        if line.startswith("[") and line.endswith("]"):
            in_licenses = line == "[licenses]"
            in_allow = False
            continue
        if not in_licenses:
            continue
        if not in_allow:
            if re.match(r"^allow\s*=\s*\[", line):
                in_allow = True
                for match in re.findall(r'"([^"]+)"', line):
                    allowed.add(match.strip())
                if "]" in line:
                    in_allow = False
            continue
        for match in re.findall(r'"([^"]+)"', line):
            allowed.add(match.strip())
        if "]" in line:
            in_allow = False
    if not allowed:
        raise ValueError(f"No allowed licenses found in {deny_path}")
    return allowed


def _tokenize_spdx(expr: str) -> list[str]:
    raw_tokens = TOKEN_RE.findall(expr.strip())
    merged: list[str] = []
    i = 0
    while i < len(raw_tokens):
        tok = raw_tokens[i]
        if tok in {"(", ")", "AND", "OR"}:
            merged.append(tok)
            i += 1
        elif tok == "/":
            # Legacy SPDX slash notation (e.g. "MIT/Apache-2.0") means OR.
            merged.append("OR")
            i += 1
        elif i + 2 < len(raw_tokens) and raw_tokens[i + 1] == "WITH":
            merged.append(f"{tok} WITH {raw_tokens[i + 2]}")
            i += 3
        else:
            merged.append(tok)
            i += 1
    return merged


def evaluate_spdx_expression(expr: str, allowed: set[str]) -> bool:
    """Evaluate an SPDX license expression against an allowed set.

    Grammar (precedence: parentheses > AND > OR):
      or_expr  := and_expr ( 'OR' and_expr )*
      and_expr := atom ( 'AND' atom )*
      atom     := '(' or_expr ')' | LICENSE_ID
    """
    tokens = _tokenize_spdx(expr)
    if not tokens:
        return False
    pos = 0

    def parse_or() -> bool:
        nonlocal pos
        val = parse_and()
        while pos < len(tokens) and tokens[pos] == "OR":
            pos += 1
            rhs = parse_and()
            val = val or rhs
        return val

    def parse_and() -> bool:
        nonlocal pos
        val = parse_atom()
        while pos < len(tokens) and tokens[pos] == "AND":
            pos += 1
            rhs = parse_atom()
            val = val and rhs
        return val

    def parse_atom() -> bool:
        nonlocal pos
        if pos >= len(tokens):
            raise ValueError(f"Unexpected end of SPDX expression: {expr!r}")
        tok = tokens[pos]
        if tok == "(":
            pos += 1
            val = parse_or()
            if pos >= len(tokens) or tokens[pos] != ")":
                raise ValueError(f"Unclosed '(' in SPDX expression: {expr!r}")
            pos += 1
            return val
        if tok in {")", "AND", "OR"}:
            raise ValueError(f"Unexpected token {tok!r} in SPDX expression: {expr!r}")
        pos += 1
        return tok in allowed

    result = parse_or()
    if pos != len(tokens):
        raise ValueError(f"Trailing tokens {tokens[pos:]!r} in SPDX expression: {expr!r}")
    return result


def check_packages(packages: list[dict], allowed: set[str]) -> list[str]:
    violations: list[str] = []
    for pkg in packages:
        name = pkg.get("name", "<unknown>")
        version = pkg.get("version", "?")
        lic = (pkg.get("license") or "").strip()
        if not lic:
            lic_file = pkg.get("license_file")
            violations.append(
                f"{name} {version}: missing SPDX `license` field (license_file={lic_file!r})"
            )
            continue
        try:
            ok = evaluate_spdx_expression(lic, allowed)
        except ValueError as err:
            violations.append(f"{name} {version}: invalid SPDX expression ({err})")
            continue
        if not ok:
            violations.append(f"{name} {version}: disallowed license `{lic}`")
    return violations


def resolve_cargo_binary() -> str:
    found = shutil.which("cargo")
    if found:
        return found
    home_cargo = Path.home() / ".cargo" / "bin" / "cargo"
    if home_cargo.is_file():
        return str(home_cargo)
    return os.environ.get("CARGO", "cargo")


def main() -> int:
    if not CORE_MANIFEST.is_file():
        print("license-check SKIPPED: core/Cargo.toml not found.")
        return 0
    if not DENY_TOML.is_file():
        print(f"license-check FAILED: missing {DENY_TOML}", file=sys.stderr)
        return 1

    allowed = load_allowed_licenses(DENY_TOML)
    cargo = resolve_cargo_binary()
    proc = subprocess.run(
        [cargo, "metadata", "--manifest-path", str(CORE_MANIFEST), "--format-version", "1"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    if proc.returncode != 0:
        print(f"license-check FAILED: cargo metadata exited {proc.returncode}:\n{proc.stderr}", file=sys.stderr)
        return 1

    meta = json.loads(proc.stdout)
    packages = meta.get("packages", [])
    violations = check_packages(packages, allowed)
    if violations:
        print("license-check FAILED: Rust dependency license violations detected:", file=sys.stderr)
        for v in violations:
            print(f"  - {v}", file=sys.stderr)
        return 1

    print(
        f"license-check PASSED: {len(packages)} Rust crates verified against "
        f"{len(allowed)} MPL-2.0-compatible SPDX licenses in core/deny.toml."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
