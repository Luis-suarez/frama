#!/usr/bin/env python3
"""Unit tests for scripts/check-arch-guards.py."""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path


def _load_module():
    script_path = Path(__file__).resolve().parent / "check-arch-guards.py"
    spec = importlib.util.spec_from_file_location("check_arch_guards", script_path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


mod = _load_module()


class CheckArchGuardsTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _write(self, rel: str, content: str) -> None:
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")

    def test_empty_repo_passes(self) -> None:
        self.assertEqual(mod.check_repo(self.root), [])

    def test_commonmain_blocks_uniffi_android_media3_surfaceview(self) -> None:
        self._write(
            "shared-ui/src/commonMain/kotlin/Bad.kt",
            "import uniffi.emby_core.EmbyCore\n"
            "import android.view.SurfaceView\n"
            "import androidx.media3.exoplayer.ExoPlayer\n"
            "// import android.content.Context (comment ignored)\n",
        )
        violations = mod.check_repo(self.root)
        rules = [v.rule for v in violations]
        self.assertEqual(rules, ["commonmain-purity"] * 4)

    def test_domain_and_state_modules_block_compose_and_coil_imports(self) -> None:
        self._write(
            "shared-domain/src/commonMain/kotlin/Model.kt",
            "import androidx.compose.runtime.Composable\n",
        )
        self._write(
            "shared-state/src/commonMain/kotlin/State.kt",
            "import coil3.ImageLoader\n",
        )
        violations = mod.check_repo(self.root)
        self.assertEqual([v.rule for v in violations], ["domain-state-no-ui", "domain-state-no-ui"])

    def test_androidmain_may_import_uniffi_and_media3(self) -> None:
        self._write(
            "shared-ui/src/androidMain/kotlin/Bridge.kt",
            "import uniffi.emby_core.EmbyCore\n"
            "import androidx.media3.exoplayer.ExoPlayer\n"
            "class Bridge(private val core: EmbyCore)\n",
        )
        self.assertEqual(mod.check_repo(self.root), [])

    def test_ui_blocks_direct_emby_endpoints_except_tests(self) -> None:
        self._write(
            "shared-ui/src/commonMain/kotlin/Login.kt",
            'val url = "$base/Users/AuthenticateByName"\n',
        )
        self._write(
            "shared-ui/src/commonTest/kotlin/LoginTest.kt",
            'val url = "$base/Users/AuthenticateByName"\n',
        )
        violations = mod.check_repo(self.root)
        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0].rule, "ui-no-direct-emby-http")

    def test_rust_blocks_raw_reqwest_outside_emby_api_client(self) -> None:
        self._write(
            "core/crates/emby-api/src/client.rs",
            "pub fn build() { let _ = reqwest::Client::builder(); }\n",
        )
        self._write(
            "core/crates/emby-core/src/lib.rs",
            "pub fn bad() { let _ = reqwest::Client::new(); }\n"
            "#[cfg(test)]\n"
            "mod tests {\n"
            "    fn ok_in_test() { let _ = reqwest::Client::new(); }\n"
            "}\n",
        )
        violations = mod.check_repo(self.root)
        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0].rule, "rust-single-http-client")
        self.assertEqual(violations[0].line_no, 1)

    def test_unredacted_secret_logging_flagged_but_redacted_passes(self) -> None:
        self._write(
            "core/crates/emby-api/src/auth.rs",
            'pub fn login(password: &str) {\n'
            '    tracing::debug!("pwd={password}");\n'
            '    tracing::info!("pwd={}", redact_secret(password));\n'
            '}\n',
        )
        self._write(
            "android-tv/src/main/kotlin/App.kt",
            'fun log(api_key: String) { Log.d("Frama", "key=$api_key") }\n',
        )
        self._write(
            "android-mobile/src/main/kotlin/MobileApp.kt",
            'fun log(access_token: String) { Log.d("Frama", "tok=$access_token") }\n',
        )
        self._write(
            "apple/Sources/FramaCoreKit/Client.swift",
            'func log(access_token: String) {\n'
            '    logger.info("tok=\\(access_token)")\n'
            '    logger.info("tok=\\(redactSecret(access_token))")\n'
            '}\n',
        )
        violations = mod.check_repo(self.root)
        self.assertEqual(len(violations), 4)
        self.assertTrue(all(v.rule == "no-unredacted-secret-logs" for v in violations))

    def test_android_mobile_blocks_direct_emby_http(self) -> None:
        self._write(
            "android-mobile/src/main/kotlin/BadClient.kt",
            'val url = "$base/Users/AuthenticateByName"\n',
        )
        self._write(
            "android-mobile/src/androidTest/kotlin/FakeServerTest.kt",
            'val url = "$base/Users/AuthenticateByName"\n',
        )
        violations = mod.check_repo(self.root)
        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0].rule, "ui-no-direct-emby-http")

    def test_apple_guards_block_direct_http_gpl_and_ios_hot_update(self) -> None:
        self._write(
            "apple/Sources/FramaSharedUI/BadView.swift",
            'let url = "\\(base)/Users/AuthenticateByName"\n',
        )
        self._write(
            "apple/Package.swift",
            '.product(name: "MPVKit-GPL", package: "MPVKit")\n',
        )
        self._write(
            "apple/Sources/FramaiOS/HotUpdate.swift",
            'let ota = "itms-services://?action=download-manifest&url=https://x/a.plist"\n',
        )
        self._write(
            "apple/Sources/FramaPlayerKit/GoodPlayer.swift",
            '// LGPL MPVKit only\nimport MPVKit\n',
        )
        violations = mod.check_repo(self.root)
        rules = sorted(v.rule for v in violations)
        self.assertEqual(
            rules,
            [
                "apple-ios-no-hot-update",
                "apple-no-gpl-contamination",
                "apple-ui-no-direct-media-http",
            ],
        )


if __name__ == "__main__":
    unittest.main()
