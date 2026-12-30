"""家庭私网接入。上游令牌、WebDAV 账号和真实下载地址全部留在本机。"""
import asyncio
import base64
import json
import re
from urllib.parse import quote, unquote, urlsplit

import jwt
from aiohttp import web
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from yarl import URL

from protocol import (HOME, check, consume, digest, document, endpoint, errors, now,
                      proof, random_id, readonly, reply, token)

LIB = r"/BlitzDownloader/v1/[A-Za-z0-9_-]{1,80}"
PUBLIC = re.compile(LIB + r"/(commits/[1-9]\d{0,18}-[a-zA-Z0-9_-]{1,80}\.json|"
                    r"versions/[a-zA-Z0-9_-]{1,80}/catalog\.json|"
                    r"media/[a-f0-9]{2}/[a-f0-9]{64}(-[a-f0-9-]+)?\.(mp4|webp|jpg|png|jpeg|heic|heif|avif|gif))")
VIDEO = re.compile(r".+\.(mp4|mov|m4v|mkv|avi|ts|webm|mpg|mpeg|flv|wmv|m2ts)",re.I)


def valid(path):
    return (isinstance(path,str) and path.startswith("/") and len(path) <= 4096 and
            all(p not in ("", ".", "..") for p in path[1:].split("/")) and
            all(ord(c)>=32 and c not in "\\:%?#;\x7f\ufffd" for c in path))


def public_file(path,sources):
    if not valid(path):
        return False
    if "BlitzDownloader" in sources and PUBLIC.fullmatch(path):
        return True
    for src in set(sources) & {"Media","Collections"}:
        kind = src.lower()
        if (path.startswith("/"+src+"/") and VIDEO.fullmatch(path) or
                path.startswith("/.blitz/indexes/"+kind+"/") and path.endswith(".json") or
                re.fullmatch(r"/\.blitz/thumbnails/"+kind+r"/[a-f0-9]{64}\.jpg",path)):
            return True
    return False


