#!/usr/bin/env python3
"""Unit tests for core/scripts/build-android.sh argument validation, NDK discovery, and atomic staging."""

from __future__ import annotations

import os
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SOURCE_SCRIPT = REPO_ROOT / "core" / "scripts" / "build-android.sh"


def _make_executable(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class BuildAndroidScriptTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name) / "workspace"
        self.script = self.root / "core" / "scripts" / "build-android.sh"
        self.script.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(SOURCE_SCRIPT, self.script)
        (self.root / "core" / "crates" / "emby-core").mkdir(parents=True, exist_ok=True)
        self.fake_bin = Path(self._tmp.name) / "fake-bin"
        self.fake_bin.mkdir(parents=True, exist_ok=True)
        self.fake_home = Path(self._tmp.name) / "fake-home"
        self.fake_home.mkdir(parents=True, exist_ok=True)

        self.ndk_dir = self.fake_home / "Library" / "Android" / "sdk" / "ndk" / "27.3.13750724"
        (self.ndk_dir / "toolchains" / "llvm" / "prebuilt").mkdir(parents=True, exist_ok=True)
        (self.ndk_dir / "source.properties").write_text("Pkg.Revision = 27.3.13750724\n", encoding="utf-8")

        self._install_fake_tools(fail_ndk=False)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _install_fake_tools(self, *, fail_ndk: bool) -> None:
        host_ext = "dylib" if os.uname().sysname == "Darwin" else "so"
        _make_executable(
            self.fake_bin / "cargo-ndk",
            "#!/usr/bin/env bash\nexit 0\n",
        )
        cargo_script = f"""#!/usr/bin/env bash
set -euo pipefail
cmd="$1"
shift
if [[ "$cmd" == "ndk" ]]; then
  if [[ "{1 if fail_ndk else 0}" == "1" ]]; then
    echo "simulated cargo-ndk failure" >&2
    exit 1
  fi
  targets=()
  out_dir=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --target) targets+=("$2"); shift 2 ;;
      --output-dir) out_dir="$2"; shift 2 ;;
      *) shift ;;
    esac
  done
  for t in "${{targets[@]}}"; do
    mkdir -p "$out_dir/$t"
    printf 'fake-so-%s' "$t" > "$out_dir/$t/libemby_core.so"
  done
  exit 0
fi
if [[ "$cmd" == "build" ]]; then
  target_root="${{CARGO_TARGET_DIR:-$PWD/target}}"
  mkdir -p "$target_root/debug"
  printf 'fake-host-lib' > "$target_root/debug/libemby_core.{host_ext}"
  exit 0
fi
if [[ "$cmd" == "run" ]]; then
  out_dir=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --out-dir) out_dir="$2"; shift 2 ;;
      *) shift ;;
    esac
  done
  mkdir -p "$out_dir/uniffi/emby_core"
  printf 'package uniffi.emby_core\\n' > "$out_dir/uniffi/emby_core/emby_core.kt"
  exit 0
fi
exit 1
"""
        _make_executable(self.fake_bin / "cargo", cargo_script)

    def _run(self, *args: str, extra_env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        env = {
            "PATH": f"{self.fake_bin}:/usr/bin:/bin",
            "HOME": str(self.fake_home),
            "TMPDIR": self._tmp.name,
        }
        if extra_env:
            env.update(extra_env)
        return subprocess.run(
            ["bash", str(self.script), *args],
            cwd=str(self.root),
            env=env,
            text=True,
            capture_output=True,
            check=False,
        )

    def test_rejects_invalid_and_empty_abi_arguments(self) -> None:
        bad_cases = [
            ("--abi",),
            ("--abi", "--debug"),
            ("--abi", ""),
            ("--abi", "arm64-v8a,"),
            ("--abi", ",arm64-v8a"),
            ("--abi", "arm64-v8a,,x86_64"),
            ("--abi", "mips64"),
            ("--abi", "arm64-v8a "),
        ]
        for args in bad_cases:
            with self.subTest(args=args):
                res = self._run(*args)
                self.assertNotEqual(res.returncode, 0, f"expected failure for {args}, got stdout={res.stdout}")

    def test_failed_build_preserves_existing_jni_and_kotlin_artifacts(self) -> None:
        existing_so = self.root / "android-tv" / "src" / "main" / "jniLibs" / "arm64-v8a" / "libemby_core.so"
        existing_so.parent.mkdir(parents=True, exist_ok=True)
        existing_so.write_text("existing-good-so", encoding="utf-8")

        existing_kt = self.root / "shared-ui" / "src" / "androidMain" / "kotlin" / "uniffi" / "emby_core" / "emby_core.kt"
        existing_kt.parent.mkdir(parents=True, exist_ok=True)
        existing_kt.write_text("existing-good-kt", encoding="utf-8")

        self._install_fake_tools(fail_ndk=True)
        res = self._run("--debug", "--abi", "arm64-v8a")
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(existing_so.read_text(encoding="utf-8"), "existing-good-so")
        self.assertEqual(existing_kt.read_text(encoding="utf-8"), "existing-good-kt")

    def test_dedupes_abis_replaces_only_managed_so_and_falls_back_from_bad_ndk_env(self) -> None:
        other_so = self.root / "android-tv" / "src" / "main" / "jniLibs" / "arm64-v8a" / "libother.so"
        other_so.parent.mkdir(parents=True, exist_ok=True)
        other_so.write_text("keep-me", encoding="utf-8")

        stale_x86 = self.root / "android-tv" / "src" / "main" / "jniLibs" / "x86_64" / "libemby_core.so"
        stale_x86.parent.mkdir(parents=True, exist_ok=True)
        stale_x86.write_text("stale", encoding="utf-8")

        custom_target = Path(self._tmp.name) / "custom-cargo-target"
        res = self._run(
            "--debug",
            "--abi",
            "arm64-v8a,arm64-v8a",
            extra_env={
                "ANDROID_NDK_HOME": str(Path(self._tmp.name) / "nonexistent-ndk"),
                "CARGO_TARGET_DIR": str(custom_target),
            },
        )
        self.assertEqual(res.returncode, 0, f"stderr={res.stderr}\nstdout={res.stdout}")
        self.assertIn("NOTE: Partial ABI build (arm64-v8a)", res.stdout)
        self.assertEqual(other_so.read_text(encoding="utf-8"), "keep-me")
        self.assertFalse(stale_x86.exists())
        new_so = self.root / "android-tv" / "src" / "main" / "jniLibs" / "arm64-v8a" / "libemby_core.so"
        self.assertEqual(new_so.read_text(encoding="utf-8"), "fake-so-arm64-v8a")
        new_kt = self.root / "shared-ui" / "src" / "androidMain" / "kotlin" / "uniffi" / "emby_core" / "emby_core.kt"
        self.assertIn("package uniffi.emby_core", new_kt.read_text(encoding="utf-8"))

    def test_reads_sdk_dir_with_spaces_from_local_properties(self) -> None:
        shutil.rmtree(self.fake_home / "Library")
        spaced_sdk = Path(self._tmp.name) / "My Android SDK"
        spaced_ndk = spaced_sdk / "ndk" / "27.3.13750724"
        (spaced_ndk / "toolchains" / "llvm" / "prebuilt").mkdir(parents=True, exist_ok=True)
        (spaced_ndk / "source.properties").write_text("Pkg.Revision = 27.3.13750724\n", encoding="utf-8")

        escaped = str(spaced_sdk).replace(" ", r"\ ")
        (self.root / "local.properties").write_text(f"sdk.dir = {escaped}\r\n", encoding="utf-8")

        res = self._run("--debug", "--abi", "arm64-v8a")
        self.assertEqual(res.returncode, 0, f"stderr={res.stderr}\nstdout={res.stdout}")
        self.assertIn(str(spaced_ndk), res.stdout)


if __name__ == "__main__":
    unittest.main()
