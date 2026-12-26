from __future__ import annotations

import importlib.util
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "tv-smoke.py"
SPEC = importlib.util.spec_from_file_location("tv_smoke", SCRIPT_PATH)
assert SPEC and SPEC.loader
tv_smoke = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = tv_smoke
SPEC.loader.exec_module(tv_smoke)

FAKE_PNG = b"\x89PNG\r\n\x1a\n" + b"fake-png-body"

SAMPLE_MEMINFO = """
** MEMINFO in pid 4321 [io.github.luissuarez.frama] **
                   Pss  Private  Private
                 Total    Dirty    Clean
  Native Heap    49152    48000        0
     Graphics    32768    32768        0
        TOTAL   163840   140000     8192
    TOTAL PSS:   163840
"""

SAMPLE_GFXINFO = """
Total frames rendered: 120
Janky frames: 6 (5.00%)
95th percentile: 14ms
99th percentile: 22ms
"""


class TvSmokeUnitTests(unittest.TestCase):
    def test_module_registered_in_sys_modules_for_py314_dataclasses(self) -> None:
        self.assertIs(sys.modules.get(SPEC.name), tv_smoke)
        self.assertIs(sys.modules.get(tv_smoke.CommandResult.__module__), tv_smoke)

    def test_main_activity_matches_gradle_application_id_and_namespace(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent
        gradle_text = (repo_root / "android-tv" / "build.gradle.kts").read_text(encoding="utf-8")
        manifest_text = (repo_root / "android-tv" / "src" / "main" / "AndroidManifest.xml").read_text(
            encoding="utf-8"
        )
        app_id_match = re.search(r'applicationId\s*=\s*"([^"]+)"', gradle_text)
        ns_match = re.search(r'namespace\s*=\s*"([^"]+)"', gradle_text)
        activity_match = re.search(r'<activity[^>]*android:name="([^"]+)"', manifest_text, re.DOTALL)

        self.assertIsNotNone(app_id_match)
        self.assertIsNotNone(ns_match)
        self.assertIsNotNone(activity_match)
        app_id = app_id_match.group(1)
        namespace = ns_match.group(1)
        activity_name = activity_match.group(1)
        full_class = f"{namespace}{activity_name}" if activity_name.startswith(".") else activity_name

        self.assertEqual(tv_smoke.PACKAGE_NAME, app_id)
        self.assertEqual(tv_smoke.MAIN_ACTIVITY, f"{app_id}/{full_class}")

    def test_private_network_guard_and_target_normalization(self) -> None:
        self.assertEqual(tv_smoke.normalize_target("192.168.1.50"), ("192.168.1.50", "192.168.1.50:5555"))
        self.assertEqual(tv_smoke.normalize_target("100.88.12.34:5555"), ("100.88.12.34", "100.88.12.34:5555"))
        self.assertEqual(tv_smoke.normalize_target("10.0.0.21"), ("10.0.0.21", "10.0.0.21:5555"))
        self.assertEqual(tv_smoke.normalize_target("tv.local"), ("tv.local", "tv.local:5555"))
        self.assertEqual(tv_smoke.normalize_target("sony.ts.net"), ("sony.ts.net", "sony.ts.net:5555"))

        with self.assertRaises(ValueError):
            tv_smoke.normalize_target("8.8.8.8")
        with self.assertRaises(ValueError):
            tv_smoke.normalize_target("example.com:5555")

        self.assertEqual(
            tv_smoke.normalize_target("8.8.8.8:5555", allow_public_target=True),
            ("8.8.8.8", "8.8.8.8:5555"),
        )

    def test_build_wol_packet_layout_and_validation(self) -> None:
        packet = tv_smoke.build_wol_packet("AA:BB:CC:11:22:33")
        self.assertEqual(len(packet), 102)
        self.assertEqual(packet[:6], b"\xff" * 6)
        self.assertEqual(packet[6:], bytes.fromhex("aabbcc112233") * 16)

        with self.assertRaises(ValueError):
            tv_smoke.build_wol_packet("not-a-mac")

    def test_mute_happens_strictly_before_launch_and_restores_then_sleeps(self) -> None:
        recorded: list[list[str]] = []

        def fake_runner(cmd: list[str], _timeout: float) -> tv_smoke.CommandResult:
            recorded.append(cmd)
            joined = " ".join(cmd)
            if "volume --stream 3 --get" in joined:
                return tv_smoke.CommandResult(0, "volume is 12 in range [0..100]\n", "")
            if "am start -W" in joined:
                return tv_smoke.CommandResult(0, "Status: ok\nTotalTime: 642\nWaitTime: 688\n", "")
            if "dumpsys meminfo" in joined:
                return tv_smoke.CommandResult(0, SAMPLE_MEMINFO, "")
            if "dumpsys gfxinfo" in joined and "reset" not in joined:
                return tv_smoke.CommandResult(0, SAMPLE_GFXINFO, "")
            if "logcat -d" in joined:
                return tv_smoke.CommandResult(
                    0,
                    "12-23 10:00:00.000 I/Frama: request https://emby.local/video?api_key=secret123 /pair/tok999\n",
                    "",
                )
            return tv_smoke.CommandResult(0, "", "")

        def fake_bin_runner(cmd: list[str], _timeout: float) -> tuple[int, bytes, str]:
            recorded.append(cmd)
            return 0, FAKE_PNG, ""

        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            report = tv_smoke.run_smoke(
                serial="192.168.1.50:5555",
                keys=("DPAD_DOWN", "DPAD_RIGHT"),
                settle_seconds=0,
                key_interval_seconds=0,
                output_dir=out_dir,
                runner=fake_runner,
                bin_runner=fake_bin_runner,
                sleep_fn=lambda _: None,
            )

            self.assertTrue(report.passed)
            self.assertTrue(report.muted_before_launch)
            self.assertEqual(report.previous_volume, 12)
            self.assertTrue(report.slept_after_run)
            self.assertEqual(report.cold_start_ms, 642)
            self.assertEqual(report.total_pss_mb, 160.0)
            self.assertEqual(report.native_heap_mb, 48.0)
            self.assertEqual(report.graphics_mb, 32.0)
            self.assertEqual(report.total_frames, 120)
            self.assertEqual(report.janky_frames, 6)
            self.assertEqual(report.p95_frame_ms, 14)

            joined_cmds = [" ".join(c) for c in recorded]
            mute_idx = next(i for i, c in enumerate(joined_cmds) if "volume --stream 3 --set 0" in c)
            start_idx = next(i for i, c in enumerate(joined_cmds) if "am start -W" in c)
            stop_idx = max(i for i, c in enumerate(joined_cmds) if "am force-stop" in c)
            restore_idx = next(i for i, c in enumerate(joined_cmds) if "volume --stream 3 --set 12" in c)
            sleep_idx = next(i for i, c in enumerate(joined_cmds) if "KEYCODE_SLEEP" in c)

            self.assertLess(mute_idx, start_idx, "Media mute MUST execute before launching Frama")
            self.assertLess(stop_idx, restore_idx, "App must stop before restoring volume")
            self.assertLess(restore_idx, sleep_idx, "Volume should restore before final KEYCODE_SLEEP")

            logcat_saved = (out_dir / "logcat.txt").read_text(encoding="utf-8")
            self.assertNotIn("secret123", logcat_saved)
            self.assertNotIn("tok999", logcat_saved)
            self.assertIn("api_key=<REDACTED>", logcat_saved)
            self.assertIn("/pair/<REDACTED>", logcat_saved)

            self.assertTrue((out_dir / "01-launch.png").is_file())
            self.assertTrue((out_dir / "02-after-dpad.png").is_file())
            parsed_report = json.loads((out_dir / "report.json").read_text(encoding="utf-8"))
            self.assertTrue(parsed_report["passed"])

    def test_finally_restores_volume_and_sleeps_even_when_launch_fails(self) -> None:
        recorded: list[list[str]] = []

        def failing_runner(cmd: list[str], _timeout: float) -> tv_smoke.CommandResult:
            recorded.append(cmd)
            joined = " ".join(cmd)
            if "volume --stream 3 --get" in joined:
                return tv_smoke.CommandResult(0, "volume is 9 in range [0..100]\n", "")
            if "am start -W" in joined:
                return tv_smoke.CommandResult(1, "", "Error: Activity class does not exist.")
            return tv_smoke.CommandResult(0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(RuntimeError):
                tv_smoke.run_smoke(
                    serial="192.168.1.50:5555",
                    settle_seconds=0,
                    key_interval_seconds=0,
                    output_dir=Path(tmp),
                    runner=failing_runner,
                    bin_runner=lambda *_: (0, FAKE_PNG, ""),
                    sleep_fn=lambda _: None,
                )

        joined_cmds = [" ".join(c) for c in recorded]
        self.assertTrue(any("volume --stream 3 --set 0" in c for c in joined_cmds))
        self.assertTrue(any("volume --stream 3 --set 9" in c for c in joined_cmds))
        self.assertTrue(any("KEYCODE_SLEEP" in c for c in joined_cmds))

    def test_detects_32bit_unsatisfied_link_and_fatal_exception(self) -> None:
        sample_log = "\n".join(
            [
                "12-23 11:00:00.100 E/AndroidRuntime: FATAL EXCEPTION: main",
                "12-23 11:00:00.101 E/AndroidRuntime: Process: io.github.luissuarez.frama, PID: 1234",
                "12-23 11:00:00.102 E/AndroidRuntime: java.lang.UnsatisfiedLinkError: dlopen failed: libjnidispatch.so not found",
                "12-23 11:00:01.000 E/AndroidRuntime: FATAL EXCEPTION: other",
                "12-23 11:00:01.001 E/AndroidRuntime: Process: com.unrelated.app, PID: 9999",
            ]
        )
        hits = tv_smoke.detect_fatal_log_lines(sample_log)
        self.assertEqual(len(hits), 2)
        self.assertTrue(any("FATAL EXCEPTION" in h for h in hits))
        self.assertTrue(any("UnsatisfiedLinkError" in h for h in hits))

        def crash_runner(cmd: list[str], _timeout: float) -> tv_smoke.CommandResult:
            joined = " ".join(cmd)
            if "am start -W" in joined:
                return tv_smoke.CommandResult(0, "Status: ok\nTotalTime: 500\n", "")
            if "logcat -d" in joined:
                return tv_smoke.CommandResult(0, sample_log, "")
            return tv_smoke.CommandResult(0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            report = tv_smoke.run_smoke(
                serial="192.168.1.50:5555",
                keys=(),
                settle_seconds=0,
                output_dir=Path(tmp),
                runner=crash_runner,
                bin_runner=lambda *_: (0, FAKE_PNG, ""),
                sleep_fn=lambda _: None,
            )
            self.assertFalse(report.passed)
            self.assertEqual(len(report.fatal_hits), 2)


if __name__ == "__main__":
    unittest.main()
