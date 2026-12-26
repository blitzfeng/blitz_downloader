"""仅监听回环地址的列表 HTTP v1 服务。"""
import argparse
import http.client as http
import os
import re
import sqlite3
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from model import Error, check, decode, encode, key, number
from store import Store

MAX_BODY = 4 * 1024 * 1024


def route_prefix(path):
    return re.fullmatch(r"(/[A-Za-z0-9_-]+)*", path)


class Config:
    def __init__(self, data):
        check(isinstance(data, dict) and data.keys() == {"port", "prefix", "upstream", "bindings", "database", "backup"})
        self.port, self.prefix = data["port"], data["prefix"]
        check(number(self.port, 1) and self.port <= 65535 and route_prefix(self.prefix))
        self.site = data["upstream"]
        u = self.upstream = urlsplit(self.site)
        check(u.hostname and not u.username and "@" not in u.netloc and not u.query and not u.fragment
              and route_prefix(u.path) and u.geturl() == self.site and u.port != 0
              and (u.scheme == "https" or (u.scheme == "http" and u.hostname in ("127.0.0.1", "::1"))))
        self.path, self.root = Path(data["database"]), Path(data["backup"])
        check(self.path.is_absolute() and self.root.is_absolute() and self.root.name
              and not self.path.resolve().is_relative_to(self.root.resolve()))
        check(isinstance(data["bindings"], list))
        self.source = None
        self.grants = self.bindings(data["bindings"])
        self.scopes = {scope for scope, _ in self.grants.values()}
        check(self.scopes)
        self.timeout = 3

    @staticmethod
    def bindings(rows):
        grants = {}
        for grant in rows:
            check(isinstance(grant, dict) and grant.keys() == {"account", "libraryId", "spaceId", "canEdit"})
            account, lib, space, edit = (grant[k] for k in ("account", "libraryId", "spaceId", "canEdit"))
            check(number(account, 1) and key(lib) and key(space) and type(edit) is bool)
            check((account, lib) not in grants)
            grants[account, lib] = (lib + "/" + space, edit)
        return grants

    def authorize(self, account, lib):
        grants = self.grants
        if self.source:
            # 只热更新授权。配置替换期间无法证明授权就拒绝，禁止使用缓存的旧权限。
            try:
                current = decode(self.source.read_bytes())
                check(isinstance(current, dict) and current.get("upstream") == self.site
                      and current.get("prefix") == self.prefix and isinstance(current.get("bindings"), list))
                grants = self.bindings(current["bindings"])
            except (OSError, Error):
                raise Error(503, "unavailable") from None
        grant = grants.get((account, lib))
        check(grant, 403, "forbidden")
        check(grant[0] in self.scopes, 503, "unavailable")
        return grant


def identify(config, auth):
    check(len(auth) == 1 and re.fullmatch("[ -~]{1,4096}", auth[0]) and auth[0].strip(), 401, "login_required")
    u = config.upstream
    client = http.HTTPSConnection if u.scheme == "https" else http.HTTPConnection
    conn = client(u.hostname, u.port, timeout=config.timeout)
    try:
        conn.request("GET", u.path + "/api/me", headers={"Authorization": auth[0]})
        response = conn.getresponse()
        if response.status in (401, 403):
            raise Error(401, "login_required")
        check(response.status == 200)
        raw = response.read(65537)
        check(len(raw) <= 65536 and response.length in (None, 0))
        obj = decode(raw)
        check(isinstance(obj, dict) and number(obj.get("code")))
        if obj["code"] in (401, 403):
            raise Error(401, "login_required")
        me = obj.get("data")
        check(obj["code"] == 200 and isinstance(me, dict) and number(me.get("id"), 1)
              and number(me.get("role")) and type(me.get("disabled")) is bool)
        check(not me["disabled"] and me["role"] == 0, 401, "login_required")
        return me["id"]
    except (Error, OSError, http.HTTPException, ValueError) as err:
        if isinstance(err, Error) and err.status == 401:
            raise
        raise Error(503, "identity_unavailable") from None
    finally:
        conn.close()


