import asyncio
import base64
import io
import json
import resource
import secrets
import ssl
import subprocess
import tempfile
from pathlib import Path

from aiohttp import web, ClientSession, TCPConnector, ClientPayloadError, ClientConnectionError
from aiohttp.test_utils import TestServer
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives import hashes

from protocol import HOME, now, random_id
from agent import Agent
from gateway import Gateway
import test_control as base


class FakeNetwork:
    def __init__(self):
        self.active = {}
        self.offline = False

    async def issue(self, ident, lifetime):
        self.active[ident] = base64.b64encode(secrets.token_bytes(32)).decode()
        return self.active[ident]

    async def revoke(self, ident):
        if self.offline:
            raise OSError()
        self.active.pop(ident,None)


class GatewayTest(base.ControlTest):
    # 仅复用 VPS 替身和测试客户端。
    test_identity = test_parallel = test_owner = test_proof = None

    async def asyncSetUp(self):
        await super().asyncSetUp()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.file = self.root/"item"
        self.media = bytes(range(256))*8192
        self.reader = "/Media/demo.mp4"
        self.streaming = asyncio.Event()
        self.resume = asyncio.Event()
        async def handler(r):
            if r.path == "/api/auth/login":
                return web.json_response(dict(code=200,data=dict(token="local-only")))
            if r.path.startswith("/api/"):
                self.assertEqual(r.headers.get("Authorization"),"local-only")
                if r.path == "/api/me":
                    return web.json_response(dict(code=200,data=self.me))
                q = await r.json()
                if "page" in q:
                    assert q["refresh"] is False
                    return web.json_response(dict(code=200,data=dict(total=2,content=[
                        dict(name="media",is_dir=True),dict(name="collections",is_dir=True)])))
                raw = "/d"+q["path"]+"?sign=upstream-only"
                if "external" in raw:
                    raw = "https://evil.invalid"+raw
                return web.json_response(dict(code=200,data=dict(size=len(self.media),
                                                                   is_dir=False,raw_url=raw)))
            if r.path.startswith("/d/"):
                assert r.query["sign"] == "upstream-only"
                if r.headers.get("Range"):
                    a,b = map(int,r.headers["Range"][6:].split("-"))
                    return web.Response(status=206,body=self.media[a:b+1],
                                        headers={"Content-Range":f"bytes {a}-{b}/{len(self.media)}"})
                out=web.StreamResponse()
                await out.prepare(r)
                await out.write(b"first")
                self.streaming.set()
                await self.resume.wait()
                return out
            assert r.path.startswith("/dav/") and r.headers["Authorization"].startswith("Basic ")
            if r.method == "PROPFIND":
                assert r.headers["Depth"]=="1"
                return web.Response(status=207,body=b"<multistatus/>")
            if r.method == "MKCOL":
                return web.Response(status=201)
            if r.method == "PUT":
                assert r.headers["If-None-Match"]=="*"
                if self.file.exists():
                    return web.Response(status=412)
                with self.file.open("xb") as f:
                    async for part in r.content.iter_chunked(65536):
                        f.write(part)
                if r.path.endswith("lost"):
                    r.transport.close()
                return web.Response(status=201)
            return web.Response(body=self.file.read_bytes())
        upstream=web.Application()
        upstream.router.add_route("*","/{path:.*}",handler)
        local=TestServer(upstream)
        await local.start_server()
        self.addAsyncCleanup(local.close)
        vc = self.cfg
        vc["p2pVerified"] = True
        vc["network"] = {"name":"test","peer":"udp://192.0.2.1:11010","subnet":"10.1.3"}
        cfg = dict(database=str(self.root/"local.db"),verification=base64.b64encode(
            self.signer.public_key().public_bytes_raw()).decode(),home="house",issuer="vps-test",
            openlist=str(local.make_url("/")),site=vc["site"],sources=["Media","BlitzDownloader"],
            vps=str(self.web.make_url("/files")),agentKey=vc["agentKey"],
            read={"username":"local","password":"mock"},dav=["backup","mock"])
        self.native=FakeNetwork()
        self.agent=Agent(cfg,self.http,self.native)
        self.addCleanup(self.agent.db.close)
        self.configure_home(cfg)
        self.gateway=Gateway(self.agent)
        cert,key = self.root/"cert",self.root/"key"
        subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256",
                        "-nodes","-days","1","-subj","/CN=localhost","-addext","subjectAltName=IP:127.0.0.1,DNS:nas.example.org",
                        "-keyout",key,"-out",cert],check=True,capture_output=True)
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cert,key)
        self.tls = ctx
        self.home=TestServer(self.gateway.app(),scheme="https")
        await self.home.start_server(ssl=ctx)
        self.addAsyncCleanup(self.home.close)
        self.client=ClientSession(connector=TCPConnector(ssl=ssl.create_default_context(cafile=str(cert))))
        self.addAsyncCleanup(self.client.close)

    def configure_home(self, cfg):
        pass

    async def setup_device(self,app="watch"):
        self.c.info["app"]=app
        reg=await self.request("/devices/register",await self.enroll(self.c))
        self.did=reg["device"]
        if app=="downloader":
            await self.action("grant",1)
        return await self.refresh()

    async def action(self,action,revision):
        data=dict(username="test",password="synthetic",device=self.did,action=action,
                  operation=random_id(),revision=revision)
        await self.request("/owner",data,self.cfg["ownerKey"])

    async def refresh(self):
        for _ in range(2):
            await self.agent.sync()
        conf=await self.request("/devices/current/config",dict(device=self.did,homeId="house",revision=0))
        self.ticket=conf["ticket"]
        return conf

    async def go(self,method,path,body=None,expect=200,c=None,**headers):
        raw = json.dumps(body).encode() if isinstance(body,dict) else body
        auth = "" if path=="/session" else self.session
        signed = not auth or path == "/logout" or path.startswith("/watch-api/")
        h=(c or self.c).headers(method,HOME+path,auth,(raw or b"") if signed else b"")
        h.update(headers)
        async with self.client.request(method,self.home.make_url(HOME+path),data=raw,headers=h) as r:
            self.assertEqual(r.status,expect,path.split("?")[0])
            return await r.read()

    async def exchange(self):
        self.session=json.loads(await self.go("POST","/session",dict(ticket=self.ticket)))["session"]

    async def test_grants(self):
        cfg=await self.setup_device()
        old=cfg["box"]
        self.assertEqual(old,(await self.refresh())["box"])
        encrypted=base64.b64decode(old)
        oaep=padding.OAEP(mgf=padding.MGF1(hashes.SHA1()),algorithm=hashes.SHA256(),label=None)
        self.assertIn(self.c.box.decrypt(encrypted,oaep).decode(),self.native.active.values())
        other=base.Client()
        with self.assertRaises(ValueError):
            other.box.decrypt(encrypted,oaep)
        await self.go("POST","/session",dict(ticket=self.ticket),401,c=other)
        await self.exchange()
        await self.go("POST","/session",dict(ticket=self.ticket),409)
        await self.go("GET","/api/me",expect=401,c=other)
        import jwt
        claims=jwt.decode(self.ticket,options={"verify_signature":False})
        for k,v in (("aud","other"),("exp",now()-1),("rev",0)):
            altered=jwt.encode({**claims,k:v},self.signer,algorithm="EdDSA")
            await self.go("POST","/session",dict(ticket=altered),403 if k=="rev" else 401)
        with self.agent.db:
            self.agent.db.execute("UPDATE issued SET until_at=0")
        self.assertNotEqual(old,(await self.refresh())["box"])
        self.assertEqual(len(self.native.active),1)
        await self.action("revoke",1)
        self.native.offline=True
        with self.assertRaises(OSError):
            await self.agent.sync()
        self.assertNotIn(self.did,self.agent.live)
        self.assertIsNotNone(self.control.device(self.did)["address"])
        self.native.offline=False
        await self.agent.sync()
        await self.agent.sync()
        self.assertFalse(self.native.active)
        self.assertIsNone(self.control.device(self.did)["address"])

    async def test_other_installation(self):
        await self.setup_device()
        await self.exchange()
        car = self.c,self.did,self.session
        self.c = base.Client()
        await self.setup_device()
        await self.exchange()
        phone = self.c,self.did,self.session
        self.c,self.did,self.session = car
        await self.action("revoke",1)
        self.native.offline=True
        with self.assertRaises(OSError):
            await self.agent.sync()
        await self.go("GET","/api/me",expect=403)
        self.c,self.did,self.session = phone
        await self.go("GET","/api/me")
        self.native.offline=False
        await self.refresh()
        self.assertIsNone(self.control.device(car[1])["address"])
        self.assertIsNotNone(self.control.device(phone[1])["address"])
        await self.go("GET","/api/me")
        await self.go("POST","/logout",{})
        await self.go("GET","/api/me",expect=401)

    async def test_lease_expiry(self):
        await self.setup_device()
        await self.exchange()
        old = self.agent.current(self.did)
        old.deadline = now()-1
        await self.go("GET","/api/me",expect=403)
        await self.agent.sync()
        await self.go("GET","/api/me",expect=403)
        self.control.last_sync = 0
        conf = await self.request("/devices/current/config",dict(device=self.did,homeId="house",revision=1))
        self.assertEqual(conf["state"],"pending")
        await self.refresh()
        await self.exchange()
        await self.go("GET","/api/me")

    async def test_limited_network(self):
        self.cfg["p2pVerified"] = False
        self.cfg["p2pTrialDevices"] = ["other-install"]
        self.assertIsNone((await self.setup_device())["network"])
        self.assertFalse(self.native.active)
        self.cfg["p2pTrialDevices"] = [self.did]
        self.assertIsNotNone((await self.refresh())["network"])
        self.assertEqual(len(self.native.active), 1)
        self.assertIsNone(self.control.network())
        self.cfg["p2pTrialDevices"] = []
        self.assertIsNone((await self.refresh())["network"])
        self.assertFalse(self.native.active)

    async def test_wss_capability(self):
        self.cfg["network"].update(peer="wss://vps.test/nas-coord/v1",
                                   peerKey=base64.b64encode(bytes(range(32))).decode())
        old = await self.setup_device()
        self.assertEqual(old["state"], "ready")
        self.assertIsNone(old["network"])
        self.assertIsNone(old["box"])
        new = await self.request("/devices/current/config",
            dict(device=self.did, homeId="house", revision=1, pinnedWss=True))
        self.assertEqual(new["network"], self.cfg["network"])
        self.assertTrue(new["box"])

    async def test_rollback(self):
        self.cfg["p2pVerified"]=False
        cfg=await self.setup_device()
        self.assertIsNone(cfg["network"])
        self.assertFalse(self.native.active)
        await self.exchange()
        self.cfg["issuing"]=False
        await self.request("/login",self.c.info,"",status=503)
        await self.request("/devices/current/config",dict(device=self.did,homeId="house",revision=1),status=503)
        await self.action("revoke",1)
        await self.agent.sync()
        await self.agent.sync()
        self.assertTrue(self.control.device(self.did)["network_done"])
        await self.go("GET","/api/me",expect=403)
        await self.home.close()
        await self.web.close()
        async with self.http.get(self.control.upstream+"/api/me",headers={"Authorization":"readonly"}) as res:
            self.assertEqual(res.status,200)
        self.assertFalse(self.file.exists())

    async def test_sources(self):
        self.agent.cfg["sources"].append("Collections")
        await self.setup_device()
        await self.exchange()
        for path in ["/BlitzDownloader/v1","/BlitzDownloader/v1/demo","/BlitzDownloader/v1/demo/commits"]:
            await self.go("POST","/api/fs/list",dict(path=path,page=1))
        await self.go("POST","/api/fs/list",dict(path="/BlitzDownloader/v1/demo/versions",page=1),403)
        for path in ["/Collections/a.mp4","/.blitz/indexes/media/manifest.json",
                     "/.blitz/thumbnails/collections/"+"a"*64+".jpg",
                     "/BlitzDownloader/v1/demo/commits/1-v.json",
                     "/BlitzDownloader/v1/demo/versions/v/catalog.json",
                     "/BlitzDownloader/v1/demo/media/ab/"+"ab"*32+".mp4"]:
            meta=await self.go("POST","/api/fs/get",dict(path=path))
            url=json.loads(meta)["data"]["raw_url"]
            self.assertEqual(await self.go("GET",url,expect=206,Range="bytes=3-6"),self.media[3:7])

    async def test_play(self):
        await self.setup_device()
        await self.exchange()
        listing=await self.go("POST","/api/fs/list",dict(path="/.blitz/indexes",page=1))
        self.assertEqual(json.loads(listing)["data"]["total"],1)
        for p in ("/Documents/x","/Collections/x.mp4","/Media/../x","/BlitzDownloader/v1/x/versions/x/db.enc",
                  "/Media/external.mp4"):
            await self.go("POST","/api/fs/get",dict(path=p),403)
        async def link():
            body=await self.go("POST","/api/fs/get",dict(path=self.reader))
            self.assertNotIn(b"upstream-only",body)
            return json.loads(body)["data"]["raw_url"]
        path=await link()
        self.assertNotEqual(path,await link())
        async def part(start):
            data=await self.go("GET",path,expect=206,Range=f"bytes={start}-{start+262143}")
            self.assertEqual(self.media[start:start+262144],data)
        await asyncio.gather(*(part(i*262144) for i in range(8)))
        print("并发 8 × 256 KiB，进程峰值 ru_maxrss",resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)
        await self.go("PUT","/dav/v1/obj",b"test",403)
        await self.go("GET",path.replace("demo","changed"),expect=403)
        req=self.home.make_url(HOME+path)
        async with self.client.get(req,headers=self.c.headers("GET",HOME+path,self.session,b"")) as r:
            self.assertEqual(await r.content.readexactly(5),b"first")
            await self.action("revoke",1)
            await self.agent.sync()
            self.resume.set()
            self.assertFalse(self.agent.live)
            with self.assertRaises((ClientPayloadError, ClientConnectionError)):
                await asyncio.wait_for(r.read(),2)
        await self.go("GET",path,expect=403)

    async def test_webdav(self):
        await self.setup_device("downloader")
        await self.exchange()
        await self.go("PROPFIND","/dav/",expect=207,Depth="1")
        self.assertFalse(self.file.exists())
        await self.go("MKCOL","/dav/v1",expect=201)
        await self.go("PUT","/dav/v1/obj",b"x",403)
        for p in ("/dav/Other","/dav/v1x/other"):
            await self.go("PUT",p,b"x",403,**{"If-None-Match":"*"})
        path="/dav/v1/lost"
        data=self.media
        await self.go("PUT",path,io.BytesIO(data),503,**{"If-None-Match":"*"})
        self.assertEqual(await self.go("GET",path),data)
        await self.go("PUT",path,b"two",412,**{"If-None-Match":"*"})
        self.assertEqual(self.file.read_bytes(),data)
        await self.go("DELETE",path,expect=403)
        await self.action("withdraw",2)
        await self.refresh()
        await self.exchange()
        await self.go("PUT",path,b"two",403,**{"If-None-Match":"*"})
