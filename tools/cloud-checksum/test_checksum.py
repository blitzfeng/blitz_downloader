import base64
import hashlib
import http.client
import http.server
import json
import os
import socketserver
import sqlite3
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import checksum as cs
from bind_library import find_binding, sha

USER = hashlib.sha256(b"fixture").hexdigest()
AUTH = "Basic " + base64.b64encode(b"fixture:synthetic").decode()
MOBILE = "Basic " + base64.b64encode(b"mobile:sample").decode()
PATH = "v1/demo/media/aa/" + "a"*64 + ".mp4"
OTHER = "v1/demo/versions/v1/database.enc"


class LocalDav(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def serve(self, code):
        if self.headers.get("Authorization") not in (AUTH, MOBILE):
            code = 401
        if "denied" in self.path:
            code = 403
        self.send_response(code)
        self.send_header("Content-Length", "4" if code == 200 else "0")
        self.end_headers()

    def do_HEAD(self):
        self.serve(200)

    def do_PROPFIND(self):
        self.serve(207)

    def do_GET(self):
        token = self.headers.get("Authorization")
        if self.path != "/api/me" or token not in ("fixture", "mobile", "disabled", "admin", "wrong-root", "no-dav"):
            return self.serve(401)
        data = {"username": "mobile" if token == "mobile" else "fixture", "disabled": token == "disabled",
                "role": int(token == "admin"), "permission": 0 if token == "no-dav" else 776,
                "base_path": "/" if token == "wrong-root" else "/BlitzDownloader"}
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps({"code": 200, "data": data}).encode())


class SocketClient(http.client.HTTPConnection):
    def connect(self):
        self.sock = cs.socket.socket(cs.socket.AF_UNIX)
        self.sock.settimeout(5)
        self.sock.connect(self.host)


class ChecksumTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(dir=os.environ.get("BLITZ_FIXTURE_DIR", "/tmp"))
        cls.root = Path(cls.tmp.name)
        cls.socket_name = str(cls.root / "api.sock")
        cls.dav = socketserver.TCPServer(("127.0.0.1", 0), LocalDav)
        cls.server = cs.Server(cls.socket_name, cs.Handler)
        cls.server.checksums = cs.Checksums(cls.root, USER, cls.dav.server_address[1])
        for s in (cls.dav, cls.server):
            threading.Thread(target=s.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        for s in (cls.server, cls.dav):
            s.shutdown()
            s.server_close()
        cls.tmp.cleanup()

    def setUp(self):
        for name in (PATH, OTHER):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"data")

    def call(self, paths, status=200, auth=AUTH, method="POST"):
        client = SocketClient(self.socket_name)
        try:
            client.request(method, cs.ENDPOINT, json.dumps(paths), {"Authorization":auth, "Content-Type":"application/json"})
            result = client.getresponse()
            self.assertEqual(result.status, status)
            self.assertEqual(result.getheader("Cache-Control"), "no-store")
            if method == "HEAD":
                self.assertEqual(result.getheader("Blitz-Storage"), "1")
                self.assertEqual(result.getheader("Blitz-Checksum"), "1")
            return json.loads(result.read() or b"null")
        finally:
            client.close()

    def test_batch_and_cache(self):
        self.call([], 204, "", "HEAD")
        rows = self.call([PATH, OTHER, "v1/demo/commits/1-test.json"])
        self.assertEqual([r["size"] for r in rows], [4, 4, -1])
        self.assertEqual(rows[0]["sha256"], hashlib.sha256(b"data").hexdigest())
        with patch.object(cs.os, "read", side_effect=AssertionError("缓存命中不应读文件")):
            self.assertEqual(self.call([PATH])[0], rows[0])
        f = self.root / PATH
        old = f.stat()
        f.write_bytes(b"test")
        os.utime(f, ns=(old.st_atime_ns, old.st_mtime_ns))
        self.assertEqual(self.call([PATH])[0]["sha256"], hashlib.sha256(b"test").hexdigest())

    def test_disk_usage(self):
        query = {"op": "storage", "library": "demo"}
        fs = SimpleNamespace(f_frsize=1024, f_blocks=100, f_bfree=30, f_bavail=24)
        with patch.object(cs.os, "statvfs", return_value=fs) as read:
            result = self.call(query)
            read.assert_called_once_with(self.root)
            self.assertEqual(result, dict(totalBytes=102400, usedBytes=71680, freeBytes=30720, availableBytes=24576))
            self.assertEqual(self.call(dict(query, library=""), auth="Bearer fixture"), result)
        for auth in ("", "Bearer expired", "Bearer mobile", "Bearer disabled", "Bearer admin",
                     "Bearer wrong-root", "Bearer no-dav", MOBILE,
                     "Basic " + base64.b64encode(b"fixture:wrong").decode()):
            self.call(query, 403, auth)
        binding = cs.library_binding(hashlib.sha256(b"mobile").hexdigest(), "demo")
        with patch.object(self.server.checksums, "extra_binding", binding):
            for auth in (MOBILE, "Bearer mobile"):
                self.assertGreater(self.call(query, auth=auth)["totalBytes"], 0)
                self.call(dict(query, library="other"), 403, auth)
                self.call(dict(query, library=""), 403, auth)
        self.call([PATH], 403, "Bearer fixture")
        for bad in (dict(query, path="/"), dict(query, library=".."), dict(query, library=None),
                    dict(query, op="other"), {"op": "storage"}):
            self.call(bad, 400)
        with patch.object(cs.os, "statvfs", side_effect=OSError):
            self.call(query, 503)

    def test_mixed_diagnostic_batch(self):
        paths = ["v1/demo/media/ab/ab" + "1"*62 + ".jpg"] + [
            f"v1/demo/versions/inc/attachments/{i:032x}.enc" for i in range(31)
        ]
        for name in paths:
            f = self.root / name
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_bytes(b"data")
        rows = self.call(paths)
        self.assertEqual([row["path"] for row in rows], paths)
        self.assertTrue(all(r["sha256"] == hashlib.sha256(b"data").hexdigest() for r in rows))

    def test_limits_and_auth(self):
        for auth in ("", "Basic xxx", "Basic " + base64.b64encode(b"fixture:wrong").decode(),
                     "Basic " + base64.b64encode(b"other:synthetic").decode()):
            self.call([PATH], 403, auth)
        for paths in ([], [PATH, PATH], ["../x"], [OTHER + "%2f.."], [None], ["x"]*33, {}):
            self.call(paths, 400)
        name = "v1/denied/versions/v1/database.enc"
        (self.root / name).parent.mkdir(parents=True, exist_ok=True)
        (self.root / name).write_bytes(b"data")
        self.call([name], 403)

    def test_additional_account_is_limited_to_one_library(self):
        self.call([PATH], 403, MOBILE)
        # 原账号先预热缓存。即使已缓存，也必须再验证额外账号的目录及文件权限。
        original = self.call([PATH, OTHER])
        binding = cs.library_binding(hashlib.sha256(b"mobile").hexdigest(), "demo")
        with patch.object(self.server.checksums, "extra_binding", binding):
            self.assertEqual(self.call([PATH, OTHER], auth=MOBILE), original)
            self.assertEqual(self.call([PATH, OTHER], auth=AUTH), original)
            wrong = "Basic " + base64.b64encode(b"mobile:wrong").decode()
            self.call([PATH], 403, wrong)
            self.call([PATH], 403, "")
            self.call([PATH, OTHER.replace("demo", "second")], 403, MOBILE)
            self.call([PATH.replace("demo", "second")], 403, MOBILE)
            denied = "v1/demo/versions/denied/database.enc"
            (self.root / denied).parent.mkdir(parents=True, exist_ok=True)
            (self.root / denied).write_bytes(b"data")
            self.call([denied], 403, MOBILE)
        self.call([PATH], 403, MOBILE)
        with self.assertRaises(ValueError):
            cs.Checksums(self.root, USER, extra_binding="*")

    def test_binding_matches_only_active_scoped_webdav_account(self):
        root = self.root.resolve() / "data"
        (root / "BlitzDownloader/v1/demo").mkdir(parents=True, exist_ok=True)
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("CREATE TABLE x_storages (disabled, driver, mount_path, addition)")
        db.execute("INSERT INTO x_storages VALUES (0,'Local','/',?)",
                   (json.dumps({"root_folder_path": str(root)}),))
        db.execute("CREATE TABLE x_users (username, role, base_path, disabled, permission)")
        db.execute("INSERT INTO x_users VALUES ('mobile',0,'/BlitzDownloader',0,776)")
        target = sha(sha("https://test.invalid/dav/\nmobile") + "demo")
        def selected():
            return find_binding(db, root, "test.invalid", target, USER)
        self.assertEqual(selected(), cs.library_binding(sha("mobile"), "demo"))
        for field in ("disabled=1", "role=1", "base_path='/'", "permission=256", "username='unrelated'"):
            db.execute("SAVEPOINT invalid")
            db.execute("UPDATE x_users SET " + field)
            with self.assertRaises(ValueError):
                selected()
            db.execute("ROLLBACK TO invalid")
            db.execute("RELEASE invalid")
        db.execute("INSERT INTO x_users SELECT * FROM x_users")
        with self.assertRaises(ValueError):
            selected()

    def test_link_and_change(self):
        link = self.root / "v1/link"
        link.symlink_to(self.root / "v1/demo")
        self.call([OTHER.replace("demo","link")],503)
        f = self.root / OTHER
        original = os.read
        def replace(fd, count):
            data = original(fd, count)
            if data:
                f.unlink()
                f.write_bytes(b"test")
            return data
        with patch.object(cs.os, "read", side_effect=replace):
            self.call([OTHER],503)
