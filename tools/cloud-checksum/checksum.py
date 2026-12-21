"""Blitz 只读校验。只处理 v1 协议中的对象，不解析用户文件名或 URL。"""
import base64
import binascii
import hashlib
import hmac
import http.client
import http.server
import json
import os
import re
import socket
import socketserver
import stat
from collections import OrderedDict
from contextlib import contextmanager

ENDPOINT = "/dav/.blitz-sha256-v1"
ID = r"[A-Za-z0-9_-]{1,80}"
OBJECT = re.compile(
    rf"v1/{ID}/(?:media/[a-f0-9]{{2}}/[a-f0-9]{{64}}(?:-[a-f0-9-]{{1,64}})?\."
    rf"(?:mp4|jpg|jpeg|png|webp|heic|heif|avif|gif)|versions/{ID}/"
    rf"(?:catalog\.json|database\.enc|restore\.enc|attachments/[a-f0-9-]{{1,64}}\.enc)"
    rf"|commits/[1-9][0-9]{{0,18}}-{ID}\.json)"
)
LIMIT = 2 * 1024**3
MAX_BATCH = 32


@contextmanager
def open_file(root, path):
    # 每一级均从已打开目录向下查找，拒绝符号链接、管道、设备及硬链接。
    parts = path.split("/")
    flags = os.O_RDONLY | os.O_NOFOLLOW
    fd = os.open(root, flags | os.O_DIRECTORY)
    try:
        for component in parts[:-1]:
            child = os.open(component, flags | os.O_DIRECTORY, dir_fd=fd)
            os.close(fd)
            fd = child
        file = os.open(parts[-1], flags | os.O_NONBLOCK, dir_fd=fd)
        try:
            info = os.fstat(file)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 0 < info.st_size <= LIMIT:
                raise ValueError
            yield file, info
        finally:
            os.close(file)
    finally:
        os.close(fd)


