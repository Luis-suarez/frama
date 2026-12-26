#!/usr/bin/env python3
"""Unit tests for scripts/check-docs-layout.py."""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path


def _load_module():
    script_path = Path(__file__).resolve().parent / "check-docs-layout.py"
    spec = importlib.util.spec_from_file_location("check_docs_layout", script_path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


mod = _load_module()


class CheckDocsLayoutTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "docs/specs").mkdir(parents=True)
        (self.root / "docs/proposals").mkdir(parents=True)
        (self.root / "README.md").write_text("# Frama\n[Arch](docs/architecture.md)\n", encoding="utf-8")
        (self.root / "AGENTS.md").write_text(
            "# Agents\n- [Core](docs/specs/core-spec.md)\n", encoding="utf-8"
        )
        (self.root / "docs/README.md").write_text("# Docs\n", encoding="utf-8")
        (self.root / "docs/architecture.md").write_text("# Arch\n", encoding="utf-8")
        (self.root / "docs/pitfalls.md").write_text("# Pitfalls\n\n## Cat\n- item\n", encoding="utf-8")
        (self.root / "docs/specs/core-spec.md").write_text(
            "# Core\n\n> Status: active\n\nBody.\n", encoding="utf-8"
        )
        (self.root / "docs/proposals/idea.md").write_text(
            "# Idea\n\n> Status: proposal\n\nV3 升级 CMP historical note.\n", encoding="utf-8"
        )

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_valid_repo_passes(self) -> None:
        self.assertEqual(mod.check_repo(self.root), [])

    def test_unexpected_doc_file_fails(self) -> None:
        (self.root / "docs/random.md").write_text("hi\n", encoding="utf-8")
        errs = mod.check_repo(self.root)
        self.assertTrue(any("Unexpected file in docs/" in e for e in errs))

    def test_orphan_spec_fails(self) -> None:
        (self.root / "docs/specs/orphan.md").write_text(
            "# Orphan\n\n> Status: active\n", encoding="utf-8"
        )
        errs = mod.check_repo(self.root)
        self.assertTrue(any("Orphan spec" in e for e in errs))

    def test_missing_status_headers_fail(self) -> None:
        (self.root / "docs/specs/core-spec.md").write_text("# Core\nNo status.\n", encoding="utf-8")
        (self.root / "docs/proposals/idea.md").write_text("# Idea\nNo status.\n", encoding="utf-8")
        errs = mod.check_repo(self.root)
        self.assertTrue(any("Status: active" in e for e in errs))
        self.assertTrue(any("Status: proposal" in e for e in errs))

    def test_line_limits_and_pitfalls_bare_bullet(self) -> None:
        (self.root / "docs/architecture.md").write_text("\n".join(["line"] * 221) + "\n", encoding="utf-8")
        (self.root / "docs/pitfalls.md").write_text(
            "# Pitfalls\n- bare bullet\n## Section\n- ok\n", encoding="utf-8"
        )
        errs = mod.check_repo(self.root)
        self.assertTrue(any("Line limit exceeded: docs/architecture.md" in e for e in errs))
        self.assertTrue(any("bare list item" in e for e in errs))

    def test_broken_link_detected_and_code_blocks_ignored(self) -> None:
        (self.root / "docs/architecture.md").write_text(
            "# Arch\n```md\n[Ignored](does-not-exist.md)\n```\n`[Inline](nope.md)`\n[Real](missing.md)\n",
            encoding="utf-8",
        )
        errs = mod.check_repo(self.root)
        self.assertEqual(len(errs), 1)
        self.assertIn("missing.md", errs[0])

    def test_poison_and_conditional_terms(self) -> None:
        (self.root / "docs/specs/core-spec.md").write_text(
            "# Core\n\n> Status: active\n\n计划采用 V3 升级 CMP。\n开启 Modifier.blur 效果。\n",
            encoding="utf-8",
        )
        errs = mod.check_repo(self.root)
        self.assertTrue(any("V3 升级 CMP" in e for e in errs))
        self.assertTrue(any("Modifier.blur" in e for e in errs))

        # Negated conditional term should pass.
        (self.root / "docs/specs/core-spec.md").write_text(
            "# Core\n\n> Status: active\n\n严禁使用 Modifier.blur。\n",
            encoding="utf-8",
        )
        self.assertEqual(mod.check_repo(self.root), [])


if __name__ == "__main__":
    unittest.main()
