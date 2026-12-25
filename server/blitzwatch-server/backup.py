"""空间级导出和离线恢复。文件 I/O 在服务库事务之外执行。"""
import os
import re
import sqlite3
import tempfile
import time
from contextlib import closing
from datetime import date, timedelta
from pathlib import Path

from model import DAY, TTL, Error, check, decode, digest, encode, label, member, number, uid
from store import Store, now_ms


def day(ms):
    return date(1970, 1, 1) + timedelta(days=ms // DAY)


def snapshot(tx, site):
    lists, purged = [], []
    for row in tx.current():
        if row["body"]:
            lists.append(decode(row["body"]))
        else:
            purged.append(dict(playlistId=row["id"], version=row["version"]))
    receipts = [dict(hash=r["hash"], result=decode(r["result"])) for r in tx.sql(
        "SELECT hash,result FROM receipts WHERE scope=? ORDER BY op")]
    return dict(format=1, siteHash=digest(site), scope=tx.s, exportedAt=tx.now, head=tx.head,
                playlists=lists, purged=purged, receipts=receipts)


def atomic(path, raw):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        stage = Path(tmp.name)
        try:
            tmp.write(raw)
            tmp.flush()
            os.fsync(tmp.fileno())
            tmp.close()
            os.replace(stage, path)
        finally:
            stage.unlink(missing_ok=True)


class Backup:
    def __init__(self, cfg, store):
        self.cfg, self.store = cfg, store

    def tick(self, force=False):
        success = True
        for scope in sorted(self.cfg.scopes):
            try:
                self.export(scope, force)
            except (OSError, sqlite3.Error, Error):
                success = False
                try:
                    with self.store.transaction(scope) as tx:
                        tx.db.execute("UPDATE spaces SET failed=1 WHERE scope=?", (scope,))
                except sqlite3.Error:
                    pass
        return success

    def run(self):
        while True:
            self.tick()
            time.sleep(10)

    def export(self, scope, force):
        with self.store.transaction(scope) as tx:
            meta = tx.sql("SELECT * FROM spaces WHERE scope=?").fetchone()
            dirty, saved = meta["dirty"], meta["saved"]
            daily = saved is not None and day(saved) < day(tx.now)
            if not (force or meta["failed"] or daily or (dirty is not None and tx.now - dirty >= 30000)):
                return
            payload = snapshot(tx, self.cfg.site)

        root = self.cfg.root
        # 挂载点缺失时禁止创建同名本地目录。
        check(root.is_dir())
        directory = root / scope
        check(directory.resolve().is_relative_to(root.resolve())
              and not directory.parent.is_symlink() and not directory.is_symlink())
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        raw = encode(dict(data=payload, sha256=digest(payload)))
        today = day(payload["exportedAt"])
        latest = directory / "latest.json"
        history = directory / f"{today}.json"
        if not history.exists():
            atomic(history, raw)
        for file in directory.glob("????-??-??.json"):
            try:
                stamp = date.fromisoformat(file.stem)
            except ValueError:
                continue
            if stamp <= today - timedelta(days=30):
                file.unlink()
        atomic(latest, raw)
        with self.store.transaction(scope) as tx:
            # 无变化回执也要导出。导出期间有新写入则保留待处理标记。
            count = tx.sql("SELECT count(*) FROM receipts WHERE scope=?").fetchone()[0]
            unchanged = tx.head == payload["head"] and count == len(payload["receipts"])
            tx.db.execute("UPDATE spaces SET saved=?,failed=0,dirty=CASE WHEN ? THEN NULL ELSE dirty END "
                          "WHERE scope=?", (payload["exportedAt"], unchanged, scope))


def fields(obj, keys):
    check(isinstance(obj, dict) and obj.keys() == set(keys.split()))


def validate(raw, cfg, now):
    wrapper = decode(raw)
    fields(wrapper, "data sha256")
    data = wrapper["data"]
    check(digest(data) == wrapper["sha256"])
    fields(data, "format siteHash scope exportedAt head playlists purged receipts")
    check(number(data["format"]) and data["format"] == 1 and data["siteHash"] == digest(cfg.site))
    check(isinstance(data["scope"], str) and data["scope"] in cfg.scopes)
    check(number(data["exportedAt"]) and data["exportedAt"] <= now and number(data["head"]))
    check(all(isinstance(data[k], list) for k in ("playlists", "purged", "receipts")))
    versions, names, refs = {}, set(), {}
    for p in data["purged"]:
        fields(p, "playlistId version")
        pid = p["playlistId"]
        check(uid(pid) and pid not in versions and number(p["version"], 3))
        versions[pid] = p["version"]
    for p in data["playlists"]:
        check(isinstance(p, dict))
        fields(p, "playlistId version name manual deletedAt members" + (" conflictOf" if "conflictOf" in p else ""))
        pid = p["playlistId"]
        check(uid(pid) and pid not in versions and number(p["version"], 1))
        versions[pid] = p["version"]
        check(number(p["manual"]) and label(p["name"]) and p["name"].strip() == p["name"])
        if p["deletedAt"] is None:
            check(p["name"] not in names)
            names.add(p["name"])
        else:
            check(number(p["deletedAt"]) and 0 <= data["exportedAt"] - p["deletedAt"] < TTL
                  and p["version"] >= 2)
        if "conflictOf" in p:
            check(uid(p["conflictOf"]) and p["conflictOf"] != pid)
            refs[pid] = p["conflictOf"]
        seen = set()
        check(isinstance(p["members"], list))
        for i, m in enumerate(p["members"]):
            member(m)
            check(m["ordinal"] == i and m["videoId"] not in seen)
            seen.add(m["videoId"])
    check(sum(versions.values()) == data["head"])
    ops, copies, confirmed = {}, {}, set()
    for record in data["receipts"]:
        fields(record, "hash result")
        check(isinstance(record["hash"], str) and re.fullmatch("[0-9a-f]{64}", record["hash"]))
        r = record["result"]
        check(isinstance(r, dict))
        fields(r, "operationId playlistId version outcome" + (" conflictId" if r.get("outcome") == "conflict" else ""))
        oid, pid = r["operationId"], r["playlistId"]
        check(uid(oid) and oid not in ops and uid(pid) and pid in versions)
        check(number(r["version"], 1) and r["version"] <= versions[pid])
        check(r["outcome"] in ("applied", "unchanged", "conflict"))
        ops[oid] = pid
        if r["outcome"] != "unchanged":
            confirmed.add((pid, r["version"]))
        if "conflictId" in r:
            copy = r["conflictId"]
            check(uid(copy) and copy != pid and copy in versions and copy not in copies)
            copies[copy] = pid
            confirmed.add((copy, 1))
    # 副本继承来源表的关系，不能引用无关表的操作或形成来源环。
    lineage = {}
    for pid in versions:
        ancestors = {pid}
        parent = pid
        while parent in copies:
            parent = copies[parent]
            check(parent not in ancestors)
            ancestors.add(parent)
        lineage[pid] = ancestors
    for p in data["playlists"]:
        pid = p["playlistId"]
        check(copies.get(pid) == refs.get(pid))
        check(all(ops.get(m["relation"]) in lineage[pid] for m in p["members"]))
    for p in data["purged"]:
        marker = (p["playlistId"], p["version"])
        check(marker not in confirmed)
        confirmed.add(marker)
    # 每个版本都有写回执、副本创建回执或最终清除标记。
    check(len(confirmed) == data["head"])
    return data


def restore(cfg, paths, output, clock=now_ms):
    check(not output.exists() and not output.resolve().is_relative_to(cfg.root.resolve()))
    now = clock()
    snapshots = [validate(path.read_bytes(), cfg, now) for path in paths]
    check(len(snapshots) == len(cfg.scopes) and {d["scope"] for d in snapshots} == cfg.scopes)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        staged = Path(directory) / "recovered.db"
        store = Store(staged, cfg.site, cfg.scopes, lambda: now)
        for data in snapshots:
            with store.transaction(data["scope"]) as tx:
                tx.head = data["head"]
                tx.db.execute("UPDATE spaces SET head=? WHERE scope=?", (tx.head, tx.s))
                for p in data["playlists"]:
                    tx.save(p["playlistId"], p["version"], p)
                for p in data["purged"]:
                    tx.save(p["playlistId"], p["version"], None)
                for r in data["receipts"]:
                    result = r["result"]
                    tx.sql("INSERT INTO receipts VALUES(?,?,?,?)", result["operationId"], r["hash"], encode(result))
                tx.expire()
        with closing(sqlite3.connect(staged)) as db:
            check(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)])
        os.link(staged, output)  # 同文件系统，目标已存在则失败，绝不覆盖。
