"""VPS 单家庭控制服务。绑定配置与数据库均独立于播放列表服务。"""
import base64
import json
from pathlib import Path
import secrets
import sqlite3

import jwt
from cryptography.fernet import Fernet, InvalidToken
from aiohttp import web
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from protocol import (LEASE, VPS, check, database, digest, document, endpoint, errors,
                      key, now, proof, random_id, readonly, reply, token)

SCHEMA = """
CREATE TABLE IF NOT EXISTS binding (id INTEGER PRIMARY KEY CHECK(id=1), scope TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS enroll (
    grant TEXT PRIMARY KEY, expires INTEGER, uid INTEGER, app TEXT, name TEXT,
    pub TEXT, box TEXT, auth TEXT, operation TEXT, device TEXT);
CREATE TABLE IF NOT EXISTS device (
    id TEXT PRIMARY KEY, uid INTEGER, app TEXT, name TEXT, pub TEXT UNIQUE, box TEXT UNIQUE,
    address INTEGER UNIQUE, created INTEGER, revision INTEGER DEFAULT 1,
    backup INTEGER DEFAULT 0, revoked INTEGER DEFAULT 0, applied INTEGER DEFAULT 0,
    wrapped TEXT, until_at INTEGER DEFAULT 0, network_done INTEGER DEFAULT 0);
CREATE TABLE IF NOT EXISTS owner_session (
    device TEXT PRIMARY KEY, auth TEXT NOT NULL, verified INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS actions (id TEXT PRIMARY KEY, intent TEXT);
"""


