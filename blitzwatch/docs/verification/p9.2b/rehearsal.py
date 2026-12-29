"""从服务目录运行，始终使用临时库与模拟身份。可用 P92_NGINX 指定本机可执行文件。"""
from contextlib import contextmanager
from http.client import HTTPConnection
import os
from pathlib import Path
import socket
import subprocess
import time
import unittest

import test_server as fixture
from backup import Backup, restore
from model import decode, encode
from server import MAX_BODY, Store


@contextmanager
def proxy(case):
    exe = Path(os.environ["P92_NGINX"]).resolve(strict=True)
    root = case.dir / "nginx"
    root.mkdir()
    (root / "logs").mkdir()
    (root / "temp").mkdir()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    deploy = Path("deploy")
    limits = (deploy / "blitzwatch-limits.conf").read_text(encoding="utf-8")
    route = (deploy / "watch-api-write.nginx").read_text(encoding="utf-8")
    route = route.replace("127.0.0.1:8765", f"127.0.0.1:{case.server.server_port}")
    if os.name == "nt":
        route = route.replace("/dev/null", "logs/errors.log")
    conf = f"""daemon off;
events {{}}
http {{
    {limits}
    server {{
        listen 127.0.0.1:{port};
        server_name watch;
        {route}
    }}
}}
"""
    (root / "local.conf").write_text(conf, encoding="utf-8")
    cmd = [str(exe), "-p", root.as_posix() + "/", "-c", "local.conf"]
    subprocess.run(cmd + ["-t"], cwd=root, check=True)
    process = subprocess.Popen(cmd, cwd=root)
    try:
        for _ in range(100):
            if process.poll() is not None:
                raise RuntimeError("临时入口启动失败")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=1):
                    break
            except OSError:
                time.sleep(.05)
        else:
            raise TimeoutError("临时入口未就绪")
        yield port
    finally:
        if process.poll() is None:
            subprocess.run(cmd + ["-s", "quit"], cwd=root, check=True)
            process.wait(timeout=10)


class FirstSync(unittest.TestCase):
    def setUp(self):
        self.case = fixture.Suite()
        self.addCleanup(self.case.doCleanups)
        self.case.setUp()
        self.case.cfg.prefix = ""
        self.case.data["prefix"] = ""
        self.case.cfg.source = self.case.dir / "access.json"
        self.grant(False)

    def grant(self, editable):
        case = self.case
        case.data["bindings"][0]["canEdit"] = editable
        case.cfg.source.write_bytes(encode(case.data))

    def request(self, port, path, expected=200, body=None, method=None, user="phone", **extra):
        headers = {"Content-Type": "application/json", **extra}
        if user:
            headers["Authorization"] = user
        conn = HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            conn.request(method or ("GET" if body is None else "POST"),
                         "/watch-api/v1/libraries/demo/" + path,
                         encode(body) if isinstance(body, dict) else body, headers)
            response = conn.getresponse()
            raw = response.read()
            self.assertEqual(response.status, expected, path)
            if expected == 200:
                self.assertEqual(response.getheader("Cache-Control"), "no-store")
                return decode(raw)
        finally:
            conn.close()

    def replay(self, port):
        case = self.case
        # 两个不同的模拟会话映射到同一账号 10。
        def send(path, *args, **kwargs):
            return self.request(port, path, *args, user="car-session", **kwargs)

        operation = case.create("CAB")
        self.assertFalse(send("access")["canEdit"])
        self.assertEqual(send("snapshot")["playlists"], [])
        send("operations", 403, operation)
        self.assertEqual(send("snapshot")["cursor"], 0)
        self.grant(True)
        self.assertTrue(send("access")["canEdit"])
        send("operations", 400, operation, **{"Content-Type": "text/plain"})
        receipt = send("operations", 200, operation)
        self.assertEqual(send("operations", 200, operation), receipt)
        snap = send("snapshot")
        self.assertEqual(snap["cursor"], 1)
        self.assertEqual(len(snap["playlists"]), 1)
        self.assertEqual([m["videoId"] for m in snap["playlists"][0]["members"]], list("CAB"))
        self.assertTrue(Backup(case.cfg, case.store).tick(True))
        out = case.dir / "restored"
        restore(case.cfg, case.cfg.root.glob("*/*/latest.json"), out, case.clock)
        case.server.store = Store(out, case.cfg.site, case.cfg.scopes, case.clock)
        try:
            copy = send("snapshot")
            self.assertNotEqual(copy["generation"], snap["generation"])
            self.assertEqual(copy, dict(snap, generation=copy["generation"]))
        finally:
            case.server.store = case.store
        self.assertEqual(self.request(port, "snapshot"), snap)
        self.request(port, "operations", body=case.append("D"))
        changes = send(f"changes?after=1&limit=10&generation={case.gen}")
        self.assertEqual(len(changes["changes"]), 1)
        self.assertEqual([m["videoId"] for m in send("snapshot")["playlists"][0]["members"]], list("CABD"))
        self.grant(False)
        send("operations", 403, case.append("E", 4, 2))
        self.assertEqual(send("snapshot")["cursor"], 2)

    def test_direct(self):
        self.replay(self.case.server.server_port)

    @unittest.skipUnless(os.getenv("P92_NGINX"), "未指定隔离 Nginx")
    def test_route(self):
        with proxy(self.case) as port:
            self.request(port, "access", 401, user=None)
            self.request(port, "operations", 401, body=b"{}", user=None)
            self.request(port, "snapshot", 403, body=b"{}")
            self.request(port, "operations", 403, method="PUT")
            self.request(port, "operations?test", 403, body=b"{}")
            self.request(port, "operations", 400, body=b"{}", **{"Content-Encoding": "gzip"})
            self.request(port, "operations", 413, body=b"", **{"Content-Length": str(MAX_BODY + 1)})
            self.replay(port)


if __name__ == "__main__":
    unittest.main()
