"""所有业务读写在一个空间的同一事务中完成。"""
import sqlite3
import time
from contextlib import closing, contextmanager
from pathlib import Path

from model import Error, TTL, check, decode, digest, encode, fresh, intent, merge, parse, uid

SCHEMA = """
CREATE TABLE origin(site TEXT);
CREATE TABLE spaces(scope TEXT PRIMARY KEY, generation TEXT UNIQUE, head INTEGER DEFAULT 0,
 dirty INTEGER, saved INTEGER, failed INTEGER DEFAULT 0);
CREATE TABLE lists(scope TEXT, id TEXT, version INTEGER, active TEXT, deleted INTEGER,
 PRIMARY KEY(scope,id), UNIQUE(scope,active));
CREATE TABLE history(scope TEXT, id TEXT, version INTEGER, body BLOB,
 PRIMARY KEY(scope,id,version));
CREATE TABLE events(scope TEXT, seq INTEGER, id TEXT, version INTEGER,
 PRIMARY KEY(scope,seq));
CREATE TABLE receipts(scope TEXT, op TEXT, hash TEXT, result BLOB, PRIMARY KEY(scope,op));
PRAGMA user_version=2;
"""


def now_ms():
    return time.time_ns() // 1000000


class Store:
    @classmethod
    def create(cls, path, site, scopes, clock=now_ms):
        """仅显式初始化或恢复新库时调用。已有文件（包括零字节文件）一律拒绝。"""
        Path(path).touch(mode=0o600, exist_ok=False)
        with closing(sqlite3.connect(Path(path).absolute().as_uri() + "?mode=rw", uri=True)) as db, db:
            db.executescript("BEGIN;" + SCHEMA)
            db.execute("INSERT INTO origin VALUES (?)", (site,))
            cls.insert_scopes(db, scopes, clock())
        return cls(path, site, scopes, clock)

    @staticmethod
    def insert_scopes(db, scopes, now):
        db.executemany("INSERT INTO spaces(scope,generation,dirty) VALUES(?,?,?)",
                       ((s, fresh(), now) for s in scopes))

    def __init__(self, path, site, scopes, clock=now_ms, retention=1000, *, readonly=False):
        self.path, self.clock, self.retention = Path(path), clock, retention
        self.readonly = readonly
        # 每次连接都禁用 SQLite 默认的自动建库，包括进程运行期间源文件被移走的情况。
        self.uri = self.path.absolute().as_uri() + ("?mode=ro" if readonly else "?mode=rw")
        with closing(sqlite3.connect(self.uri, uri=True)) as db:
            check(db.execute("PRAGMA user_version").fetchone() == (2,))
            check(db.execute("SELECT site FROM origin").fetchall() == [(site,)])
            self.generations = dict(db.execute("SELECT scope,generation FROM spaces"))
            check(all(uid(self.generations.get(s)) for s in scopes))

    def add_scopes(self, scopes):
        with closing(sqlite3.connect(self.uri, uri=True)) as db, db:
            self.insert_scopes(db, scopes, self.clock())

    @contextmanager
    def transaction(self, scope):
        with closing(sqlite3.connect(self.uri, uri=True)) as db, db:
            db.row_factory = sqlite3.Row
            db.execute("BEGIN" if self.readonly else "BEGIN IMMEDIATE")
            tx = Transaction(db, scope, self.clock(), self.retention)
            check(tx.gen == self.generations.get(scope), 503, "unavailable")
            if not self.readonly:
                tx.expire()
            yield tx