class Control:
    def __init__(self, cfg, http):
        self.cfg, self.http = cfg, http
        self.upstream = endpoint(cfg["openlist"])
        self.db = db = database(cfg["database"])
        db.executescript(SCHEMA)
        scope = json.dumps([self.upstream, cfg["home"], cfg["site"], cfg["issuer"], cfg["owner"], cfg.get("prefix","")])
        with db:
            db.execute("INSERT OR IGNORE INTO binding VALUES (1,?)", (scope,))
        if db.execute("SELECT scope FROM binding").fetchone()[0] != scope:
            db.close()
            check(False)
        self.signer = Ed25519PrivateKey.from_private_bytes(base64.b64decode(cfg["signing"]))
        self.addresses = sorted(set(cfg["pool"]) - set(cfg.get("reserved", [])))
        check(all(type(a) is int and 11 <= a <= 254 for a in self.addresses))
        check(len(cfg["agentKey"]) >= 32)
        # 旧 owner 是家庭只读身份，保留数据库绑定和原有登记。
        self.manager = cfg.get("managerId")
        if self.manager is not None:
            check(type(self.manager) is int and self.manager > 0 and self.manager != cfg["owner"])
            self.sessions = Fernet(cfg["sessionKey"].encode())
        else:
            check(len(cfg["ownerKey"]) >= 32 and cfg["ownerKey"] != cfg["agentKey"])
        self.attempts = {}
        self.last_sync = 0

    def network(self, device=None):
        net = self.cfg.get("network")
        trial = self.cfg.get("p2pTrialDevices", [])
        limited = device is not None and isinstance(trial, list) and device in trial
        if not net or (self.cfg.get("p2pVerified") is not True and not limited):
            return None
        required = {"name","peer","subnet"}
        if net["peer"].startswith("wss://"):
            check(set(net) == required | {"peerKey"})
            check(len(base64.b64decode(net["peerKey"], validate=True)) == 32)
        else:
            check(set(net) == required)
        return net

    def issuing(self):
        check(self.cfg.get("issuing", True) is True, 503, "suspended")

    def app(self):
        app = web.Application(middlewares=[errors], client_max_size=65536)
        prefix = self.cfg.get("prefix", "") + VPS
        # 运维探针仅供本机回环使用，公网反代只转发 /nas-api/v1/。
        app.router.add_get("/internal/status", self.status)
        if self.manager is None:
            app.router.add_get(prefix + "/manage", self.manage)
            app.router.add_post(prefix + "/owner", self.owner)
        else:
            app.router.add_post(prefix + "/devices/manage", self.manage_devices)
        for path, handler in [("/login", self.login), ("/devices/register", self.register),
                              ("/devices/current/config", self.config),
                              ("/agent", self.agent)]:
            app.router.add_post(prefix + path, handler)
        return app

    async def status(self, req):
        check(req.remote in ("127.0.0.1", "::1"))
        return reply(syncAge=now()-self.last_sync if self.last_sync else None,
                     issuing=self.cfg.get("issuing",True), network=bool(self.network()))

    async def manage(self, req):
        return web.Response(text=Path(__file__).with_name("manage.html").read_text(),
                            content_type="text/html", headers={"Cache-Control":"no-store",
                            "Content-Security-Policy": "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"})

    def limit(self, req, op, max_count):
        # 公网反代按真实来源额外限流，本机桶限制登录、管理和登记总量。
        bucket = (op, now() // 60)
        self.attempts = {k: v for k, v in self.attempts.items() if k[1] == bucket[1]}
        self.attempts[bucket] = self.attempts.get(bucket, 0) + 1
        check(self.attempts[bucket] <= max_count, 429, "too_many_requests")

    async def account(self, auth):
        async with self.http.get(self.upstream+"/api/me", headers={"Authorization": auth},
                                 allow_redirects=False) as r:
            me = await document(r)
        if self.manager is not None and me.get("id") == self.manager:
            check(type(me["id"]) is int and me.get("disabled") is False
                  and type(me.get("role")) is int and me["role"] == 0
                  and type(me.get("permission")) is int and me["permission"] >= 0
                  and me["permission"] & 8, 403, "owner_required")
        else:
            check(readonly(me) == self.cfg["owner"], 403, "not_bound")
        return me

    async def identify(self, auth, pub=None):
        if self.manager is not None and auth.startswith("nas1."):
            try:
                session = json.loads(self.sessions.decrypt(auth[5:].encode()))
            except InvalidToken:
                check(False, 401, "login_required")
            check(session["home"] == self.cfg["home"] and session["id"] == self.manager
                  and pub and session["key"] == digest(pub.encode()), 403, "owner_required")
            me = await self.account(session["upstream"])
            check(me["id"] == self.manager, 403, "owner_required")
            return me["id"]
        me = await self.account(auth)
        # OpenList 的写令牌本身不能作为家庭管理会话使用。
        check(me["id"] != self.manager, 403, "owner_required")
        return me["id"]

    def owner_session(self, device, auth):
        row = self.device(device)
        session = self.db.execute("SELECT * FROM owner_session WHERE device=?", (device,)).fetchone()
        check(not row["revoked"], 403, "revoked")
        check(session and row["uid"] == self.manager
              and session["auth"] == digest(auth.encode()), 401, "login_required")
        return session

    async def login(self, req):
        self.issuing()
        self.limit(req, "login", 15)
        body = await req.read()
        d = json.loads(body)
        check("Authorization" not in req.headers and d["app"] in ("watch", "downloader"))
        check(isinstance(d["name"], str) and 0 < len(d["name"]) <= 64 and d["name"].isprintable())
        key(d["box"], True)
        proof(self.db, req, d["pub"], "", body)
        fields = {k: d[k] for k in ("username", "password", "otp_code") if k in d}
        check(all(isinstance(fields.get(k), str) and fields[k] for k in ("username","password")))
        async with self.http.post(self.upstream+"/api/auth/login", json=fields,
                                  allow_redirects=False) as r:
            auth = (await document(r))["token"]
        check(isinstance(auth, str) and 0 < len(auth) <= 4096)
        uid = (await self.account(auth))["id"]
        if uid == self.manager:
            check(d.get("appOwner") is True, 403, "upgrade_required")
            payload = dict(home=self.cfg["home"], id=uid, key=digest(d["pub"].encode()), upstream=auth)
            auth = "nas1." + self.sessions.encrypt(json.dumps(payload).encode()).decode()
            check(len(auth) <= 4096, 502, "oversize")
        grant = random_id()
        with self.db:
            self.db.execute("DELETE FROM enroll WHERE expires < ?", (now(),))
            self.db.execute("INSERT INTO enroll VALUES (?,?,?,?,?,?,?,?,NULL,NULL)",
                            (digest(grant.encode()), now()+120, uid, d["app"], d["name"], d["pub"],
                             d["box"], digest(auth.encode())))
        return reply(accountId=uid, owner=uid == self.manager, vpsToken=auth, grant=grant, homeId=self.cfg["home"],
                     site=self.cfg["site"])

    def device(self, did):
        row = self.db.execute("SELECT * FROM device WHERE id=?", (did,)).fetchone()
        check(row, 404, "unknown_device")
        return row

    async def register(self, req):
        self.issuing()
        self.limit(req, "register", 30)
        auth, raw = token(req), await req.read()
        d = json.loads(raw)
        db = self.db
        gid = digest(d["grant"].encode())
        g = db.execute("SELECT * FROM enroll WHERE grant=?", (gid,)).fetchone()
        check(g and g["auth"] == digest(auth.encode()) and g["expires"] > now(), 401, "invalid_grant")
        proof(db, req, g["pub"], auth, raw)
        uid = await self.identify(auth, g["pub"])
        op = d["operation"]
        check(isinstance(op, str) and 16 <= len(op) <= 100)
        with db:
            db.execute("BEGIN IMMEDIATE")
            g = db.execute("SELECT * FROM enroll WHERE grant=?", (gid,)).fetchone()
            check(g and g["uid"] == uid and g["expires"] > now(), 401, "invalid_grant")
            if g["operation"]:
                check(g["operation"] == op, 409, "consumed")
                row = self.device(g["device"])
            else:
                row = db.execute("SELECT * FROM device WHERE pub=?", (g["pub"],)).fetchone()
                if row:
                    check(row["app"] == g["app"] and row["box"] == g["box"])
                    check(not row["revoked"], 403, "revoked")
                    if row["uid"] != uid:
                        check(self.manager is not None and
                              {row["uid"], uid} == {self.manager, self.cfg["owner"]})
                        # 身份切换复用设备和地址，清空写权并让家庭端轮换旧代次。
                        db.execute("""UPDATE device SET uid=?,name=?,revision=revision+1,backup=0,
                                      wrapped=NULL,until_at=0 WHERE id=?""", (uid,g["name"],row["id"]))
                        row = self.device(row["id"])
                else:
                    used = {r[0] for r in db.execute("SELECT address FROM device WHERE address IS NOT NULL")}
                    check(len(used) < self.cfg["maxDevices"], 409, "quota")
                    address = next((a for a in self.addresses if a not in used), None)
                    check(address, 409, "pool_full")
                    did = random_id()
                    try:
                        db.execute("""INSERT INTO device(id,uid,app,name,pub,box,address,created)
                                      VALUES(?,?,?,?,?,?,?,?)""",
                                   (did, uid, g["app"], g["name"], g["pub"], g["box"], address, now()))
                    except sqlite3.IntegrityError:
                        check(False, 409, "duplicate_key")
                    row = self.device(did)
                db.execute("UPDATE enroll SET operation=?,device=? WHERE grant=?", (op,row["id"],gid))
                db.execute("DELETE FROM enroll WHERE pub=? AND grant<>?", (g["pub"],gid))
                db.execute("DELETE FROM owner_session WHERE device=?", (row["id"],))
                if uid == self.manager:
                    db.execute("INSERT INTO owner_session VALUES (?,?,?)",
                               (row["id"],g["auth"],g["expires"]-120))
            check(not row["revoked"], 403, "revoked")
            check(row["uid"] == uid)
        return reply(device=row["id"], address=row["address"])

    async def config(self, req):
        self.issuing()
        auth, raw = token(req), await req.read()
        d = json.loads(raw)
        row = self.device(d["device"])
        proof(self.db, req, row["pub"], auth, raw)
        uid = await self.identify(auth, row["pub"])
        row = self.device(d["device"])
        check(row["uid"] == uid)
        if uid == self.manager:
            self.owner_session(row["id"], auth)
        check(not row["revoked"], 403, "revoked")
        check(d["revision"] <= row["revision"], 409, "version")
        check(d["homeId"] == self.cfg["home"])
        if row["applied"] != row["revision"] or self.last_sync + LEASE <= now():
            return reply(state="pending", revision=row["revision"])
        network = self.network(row["id"])
        # 老版本只支持 UDP，仍可刷新局域网授权。
        if network and "peerKey" in network and d.get("pinnedWss") is not True:
            network = None
        active = network and row["wrapped"] and row["until_at"] > now()
        claims = dict(iss=self.cfg["issuer"], aud=d["homeId"], sub=row["id"], uid=uid,
                      rev=row["revision"], write=bool(row["backup"]), jti=random_id(),
                      iat=now(), exp=now()+90)
        return reply(state="ready", site=self.cfg["site"], homeId=d["homeId"],
                     accountId=uid, owner=uid == self.manager, device=row["id"], address=row["address"],
                     revision=row["revision"], backup=bool(row["backup"]),
                     ticket=jwt.encode(claims, self.signer, algorithm="EdDSA"),
                     network=network if active else None, box=row["wrapped"] if active else None,
                     until=row["until_at"] if active else 0)

    async def owner(self, req):
        self.limit(req, "owner", 20)
        check(secrets.compare_digest(token(req), self.cfg["ownerKey"]))
        d = await req.json()
        # 管理入口每次重新验证所有者，独立管理因子不下发给应用。
        check("session" not in d and d.get("username") and d.get("password"),401,"login_required")
        async with self.http.post(self.upstream+"/api/auth/login", json={
                k:d[k] for k in ("username","password","otp_code") if k in d},
                allow_redirects=False) as r:
            session = (await document(r))["token"]
        check(await self.identify(session) == self.cfg["owner"])
        return self.apply_action(d)

    async def manage_devices(self, req):
        self.limit(req, "manage", 40)
        auth, raw = token(req), await req.read()
        d = json.loads(raw)
        actor = self.device(d["actor"])
        proof(self.db, req, actor["pub"], auth, raw)
        check(actor["uid"] == self.manager and d["homeId"] == self.cfg["home"], 403, "owner_required")
        self.owner_session(actor["id"], auth)
        check(await self.identify(auth, actor["pub"]) == self.manager, 403, "owner_required")
        session = self.owner_session(actor["id"], auth)
        fresh = session["verified"] + 300 > now()
        if d["action"] != "list":
            check(fresh, 401, "reauth_required")
            check(d["action"] != "revoke" or d["device"] != actor["id"], 403, "self_revoke")
        return self.apply_action(d, fresh)

    def apply_action(self, d, fresh=False):
        if d["action"] != "list":
            action, op = d["action"], d["operation"]
            if action == "grant":
                self.issuing()
            check(action in ("revoke", "grant", "withdraw") and 16 <= len(op) <= 100)
            intent = json.dumps([d["device"], action, d["revision"]])
            with self.db:
                old = self.db.execute("SELECT intent FROM actions WHERE id=?", (op,)).fetchone()
                if old:
                    check(old[0] == intent, 409, "conflict")
                else:
                    row = self.device(d["device"])
                    check(not row["revoked"] and row["revision"] == d["revision"],409,"version")
                    check(action == "revoke" or row["app"] == "downloader")
                    self.db.execute("""UPDATE device SET revision=revision+1, backup=?, revoked=?,
                                        wrapped=NULL, until_at=0 WHERE id=?""",
                                    (action=="grant", action=="revoke", row["id"]))
                    if action == "revoke":
                        self.db.execute("DELETE FROM owner_session WHERE device=?", (row["id"],))
                    self.db.execute("INSERT INTO actions VALUES (?,?)", (op, intent))
        return reply(fresh=fresh, devices=[dict(id=r["id"],name=r["name"],app=r["app"],created=r["created"],
                   fingerprint=digest(r["pub"].encode())[:16],revision=r["revision"],
                   backup=bool(r["backup"]),root="/BlitzDownloader",
                   state=("revoked" if r["network_done"] else "revoking") if r["revoked"]
                   else ("active" if r["applied"]==r["revision"] else "pending"))
                   for r in self.db.execute("SELECT * FROM device ORDER BY created")])

    async def agent(self, req):
        check(secrets.compare_digest(token(req), self.cfg["agentKey"]))
        d = await req.json()
        check(d["homeId"] == self.cfg["home"])
        with self.db:
            for a in d["acks"]:
                row = self.device(a["device"])
                if row["revision"] != a["revision"] or row["network_done"]:
                    continue
                if row["revoked"]:
                    if a["business"] is True and a["network"] is True:
                        self.db.execute("""UPDATE device SET applied=revision,network_done=1,
                                            address=NULL WHERE id=?""", (row["id"],))
                elif a["business"] is True:
                    self.db.execute("UPDATE device SET applied=revision,wrapped=?,until_at=? WHERE id=?",
                                    (a.get("wrapped"), a.get("until",0), row["id"]))
        self.last_sync = now()
        rows = self.db.execute("""SELECT id,uid,pub,box,app,revision,backup,revoked FROM device
                                  WHERE network_done=0 ORDER BY revoked DESC,backup ASC""")
        devices = [dict(r) for r in rows]
        enabled = self.cfg.get("issuing", True) is True
        network = enabled and bool(self.network())
        # 试用范围只按服务端分配的安装 ID 选择。老 Agent 忽略此字段并维持局域网模式。
        trial = [] if network or not enabled else [
            r["id"] for r in devices if not r["revoked"] and self.network(r["id"])]
        return reply(homeId=d["homeId"], devices=devices, leaseUntil=now()+LEASE,
                     network=network, networkTrial=trial)