class Gateway:
    def __init__(self, agent):
        self.agent, self.cfg, self.http = agent,agent.cfg,agent.http
        self.public = Ed25519PublicKey.from_public_bytes(base64.b64decode(self.cfg["verification"]))
        self.up = endpoint(self.cfg["openlist"])
        self.sessions = {}
        self.links = {}
        self.reader = None
        self.playlists = None
        if "playlists" in self.cfg:
            from playlists import Playlists
            self.playlists = Playlists(self.cfg)

    def app(self):
        a = web.Application(middlewares=[errors],client_max_size=65536)
        if self.playlists:
            a.cleanup_ctx.append(self.playlists.lifetime)
        a.router.add_post(HOME+"/session",self.exchange)
        a.router.add_route("*", HOME+"/{path:.*}",self.handle)
        return a

    async def exchange(self, req):
        body = await req.read()
        try:
            claims = jwt.decode(json.loads(body)["ticket"], self.public, algorithms=["EdDSA"],
                                issuer=self.cfg["issuer"], audience=self.cfg["home"],
                                options={"require":["exp","iat","sub","jti","aud","iss"]})
        except jwt.InvalidTokenError:
            check(False,401,"invalid_ticket")
        grant = self.agent.current(claims["sub"])
        r = grant.row
        check(r["uid"] == claims["uid"] and r["revision"] == claims["rev"]
              and bool(r["backup"]) == claims["write"])
        proof(self.agent.db,req,r["pub"],"",body)
        consume(self.agent.db,"ticket:"+claims["jti"],claims["exp"])
        secret = random_id()
        expiry = min(now()+240,grant.deadline)
        self.sessions = {k:v for k,v in self.sessions.items() if v[1] > now() and v[0].deadline > now()}
        self.sessions[digest(secret.encode())] = (grant,expiry)
        return reply(session=secret,expires=expiry)

    async def handle(self, req):
        auth = token(req)
        entry = self.sessions.get(digest(auth.encode()))
        check(entry and entry[1] > now(),401,"session_expired")
        g = entry[0]
        check(g is self.agent.current(g.row["id"]))
        path = req.path[len(HOME):]
        if path == "/logout" and req.method == "POST":
            proof(self.agent.db,req,g.row["pub"],auth,await req.read())
            self.sessions.pop(digest(auth.encode()),None)
            return reply(closed=True)
        check(req.raw_path.startswith(HOME+"/") and not re.search(r"(?i)%2f|%5c",req.raw_path))
        task = asyncio.current_task()
        g.calls.add(task)
        try:
            if path.startswith("/watch-api/"):
                check(self.playlists is not None)
                return await self.playlists.handle(self, entry, req, auth)
            proof(self.agent.db,req,g.row["pub"],auth)
            if path.startswith("/dav/"):
                return await self.dav(req,path,g)
            check(g.row["app"] == "watch")
            if path == "/api/me" and req.method == "GET":
                return reply(code=200,data=dict(id=g.row["uid"],role=0,permission=1,disabled=False))
            if path in ("/api/fs/list","/api/fs/get") and req.method == "POST":
                return await self.metadata(req,path,g)
            if path.startswith("/d/") and req.method=="GET":
                info = self.links.get(req.query.get("sign"))
                check(info and info[0] == g.row["id"] and info[1] == path[2:] and info[2] > now())
                return await self.forward(req,g,info[3],{},None)
            check(False)
        finally:
            g.calls.discard(task)

    async def reader_token(self):
        if self.reader is None:
            async with self.http.post(self.up+"/api/auth/login",json=self.cfg["read"],
                                      allow_redirects=False) as res:
                self.reader = (await document(res))["token"]
        headers={"Authorization":self.reader}
        async with self.http.get(self.up+"/api/me",headers=headers,allow_redirects=False) as res:
            readonly(await document(res))
        return headers

    async def metadata(self, req,path,g):
        q = await req.json()
        p = q["path"]
        roots = self.cfg["sources"]
        listing = path.endswith("list")
        check(valid(p))
        body = {"path":p}
        if listing:
            check(p == "/.blitz/indexes" or "BlitzDownloader" in roots and
                  (p == "/BlitzDownloader/v1" or re.fullmatch(LIB+"(/commits)?",p)))
            check(type(q["page"]) is int and 1 <= q["page"] <= 10000)
            body.update(page=q["page"],per_page=200,refresh=False)
        else:
            check(public_file(p,roots))
        try:
            headers = await self.reader_token()
            async with self.http.post(self.up+path,headers=headers,json=body,allow_redirects=False) as r:
                data = await document(r,1024*1024)
        except Exception:
            self.reader = None
            raise
        if listing:
            items = [{k:e.get(k) for k in ("name","size","is_dir","modified")}
                     for e in (data["content"] or [])]
            total = data["total"]
            if p == "/.blitz/indexes":
                items = [e for e in items if e["name"] in [s.lower() for s in roots if s in ("Media","Collections")]]
                total = len(items)
            elif re.fullmatch(LIB,p):
                items = [e for e in items if e["name"] == "commits" and e["is_dir"] is True]
                total = len(items)
            return reply(code=200,data=dict(content=items,total=total))
        raw = urlsplit(data["raw_url"])
        upstream = urlsplit(self.up)
        check(not raw.fragment and not raw.username and not raw.password and not raw.path.startswith("//"))
        check((not raw.netloc and not raw.scheme) or (raw.scheme,raw.netloc) in
              ((upstream.scheme,upstream.netloc),("https",urlsplit(self.cfg["site"]).netloc)))
        check(unquote(raw.path) in ("/d/"+p[1:],"/p/"+p[1:]) and raw.query and data["is_dir"] is False)
        self.links = {k:v for k,v in self.links.items() if v[2]>now()}
        check(len(self.links)<10000,429,"too_many_links")
        sign = random_id()
        self.links[sign] = (g.row["id"],p,now()+180,self.up+raw.path+"?"+raw.query)
        return reply(code=200,data=dict(is_dir=False,size=data["size"],name=p.split("/")[-1],
                         raw_url="/d"+quote(p)+"?sign="+sign))

    async def dav(self,req,path,g):
        check(g.row["app"]=="downloader" and g.row["backup"] and not req.query_string)
        if path == "/dav/.blitz-sha256-v1":
            raise web.HTTPNotFound()
        check(path == "/dav/" or valid(path) and (path=="/dav/v1" or path.startswith("/dav/v1/")))
        check(req.method in ("GET","HEAD","PROPFIND","MKCOL","PUT"))
        check(path!="/dav/" or req.method=="PROPFIND")
        check(req.content_length is None or req.content_length <= 2147483648)
        user,password = self.cfg["dav"]
        check(user and ":" not in user and password)
        headers={"Authorization":"Basic "+base64.b64encode(f"{user}:{password}".encode()).decode()}
        body = None
        if req.method=="PROPFIND":
            check(req.headers.get("Depth")=="1")
            headers.update(Depth="1",**{"Content-Type":"application/xml"})
            body = b'<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>'
        if req.method=="PUT":
            check(path.startswith("/dav/v1/") and req.headers.get("If-None-Match")=="*"
                  and req.content_length is not None)
            headers.update({"If-None-Match":"*","Content-Length":str(req.content_length)})
            body = req.content.iter_chunked(65536)
        return await self.forward(req,g,self.up+quote(path),headers,body)

    async def forward(self,req,g,url,headers,body):
        headers["Accept-Encoding"]="identity"
        if "Range" in req.headers:
            check(req.method=="GET" and re.fullmatch(r"bytes=\d+-\d*",req.headers["Range"]))
            headers["Range"]=req.headers["Range"]
        async with self.http.request(req.method,URL(url,encoded=True),data=body,headers=headers,
                                     allow_redirects=False) as resp:
            if resp.status>=300:
                check(resp.status>=400,502,"redirect")
                return web.Response(status=resp.status,headers={"Cache-Control":"no-store"})
            out = {k:v for k,v in resp.headers.items() if k.lower() in
                   ("content-type","content-range","accept-ranges","etag","last-modified","content-length")}
            out["Cache-Control"]="no-store"
            stream=web.StreamResponse(status=resp.status,headers=out)
            await stream.prepare(req)
            async for chunk in resp.content.iter_chunked(65536):
                if g.deadline<=now():
                    req.transport.close()
                    break
                await stream.write(chunk)
            return stream