class Transaction:
    def __init__(self, db, scope, now, retention):
        self.db, self.s, self.now, self.retention = db, scope, now, retention
        self.meta = self.sql("SELECT * FROM spaces WHERE scope=?").fetchone()
        check(self.meta is not None, 503, "unavailable")
        self.gen, self.head = self.meta["generation"], self.meta["head"]

    def sql(self, statement, *args):
        return self.db.execute(statement, (self.s, *args))

    def expire(self):
        for row in self.sql("SELECT id,version FROM lists WHERE scope=? AND deleted<=?",
                            self.now - TTL).fetchall():
            pid = row["id"]
            # 清除内容时一并提升增量下界，已见删除的客户端仍能拉到清除标记。
            self.sql("DELETE FROM events WHERE scope=? AND seq<="
                     "(SELECT max(seq) FROM events WHERE scope=? AND id=?)", self.s, pid)
            self.sql("DELETE FROM history WHERE scope=? AND id=?", pid)
            self.sql("DELETE FROM lists WHERE scope=? AND id=?", pid)
            self.publish(pid, row["version"] + 1, None)

    def publish(self, pid, version, state):
        self.head += 1
        self.sql("INSERT INTO events VALUES(?,?,?,?)", self.head, pid, version)
        self.sql("DELETE FROM events WHERE scope=? AND seq<=?", self.head - self.retention)
        self.db.execute("UPDATE spaces SET head=?,dirty=coalesce(dirty,?) WHERE scope=?",
                        (self.head, self.now, self.s))
        self.save(pid, version, state)

    def save(self, pid, version, state):
        deleted = state and state["deletedAt"]
        active = state["name"] if state and deleted is None else None
        check(active is None or not self.taken(active, pid), 409, "name_taken")
        self.sql("INSERT INTO lists VALUES(?,?,?,?,?) ON CONFLICT(scope,id) DO UPDATE SET "
                 "version=excluded.version,active=excluded.active,deleted=excluded.deleted",
                 pid, version, active, deleted)
        if state:
            self.sql("INSERT INTO history VALUES(?,?,?,?)", pid, version, encode(state))

    def taken(self, name, pid):
        return self.sql("SELECT 1 FROM lists WHERE scope=? AND active=? AND id<>?", name, pid).fetchone()

    def current(self):
        return self.sql("SELECT id,version,body FROM lists LEFT JOIN history USING(scope,id,version) "
                        "WHERE scope=? ORDER BY id").fetchall()

    def read(self, route, can_edit, query):
        library, space = self.s.split("/")
        result = dict(libraryId=library, spaceId=space, generation=self.gen)
        if route == "access":
            m = self.sql("SELECT * FROM spaces WHERE scope=?").fetchone()
            return dict(result, canEdit=can_edit, head=self.head,
                        backup=dict(pending=m["dirty"] is not None, failed=bool(m["failed"]),
                                    savedAt=m["saved"]))
        if route == "snapshot":
            lists = [decode(r["body"]) for r in self.current() if r["body"]]
            lists.sort(key=lambda p: p["manual"])
            return dict(result, cursor=self.head, playlists=lists)
        after, limit = query["after"], query["limit"]
        check(query["generation"] == self.gen and 0 <= after <= self.head, 409, "resync_required")
        changes = []
        for r in self.sql("SELECT seq,id,version,body FROM events LEFT JOIN history USING(scope,id,version) "
                          "WHERE scope=? AND seq>? ORDER BY seq LIMIT ?", after, limit):
            changes.append(dict(sequence=r["seq"], playlist=decode(r["body"])) if r["body"]
                           else dict(sequence=r["seq"], purged=r["id"], version=r["version"]))
        check(len(changes) == min(limit, self.head - after)
              and all(c["sequence"] == after+i for i, c in enumerate(changes, 1)), 409, "resync_required")
        return dict(generation=self.gen, changes=changes, next=after+len(changes),
                    hasMore=after+len(changes) < self.head)

    def write(self, body):
        gen, op = parse(body)
        check(gen == self.gen, 409, "resync_required")
        oid, fingerprint = op["operationId"], digest(op)
        prior = self.sql("SELECT hash,result FROM receipts WHERE scope=? AND op=?", oid).fetchone()
        if prior:
            check(prior["hash"] == fingerprint, 409, "operation_mismatch")
            return decode(prior["result"])
        result = self.apply(op)
        self.sql("INSERT INTO receipts VALUES(?,?,?,?)", oid, fingerprint, encode(result))
        self.db.execute("UPDATE spaces SET dirty=coalesce(dirty,?) WHERE scope=?", (self.now, self.s))
        return result

    def apply(self, op):
        pid, k, base_version = op["playlistId"], op["kind"], op["baseVersion"]
        row = self.sql("SELECT version,body FROM lists LEFT JOIN history USING(scope,id,version) "
                       "WHERE scope=? AND id=?", pid).fetchone()
        conflict = None
        if k == "create":
            check(not row, 409, "playlist_exists")
            live = None
            state = intent(dict(playlistId=pid, version=0, members=[], deletedAt=None, deletionEpoch=0), op)
        else:
            check(row, 409, "resync_required")
            if not row["body"] and k == "restore":
                raise Error(410, "expired")
            check(row["body"], 409, "resync_required")
            live = state = decode(row["body"])
            record = self.sql("SELECT body FROM history WHERE scope=? AND id=? AND version=?",
                              pid, base_version).fetchone()
            check(record, 409, "resync_required")
            base = decode(record["body"])
            if k == "restore":
                check(base == live and live["deletedAt"] is not None, 409, "resync_required")
                state = dict(live, deletedAt=None, name=op["name"])
            else:
                check(base["deletedAt"] is None, 409, "resync_required")
                # 跨过一次恢复的旧基础失效，不能影响下一次删除。
                expected_epoch = live["deletionEpoch"] - int(live["deletedAt"] is not None)
                check(base["deletionEpoch"] == expected_epoch, 409, "resync_required")
                if k == "delete":
                    if live["deletedAt"] is None:
                        if base != live:
                            conflict = live
                        state = dict(base, deletedAt=self.now, deletionEpoch=live["deletionEpoch"] + 1)
                else:
                    draft = intent(base, op)
                    merged = None if live["deletedAt"] is not None else merge(base, live, draft)
                    if merged is None:
                        conflict = draft
                    else:
                        state = merged

        changed = state != live
        version = (live["version"] if live else 0) + int(changed)
        if changed:
            self.publish(pid, version, dict(state, version=version))
        receipt = dict(operationId=op["operationId"], playlistId=pid, version=version,
                       outcome="applied" if changed else "unchanged")
        if conflict:
            copy = fresh()
            suffix = 1
            while self.taken(name := f'{conflict["name"]}（冲突副本 {suffix}）', copy):
                suffix += 1
            self.publish(copy, 1, dict(conflict, name=name, playlistId=copy, version=1,
                                       conflictOf=pid, deletedAt=None, deletionEpoch=0))
            receipt.update(conflictId=copy, outcome="conflict")
        return receipt
