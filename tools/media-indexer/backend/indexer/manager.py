import fcntl
import json
import re
import shutil
import sqlite3
import subprocess
from contextlib import closing, contextmanager
from datetime import datetime, timedelta
from pathlib import Path

from .publish import prefix, verify
from .scan import scan
from .volume import SOURCES, Problem, SplitRoot, check, identity, inside


class Stop(Exception):
    pass


class Manager:
    def __init__(self, home=None):
        self.home = home or Path.home() / "Library/Application Support/BlitzMedia"
        self.home.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.db = self.home / "state.sqlite"
        with closing(sqlite3.connect(self.db)) as conn:
            conn.execute("create table if not exists kv(k text primary key,v text)")

    def get(self, k, default=None):
        with closing(sqlite3.connect(self.db)) as conn:
            row = conn.execute("select v from kv where k=?", (k,)).fetchone()
            return json.loads(row[0]) if row else default

    def put(self, k, v):
        with closing(sqlite3.connect(self.db)) as conn:
            conn.execute(
                "insert or replace into kv values(?,?)",
                (k, json.dumps(v, ensure_ascii=False)),
            )
            conn.commit()
        return v

    def clear_checkpoints(self, source):
        with closing(sqlite3.connect(self.db)) as conn:
            conn.execute("delete from kv where k glob ?", (f"fingerprint:{source}:*",))
            conn.commit()

    @contextmanager
    def lock(self):
        with (self.home / "volume.lock").open("a") as handle:
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise Problem("卷正忙，请稍后再试")
            yield

    def bind_shares(self, source, originals, output):
        with self.lock():
            check(not self.get("binding"), "已有整卷绑定")
            pair = SplitRoot(source, Path(originals), Path(output))
            ids = pair.binding()
            prior = self.get("shares", {})
            check(
                all(item["ids"]["output"] == ids["output"] for item in prior.values()),
                "其他来源已绑定不同输出",
            )
            check(source not in prior or prior[source]["ids"] == ids, "已绑定其他共享")
            prior[source] = {
                "originals": str(originals),
                "output": str(output),
                "ids": ids,
            }
            self.put("shares", prior)
            return {"source": source, "bound": True}

    def root(self, s):
        share = self.get("shares", {}).get(s)
        if share:
            pair = SplitRoot(s, Path(share["originals"]), Path(share["output"]))
            check(pair.binding() == share["ids"], "独立共享身份发生变化")
            return pair
        cfg = self.get("binding")
        check(cfg, "请先通过命令行绑定卷")
        p = Path(cfg["root"])
        check(
            identity(p) == cfg["identity"] and inside(p, s).is_dir(),
            "请重新核对卷和来源",
        )
        return p

    def status(self):
        result = {}
        for s in SOURCES:
            job = self.get(s, {})
            try:
                self.root(s)
                online = True
            except (OSError, Problem, subprocess.SubprocessError):
                online = False
            if job.get("state") == "运行中":
                try:
                    with self.lock():
                        if self.get(s) == job:
                            job = self.put(s, dict(job, state="已暂停"))
                except Problem:
                    pass
            result[s] = dict(
                job,
                online=online,
                enabled=self.get("enabled" + s, False),
                schedule=self.get("plan" + s, {}),
                output=prefix(s),
            )
        return {
            "sources": result,
            "dependencies": {
                k: bool(shutil.which(k)) for k in ("ffmpeg", "ffprobe", "exiftool")
            },
        }

    def command(
        self,
        action,
        source=None,
        root=None,
        time=None,
        item=None,
        audience_checked=False,
        atomic_checked=False,
    ):
        s = source
        if action == "status":
            return self.status()
        if action == "bind":
            with self.lock():
                check(not self.get("shares"), "已有独立共享绑定")
                check(root, "请指定 --root")
                cfg = {"root": root, "identity": identity(root)}
                check(
                    any(inside(Path(root), name).is_dir() for name in SOURCES),
                    "卷上缺少媒体目录",
                )
                check(
                    self.get("binding", cfg)["identity"] == cfg["identity"],
                    "当前工作库绑定了其他卷",
                )
                return self.put("binding", cfg)
        check(s in SOURCES, "请指定 Media 或 Collections")
        if action in ("pause", "cancel"):
            job = self.get(s, {})
            if action == "cancel" and (
                job.get("state") == "已暂停" or job.get("resumable")
            ):
                with self.lock():
                    check(self.get(s) == job, "任务已变化")
                    self.clear_checkpoints(s)
                    return self.put(s, dict(job, state="已取消", resumable=False))
            check(job.get("state") == "运行中", "没有运行中的任务")
            return self.put("control" + s, action)
        with self.lock():
            if action == "schedule" and not time:
                return self.put("plan" + s, {})
            p = self.root(s)
            if action == "enable":
                check(
                    audience_checked and atomic_checked,
                    "请先确认受众权限及原子替换支持",
                )
                check(not self.get("plan" + s, {}).get("time"), "请先关闭计划")
                inside(p, prefix(s) + "manifest.json")
                return self.put("enabled" + s, True)
            if action == "schedule":
                check(
                    not time
                    or (
                        self.get("enabled" + s)
                        and re.fullmatch(r"([01]\d|2[0-3]):[0-5]\d", time)
                    ),
                    "请先启用发布并设置有效时间",
                )
                return self.put(
                    "plan" + s,
                    {"time": time, "next": next_run(time, datetime.now())}
                    if time
                    else {},
                )
            job = self.get(s, {})
            if job.get("state") == "已暂停":
                check(action == "resume", "请先恢复或取消暂停中的任务")
            resuming = action == "resume"
            if resuming:
                check(
                    job.get("state") == "已暂停" or job.get("resumable"),
                    "没有可恢复任务",
                )
                action = job["action"]
                item = job.get("item")
                if job.get("base") and action != "inventory":
                    check(
                        verify(p, s)[0]["revision"] == job["base"],
                        "版本已变化，请重新扫描",
                    )
            check(
                action in ("inventory", "full", "incremental", "retry", "rollback"),
                "未知操作",
            )
            if action != "inventory":
                check(self.get("enabled" + s), "请先确认发布范围并启用")
            if not resuming:
                self.clear_checkpoints(s)
            job = {
                "initializing": job.get("initializing", False),
                "action": action,
                "item": item,
                "stage": "检查",
                "state": "运行中",
                "revision": job.get("revision"),
                "base": job.get("revision"),
            }
            self.put("control" + s, None)
            self.put(s, job)

            def guard():
                check(self.root(s) == p, "挂载已改变")
                cmd = self.get("control" + s)
                if cmd:
                    raise Stop(cmd)

            def update():
                if self.get("control" + s):
                    guard()
                self.put(s, job)

            def cache(k, key, value):
                field = f"cache:{s}:{key}"
                if value:
                    return self.put(field, value)
                saved = self.get(field)
                if saved and all(
                    inside(p, r["path"]).is_file() for r in saved["previews"]
                ):
                    return saved

            def checkpoint(key, value=None):
                field = f"fingerprint:{s}:{key}"
                if value is not None:
                    return self.put(field, value)
                if resuming:
                    return self.get(field)

            try:
                scan(
                    p, s, action, item, job, guard, update, cache, checkpoint=checkpoint
                )
                job["state"] = "已完成"
                if job.get("revision"):
                    job["initializing"] = False
            except Stop as e:
                job["state"] = "已暂停" if str(e) == "pause" else "已取消"
            except Exception as e:  # noqa: BLE001 - 在任务边界统一脱敏，避免暴露真实路径和凭据
                job.update(
                    state="失败",
                    message=diagnosis(e),
                    resumable=action in ("full", "incremental", "retry")
                    and (resuming or "hashedBytes" in job),
                )
            if job["state"] in ("已完成", "已取消"):
                self.clear_checkpoints(s)
            return self.put(s, job)

    def tick(self, now):
        for s in SOURCES:
            key = "plan" + s
            plan = self.get(key, {})
            if not plan.get("next"):
                continue
            due = datetime.fromisoformat(plan["next"])
            if now < due:
                continue
            plan.update(
                next=next_run(plan["time"], now),
                last=due.isoformat(),
                result="错过执行时段",
            )
            self.put(key, plan)
            if now - due < timedelta(minutes=1):
                try:
                    pending = self.get(s, {})
                    check(
                        pending.get("state") not in ("运行中", "已暂停")
                        and not pending.get("resumable"),
                        "任务等待完成或恢复",
                    )
                    plan["result"] = self.command("incremental", s)["state"]
                except Exception as e:  # noqa: BLE001 - 在任务边界统一脱敏，避免暴露真实路径和凭据
                    plan["result"] = diagnosis(e)
                if self.get(key, {}).get("last") == plan["last"]:
                    self.put(key, plan)


def next_run(time, now):
    due = datetime.combine(now.date(), datetime.strptime(time, "%H:%M").time())
    return (due if due > now else due + timedelta(days=1)).isoformat(timespec="minutes")


def diagnosis(e):
    if isinstance(e, Problem):
        return str(e)
    if isinstance(e, PermissionError):
        return "权限不足，请核对共享授权"
    if isinstance(e, OSError):
        return "请检查挂载、权限和可用空间"
    return "请校验索引和媒体格式后重试"