def identity(info):
    return (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def library_binding(account_hash, library):
    return hashlib.sha256((account_hash + "\n" + library).encode()).hexdigest()


class Checksums:
    def __init__(self, root, account_hash, port=5244, *, extra_binding=None):
        self.root, self.account_hash, self.port = root, account_hash, port
        if extra_binding is not None and not re.fullmatch("[a-f0-9]{64}", extra_binding):
            raise ValueError("附加库授权格式错误")
        self.extra_binding = extra_binding
        self.cache = OrderedDict()

    def check_account(self, account, libraries):
        if hmac.compare_digest(account, self.account_hash):
            return
        if not self.extra_binding or len(libraries) != 1 or not hmac.compare_digest(
                library_binding(account, next(iter(libraries))), self.extra_binding):
            raise PermissionError

    def authorize(self, auth, libraries):
        if not auth.startswith("Basic ") or len(auth) > 4096:
            raise PermissionError
        try:
            user, sep, password = base64.b64decode(auth[6:], validate=True).partition(b":")
        except (binascii.Error, ValueError):
            raise PermissionError from None
        if not sep or not password:
            raise PermissionError
        self.check_account(hashlib.sha256(user).hexdigest(), libraries)
        self.dav(auth, "PROPFIND", "")

    def web_account(self, token):
        # 仅容量查询接受网页令牌。由 OpenList 校验当前登录状态，不自行解析令牌。
        if not re.fullmatch(r"[!-~]{1,4096}", token):
            raise PermissionError
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=6)
        try:
            conn.request("GET", "/api/me", headers={"Authorization": token})
            response = conn.getresponse()
            if response.status in (401, 403):
                raise PermissionError
            if response.status != 200:
                raise OSError
            result = json.loads(response.read(65537))
            user = result.get("data") if isinstance(result, dict) else None
            if (not isinstance(user, dict) or result.get("code") != 200
                    or user.get("role") != 0 or user.get("disabled") is not False
                    or user.get("base_path") not in ("/BlitzDownloader", "/BlitzDownloader/")
                    or not isinstance(user.get("permission"), int) or not user["permission"] & 256
                    or not isinstance(user.get("username"), str) or not user["username"]):
                raise PermissionError
            return hashlib.sha256(user["username"].encode()).hexdigest()
        finally:
            conn.close()

    def storage(self, auth, query):
        if set(query) != {"op", "library"} or query["op"] != "storage":
            raise ValueError
        library = query["library"]
        if not isinstance(library, str) or (library and not re.fullmatch(ID, library)):
            raise ValueError
        libraries = {library} if library else set()
        if auth.startswith("Bearer "):
            self.check_account(self.web_account(auth[7:]), libraries)
        else:
            self.authorize(auth, libraries)
        # OpenList Local 按整块文件系统统计空闲块，普通账号可写空间还要扣除保留块。
        fs = os.statvfs(self.root)
        unit = fs.f_frsize
        return {"totalBytes": fs.f_blocks * unit, "usedBytes": (fs.f_blocks - fs.f_bfree) * unit,
                "freeBytes": fs.f_bfree * unit, "availableBytes": max(0, fs.f_bavail) * unit}

    def dav(self, auth, method, path):
        # 固定回环目标，禁止跳转。密码仅在请求内交给原有 WebDAV 认证。
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=6)
        try:
            conn.request(method, "/dav/" + path, headers={"Authorization": auth, "Depth": "0"})
            response = conn.getresponse()
            if response.status in (401, 403):
                raise PermissionError
            if method == "PROPFIND" and response.status == 207:
                return
            if method == "HEAD" and response.status == 200:
                return int(response.getheader("Content-Length", "-1"))
            raise OSError
        finally:
            conn.close()

    def compute(self, auth, paths):
        if (not isinstance(paths, list) or not 1 <= len(paths) <= MAX_BATCH
                or not all(isinstance(p, str) and OBJECT.fullmatch(p) for p in paths)
                or len(set(paths)) != len(paths)):
            raise ValueError
        self.authorize(auth, {p.split("/")[1] for p in paths})
        return [self.one(auth, path) for path in paths]

    def one(self, auth, path):
        try:
            with open_file(self.root, path) as (fd, info):
                if self.dav(auth, "HEAD", path) != info.st_size:
                    raise OSError
                key = identity(info)
                value = self.cache.get(key)
                if value is None:
                    digest = hashlib.sha256()
                    while block := os.read(fd, 256 * 1024):
                        digest.update(block)
                    value = digest.hexdigest()
                # 读完再次核对已打开描述符和当前路径，拒绝计算期间的修改、替换。
                with open_file(self.root, path) as (_, current):
                    if key != identity(current) or key != identity(os.fstat(fd)):
                        raise OSError
                self.cache[key] = value
                self.cache.move_to_end(key)
                if len(self.cache) > 8192:
                    self.cache.popitem(last=False)
                return {"path": path, "size": info.st_size, "sha256": value}
        except FileNotFoundError:
            return {"path": path, "size": -1, "sha256": None}


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_HEAD(self):
        self.send_response_only(204 if self.path == ENDPOINT else 404)
        self.send_header("Blitz-Checksum", "1")
        self.send_header("Blitz-Storage", "1")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()

    def do_POST(self):
        if self.path != ENDPOINT:
            return self.reply(404)
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 16384 or self.headers.get_content_type() != "application/json":
                return self.reply(400)
            query = json.loads(self.rfile.read(size))
            service = self.server.checksums
            auth = self.headers.get("Authorization", "")
            rows = service.storage(auth, query) if isinstance(query, dict) else service.compute(auth, query)
        except PermissionError:
            return self.reply(403)
        except (ValueError, RecursionError):
            return self.reply(400)
        except (OSError, http.client.HTTPException):
            return self.reply(503)
        self.reply(200, rows)

    def reply(self, status, rows=None):
        data = b"" if rows is None else json.dumps(rows, separators=(",", ":")).encode()
        self.send_response_only(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class Server(socketserver.UnixStreamServer):
    # 单个校验队列，客户端断开时不记录请求或认证信息。
    def handle_error(self, request, client_address):
        pass

    def get_request(self):
        sock, peer = super().get_request()
        sock.settimeout(10)
        return sock, peer


if __name__ == "__main__":
    if os.getenv("LISTEN_PID") != str(os.getpid()) or os.getenv("LISTEN_FDS") != "1":
        raise SystemExit("需要 systemd 提供唯一的 Unix 监听套接字")
    with Server("", Handler, bind_and_activate=False) as server:
        server.socket.close()
        server.socket = socket.socket(fileno=3)
        server.checksums = Checksums("/data/blitz/BlitzDownloader", os.environ["BLITZ_ACCOUNT"],
                                     extra_binding=os.environ.get("BLITZ_LIBRARY_BINDING"))
        server.serve_forever()
