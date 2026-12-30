"""家庭端只建立出站控制连接。完整快照优先收回权限，失败保留待执行记录。"""
import asyncio
import json
import logging
import subprocess
from dataclasses import dataclass, field

from protocol import check, database, endpoint, now, random_id, seal


class EasyTier:
    def __init__(self, exe, port, host="127.0.0.1"):
        # 老内核以低权限绑定网卡会失败，允许独立的本机回环地址。
        check(host in ("127.0.0.1", "127.0.0.2"))
        self.base = [exe, "-p", f"{host}:{int(port)}", "-o", "json", "credential"]

    async def call(self, *args):
        result = await asyncio.to_thread(subprocess.run, self.base+list(args),
                                         timeout=12, capture_output=True)
        check(result.returncode == 0, 503, "credential_service")
        doc = json.loads(result.stdout)
        if isinstance(doc, list):
            check(len(doc) == 1)
            doc = doc[0]
        return doc

    async def issue(self, ident, lifetime):
        data = await self.call("generate", "--credential-id", ident, "--ttl", str(lifetime),
                               "--reusable", "false")
        check(data["credential_id"] == ident)
        return data["credential_secret"]

    async def revoke(self, ident):
        data = await self.call("revoke", ident)
        # 2.7.2 的 protobuf JSON 会省略 false 字段和空列表。
        check(data == {} or isinstance(data.get("success"), bool))
        listing = await self.call("list")
        rows = [] if listing == {} else listing["credentials"]
        check(all(r["credential_id"] != ident for r in rows))


@dataclass
class Grant:
    row: dict
    deadline: int
    calls: set = field(default_factory=set)

    def cancel(self):
        self.deadline = 0
        for task in list(self.calls):
            task.cancel()


class Agent:
    def __init__(self, cfg, http, native=None):
        self.cfg, self.http, self.native = cfg, http, native
        self.db = database(cfg["database"])
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS issued (
              device TEXT PRIMARY KEY, revision INTEGER, credential TEXT, wrapped TEXT,
              until_at INTEGER, revoked INTEGER);
            CREATE TABLE IF NOT EXISTS binding (scope TEXT PRIMARY KEY);
        """)
        scope = json.dumps([cfg["issuer"],cfg["home"],cfg["verification"]])
        row = self.db.execute("SELECT scope FROM binding").fetchone()
        check(not row or row[0] == scope)
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO binding VALUES (?)",(scope,))
        self.live = {}
        self.acks = []

    def current(self, device):
        g = self.live.get(device)
        check(g and g.deadline > now(), 403, "grant_inactive")
        return g

    async def stop(self, device):
        old = self.live.pop(device, None)
        if old:
            old.cancel()
            if old.calls:
                await asyncio.gather(*list(old.calls),return_exceptions=True)

    async def apply(self, r, deadline, network):
        did, rev = r["id"], r["revision"]
        db = self.db
        old = db.execute("SELECT * FROM issued WHERE device=?", (did,)).fetchone()
        check(not old or rev >= old["revision"] and not (old["revoked"] and not r["revoked"]))
        if old and old["credential"] and (r["revoked"] or not network or
                old["revision"] != rev or old["until_at"] <= now()+300 or not old["wrapped"]):
            check(self.native is not None)
            await self.native.revoke(old["credential"])
            with db:
                db.execute("UPDATE issued SET credential=NULL,wrapped=NULL,until_at=0 WHERE device=?", (did,))
            old = None
        ack = dict(device=did, revision=rev, business=True, network=False)
        if not old or rev != old["revision"] or r["revoked"]:
            with db:
                db.execute("INSERT OR REPLACE INTO issued VALUES(?,?,NULL,NULL,0,?)",
                           (did,rev,r["revoked"]))
        if r["revoked"]:
            return dict(ack,network=True)
        if network:
            check(self.native is not None)
            if not old or not old["credential"]:
                # 调用前先持久化管理 ID，进程被中止后可按原 ID 回收。
                ident = "nas-" + random_id()
                ttl = self.cfg.get("credentialSeconds",86400)
                check(600 <= ttl <= 604800)
                until = now() + ttl
                with db:
                    db.execute("UPDATE issued SET credential=?,until_at=? WHERE device=?",(ident,until,did))
                wrapped = seal(r, await self.native.issue(ident,ttl))
                with db:
                    db.execute("UPDATE issued SET wrapped=? WHERE device=?",(wrapped,did))
                ack.update(wrapped=wrapped,until=until)
            else:
                ack.update(wrapped=old["wrapped"],until=old["until_at"])
        if did in self.live:
            check(self.live[did].row == r)
            self.live[did].deadline = deadline
        else:
            self.live[did] = Grant(r,deadline)
        return ack

    async def sync(self):
        cfg = self.cfg
        async with self.http.post(endpoint(cfg["vps"])+"/nas-api/v1/agent",
                                  headers={"Authorization":cfg["agentKey"]},allow_redirects=False,
                                  json=dict(homeId=cfg["home"],acks=self.acks)) as res:
            check(res.status == 200)
            snap = await res.json()
        check(snap["homeId"] == cfg["home"] and now() < snap["leaseUntil"] <= now()+360)
        self.acks = []
        devices = {d["id"]:d for d in snap["devices"]}
        for did in list(self.live):
            if self.live[did].row != devices.get(did) or self.live[did].deadline <= now():
                await self.stop(did)
        for row in self.db.execute("SELECT * FROM issued WHERE credential IS NOT NULL").fetchall():
            if row["device"] not in devices:
                devices[row["device"]] = dict(id=row["device"],revision=row["revision"],revoked=1)
        # 每次都先完成撤销，再处理需要签发的设备。
        failure = None
        for row in sorted(devices.values(),key=lambda r:not r["revoked"]):
            try:
                network = snap["network"] is True or row["id"] in snap.get("networkTrial", [])
                self.acks.append(await self.apply(row,snap["leaseUntil"],network))
            except Exception as error:
                # 单设备管理故障不阻止其他已生效设备续租，保留未确认项待重试。
                failure = error
        if failure:
            raise failure

    async def expire(self):
        # 控制请求阻塞或网络失联期间也要终止已超过租期的在途上传和读取。
        while True:
            await asyncio.sleep(1)
            for did,grant in list(self.live.items()):
                if grant.deadline <= now() and self.live.get(did) is grant:
                    await self.stop(did)

    async def run(self):
        async with asyncio.TaskGroup() as tasks:
            tasks.create_task(self.expire())
            tasks.create_task(self.poll())

    async def poll(self):
        while True:
            try:
                await self.sync()
                await asyncio.sleep(3)
            except Exception:
                logging.warning("家庭授权同步未完成，稍后重试")
                await asyncio.sleep(8)
