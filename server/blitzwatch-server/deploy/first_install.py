"""P9.2a 单站点首次安装。仅在已核对的 Ubuntu 主机上，由 root 从已验证的只读发行目录运行。"""
import argparse
from contextlib import closing
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import sqlite3
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler

HERE = Path(__file__).resolve().parent
BACKUP = Path("/var/backups/blitzwatch/p92a")
APP = Path("/opt/blitzwatch")
DATA = Path("/var/lib/blitzwatch")
SNAP = Path("/data/blitzwatch-backup")
CONF = Path("/etc/blitzwatch.json")
UNIT = Path("/etc/systemd/system/blitzwatch.service")
LIMITS = Path("/etc/nginx/conf.d/00-blitzwatch-limits.conf")
ANCHOR = b"    include /opt/blitz-checksum/checksum.nginx;\n"
INCLUDE = b"    include /opt/blitzwatch/watch-api.nginx;\n"


def check(ok, message):
    if not ok:
        raise SystemExit(message)


def run(*cmd):
    subprocess.run(cmd, check=True)


def binding():
    """仅用已有库的角色、权限和唯一发布目录做匹配。禁止输出用户信息。"""
    home = Path("/var/lib/openlist")
    cfg = json.loads((home / "config.json").read_bytes())["database"]
    check(cfg["type"] == "sqlite3" and cfg["table_prefix"] == "x_", "OpenList 配置已变更")
    path = (home / cfg["db_file"]).resolve(strict=True)
    check(path.is_relative_to(home), "OpenList 数据库路径需要复核")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("BEGIN")
        mounts = db.execute("""SELECT driver, mount_path, web_proxy,
            json_extract(addition,'$.root_folder_path') FROM x_storages WHERE disabled=0""").fetchall()
        check(mounts == [("Local", "/", 1, "/data/blitz")], "媒体存储映射已变更")
        ids = db.execute("""SELECT id FROM x_users WHERE disabled=0 AND role=0 AND id>0
            AND (permission & ~5379)=0 AND base_path='/BlitzDownloader'""").fetchall()
    base = Path("/data/blitz/BlitzDownloader/v1")
    check(base.resolve(strict=True) == base, "发布根路径发生重定向")
    libs = [p for p in base.iterdir() if p.is_dir() and re.fullmatch("[A-Za-z0-9_-]{1,80}", p.name)]
    check(len(ids) == len(libs) == 1, "请核对只读账号及库的唯一性")
    commits = libs[0] / "commits"
    check(commits.resolve(strict=True) == commits and any(
        p.is_file() and not p.is_symlink() for p in commits.glob("*.json")), "未找到已发布库")
    return dict(account=ids[0][0], libraryId=libs[0].name, spaceId="personal", canEdit=False)


def verify_site(site, expected):
    check(not site.is_symlink() and site.is_file(), "请核对虚拟主机配置")
    before = site.read_bytes()
    check(sha256(before).hexdigest() == expected and before.count(ANCHOR) == 1
          and b"/watch-api/" not in before and INCLUDE not in before, "站点基线或插入点不符")
    return before


def replace_site(site, old, new):
    # 同目录临时文件不匹配 *.conf，不干扰其他站点。
    out = tempfile.NamedTemporaryFile(dir=site.parent, delete=False)
    tmp = Path(out.name)
    try:
        with out:
            out.write(new)
            out.flush()
            os.fsync(out.fileno())
        tmp.chmod(0o644)
        check(site.read_bytes() == old, "已有其他改动，停止覆盖")
        os.replace(tmp, site)
    finally:
        tmp.unlink(missing_ok=True)


