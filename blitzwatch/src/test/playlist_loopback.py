"""从仓库根运行，仅在合成 P7.1 实例前提供临时测试 TLS 和时钟控制。"""
import base64
import os
from pathlib import Path
import ssl
import subprocess
import sys

root = Path.cwd()
sys.path.insert(0, str(root / "server/blitzwatch-server"))
os.chdir(sys.path[0])
from test_server import Suite, Server, Store, DAY, fresh
from server import Handler
from model import Error
from backup import Backup, restore

case = Suite()
case.setUp()
try:
    key, cert = case.dir / "key", case.dir / "cert"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=localhost",
                    "-addext", "subjectAltName=DNS:localhost"], check=True, stderr=subprocess.DEVNULL)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)

    class TestHandler(Handler):
        protocol_version = "HTTP/1.1"

        def dispatch(self):
            if self.path in ("/offline", "/online"):
                self.server.offline = self.path == "/offline"
                return {"offline": self.server.offline}
            if getattr(self.server, "offline", False):
                raise Error(503, "unavailable")
            if self.path == "/checkpoint":
                if not Backup(case.cfg, self.server.store).tick(True):
                    raise Error(503, "unavailable")
                return {"saved": True}
            if self.path in ("/rebind", "/original"):
                space = "other" if self.path == "/rebind" else "family"
                case.cfg.grants[10, "demo"] = ("demo/" + space, True)
                return {"space": space}
            if self.path == "/advance":
                case.now += DAY
                return {"now": case.now}
            if self.path in ("/restore", "/rollback"):
                if self.path == "/restore" and not Backup(case.cfg, self.server.store).tick(True):
                    raise Error(503, "unavailable")
                out = case.dir / fresh()
                restore(case.cfg, case.cfg.root.glob("*/*/latest.json"), out, case.clock)
                self.server.store = Store(out, case.cfg.site, case.cfg.scopes, case.clock)
                return {"restored": True}
            return super().dispatch()

        def reply(self, status, obj):
            print(self.command, self.path.split("?")[0].split("/")[-1], status, flush=True)
            return super().reply(status, obj)

    with Server(case.cfg, case.store, 0) as server:
        server.RequestHandlerClass = TestHandler
        server.socket = context.wrap_socket(server.socket, server_side=True)
        der = ssl.PEM_cert_to_DER_cert(cert.read_text())
        (root / "build/p72-endpoint").write_text(f"{server.server_port} {base64.b64encode(der).decode()}\n")
        server.serve_forever()
finally:
    case.doCleanups()
