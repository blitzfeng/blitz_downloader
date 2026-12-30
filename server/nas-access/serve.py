"""仅绑定本机回环。TLS 在同机反向代理终止。"""
import asyncio
import json
import os
import sys
from pathlib import Path

from aiohttp import ClientSession, ClientTimeout, DummyCookieJar, web

from agent import Agent, EasyTier
from control import Control
from gateway import Gateway


async def application(cfg):
    if cfg["role"] == "home" and not all([cfg["read"]["username"],cfg["read"]["password"],*cfg["dav"]]):
        raise ValueError("请配置家庭只读账号和专用备份账号")
    http = ClientSession(cookie_jar=DummyCookieJar(),auto_decompress=False,
                         headers={"Accept-Encoding":"identity"},
                         timeout=ClientTimeout(total=None,sock_connect=6,sock_read=60))
    if cfg["role"] == "vps":
        service = Control(cfg,http)
        app = service.app()
    elif cfg["role"] == "home":
        native = EasyTier(cfg["cli"], cfg["rpcPort"], cfg.get("rpcHost", "127.0.0.1")) if cfg.get("cli") else None
        service = Agent(cfg,http,native)
        app = Gateway(service).app()
    else:
        raise ValueError("未知服务类型")

    async def lifetime(_):
        task = asyncio.create_task(service.run()) if isinstance(service, Agent) else None
        try:
            yield
        finally:
            if task:
                task.cancel()
                await asyncio.gather(task,return_exceptions=True)
            service.db.close()
            await http.close()
    app.cleanup_ctx.append(lifetime)
    return app


if __name__ == "__main__":
    os.umask(0o077)
    path=Path(sys.argv[1])
    if path.stat().st_mode & 0o077:
        sys.exit("请将配置文件权限设为 0600")
    settings=json.loads(path.read_text())
    web.run_app(application(settings),host="127.0.0.1",port=settings["port"],access_log=None,
                handler_cancellation=True)