def params(q):
    items = [item.split("=") for item in q.split("&")]
    check(len(items) == 3 and all(len(item) == 2 for item in items))
    query = dict(items)
    check(query.keys() == {"generation", "after", "limit"} and key(query["generation"]))
    for field in ("after", "limit"):
        check(re.fullmatch("[0-9]{1,19}", query[field]))
        query[field] = int(query[field])
    check(1 <= query["limit"] <= 100)
    return query


class Handler(BaseHTTPRequestHandler):
    timeout = 5

    def log_message(self, *args):
        pass

    def send_error(self, code, *args, **kwargs):
        self.reply(400, {"code": "invalid_request"})

    def reply(self, status, obj):
        raw = encode(obj)
        self.send_response_only(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def dispatch(self):
        cfg = self.server.config
        path, sep, query = self.path.partition("?")
        match = re.fullmatch(re.escape(cfg.prefix) + r"/watch-api/v1/libraries/([A-Za-z0-9_-]{1,80})/"
                             "(access|snapshot|changes|operations)", path)
        check(match and "Transfer-Encoding" not in self.headers and "Content-Encoding" not in self.headers
              and not self.headers.defects and not self.requestline.split()[1].startswith("//"))
        lib, route = match.groups()
        writing = route == "operations"
        check(writing == (self.command == "POST") and bool(sep) == (route == "changes"))
        args = params(query) if sep else {}
        sizes = self.headers.get_all("Content-Length", [] if writing else ["0"])
        check(len(sizes) == 1 and re.fullmatch("[0-9]{1,16}", sizes[0]))
        size = int(sizes[0])
        check(size <= MAX_BODY, 413, "too_large")
        check(bool(size) == writing)
        account = identify(cfg, self.headers.get_all("Authorization", []))
        scope, edit = cfg.authorize(account, lib)
        check(not writing or edit, 403, "forbidden")
        if writing:
            check(len(self.headers.get_all("Content-Type", [])) == 1
                  and self.headers.get_content_type() == "application/json")
            raw = self.rfile.read(size)
            check(len(raw) == size)
            args = decode(raw)
        with self.server.store.transaction(scope) as tx:
            return tx.write(args) if writing else tx.read(route, edit, args)

    def do_GET(self):
        try:
            obj = self.dispatch()
        except Error as err:
            self.reply(err.status, {"code": err.code})
        except Exception:
            self.reply(503, {"code": "unavailable"})
        else:
            self.reply(200, obj)

    do_POST = do_GET


class Server(ThreadingHTTPServer):
    request_queue_size = 32
    daemon_threads = False

    def __init__(self, config, store, port=None):
        self.config, self.store = config, store
        super().__init__(("127.0.0.1", config.port if port is None else port), Handler)

    def handle_error(self, *args):
        pass  # 客户端断开时也不记录请求信息


def main():
    from backup import Backup, initialize, restore
    parser = argparse.ArgumentParser()
    parser.add_argument("config", type=Path)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("init")
    sub.add_parser("serve")
    sub.add_parser("export")
    recovery = sub.add_parser("restore")
    recovery.add_argument("snapshots", nargs="+", type=Path)
    recovery.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    cfg = Config(decode(args.config.read_bytes()))
    cfg.source = args.config
    if args.command == "init":
        initialize(cfg)
        return
    if args.command == "restore":
        restore(cfg, args.snapshots, args.output)
        return
    store = Store(cfg.path, cfg.site, cfg.scopes, readonly=args.command == "export")
    backup = Backup(cfg, store)
    if args.command == "export":
        backup.manual()
        return
    with Server(cfg, store) as server:
        threading.Thread(target=backup.run, daemon=True).start()
        server.serve_forever()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (Error, OSError, sqlite3.Error, ValueError, TypeError, AttributeError, KeyError):
        raise SystemExit("操作失败，请核对配置、数据库版本及备份。") from None
