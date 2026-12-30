import asyncio
import base64
import json
import tempfile
import unittest
from pathlib import Path

from aiohttp import web, ClientSession, CookieJar
from aiohttp.test_utils import TestClient, TestServer
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa, ed25519
from control import Control
from protocol import VPS, digest, random_id, now, seal


def public(private):
    return base64.b64encode(private.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode()


class Client:
    def __init__(self):
        self.sign = ec.generate_private_key(ec.SECP256R1())
        self.box = rsa.generate_private_key(65537, 2048)
        self.pub = public(self.sign)
        self.info = dict(pub=self.pub, box=public(self.box), app="watch", name="测试设备",
                         username="test", password="synthetic")

    def headers(self, method, path, auth, raw, nonce=None):
        nonce = nonce or random_id()
        stamp = str(now())
        txt = "\n".join([method, path, stamp, nonce, digest(auth.encode()), digest(raw)])
        sig = self.sign.sign(txt.encode(), ec.ECDSA(hashes.SHA256()))
        return {"X-Time": stamp, "X-Nonce": nonce, "X-Proof": base64.b64encode(sig).decode(),
                "Content-Type": "application/json", **({"Authorization": auth} if auth else {})}


class ControlTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.http = ClientSession(cookie_jar=CookieJar(unsafe=False))
        self.addAsyncCleanup(self.http.close)
        self.me = dict(id=4, role=0, permission=1, disabled=False)
        self.redirect = False
        self.writer = dict(id=7, role=0, permission=776, disabled=False)

        async def login(r):
            if self.redirect:
                raise web.HTTPFound("/unsafe")
            body = await r.json()
            assert set(body) == {"username","password"}
            return web.json_response(dict(code=200,data=dict(
                token="write-upstream" if body["username"]=="writer" else "readonly")))

        async def identity(r):
            if r.headers.get("Authorization") == "write-upstream":
                return web.json_response(dict(code=200,data=self.writer))
            if r.headers.get("Authorization") != "readonly":
                raise web.HTTPUnauthorized()
            return web.json_response(dict(code=200,data=self.me))

        mock = web.Application()
        mock.router.add_post("/files/api/auth/login", login)
        mock.router.add_get("/files/api/me", identity)
        upstream = TestServer(mock)
        await upstream.start_server()
        self.addAsyncCleanup(upstream.close)
        self.signer = ed25519.Ed25519PrivateKey.generate()
        self.cfg = dict(database=str(Path(tmp.name)/"vps.db"), prefix="/files",
                        ownerKey=random_id(),agentKey=random_id(),issuer="vps-test",
                        home="house", site="https://nas.example.org:5245/",owner=4,
                        signing=base64.b64encode(self.signer.private_bytes_raw()).decode(),
                        openlist=str(upstream.make_url("/files")),pool=[11,12,13,14],
                        reserved=[12],maxDevices=8)
        if getattr(self,"with_manager",False):
            from cryptography.fernet import Fernet
            self.cfg.pop("ownerKey")
            self.cfg.update(managerId=7,sessionKey=Fernet.generate_key().decode())
        self.control = Control(self.cfg, self.http)
        self.addCleanup(self.control.db.close)
        self.web = TestClient(TestServer(self.control.app()))
        await self.web.start_server()
        self.addAsyncCleanup(self.web.close)
        self.c = Client()

    async def request(self, route, body, auth="readonly", status=200, c=None, nonce=None):
        path = "/files"+VPS+route
        raw = json.dumps(body).encode()
        h = (c or self.c).headers("POST", path, auth, raw, nonce)
        async with self.web.post(path,data=raw,headers=h,allow_redirects=False) as r:
            data = await r.json()
            self.assertEqual(r.status,status, data.get("code"))
            self.assertEqual(r.headers["Cache-Control"],"no-store")
            return data

    async def enroll(self,c):
        d = await self.request("/login",c.info,"",c=c)
        return dict(grant=d["grant"],operation=random_id())

    async def test_identity(self):
        for k,v in [("disabled",True),("role",1),("role",2),("permission",8),("id",9)]:
            old = self.me[k]
            self.me[k] = v
            await self.request("/login",self.c.info,"",403)
            self.me[k] = old
        await self.request("/login",self.c.info,status=403)
        self.redirect = True
        await self.request("/login",self.c.info,"",503)

    async def test_proof(self):
        d = await self.enroll(self.c)
        await self.request("/devices/register",d,c=Client(),status=401)
        nonce = random_id()
        first = await self.request("/devices/register",d,nonce=nonce)
        await self.request("/devices/register",d,status=409,nonce=nonce)
        self.assertEqual(first,await self.request("/devices/register",d))
        await self.request("/devices/register",dict(d,operation=random_id()),status=409)
        await self.request("/devices/register",d,"expired",401)
        await self.request("/devices/current/config",dict(device=first["device"],revision=0,
                                                         homeId="other"),status=403)
        self.c.info["pub"] = public(Client().sign)
        await self.request("/login",self.c.info,"",401)

    async def test_parallel(self):
        async def create(c):
            return await self.request("/devices/register",await self.enroll(c),c=c)
        rows = await asyncio.gather(*[create(Client()) for _ in range(3)])
        self.assertEqual({r["address"] for r in rows},{11,13,14})
        await self.request("/devices/register",await self.enroll(self.c),status=409)
        self.cfg["maxDevices"] = 3
        await self.request("/devices/register",await self.enroll(self.c),status=409)
        other = Control(self.cfg,self.http)
        self.addCleanup(other.db.close)
        self.assertEqual(other.device(rows[0]["device"])["address"],rows[0]["address"])
        with self.assertRaises(Exception):
            Control(dict(self.cfg,home="wrong"),self.http)
        for _ in range(10):
            await self.enroll(self.c)
        await self.request("/login",self.c.info,"",429)

    async def test_owner(self):
        self.c.info["app"]="downloader"
        reg=await self.request("/devices/register",await self.enroll(self.c))
        other=Client()
        await self.request("/devices/register",await self.enroll(other),c=other)
        action=dict(device=reg["device"],username="test",password="synthetic",action="grant",
                    revision=1,operation=random_id())
        await self.request("/owner",action,status=403)
        owner=self.cfg["ownerKey"]
        await self.request("/owner",dict(action,session="invalid"),owner,401)
        devs=(await self.request("/owner",action,owner))["devices"]
        self.assertEqual(len(set(r["fingerprint"] for r in devs)),2)
        self.assertEqual(sum(r["backup"] for r in devs),1)
        agent=self.cfg["agentKey"]
        conf=dict(device=reg["device"],revision=1,homeId="house")
        check=await self.request("/devices/current/config",conf)
        self.assertEqual(check["state"],"pending")
        await self.request("/agent",dict(homeId="house",acks=[
            dict(device=reg["device"],revision=2,business=True)]),agent)
        self.assertTrue((await self.request("/devices/current/config",conf))["backup"])
        await self.request("/devices/current/config",dict(conf,revision=10),status=409)
        revoke=dict(action,action="revoke",operation=random_id(),revision=2)
        for _ in range(2):
            rows=(await self.request("/owner",revoke,owner))["devices"]
            self.assertIn("revoking",[r["state"] for r in rows])
        await self.request("/devices/current/config",conf,status=403)
        await self.request("/devices/register",await self.enroll(self.c),status=403)
        other=Control(self.cfg,self.http)
        self.addCleanup(other.db.close)
        self.assertTrue(other.device(reg["device"])["revoked"])
        self.assertIsNotNone(other.device(reg["device"])["address"])
