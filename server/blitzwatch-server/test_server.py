"""只用合成身份、回环 HTTP 和独立临时目录。"""
import contextlib
import io
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from model import DAY, TTL, Error, decode, encode, fresh
from server import Config, Server, Store, MAX_BODY


class Identity(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        auth = self.headers["Authorization"]
        self.server.seen.append(self.path)
        if auth == "slow":
            time.sleep(.3)
            return
        if auth == "redirect":
            self.send_response(302)
            self.send_header("Location", "/leak")
            self.end_headers()
            return
        me = dict(id={"car": 11, "reader": 12, "other": 13, "stranger": 99,
                      "zero": 0, "boolean": True}.get(auth, 10),
                  role=int(auth == "admin"), disabled=auth == "disabled", permission=0)
        if auth == "missing":
            del me["disabled"]
        data = dict(code={"expired": 401, "bad": 500}.get(auth, 200), data=me, message="PRIVATE")
        self.send_response(401 if auth == "revoked" else 200)
        self.end_headers()
        self.wfile.write(b'{"id":1,"id":2}' if auth == "duplicate" else encode(data))


def start(case, server):
    t = threading.Thread(target=server.serve_forever, args=(.01,), daemon=True)
    t.start()
    case.addCleanup(server.server_close)
    case.addCleanup(server.shutdown)
    return server


def members(ids, relation, start=0):
    return [dict(videoId=v, relation=relation, ordinal=i) for i, v in enumerate(ids, start)]


class Suite(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.now = 1800000000000
        self.up = start(self, ThreadingHTTPServer(("127.0.0.1", 0), Identity))
        self.up.seen = []
        self.data = decode(Path("config.example.json").read_bytes())
        self.data.update(database=str(self.dir/"db"), backup=str(self.dir/"mount"),
                         upstream=f"http://127.0.0.1:{self.up.server_port}/site")
        self.data["bindings"].extend([
            dict(account=10, libraryId="lib", spaceId="family", canEdit=True),
            dict(account=13, libraryId="demo", spaceId="other", canEdit=True)])
        self.cfg = Config(self.data)
        self.cfg.root.mkdir()
        self.clock = lambda: self.now
        self.store = Store.create(self.cfg.path, self.cfg.site, self.cfg.scopes, self.clock)
        self.server = start(self, Server(self.cfg, self.store, 0))
        self.gen = self.call("access")["generation"]
        self.pid, self.rel = fresh(), fresh()

    def call(self, path, body=None, status=200, who="phone", lib="demo", drop=False):
        c = HTTPConnection("127.0.0.1", self.server.server_port, timeout=10)
        headers = {"Content-Type": "application/json"}
        if who:
            headers["Authorization"] = who
        if body == b"oversize":
            headers["Content-Length"] = str(MAX_BODY+1)
            body = b""
        try:
            c.request("GET" if body is None else "POST",
                      "/files/watch-api/v1/libraries/" + lib + "/" + path,
                      encode(body) if isinstance(body, dict) else body, headers)
            if drop:
                return
            r = c.getresponse()
            raw = r.read()
            self.assertNotIn(b"PRIVATE", raw)
            obj = decode(raw)
            self.assertEqual(r.status, status, obj.get("code"))
            return obj
        finally:
            c.close()

    def op(self, kind, base=1, args=None, **kw):
        body = dict(generation=self.gen, format=1, operationId=fresh(), playlistId=self.pid,
                    baseVersion=base, kind=kind, arguments=args or [])
        body.update(kw)
        return body

    def create(self, ids="ABC", name="表"):
        return self.op("create", None, members(ids, self.rel), operationId=self.rel, name=name, manual=1)

    def post(self, body, status=200, **kw):
        return self.call("operations", body, status, **kw)

    def snap(self, **kw):
        return self.call("snapshot", **kw)["playlists"]

    def ids(self):
        return [m["videoId"] for m in self.snap()[0]["members"]]

    def page(self, n, limit=1, gen=None, **kw):
        return self.call(f"changes?after={n}&limit={limit}&generation={gen or self.gen}", **kw)

    def test_config(self):
        for patch in (dict(upstream="http://example.invalid"), dict(upstream="https://a@b"),
                      dict(prefix="/../a"), dict(port=True), dict(bindings=self.data["bindings"]*2),
                      dict(database=str(self.cfg.root/"db"))):
            self.assertRaises(Error, Config, dict(self.data, **patch))
        self.assertRaises(Error, Store, self.cfg.path, "other", self.cfg.scopes)
        with contextlib.closing(sqlite3.connect(self.cfg.path)) as db:
            db.execute("PRAGMA user_version=3")
        self.assertRaises(Error, Store, self.cfg.path, self.cfg.site, self.cfg.scopes)

    def test_identity(self):
        self.cfg.timeout = .1
        logs = io.StringIO()
        with contextlib.redirect_stderr(logs), contextlib.redirect_stdout(logs):
            for who in (None, "expired", "revoked", "disabled", "admin"):
                self.call("access", who=who, status=401)
            for who in ("zero", "boolean", "missing", "duplicate", "bad", "redirect", "slow"):
                self.call("access", who=who, status=503)
        self.assertEqual(set(self.up.seen), {"/site/api/me"})
        self.assertEqual(logs.getvalue(), "")
        self.assertNotIn(b"PRIVATE", self.cfg.path.read_bytes())

    def test_validation(self):
        for k in ("autoOffline", "deviceId", "history", "position", "url", "token", "upstream"):
            self.post(dict(self.create(), **{k: "PRIVATE"}), 400)
        for body in (b"{", b'{"a":1,"a":2}', b'[]', b'NaN', dict(self.create(), name=" "),
                     dict(self.create(), arguments=[dict(members("A", self.rel)[0], url="PRIVATE")]),
                     dict(self.create(), manual=False), self.create(["https://PRIVATE"])):
            self.post(body, 400)
        self.post(b"oversize", 413)
        self.call("access?host=PRIVATE", status=400)
        self.call("access", status=400, lib="../demo")
        self.page(0, 101, status=400)
        self.assertEqual(self.snap(), [])
        self.assertNotIn(b"PRIVATE", self.cfg.path.read_bytes())

    def test_auth(self):
        op = self.create()
        receipt = self.post(op, who="car")
        self.assertEqual(self.snap(), self.snap(who="reader"))
        self.post(op, 403, who="reader")
        self.call("snapshot", who="stranger", status=403)
        self.post(op, 403, lib="lib", who="car")
        self.assertEqual(self.snap(who="other"), [])
        for kw in (dict(lib="lib"), dict(who="other")):
            self.post(op, 409, **kw)
            self.page(0, status=409, **kw)
            g = self.call("access", **kw)["generation"]
            self.post(dict(op, generation=g, name="独立"), **kw)
            self.assertEqual(self.snap(**kw)[0]["name"], "独立")
        self.assertEqual(self.post(op), receipt)
        self.cfg.source = self.dir/"grants.json"
        self.data["bindings"][1]["spaceId"] = "other"
        self.cfg.source.write_bytes(encode(self.data))
        self.post(op, 409, who="car")
        self.cfg.source.write_bytes(b"{")
        self.post(op, 503, who="car")
        del self.data["bindings"][1]
        self.cfg.source.write_bytes(encode(self.data))
        self.post(op, 403, who="car")
        self.call("access", status=403, who="car")

    def append(self, ids="D", n=3, base=1):
        oid = fresh()
        return self.op("append", base, members(ids, oid, n), operationId=oid)

    def remove_a(self, kind="edit"):
        return self.op(kind, args=[dict(videoId="A", relation=self.rel, ordinal=None),
                                   *members("BC", self.rel)])

    def test_chain(self):
        op = self.create(["001", "1", "未知"])
        rename = self.op("rename", None, name=" 新表 ")
        receipt = self.post(op)
        self.post(rename, 400)
        rename["baseVersion"] = receipt["version"]
        self.post(rename)
        self.post(self.op("order", 2, manual=0))
        self.post(self.append(base=3))
        self.assertEqual(self.ids(), ["001", "1", "未知", "D"])
        self.post(self.op("edit", 4, members(["1", "001"], self.rel)))
        clean = self.op("clean", 5, [dict(videoId="1", relation=self.rel, ordinal=None),
                                     *members(["001", "未知"], self.rel),
                                     dict(self.snap()[0]["members"][-1], ordinal=2)])
        self.post(clean)
        self.assertEqual(self.ids(), ["001", "未知", "D"])
        undo = self.op("undo", 6)
        undo["arguments"] = members("1", undo["operationId"]) + [
            dict(m, ordinal=i+1) for i, m in enumerate(self.snap()[0]["members"])]
        self.post(undo)
        self.assertEqual(self.post(dict(clean, operationId=fresh()))["outcome"], "unchanged")
        self.post(dict(clean, operationId=fresh(), baseVersion=7), 400)
        self.post(self.op("delete", 7))
        self.post(self.op("restore", 8, name="新表"))
        self.assertEqual(self.ids(), ["1", "001", "未知", "D"])
        self.assertEqual(self.snap()[0]["members"][0]["relation"], undo["operationId"])
        self.assertEqual(self.snap()[0]["version"], 9)
        self.assertEqual(self.snap()[0]["manual"], 0)

    def test_capacity(self):
        ids = [str(i).zfill(6) for i in range(10000)]
        self.post(self.create(ids))
        self.post(self.op("edit", args=members(ids[::-1], self.rel)))
        self.assertEqual(self.ids(), ids[::-1])

    def test_atomic(self):
        op = self.create()
        with contextlib.closing(sqlite3.connect(self.cfg.path)) as db:
            db.execute("CREATE TRIGGER fault BEFORE INSERT ON receipts BEGIN SELECT RAISE(ABORT,'PRIVATE'); END")
            self.post(op, 503)
            self.assertEqual(self.snap(), [])
            self.assertEqual(self.call("access")["head"], 0)
            db.execute("DROP TRIGGER fault")
        self.post(op, drop=True)
        for _ in range(100):
            if self.call("access")["head"]:
                break
            time.sleep(.01)
        self.assertEqual(self.call("access")["head"], 1)
        self.server.shutdown()
        self.server.server_close()
        self.store = Store(self.cfg.path, self.cfg.site, self.cfg.scopes, self.clock)
        self.server = start(self, Server(self.cfg, self.store, 0))
        self.assertEqual(self.post(op)["version"], 1)
        add = self.append()
        with ThreadPoolExecutor(8) as pool:
            results = list(pool.map(self.post, [add]*8))
        self.assertEqual(results, [results[0]]*8)
        self.assertEqual(self.call("access")["head"], 2)
        self.assertEqual(self.post(dict(op, name="改"), 409)["code"], "operation_mismatch")
        self.post(self.op("delete", 3), 409)
        self.post(self.op("delete", None), 400)
        self.post(self.op("edit", args=members("A", self.rel, 1)), 400)
        self.post(self.op("edit", args=members("AA", self.rel)), 400)
        self.post(dict(op, operationId=fresh()), 409)
        self.post(dict(op, operationId=fresh(), playlistId=fresh(), arguments=[]), 409)
        self.assertEqual(self.ids(), list("ABCD"))

    def pair(self, a, b, reverse, name):
        self.post(self.create(name=name))
        first, last = (b, a) if reverse else (a, b)
        self.post(first)
        result = self.post(last, who="car")
        self.assertEqual(self.post(last), result)
        return result, {p["playlistId"]: p for p in self.snap(who="car")}

    def test_merge(self):
        for reverse in (False, True):
            for case, expected in enumerate(("BCD", "ABCD", "ABCD", "CBAD")):
                self.pid, self.rel = fresh(), fresh()
                name = str((reverse, case))
                left = [self.remove_a(), self.append(), self.op("rename", name=name+"改"),
                        self.op("edit", args=members("CBA", self.rel))][case]
                receipt, lists = self.pair(left, self.append(), reverse, name)
                self.assertNotIn("conflictId", receipt)
                state = lists[self.pid]
                self.assertEqual([m["videoId"] for m in state["members"]], list(expected))
                if case == 2:
                    self.assertEqual(state["name"], name+"改")

    def test_conflicts(self):
        for reverse in (True, False):
            for case in range(4):
                self.pid, self.rel = fresh(), fresh()
                name = str((reverse, case))
                a, b = [(self.op("rename", name=name+"甲"), self.op("rename", name=name+"乙")),
                        (self.op("edit", args=members("CBA", self.rel)),
                         self.op("edit", args=members("BAC", self.rel))),
                        (self.op("order", manual=2), self.op("order", manual=3)),
                        (self.op("delete"), self.append())][case]
                before = self.call("access")["head"]
                ack, lists = self.pair(a, b, reverse, name)
                orig, copy = lists[self.pid], lists[ack["conflictId"]]
                self.assertEqual(copy["conflictOf"], self.pid)
                self.assertEqual(len(lists), len({p["name"] for p in lists.values()}))
                self.assertEqual(len(lists), 2*(case+1+4*int(not reverse)))
                self.assertEqual(self.page(before, 10)["changes"][-1]["playlist"], copy)
                if case == 0:
                    self.assertTrue(copy["name"].startswith(name+("甲" if reverse else "乙")))
                if case == 1:
                    self.assertEqual({"".join(m["videoId"] for m in p["members"])
                                      for p in (orig, copy)}, {"CBA", "BAC"})
                if case == 2:
                    self.assertEqual({orig["manual"], copy["manual"]}, {2, 3})
                if case == 3:
                    self.assertEqual(orig["deletedAt"], self.now)
                    self.assertIsNone(copy["deletedAt"])
                    self.assertEqual(len(orig["members"]), 3)
                    self.assertEqual(len(copy["members"]), 4)
                    self.post(self.op("restore", orig["version"], name=name))
                    self.post(self.op("delete"), 409)
                    self.post(self.append(), 409)
                    self.post(a)
                    self.assertIsNone(next(p for p in self.snap() if p["playlistId"] == self.pid)["deletedAt"])

    def test_expiry(self):
        self.post(self.create())
        delete = self.op("delete")
        self.now += 40*DAY
        self.post(delete)
        when = self.now
        self.now += TTL-1
        self.post(delete)
        self.assertEqual(self.snap()[0]["deletedAt"], when)
        self.post(dict(self.create(""), playlistId=fresh(), operationId=fresh()))
        restore = self.op("restore", 2, name="表")
        self.assertEqual(self.post(restore, 409)["code"], "name_taken")
        restore["name"] = "恢复"
        self.post(restore)
        p = next(p for p in self.snap() if p["playlistId"] == self.pid)
        self.assertEqual(p["members"], members("ABC", self.rel))
        self.post(self.op("delete", 3))
        self.post(restore)
        self.post(dict(restore, operationId=fresh()), 409)
        self.assertEqual(self.call("access")["head"], 5)
        self.now += TTL
        self.post(self.op("restore", 4, name="恢复"), 410)
        self.assertEqual(self.page(5)["changes"][0]["purged"], self.pid)
        self.now += 1
        self.post(self.op("restore", 4, name="恢复"), 410)
        self.post(delete)
        self.assertEqual(len(self.snap()), 1)
        self.post(dict(self.create(""), operationId=fresh()), 409)

    def test_cursor(self):
        self.store.retention = 3
        self.post(self.create())
        with ThreadPoolExecutor(2) as pool:
            write = pool.submit(self.post, self.append())
            snapshot = self.call("snapshot")
            write.result()
        self.assertEqual(snapshot["cursor"], len(snapshot["playlists"][0]["members"])-2)
        self.post(self.op("rename", 2, name="改"), who="car")
        self.post(self.op("order", 3, manual=4))
        for who, cursor in (("phone", snapshot["cursor"]), ("car", 1)):
            while True:
                page = self.page(cursor, who=who)
                self.assertEqual(self.page(cursor, who=who), page)
                self.assertEqual(page["changes"][0]["sequence"], cursor+1)
                cursor = page["next"]
                if not page["hasMore"]:
                    break
            self.assertEqual(page["changes"][0]["playlist"], self.snap()[0])
            self.assertEqual(self.page(cursor), dict(generation=self.gen, changes=[], next=4, hasMore=False))
        for n in (0, 5):
            self.assertEqual(self.page(n, status=409)["code"], "resync_required")

    def test_backup(self):
        from backup import Backup
        from unittest.mock import patch
        b = Backup(self.cfg, self.store)
        root = self.cfg.root/"demo/family"
        latest = root/"latest.json"
        self.post(self.create())
        self.post(self.append())
        self.assertTrue(b.tick())
        self.assertFalse(latest.exists())
        self.now += 30000
        self.assertTrue(b.tick())
        first = latest.read_bytes()
        data = decode(first)["data"]
        self.assertEqual(data["head"], 2)
        self.assertEqual(data["playlists"], self.snap())
        self.assertEqual(len(list(root.glob("*.json"))), 2)
        for private in ("phone", "Authorization", "permission", "account", "PRIVATE", "http:",
                        "backup", "history", "autoOffline", "position", "settings"):
            self.assertNotIn(private.encode(), first)
        self.post(self.op("rename", 2, name="更新"))
        with patch("backup.os.replace", side_effect=PermissionError()):
            self.assertFalse(b.tick(True))
        self.assertEqual(latest.read_bytes(), first)
        self.assertTrue(self.call("access")["backup"]["failed"])
        self.assertEqual(self.snap()[0]["name"], "更新")
        self.assertTrue(b.tick())
        self.assertFalse(self.call("access")["backup"]["failed"])
        self.assertNotEqual(latest.read_bytes(), first)
        self.assertEqual(len(list(root.glob("*.json"))), 2)
        self.assertEqual(next(f for f in root.glob("2*.json")).read_bytes(), first)
        for _ in range(31):
            self.now += DAY
            self.assertTrue(b.tick())
        self.assertEqual(len(list(root.glob("2*.json"))), 30)
        self.cfg.root.rename(self.dir/"detached")
        self.assertFalse(b.tick(True))
        self.assertFalse(self.cfg.root.exists())
        self.assertEqual(self.ids(), list("ABCD"))

    def test_restore(self):
        from backup import Backup, restore
        from model import digest
        self.post(self.create())
        self.post(self.append())
        op = self.op("delete")
        receipt = self.post(op)
        snap = self.call("snapshot")
        self.assertEqual(len(snap["playlists"]), 2)
        self.assertTrue(Backup(self.cfg, self.store).tick(True))
        paths = sorted(self.cfg.root.glob("*/*/latest.json"))
        out = self.dir/"new"
        bad = self.dir/"bad"
        first = paths[0].read_bytes()
        for mutation in ("version", "hash", "scope", "relation", "private", "reference", "receipt", "missing"):
            wrap = decode(first)
            data = wrap["data"]
            if mutation == "version":
                data["format"] = 1
            if mutation == "scope":
                data["scope"] = "demo/other"
            if mutation == "relation":
                data["playlists"][0]["members"][0]["relation"] = fresh()
            if mutation == "private":
                data["playlists"][0]["token"] = "PRIVATE"
            if mutation == "reference":
                data["playlists"][0]["conflictOf"] = fresh()
            if mutation == "missing":
                data["receipts"] = []
            if mutation == "receipt":
                data["receipts"][0]["result"]["version"] = 500
            wrap["sha256"] = "" if mutation == "hash" else digest(data)
            bad.write_bytes(encode(wrap))
            self.assertRaises(Error, restore, self.cfg, [bad]+paths[1:], out, self.clock)
            self.assertFalse(out.exists())
        self.assertRaises(Error, restore, self.cfg, paths, self.cfg.path, self.clock)
        self.assertEqual(snap, self.call("snapshot"))
        self.assertEqual(first, paths[0].read_bytes())
        self.now += TTL-1
        restore(self.cfg, paths, out, self.clock)
        self.server.store = Store(out, self.cfg.site, self.cfg.scopes, self.clock)
        after = self.call("snapshot")
        self.assertNotEqual(after["generation"], self.gen)
        self.assertEqual(dict(snap, generation=after["generation"]), after)
        self.page(snap["cursor"], status=409)
        self.assertEqual(self.post(op, 409)["code"], "resync_required")
        self.post(self.op("restore", 3, name="恢复"), 409)
        self.gen = after["generation"]
        self.assertEqual(self.post(dict(op, generation=self.gen)), receipt)
        self.page(0, status=409)
        self.assertEqual(self.page(snap["cursor"])["changes"], [])
        self.now += 1
        self.assertEqual(self.page(snap["cursor"])["changes"][0]["purged"], self.pid)
        self.assertTrue(Backup(self.cfg, self.server.store).tick(True))
        archived = sorted(self.cfg.root.glob("*/*/2*.json"))
        for i, files in enumerate((paths, archived)):
            dest = self.dir/f"expired{i}"
            restore(self.cfg, files, dest, self.clock)
            self.server.store = Store(dest, self.cfg.site, self.cfg.scopes, self.clock)
            self.gen = self.call("access")["generation"]
            self.assertEqual([p["playlistId"] for p in self.snap()], [receipt["conflictId"]])
            self.post(self.op("restore", 3, name="恢复"), 410)

    def test_process(self):
        import socket
        config = self.dir/"test.json"
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        config.write_bytes(encode(dict(self.data, port=port, database=str(self.dir/"process"))))
        command = [sys.executable, "-B", "server.py", str(config)]
        subprocess.run(command+["init"], check=True)
        for run in range(2):
            with subprocess.Popen(command+["serve"]) as proc:
                try:
                    for attempt in range(100):
                        with contextlib.closing(HTTPConnection("127.0.0.1", port, timeout=3)) as c:
                            try:
                                c.request("GET", "/files/watch-api/v1/libraries/demo/access",
                                          headers={"Authorization": "car"})
                            except ConnectionRefusedError:
                                time.sleep(.02)
                                continue
                            access = decode(c.getresponse().read())
                            break
                    else:
                        self.fail("进程未启动")
                    self.assertEqual(access["head"], run)
                    if run == 0:
                        initial = access["generation"]
                        with contextlib.closing(HTTPConnection("127.0.0.1", port, timeout=3)) as c:
                            c.request("POST", "/files/watch-api/v1/libraries/demo/operations",
                                      encode(dict(self.create(), generation=initial)),
                                      {"Authorization": "car", "Content-Type": "application/json"})
                            self.assertEqual(c.getresponse().status, 200)
                    self.assertEqual(initial, access["generation"])
                finally:
                    proc.terminate()
            if run == 0:
                subprocess.run(command+["export"], check=True)
                snapshots = {p: p.read_bytes() for p in self.cfg.root.rglob("*.json")}
            else:
                self.assertEqual(snapshots, {p: p.read_bytes() for p in self.cfg.root.rglob("*.json")})
        out = self.dir/"restored.db"
        subprocess.run(command+["restore", "--output", out, *self.cfg.root.glob("*/*/latest.json")], check=True)
        with Store(out, self.cfg.site, self.cfg.scopes).transaction("demo/family") as tx:
            self.assertNotEqual(tx.gen, initial)
            self.assertEqual(tx.head, 1)

    def test_readd_and_move(self):
        self.post(self.create("ABCD"))
        edit = self.op("edit", args=[dict(videoId=v, relation=self.rel, ordinal=None) for v in "BC"]
                       + members("DA", self.rel))
        self.post(edit)
        self.assertEqual(self.ids(), list("DA"))
        self.post(self.append("B", 2, 2))
        self.post(dict(edit, operationId=fresh()))
        self.assertEqual(self.ids(), list("DAB"))
        self.post(self.op("edit", 3, [dict(videoId="D", relation=self.rel, ordinal=None),
                                      *members("A", self.rel),
                                      dict(self.snap()[0]["members"][2], ordinal=1)]))
        self.assertEqual(self.ids(), list("AB"))

    def test_backup_race(self):
        import backup
        from unittest.mock import patch
        b = backup.Backup(self.cfg, self.store)
        self.post(self.create())
        atomic = backup.atomic

        def write_during_export(path, raw):
            if path == self.cfg.root/"demo/family/latest.json":
                self.post(self.append())
            atomic(path, raw)

        with patch("backup.atomic", side_effect=write_during_export):
            self.assertTrue(b.tick(True))
        self.assertTrue(self.call("access")["backup"]["pending"])
        self.now += 30000
        self.assertTrue(b.tick())
        self.assertFalse(self.call("access")["backup"]["pending"])
        self.assertEqual(decode((self.cfg.root/"demo/family/latest.json").read_bytes())["data"]["head"], 2)

    def test_http_examples(self):
        import json
        from unittest.mock import patch
        examples = decode(Path("http-v1.json").read_bytes())
        fixture_gen = examples[0]["response"]["body"]["generation"]
        examples = json.loads(json.dumps(examples).replace(fixture_gen, self.gen))
        copy = examples[-2]["response"]["body"]["conflictId"]
        with patch("store.fresh", return_value=copy):
            for step in examples:
                req, res = step["request"], step["response"]
                path = req["path"].removeprefix("/files/watch-api/v1/libraries/demo/")
                self.assertEqual(req["method"], "POST" if "body" in req else "GET")
                actual = self.call(path, req.get("body"), res["status"], who=req["headers"]["Authorization"])
                self.assertEqual(actual, res["body"])

    def test_disjoint_moves(self):
        for reverse in (False, True):
            self.pid, self.rel = fresh(), fresh()
            self.post(self.create("ABCD", str(reverse)))
            a = self.op("edit", args=members("BA", self.rel))
            b = self.op("edit", args=members("DC", self.rel, 2))
            first, second = (b, a) if reverse else (a, b)
            self.post(first)
            result = self.post(second, who="car")
            self.assertEqual(result["outcome"], "applied")
            self.assertEqual(result["version"], 3)
            self.assertEqual(self.post(second), result)
            state = self.snap(who="car")
            self.assertEqual(len(state), 1 + int(reverse))
            for p in state:
                self.assertEqual([m["videoId"] for m in p["members"]], list("BADC"))
                self.assertNotIn("conflictOf", p)

    def test_large_disjoint_moves(self):
        ids = [str(i) for i in range(10000)]
        self.post(self.create(ids))
        first = members(ids[:5000][::-1], self.rel)
        second = members(ids[5000:][::-1], self.rel, 5000)
        self.post(self.op("edit", args=first))
        self.post(self.op("edit", args=second), who="car")
        self.assertEqual(self.snap()[0]["members"], first + second)

    def test_invalid_epoch(self):
        from backup import Backup, restore
        from model import digest
        self.post(self.create())
        self.post(self.op("delete"))
        self.assertTrue(Backup(self.cfg, self.store).tick(True))
        paths = sorted(self.cfg.root.glob("*/*/latest.json"))
        bad, out = self.dir/"bad.json", self.dir/"new.db"
        for value in (None, False, 0, -1, 2, "1", 1.0):
            wrapper = decode(paths[0].read_bytes())
            state = wrapper["data"]["playlists"][0]
            if value is None:
                del state["deletionEpoch"]
            else:
                state["deletionEpoch"] = value
            wrapper["sha256"] = digest(wrapper["data"])
            bad.write_bytes(encode(wrapper))
            self.assertRaises(Error, restore, self.cfg, [bad]+paths[1:], out, self.clock)
            self.assertFalse(out.exists())

    def test_epoch_snapshot(self):
        from backup import Backup, restore
        self.post(self.create())
        initial = self.call("snapshot", who="car")
        self.assertEqual(initial["playlists"][0]["deletionEpoch"], 0)
        self.post(self.op("rename", 1, name="改"))
        self.assertEqual(self.snap()[0]["deletionEpoch"], 0)
        delete = self.op("delete", 2)
        self.post(delete)
        self.post(delete)
        self.post(self.op("delete", 2))
        self.post(self.op("restore", 3, name="改"))
        self.post(self.append(base=4))
        # 车机错过删除和恢复，直接取快照，仍可识别原表曾被删除。
        current = self.call("snapshot", who="car")
        p = current["playlists"][0]
        self.assertEqual(p["playlistId"], self.pid)
        self.assertIsNone(p["deletedAt"])
        self.assertEqual(p["deletionEpoch"], 1)
        self.assertEqual([e["playlist"]["deletionEpoch"] for e in self.page(0, 10)["changes"]],
                         [0, 0, 1, 1, 1])
        self.post(delete)
        self.post(self.op("rename", 2, name="旧"), 409)
        self.assertTrue(Backup(self.cfg, self.store).tick(True))
        out = self.dir/"restored"
        restore(self.cfg, self.cfg.root.glob("*/*/latest.json"), out, self.clock)
        self.server.store = Store(out, self.cfg.site, self.cfg.scopes, self.clock)
        recovered = self.call("snapshot", who="car")
        self.assertNotEqual(recovered["generation"], self.gen)
        self.assertEqual(recovered["playlists"], [p])
        self.gen = recovered["generation"]
        self.post(self.op("rename", 5, name="新"))
        receipt = self.post(self.op("delete", 5))
        by_id = {p["playlistId"]: p for p in self.snap()}
        self.assertEqual(by_id[self.pid]["deletionEpoch"], 2)
        self.assertEqual(by_id[receipt["conflictId"]]["deletionEpoch"], 0)
        self.post(self.op("restore", 7, name="再次恢复"))
        self.assertEqual(next(p for p in self.snap() if p["playlistId"] == self.pid)["deletionEpoch"], 2)

    def test_cli_protect_backup(self):
        import socket
        config = self.dir/"test.json"
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.data["port"] = sock.getsockname()[1]
        config.write_bytes(encode(self.data))
        command = [sys.executable, "-B", "server.py", config]

        def files():
            return {p: p.read_bytes() for p in self.cfg.root.rglob("*.json")}

        def refused(*commands):
            for action in commands:
                result = subprocess.run(command+[action], capture_output=True, timeout=4)
                self.assertNotEqual(result.returncode, 0, action)
                self.assertEqual(files(), originals)

        self.post(self.create())
        source = self.cfg.path.read_bytes()
        subprocess.run(command+["export"], check=True)
        self.assertEqual(self.cfg.path.read_bytes(), source)
        originals = files()
        self.assertEqual(len(originals), 2*len(self.cfg.scopes))
        self.assertEqual(decode(originals[self.cfg.root/"demo/family/latest.json"])["data"]["head"], 1)
        saved = self.cfg.path.rename(self.dir/"safe.db")
        from backup import Backup
        self.assertFalse(Backup(self.cfg, self.store).tick(True))
        self.assertEqual(files(), originals)
        refused("export", "serve", "init")
        self.assertFalse(self.cfg.path.exists())
        self.cfg.path.touch()
        refused("export", "serve", "init")
        self.assertEqual(self.cfg.path.read_bytes(), b"")
        with contextlib.closing(sqlite3.connect(self.cfg.path)) as db:
            db.execute("CREATE TABLE unrelated(id INTEGER)")
        unknown = self.cfg.path.read_bytes()
        refused("export", "serve", "init")
        self.assertEqual(self.cfg.path.read_bytes(), unknown)

        # 同一站点另一份库仅有部分空间，已有空间及缺少的空间都不能被初始化或覆盖。
        other = self.dir/"other.db"
        Store.create(other, self.cfg.site, {"demo/other"})
        previous = other.read_bytes()
        config.write_bytes(encode(dict(self.data, database=str(other))))
        refused("export", "serve", "init")
        self.assertEqual(other.read_bytes(), previous)
        config.write_bytes(encode(dict(self.data, database=str(saved), upstream="http://127.0.0.1/other")))
        refused("export", "serve", "init")
        self.assertEqual(saved.read_bytes(), source)

        # 即使站点、空间相同，错误的已初始化空库也不能倒退覆盖。
        blank = self.dir/"blank.db"
        wrong = Store.create(blank, self.cfg.site, self.cfg.scopes)
        config.write_bytes(encode(dict(self.data, database=str(blank))))
        refused("export")
        self.assertFalse(Backup(self.cfg, wrong).tick(True))
        self.assertEqual((self.cfg.root/"demo/family/latest.json").read_bytes(),
                         originals[self.cfg.root/"demo/family/latest.json"])

    def test_cli_add_space(self):
        config = self.dir/"test.json"
        command = [sys.executable, "-B", "server.py", config]
        self.post(self.create())
        self.data["bindings"].append(dict(account=9, libraryId="new", spaceId="room", canEdit=True))
        config.write_bytes(encode(self.data))
        self.assertNotEqual(subprocess.run(command+["export"], capture_output=True).returncode, 0)
        self.assertEqual(list(self.cfg.root.iterdir()), [])
        subprocess.run(command+["init"], check=True)
        subprocess.run(command+["export"], check=True)
        space = decode((self.cfg.root/"new/room/latest.json").read_bytes())["data"]
        self.assertEqual(space["head"], 0)
        self.assertEqual(self.call("access")["generation"], self.gen)
        self.assertEqual(self.ids(), list("ABC"))

    def test_cli_expiry(self):
        from store import now_ms
        self.now = now_ms() - TTL - 1
        self.post(self.create())
        self.post(self.op("delete"))
        config = self.dir/"test.json"
        config.write_bytes(encode(self.data))
        before = self.cfg.path.read_bytes()
        subprocess.run([sys.executable, "-B", "server.py", config, "export"], check=True)
        self.assertEqual(self.cfg.path.read_bytes(), before)
        data = decode((self.cfg.root/"demo/family/latest.json").read_bytes())["data"]
        self.assertEqual(data["playlists"], [])
        self.assertEqual(data["purged"], [dict(playlistId=self.pid, version=3)])
        self.assertEqual(data["head"], 3)
