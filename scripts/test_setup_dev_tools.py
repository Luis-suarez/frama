#!/usr/bin/env python3
"""Unit tests for scripts/setup-dev-tools.py."""

from __future__ import annotations

import importlib.util
import os
import sys
import tempfile
import unittest
from pathlib import Path


def _load_module():
    script_path = Path(__file__).resolve().parent / "setup-dev-tools.py"
    spec = importlib.util.spec_from_file_location("setup_dev_tools", script_path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


mod = _load_module()


class SetupDevToolsTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "AGENTS.md").write_text("# Frama Rules\n\nRule 1.\n", encoding="utf-8")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_generates_all_targets_and_check_passes(self) -> None:
        self.assertEqual(mod.run(self.root, ["all"]), 0)
        for target in mod.TARGETS.values():
            dest = self.root / target.rel_path
            self.assertTrue(dest.is_file(), f"Missing {target.rel_path}")
            content = dest.read_text(encoding="utf-8")
            self.assertIn(mod.MARKER, content)
            self.assertIn("# Frama Rules", content)

        cursor_text = (self.root / ".cursor/rules/frama.mdc").read_text(encoding="utf-8")
        self.assertTrue(cursor_text.startswith("---\n"))
        self.assertIn("alwaysApply: true", cursor_text)

        self.assertEqual(mod.run(self.root, ["all"], check=True), 0)

    def test_idempotent_preserves_mtime(self) -> None:
        self.assertEqual(mod.run(self.root, ["claude"]), 0)
        dest = self.root / "CLAUDE.md"
        old_mtime = dest.stat().st_mtime_ns - 5_000_000_000
        os.utime(dest, ns=(old_mtime, old_mtime))

        self.assertEqual(mod.run(self.root, ["claude"]), 0)
        self.assertEqual(dest.stat().st_mtime_ns, old_mtime)

    def test_check_detects_drift_and_missing(self) -> None:
        self.assertEqual(mod.run(self.root, ["claude"], check=True), 1)
        self.assertEqual(mod.run(self.root, ["claude"]), 0)
        (self.root / "AGENTS.md").write_text("# Frama Rules\n\nUpdated.\n", encoding="utf-8")
        self.assertEqual(mod.run(self.root, ["claude"], check=True), 1)

    def test_refuses_to_overwrite_custom_file_whole_batch(self) -> None:
        custom = self.root / "CLAUDE.md"
        custom.write_text("# My Personal Claude Instructions\n", encoding="utf-8")

        rc = mod.run(self.root, ["all"])
        self.assertEqual(rc, 1)
        self.assertEqual(custom.read_text(encoding="utf-8"), "# My Personal Claude Instructions\n")
        # Preflight aborts whole batch: GEMINI.md must not be created either.
        self.assertFalse((self.root / "GEMINI.md").exists())

    def test_refuses_symlink_target_or_parent(self) -> None:
        outside = self.root / "outside.md"
        outside.write_text(f"{mod.MARKER}\nhello\n", encoding="utf-8")
        os.symlink(outside, self.root / "CLAUDE.md")

        rc = mod.run(self.root, ["claude"])
        self.assertEqual(rc, 1)

    def test_dry_run_writes_nothing(self) -> None:
        rc = mod.run(self.root, ["all"], dry_run=True)
        self.assertEqual(rc, 0)
        for target in mod.TARGETS.values():
            self.assertFalse((self.root / target.rel_path).exists())

    def test_unknown_tool_returns_2(self) -> None:
        self.assertEqual(mod.run(self.root, ["nonexistent"]), 2)


if __name__ == "__main__":
    unittest.main()
