import importlib.util
import sys
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "check-rust-licenses.py"
SPEC = importlib.util.spec_from_file_location("check_rust_licenses", SCRIPT_PATH)
assert SPEC and SPEC.loader
check_rust_licenses = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = check_rust_licenses
SPEC.loader.exec_module(check_rust_licenses)


class CheckRustLicensesTests(unittest.TestCase):
    def setUp(self) -> None:
        self.allowed = {
            "MIT",
            "Apache-2.0",
            "Apache-2.0 WITH LLVM-exception",
            "MPL-2.0",
            "BSD-3-Clause",
            "Unicode-3.0",
            "ISC",
        }

    def test_loads_real_deny_toml_allowlist(self) -> None:
        loaded = check_rust_licenses.load_allowed_licenses()
        self.assertIn("MPL-2.0", loaded)
        self.assertIn("MIT", loaded)
        self.assertIn("Apache-2.0", loaded)
        self.assertNotIn("GPL-3.0-only", loaded)
        self.assertNotIn("AGPL-3.0-only", loaded)

    def test_spdx_expressions_accept_compliant_licenses(self) -> None:
        for expr in [
            "MIT",
            "MPL-2.0",
            "MIT OR Apache-2.0",
            "MIT/Apache-2.0",
            "MIT OR Apache-2.0 OR LGPL-2.1-or-later",
            "(MIT OR Apache-2.0) AND Unicode-3.0",
            "(Apache-2.0 OR MIT) AND BSD-3-Clause",
            "Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT",
        ]:
            self.assertTrue(
                check_rust_licenses.evaluate_spdx_expression(expr, self.allowed),
                f"Expected compliant SPDX expression: {expr}",
            )

    def test_spdx_expressions_reject_copyleft_and_unallowed_and_branches(self) -> None:
        for expr in [
            "GPL-3.0-only",
            "GPL-3.0-or-later",
            "AGPL-3.0-only",
            "LGPL-3.0-only",
            "MIT AND GPL-3.0-only",
            "(MIT OR Apache-2.0) AND AGPL-3.0-or-later",
        ]:
            self.assertFalse(
                check_rust_licenses.evaluate_spdx_expression(expr, self.allowed),
                f"Expected disallowed SPDX expression: {expr}",
            )

    def test_check_packages_reports_missing_and_disallowed(self) -> None:
        packages = [
            {"name": "ok-crate", "version": "1.0.0", "license": "MIT OR Apache-2.0"},
            {"name": "gpl-crate", "version": "2.1.0", "license": "GPL-3.0-only"},
            {"name": "no-lic", "version": "0.1.0", "license": None, "license_file": "LICENSE"},
        ]
        violations = check_rust_licenses.check_packages(packages, self.allowed)
        self.assertEqual(len(violations), 2)
        self.assertTrue(any("gpl-crate 2.1.0" in v for v in violations))
        self.assertTrue(any("no-lic 0.1.0" in v for v in violations))


if __name__ == "__main__":
    unittest.main()
