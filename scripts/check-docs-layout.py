#!/usr/bin/env python3
"""Minimal live-docs layout, link integrity, and anti-poison linter for Frama.

Zero third-party dependencies (Python stdlib only).
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote

ALLOWED_DOCS_FILES = {"README.md", "architecture.md", "pitfalls.md"}
ALLOWED_DOCS_DIRS = {"specs", "proposals"}

LINE_LIMITS = {
    "docs/architecture.md": 220,
    "docs/pitfalls.md": 160,
}
SPEC_LINE_LIMIT = 260

FORBIDDEN_TRACKED_PATHS = {
    "CLAUDE.md",
    "GEMINI.md",
    ".github/copilot-instructions.md",
}
FORBIDDEN_TRACKED_PREFIXES = (
    ".claude/",
    ".codex/",
    ".cursor/",
    ".gemini/",
    ".pi/",
    ".superpowers/",
    ".trellis/",
)

# Retired/rejected architecture phrases that must never appear in active docs.
HARD_POISON_TERMS = (
    "V3 升级 CMP",
    "V3.0 升级 CMP",
    "V3.0 迁移到 CMP",
    "平滑升级至 Compose Multiplatform",
    "平滑迁移到 Compose Multiplatform",
    "macOS 走 CMP",
    "iOS 走 CMP",
)

# Terms allowed in active docs only when explicitly negated on the same line.
CONDITIONAL_RETIRED_TERMS = (
    "全库扫库",
    "Modifier.blur",
    "import uniffi.",
    "AVPlayer 硬解 MKV",
)
NEGATION_MARKERS = (
    "严禁",
    "禁止",
    "不得",
    "不要",
    "不做",
    "不再",
    "绝不",
    "避免",
    "非",
    "不是",
    "无",
    "不走",
    "不建议",
    "规避",
    "消灭",
    "替代",
    "淘汰",
    "废除",
    "退役",
    "封死",
    "拦截",
    "屏蔽",
    "不",
)

MD_LINK_RE = re.compile(r"(?<!!)\[[^\]]*\]\(([^)]+)\)")
INLINE_CODE_RE = re.compile(r"`[^`]*`")
FENCE_RE = re.compile(r"^\s*(`{3,}|~{3,})")


def _git_tracked_files(root: Path) -> set[str] | None:
    if not (root / ".git").exists():
        return None
    proc = subprocess.run(
        ["git", "-C", str(root), "ls-files", "-z"],
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        return None
    raw = proc.stdout.decode("utf-8", errors="replace")
    return {item for item in raw.split("\0") if item}


def _strip_code_and_fences(lines: list[str]) -> list[tuple[int, str]]:
    """Return (1-based line_no, text_without_inline_code) skipping fenced blocks."""
    out: list[tuple[int, str]] = []
    in_fence = False
    fence_char = ""
    fence_len = 0
    for idx, line in enumerate(lines, start=1):
        m = FENCE_RE.match(line)
        if m:
            marker = m.group(1)
            if not in_fence:
                in_fence = True
                fence_char = marker[0]
                fence_len = len(marker)
            elif marker[0] == fence_char and len(marker) >= fence_len:
                in_fence = False
            continue
        if in_fence:
            continue
        out.append((idx, INLINE_CODE_RE.sub("", line)))
    return out


def check_repo(root: Path) -> list[str]:
    errors: list[str] = []

    agents_path = root / "AGENTS.md"
    if not agents_path.is_file():
        errors.append("Missing required root file: AGENTS.md")
        agents_text = ""
    else:
        agents_text = agents_path.read_text(encoding="utf-8")

    # 1. Forbidden tracked repo paths
    tracked = _git_tracked_files(root)
    if tracked is not None:
        for rel in sorted(tracked):
            if rel in FORBIDDEN_TRACKED_PATHS or rel.startswith(FORBIDDEN_TRACKED_PREFIXES):
                errors.append(f"Forbidden tool/generated path tracked in git: {rel}")

    # 2. docs/ root topology
    docs_dir = root / "docs"
    if not docs_dir.is_dir():
        errors.append("Missing required directory: docs/")
        return errors

    found_files: set[str] = set()
    found_dirs: set[str] = set()
    for entry in sorted(docs_dir.iterdir()):
        if entry.name.startswith("."):
            continue
        if entry.is_dir():
            found_dirs.add(entry.name)
            if entry.name not in ALLOWED_DOCS_DIRS:
                errors.append(f"Unexpected directory in docs/: docs/{entry.name}/")
        else:
            found_files.add(entry.name)
            if entry.name not in ALLOWED_DOCS_FILES:
                errors.append(f"Unexpected file in docs/: docs/{entry.name}")

    for req_file in sorted(ALLOWED_DOCS_FILES - found_files):
        errors.append(f"Missing required doc file: docs/{req_file}")
    for req_dir in sorted(ALLOWED_DOCS_DIRS - found_dirs):
        errors.append(f"Missing required doc directory: docs/{req_dir}/")

    # 3. Line limits & pitfalls.md heading rule
    for rel, limit in LINE_LIMITS.items():
        path = root / rel
        if path.is_file():
            lines = path.read_text(encoding="utf-8").splitlines()
            if len(lines) > limit:
                errors.append(f"Line limit exceeded: {rel} has {len(lines)} lines (max {limit})")
            if rel == "docs/pitfalls.md":
                for idx, line in enumerate(lines, start=1):
                    if line.startswith("## "):
                        break
                    if re.match(r"^\s*[-*+]\s+", line):
                        errors.append(
                            f"docs/pitfalls.md:{idx}: bare list item before first `## ` heading"
                        )

    # 4. docs/specs/ rules: no subdirs, Status: active in top 5 lines, referenced in AGENTS.md, line limit
    specs_dir = docs_dir / "specs"
    active_spec_paths: list[Path] = []
    if specs_dir.is_dir():
        for entry in sorted(specs_dir.iterdir()):
            if entry.name.startswith("."):
                continue
            if entry.is_dir():
                errors.append(f"Subdirectories not allowed in docs/specs/: {entry.name}/")
                continue
            if entry.suffix != ".md":
                errors.append(f"Non-markdown file in docs/specs/: {entry.name}")
                continue
            active_spec_paths.append(entry)
            lines = entry.read_text(encoding="utf-8").splitlines()
            rel = f"docs/specs/{entry.name}"
            if len(lines) > SPEC_LINE_LIMIT:
                errors.append(f"Line limit exceeded: {rel} has {len(lines)} lines (max {SPEC_LINE_LIMIT})")
            top5 = "\n".join(lines[:5])
            if "> Status: active" not in top5:
                errors.append(f"Missing `> Status: active` in top 5 lines of {rel}")
            if rel not in agents_text and entry.name not in agents_text:
                errors.append(f"Orphan spec not routed in AGENTS.md: {rel}")

    # 5. docs/proposals/ rules: no subdirs, Status: proposal in top 5 lines
    proposals_dir = docs_dir / "proposals"
    proposal_paths: list[Path] = []
    if proposals_dir.is_dir():
        for entry in sorted(proposals_dir.iterdir()):
            if entry.name.startswith("."):
                continue
            if entry.is_dir():
                errors.append(f"Subdirectories not allowed in docs/proposals/: {entry.name}/")
                continue
            if entry.suffix != ".md":
                errors.append(f"Non-markdown file in docs/proposals/: {entry.name}")
                continue
            proposal_paths.append(entry)
            lines = entry.read_text(encoding="utf-8").splitlines()
            rel = f"docs/proposals/{entry.name}"
            top5 = "\n".join(lines[:5])
            if "> Status: proposal" not in top5:
                errors.append(f"Missing `> Status: proposal` in top 5 lines of {rel}")

    # 6. Markdown zero broken relative links across README, AGENTS, and docs/**/*.md
    md_files: list[Path] = []
    for top_md in ("README.md", "AGENTS.md"):
        p = root / top_md
        if p.is_file():
            md_files.append(p)
    for req_file in sorted(ALLOWED_DOCS_FILES):
        p = docs_dir / req_file
        if p.is_file():
            md_files.append(p)
    md_files.extend(active_spec_paths)
    md_files.extend(proposal_paths)

    for md_path in md_files:
        rel_md = md_path.relative_to(root).as_posix()
        lines = md_path.read_text(encoding="utf-8").splitlines()
        for line_no, text in _strip_code_and_fences(lines):
            for match in MD_LINK_RE.finditer(text):
                raw_target = match.group(1).strip()
                if not raw_target:
                    continue
                if raw_target.startswith(("#", "http://", "https://", "mailto:", "tel:")):
                    continue
                # Strip optional markdown title: (path "title")
                target_part = raw_target.split()[0].strip("<>")
                target_part = target_part.split("#", 1)[0].split("?", 1)[0]
                if not target_part:
                    continue
                target_part = unquote(target_part)
                resolved = (md_path.parent / target_part).resolve()
                try:
                    resolved.relative_to(root.resolve())
                except ValueError:
                    errors.append(f"{rel_md}:{line_no}: link escapes repo root -> {raw_target}")
                    continue
                if not resolved.exists():
                    errors.append(f"{rel_md}:{line_no}: broken relative link -> {raw_target}")

    # 7. Anti-poison retired term scan on active docs (excludes docs/proposals/)
    active_md_files = [p for p in md_files if p not in proposal_paths]
    for md_path in active_md_files:
        rel_md = md_path.relative_to(root).as_posix()
        lines = md_path.read_text(encoding="utf-8").splitlines()
        for line_no, line in enumerate(lines, start=1):
            for term in HARD_POISON_TERMS:
                if term in line:
                    errors.append(f"{rel_md}:{line_no}: retired poison term '{term}'")
            for term in CONDITIONAL_RETIRED_TERMS:
                if term in line and not any(neg in line for neg in NEGATION_MARKERS):
                    errors.append(
                        f"{rel_md}:{line_no}: conditional retired term '{term}' "
                        "must appear with an explicit prohibition/negation marker on the same line"
                    )

    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Lint Frama live-docs topology and links")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root directory.",
    )
    args = parser.parse_args(argv)
    errors = check_repo(args.root.resolve())
    if errors:
        print("docs-lint FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print("docs-lint PASSED: topology, statuses, line limits, links, and anti-poison checks clean.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
