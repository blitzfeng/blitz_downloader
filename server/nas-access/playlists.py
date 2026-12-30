"""家庭短视频列表。只在家庭网关显式绑定的单个库中复用播放列表事务。"""
import asyncio
import logging
import re
from pathlib import Path

from aiohttp import web
from protocol import HOME, Denied, check, digest, endpoint, now, proof

from playlist_db import backup, model, settings, store

MAX_BODY = 4 * 1024 * 1024
ROUTE = re.compile(r"/watch-api/v1/libraries/([A-Za-z0-9_-]{1,80})/(access|snapshot|changes|operations)")


def page(query):
    pairs = query.split("&")
    check(len(pairs) == 3 and all(p.count("=") == 1 for p in pairs), 400, "invalid_request")
    args = dict(p.split("=") for p in pairs)
    check(args.keys() == {"generation", "after", "limit"} and model.key(args["generation"]),
          400, "invalid_request")
    for k in ("after", "limit"):
        check(re.fullmatch("[0-9]{1,19}", args[k]), 400, "invalid_request")
        args[k] = int(args[k])
    check(1 <= args["limit"] <= 100, 400, "invalid_request")
    return args


class Playlists:
    def __init__(self, cfg):
        conf = cfg["playlists"]
        self.library = conf["libraryId"]
        self.accounts = conf["accounts"]
        check("BlitzDownloader" in cfg["sources"] and isinstance(self.accounts, dict)
              and self.accounts and all(re.fullmatch("[1-9][0-9]*", uid) and type(edit) is bool
                                        for uid, edit in self.accounts.items()))
        self.cfg = settings(endpoint(cfg["site"]), self.library, Path(conf["directory"]))
        self.scope, = self.cfg.scopes
        check(self.cfg.root.is_dir())
        self.store = store.Store(self.cfg.path, self.cfg.site, self.cfg.scopes)
        self.backup = backup.Backup(self.cfg, self.store)
        self.lock = asyncio.Lock()

    async def lifetime(self, _):
        stop = asyncio.Event()

        async def export():
            while not stop.is_set():
                try:
                    if not await asyncio.to_thread(self.backup.tick):
                        logging.warning("家庭播放列表快照待重试")
                except Exception:
                    logging.warning("家庭播放列表备份暂不可用")
                try:
                    await asyncio.wait_for(stop.wait(), 10)
                except asyncio.TimeoutError:
                    pass

        task = asyncio.create_task(export())
        try:
            yield
        finally:
            stop.set()
            await task

    def dispatch(self, route, edit, query, body):
        try:
            args = model.decode(body) if body else query
            with self.store.transaction(self.scope) as tx:
                data = tx.write(args) if body else tx.read(route, edit, args)
                return model.encode(data)
        except model.Error as err:
            raise Denied(err.status, err.code) from None

    async def handle(self, gateway, entry, req, auth):
        agent = gateway.agent
        grant, expires = entry
        row = grant.row
        path, sep, query = req.raw_path.partition("?")
        match = ROUTE.fullmatch(path[len(HOME):])
        check(row["app"] == "watch" and match and match[1] == self.library)
        edit = self.accounts.get(str(row["uid"]))
        check(edit is not None)
        route = match[2]
        writing = route == "operations"
        check(req.method == ("POST" if writing else "GET") and bool(sep) == (route == "changes")
              and "Content-Encoding" not in req.headers and "Transfer-Encoding" not in req.headers,
              400, "invalid_request")
        args = page(query) if sep else {}
        body = b""
        if writing:
            check(edit)
            check(req.content_type == "application/json" and req.content_length, 400, "invalid_request")
            check(req.content_length <= MAX_BODY, 413, "too_large")
            # 仅此路由允许超过家庭元数据接口的 64 KiB 上限。
            body = await asyncio.wait_for(req.content.readexactly(req.content_length), 30)
        else:
            check(not req.content_length, 400, "invalid_request")
        proof(agent.db, req, row["pub"], auth, body)
        async with self.lock:
            check(expires > now() and gateway.sessions.get(digest(auth.encode())) is entry,
                  401, "session_expired")
            check(grant is agent.current(row["id"]))
            result = await asyncio.to_thread(self.dispatch, route, edit, args, body)
            check(expires > now() and gateway.sessions.get(digest(auth.encode())) is entry,
                  401, "session_expired")
            check(grant is agent.current(row["id"]))
        return web.Response(body=result, content_type="application/json", headers={"Cache-Control": "no-store"})
