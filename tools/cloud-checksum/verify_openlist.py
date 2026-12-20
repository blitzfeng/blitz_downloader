"""由受限的临时 systemd 单元运行。只在独立网络和临时目录创建合成账号与文件。"""
import base64
import concurrent.futures
import hashlib
import http.client
import json
import os
import secrets
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from checksum import Checksums
from bind_library import find_binding, sha
import sqlite3


def api(path, args, token=""):
    conn = http.client.HTTPConnection("127.0.0.1", 5244, timeout=5)
    try:
        conn.request("POST","/api/"+path,json.dumps(args),{"Content-Type":"application/json","Authorization":token})
        result = json.load(conn.getresponse())
        if result["code"] != 200:
            raise RuntimeError((path,result["code"],str(result.get("message",""))[:140]))
        return result["data"]
    finally:
        conn.close()


def run(binary, tmp):
    admin = secrets.token_hex(24)
    credential = secrets.token_hex(24)
    common = [binary, "--data", str(tmp/"data")]
    server = subprocess.Popen(common + ["server"], cwd=tmp, env={**os.environ, "OPENLIST_ADMIN_PASSWORD":admin}, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(100):
            try:
                token = api("auth/login", {"username":"admin","password":admin})["token"]
                break
            except ConnectionRefusedError:
                time.sleep(.2)
        else:
            raise RuntimeError("隔离实例未就绪")
        media = tmp/"files"
        root = media/"BlitzDownloader"
        root.mkdir(parents=True)
        api("admin/storage/create",{"mount_path":"/","driver":"Local","cache_expiration":0,
            "addition":json.dumps({"root_folder_path":str(media)})},token)
        api("admin/user/create",{"username":"fixture","password":credential,"role":0,
            "base_path":"/BlitzDownloader","permission":776,"disabled":False},token)
        mobile_pwd = secrets.token_hex(24)
        api("admin/user/create",{"username":"mobile","password":mobile_pwd,"role":0,
            "base_path":"/BlitzDownloader","permission":776,"disabled":False},token)
        mobile = "Basic "+base64.b64encode(("mobile:"+mobile_pwd).encode()).decode()
        auth = "Basic "+base64.b64encode(("fixture:"+credential).encode()).decode()
        helper = Checksums(str(root), hashlib.sha256(b"fixture").hexdigest())

        def dav(method, path, body=None):
            conn = http.client.HTTPConnection("127.0.0.1",5244,timeout=10)
            try:
                conn.request(method,"/dav/"+path,body,{"Authorization":auth,"If-None-Match":"*"})
                response = conn.getresponse()
                if response.status != 201:
                    raise RuntimeError((method,response.status))
            finally:
                conn.close()

        for path in ("v1","v1/demo","v1/demo/media","v1/demo/media/aa"):
            dav("MKCOL",path)
        samples = {"v1/demo/media/aa/" + str(i)*64 + ".mp4":os.urandom(262144) for i in range(3)}
        assert all(row["size"] == -1 for row in helper.compute(auth,list(samples)))
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            list(pool.map(lambda p:dav("PUT",p,samples[p]),samples))
        for _ in range(2):
            result = helper.compute(auth,list(samples))
            assert [r["sha256"] for r in result] == [hashlib.sha256(data).hexdigest() for data in samples.values()]
        assert len(helper.cache) == 3
        config = json.loads((tmp/"data/config.json").read_text())["database"]
        db = sqlite3.connect((tmp/config["db_file"]).as_uri()+"?mode=ro",uri=True)
        target = sha(sha("https://test.invalid/dav/\nmobile")+"demo")
        key = find_binding(db, media, "test.invalid", target, sha("fixture"))
        restricted = Checksums(str(root),sha("fixture"),extra_binding=key)
        assert restricted.compute(mobile,list(samples)) == result
        assert restricted.compute(auth,list(samples)) == result
        try:
            restricted.compute(mobile,[next(iter(samples)).replace("demo","other")])
        except PermissionError:
            pass
        else:
            raise AssertionError("跨库授权未阻止")
        print("已验证第二个普通账号按目的地授权、原有账号与跨库拒绝")
        print("独立 OpenList 认证、授权子目录、三路 PUT、批量 SHA-256 及缓存核对通过")
    finally:
        server.terminate()
        try:
            server.wait(timeout=5)
        except subprocess.TimeoutExpired:
            server.kill()
            server.wait()


if __name__ == "__main__":
    if os.getuid() == 0 or os.listdir("/sys/class/net") != ["lo"] or not os.environ.get("INVOCATION_ID"):
        raise SystemExit("只允许无公网的独立非 root 临时单元")
    with tempfile.TemporaryDirectory(dir=Path.cwd()) as tmpdir:
        run(sys.argv[1],Path(tmpdir))
