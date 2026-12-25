import http.client
import importlib.util
import json
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import threading
import unittest
from unittest.mock import MagicMock, patch

SPEC = importlib.util.spec_from_file_location(
    "g2ray_sync", Path(__file__).resolve().parents[1] / "scripts" / "g2ray-sync-server.py"
)
sync = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(sync)


class SyncLifecycleTest(unittest.TestCase):
    def test_failed_key_rotation_keeps_existing_key_without_leaving_a_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            key = Path(tmp) / "key"
            sync.rotate_key(key)
            before = key.read_bytes()
            with patch.object(sync.os, "replace", side_effect=OSError("failed replacement")):
                with self.assertRaises(OSError):
                    sync.rotate_key(key)
            self.assertEqual(list(Path(tmp).iterdir()), [key])
            self.assertTrue(key.read_bytes() == before)

    def test_check_export_is_read_only_and_never_discloses_a_pairing_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            key, bundle = Path(tmp) / "key", Path(tmp) / "bundle"
            cmd = [sys.executable, "-I", "-B", sync.__file__, "check-export",
                   "--key-file", str(key), "--bundle", str(bundle), "--name", "demo-space", "--port", "8088"]
            for name, expected in (("other-space", False), ("demo-space", True)):
                bundle.write_text(json.dumps({"schema_version": 2, "codespace_name": name,
                                              "configs": ["vless://sensitive"]}))
                result = subprocess.run(cmd, capture_output=True, timeout=10)
                self.assertEqual(result.returncode == 0, expected)
                self.assertFalse(key.exists())
                self.assertEqual(result.stdout, b"")
                self.assertNotIn(b"sensitive", result.stderr)

    def test_opt_in_resume_rotation_and_disable(self):
        with tempfile.TemporaryDirectory() as tmp:
            key = Path(tmp) / "config-sync.key"
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]

            def manage(action):
                return subprocess.run(
                    [sys.executable, "-I", "-B", sync.__file__, action, "--key-file", str(key),
                     "--bundle", str(Path(tmp) / "bundle"), "--name", "demo-space", "--port", str(port)],
                    capture_output=True, timeout=10
                )

            self.assertNotEqual(manage("status").returncode, 0)
            self.assertFalse(key.exists())
            try:
                result = manage("enable")
                self.assertEqual(result.returncode, 0, result.stderr)
                original = sync.read_key(key)
                self.assertIsNotNone(original)
                self.assertNotIn(original.encode(), result.stdout)
                self.assertEqual(manage("resume").returncode, 0)
                self.assertEqual(sync.read_key(key), original)
                self.assertEqual(manage("rotate").returncode, 0)
                self.assertNotEqual(sync.read_key(key), original)
                self.assertEqual(manage("status").returncode, 0)
            finally:
                self.assertEqual(manage("disable").returncode, 0)
            self.assertFalse(key.exists())
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                try:
                    # Windows can delay ECONNREFUSED on loopback for two seconds.
                    with socket.create_connection(("127.0.0.1", port), timeout=3):
                        pass
                except ConnectionRefusedError:
                    break
                time.sleep(0.1)
            else:
                self.fail("Disabled sync listener is still active")


class SyncServerTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.bundle = Path(root.name) / "bundle"
        self.key = Path(root.name) / "key"
        sync.rotate_key(self.key)
        self.secret = sync.read_key(self.key)
        self.obj = {"schema_version": 2, "codespace_name": "demo-space",
                    "configs": ["vless://test"], "generated_at": "first"}
        self.bundle.write_text(json.dumps(self.obj))
        self.server = sync.ExportServer(0, self.key, self.bundle, "demo-space")
        self.addCleanup(self.server.server_close)
        worker = threading.Thread(target=self.server.serve_forever, args=(0.02,), daemon=True)
        worker.start()
        self.addCleanup(worker.join, 2)
        self.addCleanup(self.server.shutdown)

    def request(self, key=None, etag=None, forwarded="fixture"):
        conn = http.client.HTTPConnection(*self.server.server_address, timeout=2)
        try:
            headers = {"Authorization": "Bearer " + (self.secret if key is None else key),
                       "X-Forwarded-For": forwarded}
            if etag:
                headers["If-None-Match"] = etag
            conn.request("GET", "/v1/sync", headers=headers)
            res = conn.getresponse()
            return res.status, res.read(), res.getheader("ETag")
        finally:
            conn.close()

    def test_incomplete_headers_do_not_block_another_phone(self):
        with socket.create_connection(self.server.server_address, timeout=2) as stalled:
            stalled.sendall(b"GET /v1/sync HTTP/1.1\r\nHost: localhost\r\n")
            self.assertEqual(self.request()[0], 200)

    def test_real_envelope_etag_and_revocation(self):
        status, body, etag = self.request()
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["configs"], self.obj["configs"])
        self.obj["generated_at"] = "second"
        self.bundle.write_text(json.dumps(self.obj))
        self.assertEqual(self.request(etag=etag), (304, b"", etag))
        sync.rotate_key(self.key)
        self.assertEqual(self.request(etag=etag)[0], 401)
        self.assertEqual(self.request(key=sync.read_key(self.key))[0], 200)
        self.key.unlink()
        self.assertEqual(self.request()[0], 503)

    def test_bound_global_failure_budget_and_no_trust_in_forwarded_header(self):
        for i in range(12):
            status, body, _ = self.request("wrong", forwarded=str(i))
            self.assertEqual(status, 401 if i < 10 else 429)
            self.assertEqual(body, b"")
        self.assertEqual(len(self.server.failed), 10)
        self.assertEqual(self.request()[0], 200)

    def get(self, headers):
        conn = http.client.HTTPConnection(*self.server.server_address, timeout=2)
        try:
            conn.request("GET", "/v1/sync", headers=headers)
            res = conn.getresponse()
            return res.status, res.read()
        finally:
            conn.close()

    def test_one_link_of_the_workspace_opens_the_other_links(self):
        uuid = "0A1B2C3D-0000-4000-8000-00000000abcd"
        self.obj["configs"] = [f"vless://{uuid}@192.0.2.1:443#a", f"vless://{uuid}@192.0.2.2:443#b"]
        self.bundle.write_text(json.dumps(self.obj))
        # The phone computes the same value in SyncPair.fromLink.
        key = sync.link_key(uuid, "demo-space")
        self.assertEqual(key, "d267a76d977a00439354752d156feabf76d85de9a8fde98d2a0318300c356af3")
        self.assertEqual(self.get({"Authorization": "Bearer " + key})[0], 200)
        self.assertEqual(self.get({"Authorization": "Bearer " + sync.link_key(uuid, "other-space")})[0], 401)
        # A regenerated config has another UUID, so an old link stops opening it.
        self.obj["configs"] = ["vless://11111111-0000-4000-8000-000000000000@192.0.2.1:443#a"]
        self.bundle.write_text(json.dumps(self.obj))
        self.assertEqual(self.get({"Authorization": "Bearer " + key})[0], 401)

    def test_owner_token_is_checked_by_github_once_and_never_kept(self):
        token, asked = "gho_" + "a" * 36, []

        def github(value, name):
            asked.append((value, name))
            return value == token

        with patch.object(sync, "github_accepts", side_effect=github):
            for _ in range(3):
                self.assertEqual(self.get({"X-Github-Token": token})[0], 200)
            self.assertEqual(asked, [(token, "demo-space")])
            self.assertNotIn(token, repr(self.server.owners))
            self.assertEqual(self.get({"X-Github-Token": "gho_" + "b" * 36})[0], 401)
            for bad in ("short", "x" * 300, "gho_" + "c" * 30 + "!"):
                self.assertEqual(self.get({"X-Github-Token": bad})[0], 401)
            self.assertEqual(len(asked), 2)
            for _ in range(8):
                self.get({})
            # Guessing must not turn this workspace into a stream of GitHub requests.
            self.assertEqual(self.get({"X-Github-Token": "gho_" + "d" * 36})[0], 429)
            self.assertEqual(len(asked), 2)
            self.assertEqual(self.get({"X-Github-Token": token})[0], 200)

    def test_unreachable_github_is_not_a_rejected_owner(self):
        with patch.object(sync, "github_accepts", return_value=None):
            self.assertEqual(self.get({"X-Github-Token": "gho_" + "a" * 36})[0], 503)
        self.assertEqual(len(self.server.failed), 0)

    def test_github_answers_are_read_strictly(self):
        def answer(value):
            response = MagicMock()
            response.__enter__.return_value.read.return_value = value
            return response

        for value, expected in ((b'{"name":"demo-space"}', True), (b'{"name":"other"}', False), (b"[]", None), (b"<", None)):
            with patch.object(sync.urllib.request, "urlopen", return_value=answer(value)):
                self.assertIs(sync.github_accepts("t", "demo-space"), expected)
        for code, expected in ((401, False), (403, False), (404, False), (429, None), (502, None)):
            error = sync.urllib.error.HTTPError("u", code, "", {}, None)
            with patch.object(sync.urllib.request, "urlopen", side_effect=error):
                self.assertIs(sync.github_accepts("t", "demo-space"), expected)
        with patch.object(sync.urllib.request, "urlopen", side_effect=TimeoutError()):
            self.assertIsNone(sync.github_accepts("t", "demo-space"))

    def test_explicit_websocket_port_is_preserved_and_validated(self):
        self.bundle.write_text(json.dumps(dict(self.obj, ws_port=9443)))
        self.assertEqual(json.loads(self.request()[1])["ws_port"], 9443)
        for invalid in (443, 65536, "8443", 9443.5, True):
            self.bundle.write_text(json.dumps(dict(self.obj, ws_port=invalid)))
            self.assertEqual(self.request()[0], 503)

    def test_rejects_websocket_port_matching_active_sync_listener(self):
        self.bundle.write_text(json.dumps(dict(self.obj, ws_port=self.server.server_port)))
        self.assertEqual(self.request()[0], 503)

    def test_concurrency_is_bounded_and_recovers(self):
        for _ in range(4):
            self.assertTrue(self.server.slots.acquire(blocking=False))
        try:
            with self.assertRaises((ConnectionError, http.client.RemoteDisconnected)):
                self.request()
        finally:
            for _ in range(4):
                self.server.slots.release()
        self.assertEqual(self.request()[0], 200)

    def test_refuses_wrong_schema_origin_and_missing_export(self):
        for change in [dict(schema_version=1), dict(codespace_name="other"), dict(configs=[])]:
            self.bundle.write_text(json.dumps(dict(self.obj, **change)))
            self.assertEqual(self.request()[0], 503)
        self.bundle.unlink()
        self.assertEqual(self.request()[0], 503)

    def test_rejects_oversized_export_before_reading(self):
        with self.bundle.open("wb") as f:
            f.truncate(sync.MAX_BYTES + 1)
        from unittest.mock import MagicMock
        with self.bundle.open("rb") as actual:
            path = MagicMock()
            stream = path.open.return_value.__enter__.return_value
            stream.fileno.return_value = actual.fileno()
            with self.assertRaises(ValueError):
                sync.load_bundle(path, "demo-space", self.server.server_port)
            stream.read.assert_not_called()
        self.assertEqual(self.request()[0], 503)

    def test_readiness_is_bound_to_listener_and_key(self):
        from types import SimpleNamespace
        args = SimpleNamespace(name="demo-space", port=self.server.server_port)
        self.assertTrue(sync.healthy(args, self.secret))
        self.assertFalse(sync.healthy(args, "0" * 64))
        args.name = "other"
        self.assertFalse(sync.healthy(args, self.secret))
