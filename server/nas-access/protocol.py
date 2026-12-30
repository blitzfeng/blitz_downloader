"""账号控制接口。每个进程只服务显式配置的一处家庭。"""
import base64
import hashlib
import json
import secrets
import sqlite3
import time
from urllib.parse import urlsplit

from aiohttp import web
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa, padding

VPS = "/nas-api/v1"
HOME = "/nas-access/v1"
LEASE = 300
WINDOW = 60
READ_BITS = 1 | 2 | 256 | 1024 | 4096


def now():
    return int(time.time())


def random_id():
    return secrets.token_urlsafe(24)


def digest(data):
    return hashlib.sha256(data).hexdigest()


class Denied(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code


def check(ok, status=403, code="forbidden"):
    if not ok:
        raise Denied(status, code)


def reply(**data):
    return web.json_response(data, headers={"Cache-Control": "no-store"})


@web.middleware
async def errors(request, handler):
    try:
        return await handler(request)
    except Denied as e:
        status, code = e.status, e.code
    except web.HTTPException as e:
        status, code = e.status, "invalid_request"
    except (KeyError, TypeError, ValueError, InvalidSignature):
        status, code = 400, "invalid_request"
    except Exception:
        # 不回传上游异常、路径、命令行或认证材料。
        status, code = 503, "unavailable"
    return web.json_response({"code": code}, status=status, headers={"Cache-Control": "no-store"})


def endpoint(base):
    u = urlsplit(base)
    check(u.hostname and not (u.username or u.password or u.query or u.fragment)
          and (u.scheme == "https" or (u.scheme == "http" and u.hostname in ("127.0.0.1", "::1"))))
    return base.rstrip("/")


def key(encoded, encryption=False):
    check(isinstance(encoded, str) and len(encoded) <= 1024)
    obj = serialization.load_der_public_key(base64.b64decode(encoded, validate=True))
    if encryption:
        check(isinstance(obj, rsa.RSAPublicKey) and obj.key_size == 2048)
    else:
        check(isinstance(obj, ec.EllipticCurvePublicKey) and isinstance(obj.curve, ec.SECP256R1))
    check(base64.b64encode(obj.public_bytes(serialization.Encoding.DER,
          serialization.PublicFormat.SubjectPublicKeyInfo)).decode() == encoded)
    return obj


def seal(device, secret):
    # Android API 24 的 Keystore 使用 MGF1-SHA1，OAEP 主摘要仍为 SHA-256。
    wrapped = key(device["box"], True).encrypt(secret.encode(), padding.OAEP(
        mgf=padding.MGF1(hashes.SHA1()), algorithm=hashes.SHA256(), label=None))
    return base64.b64encode(wrapped).decode()


def database(path):
    db = sqlite3.connect(path)
    db.row_factory = sqlite3.Row
    db.executescript("""
        CREATE TABLE IF NOT EXISTS used (nonce TEXT PRIMARY KEY, expiry INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS deadline ON used(expiry);
    """)
    return db


def consume(db, nonce, expiry):
    with db:
        db.execute("DELETE FROM used WHERE expiry < ?", (now(),))
        try:
            db.execute("INSERT INTO used VALUES (?, ?)", (nonce, expiry))
        except sqlite3.IntegrityError:
            raise Denied(409, "replay") from None


def proof(db, req, public, auth, body=b""):
    stamp = req.headers.get("X-Time", "")
    nonce = req.headers.get("X-Nonce", "")
    check(stamp.isdigit() and abs(now()-int(stamp)) <= WINDOW and 22 <= len(nonce) <= 64,
          401, "proof_required")
    msg = "\n".join([req.method, req.raw_path, stamp, nonce, digest(auth.encode()), digest(body)])
    try:
        key(public).verify(base64.b64decode(req.headers.get("X-Proof", ""), validate=True),
                           msg.encode(), ec.ECDSA(hashes.SHA256()))
    except (InvalidSignature, ValueError):
        raise Denied(401, "invalid_proof") from None
    consume(db, public + ":" + nonce, int(stamp)+WINDOW)


def token(req):
    headers = req.headers.getall("Authorization", [])
    check(len(headers) == 1 and 1 <= len(headers[0]) <= 4096, 401, "login_required")
    return headers[0]


async def document(response, limit=65536):
    check(response.status not in (401, 403), 401, "login_required")
    check(response.status == 200, 503, "upstream")
    data = bytearray()
    async for part in response.content.iter_chunked(16384):
        data.extend(part)
        check(len(data) <= limit, 502, "oversize")
    obj = json.loads(data)
    check(isinstance(obj, dict) and obj.get("code") == 200, 403, "upstream_denied")
    check(isinstance(obj.get("data"), dict), 502, "upstream")
    return obj["data"]


def readonly(me):
    check(type(me.get("id")) is int and me["id"] > 0 and me.get("disabled") is False
          and type(me.get("role")) is int and me["role"] == 0
          and type(me.get("permission")) is int and not me["permission"] & ~READ_BITS,
          403, "readonly_required")
    return me["id"]