def prepare(site, expected):
    original = verify_site(site, expected)
    check((site.stat().st_uid, site.stat().st_gid, site.stat().st_mode & 0o7777) == (0, 0, 0o644),
          "请复查站点配置权限")
    for p in (APP, DATA, SNAP, CONF, UNIT, LIMITS, BACKUP):
        check(not p.exists() and not p.is_symlink() and p.resolve() == p, "目标路径已占用或重定向")
    for kind in ("passwd", "group"):
        check(subprocess.run(["getent", kind, "blitzwatch"], stdout=subprocess.DEVNULL).returncode == 2,
              "已有同名账号或组")
    grant = binding()
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 8765))
    check(subprocess.check_output(["systemctl", "show", UNIT.name, "-p", "LoadState", "--value"],
                                  text=True).strip() == "not-found", "存在同名服务")
    run("nginx", "-t")
    BACKUP.mkdir(parents=True, mode=0o700)
    (BACKUP / "before.conf").write_bytes(original)
    (BACKUP / "after.conf").write_bytes(original.replace(ANCHOR, ANCHOR + INCLUDE))
    run("useradd", "--system", "--user-group", "--no-create-home", "--home-dir", str(DATA),
        "--shell", "/usr/sbin/nologin", "blitzwatch")
    run("install", "-d", "-m", "0755", APP)
    for name in ("server.py", "model.py", "store.py", "backup.py", "watch-api.nginx"):
        run("install", "-m", "0644", HERE / name, APP / name)
    for p in (DATA, SNAP):
        run("install", "-d", "-m", "0700", "-o", "blitzwatch", "-g", "blitzwatch", p)
    config = dict(port=8765, prefix="", upstream="http://127.0.0.1:5244",
                  database=str(DATA / "watch.db"), backup=str(SNAP), bindings=[grant])
    with CONF.open("x") as out:
        json.dump(config, out)
    run("chgrp", "blitzwatch", CONF)
    CONF.chmod(0o640)
    run("install", "-m", "0644", HERE / UNIT.name, UNIT)
    run("systemd-analyze", "verify", UNIT)
    run("systemctl", "daemon-reload")
    run("runuser", "-u", "blitzwatch", "--", "/usr/bin/python3", "-B", APP / "server.py", CONF, "init")
    run("systemctl", "enable", "--now", UNIT.name)
    print("已备份，启动回环服务。尚未添加路由。")


def check_service():
    run("systemctl", "is-active", UNIT.name)
    cfg = json.loads(CONF.read_bytes())
    check(cfg["bindings"] == [binding()] and cfg["bindings"][0]["canEdit"] is False, "只读绑定不符")
    opener = build_opener(ProxyHandler({}))
    try:
        opener.open("http://127.0.0.1:8765/watch-api/v1/libraries/probe/access", timeout=5)
    except HTTPError as e:
        check(e.code == 401 and json.load(e) == {"code": "login_required"}, "回环身份检查异常")
    else:
        raise SystemExit("回环未拒绝匿名请求")


def reload_nginx():
    run("nginx", "-t")
    run("systemctl", "reload", "nginx")


def change_route(site, expected, publish):
    before = verify_site(BACKUP / "before.conf", expected)
    after = before.replace(ANCHOR, ANCHOR + INCLUDE)
    check((BACKUP / "after.conf").read_bytes() == after and not site.is_symlink(), "备份或目标异常")
    limit_data = (HERE / "blitzwatch-limits.conf").read_bytes()
    if publish:
        check_service()
        check(verify_site(site, expected) == before, "基线不符")
        with LIMITS.open("xb") as out:
            out.write(limit_data)
        LIMITS.chmod(0o644)
        try:
            replace_site(site, before, after)
            reload_nginx()
            time.sleep(1)
            run("curl", "--noproxy", "*", "--fail", "-sS", "--max-time", "5",
                "--resolve", site.stem + ":443:127.0.0.1", "-o", "/dev/null", "https://" + site.stem + "/library/")
        except (Exception, SystemExit):
            if site.read_bytes() == after:
                replace_site(site, after, before)
            if site.read_bytes() == before and LIMITS.read_bytes() == limit_data:
                LIMITS.unlink()
                reload_nginx()
            raise
    else:
        check(not LIMITS.is_symlink() and LIMITS.read_bytes() == limit_data, "限流文件已变化，请人工复核")
        replace_site(site, after, before)
        LIMITS.unlink()
        reload_nginx()
        print("已撤回路由。复核原站点后按需单独停服，保留数据库和快照。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "publish", "withdraw"])
    parser.add_argument("host")
    parser.add_argument("expected")
    args = parser.parse_args()
    os.umask(0o077)
    check(os.geteuid() == 0 and re.fullmatch("[a-z0-9][a-z0-9.-]+", args.host), "需 root 和已核对的站点名")
    for directory in (HERE, *HERE.parents):
        check(directory.stat().st_uid == 0 and not directory.stat().st_mode & 0o022,
              "安装文件目录必须由 root 管理")
    target = Path("/etc/nginx/conf.d") / (args.host + ".conf")
    if args.action == "prepare":
        prepare(target, args.expected)
    else:
        change_route(target, args.expected, args.action == "publish")
