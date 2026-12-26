from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.request import urlopen

SCRIPT_PATH = Path(__file__).resolve().parent / "serve-lan-ota.py"
SPEC = importlib.util.spec_from_file_location("serve_lan_ota", SCRIPT_PATH)
assert SPEC and SPEC.loader
serve_lan_ota = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = serve_lan_ota
SPEC.loader.exec_module(serve_lan_ota)


class ServeLanOtaTests(unittest.TestCase):
    def test_module_registered_in_sys_modules(self) -> None:
        self.assertIs(sys.modules.get(SPEC.name), serve_lan_ota)

    def test_serves_manifest_and_apk_with_matching_sha256(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "test.apk"
            payload = b"PK\x03\x04" + b"frama-ota-test" * 1024
            apk.write_bytes(payload)

            sha256 = serve_lan_ota.compute_sha256(apk)
            manifest = serve_lan_ota.build_manifest(
                version="1.9.9",
                apk_filename="frama-1.9.9.apk",
                sha256=sha256,
                size_bytes=len(payload),
                notes="OTA test",
            )
            server = ThreadingHTTPServer(
                ("127.0.0.1", 0),
                serve_lan_ota.make_handler(apk, "frama-1.9.9.apk", manifest),
            )
            port = server.server_address[1]
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                with urlopen(f"http://127.0.0.1:{port}/update.json", timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    parsed = json.loads(resp.read().decode("utf-8"))
                self.assertEqual(parsed["version"], "1.9.9")
                self.assertEqual(parsed["apk_url"], "/frama-1.9.9.apk")
                self.assertEqual(parsed["sha256"], sha256)
                self.assertEqual(parsed["size_bytes"], len(payload))

                with urlopen(f"http://127.0.0.1:{port}{parsed['apk_url']}", timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    downloaded = resp.read()
                self.assertEqual(downloaded, payload)
            finally:
                server.shutdown()
                server.server_close()


if __name__ == "__main__":
    unittest.main()
