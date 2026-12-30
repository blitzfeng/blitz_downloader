"""仅用于独立 5246 家庭网关。先加载 TLS 和配置，再切换到专用目录和低权限 UID。"""
import ipaddress
import json
import os
from pathlib import Path
import ssl
import sys

ROOT = "/jffs/nas-account"
UID = 65499


def restrict():
    if os.getcwd() != ROOT or os.getuid() != 0:
        raise RuntimeError("请通过家庭网关启动脚本运行")
    os.umask(0o077)
    path = Path("home.json")
    if path.stat().st_mode & 0o077:
        raise RuntimeError("配置权限不正确")
    cfg = json.loads(path.read_text())
    network = ipaddress.IPv4Network(cfg["lan"])
    if (cfg["role"] != "home" or not network.is_private or network.prefixlen < 24
            or ipaddress.IPv4Address(cfg["bind"]) not in network or cfg["port"] != 5246):
        raise RuntimeError("家庭端监听配置无效")
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain("/jffs/nas-tls/live/fullchain.pem", "/jffs/nas-tls/live/privkey.pem")
    os.chroot(ROOT)
    os.chdir("/")
    os.setgroups([])
    os.setgid(UID)
    os.setuid(UID)
    sys.path[:] = ["/app", "/deps-aarch64", "/python/lib/python3.12", "/python/lib/python3.12/lib-dynload"]
    for module in list(sys.modules.values()):
        paths = getattr(module, "__path__", None)
        if isinstance(paths, list):
            paths[:] = [p.removeprefix(ROOT) for p in paths]
    return cfg, tls, network


if __name__ == "__main__":
    cfg, tls, network = restrict()
    from aiohttp import web
    from serve import application
    from protocol import reply

    @web.middleware
    async def local_only(req, handler):
        if not req.remote or ipaddress.ip_address(req.remote) not in network:
            raise web.HTTPForbidden()
        return await handler(req)

    async def probe(req):
        return reply(code=200, data={"gateway": 1})

    async def start():
        app = await application(cfg)
        app.middlewares.insert(0, local_only)
        app.router.add_get("/api/public/settings", probe)
        return app

    web.run_app(start(), host=cfg["bind"], port=5246, ssl_context=tls,
                access_log=None, print=None, handler_cancellation=True)
