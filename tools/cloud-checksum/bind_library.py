"""从手机目的地指纹精确选择一个已授权普通账号和库，不写入 OpenList。"""
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import sys


def sha(value):
    return hashlib.sha256(value.encode()).hexdigest()


def find_binding(db, media, site, target, primary):
    if not re.fullmatch(r"[a-z0-9][a-z0-9.-]+", site) or not re.fullmatch("[0-9a-f]{64}", target):
        raise ValueError("无效站点或目的地标识")
    if db.execute("SELECT count(*) FROM x_storages WHERE disabled=0").fetchone()[0] != 1 or not db.execute(
        """SELECT 1 FROM x_storages WHERE disabled=0 AND driver='Local' AND mount_path='/'
        AND json_extract(addition,'$.root_folder_path')=?""", (str(media),)
    ).fetchone():
        raise ValueError("存储映射有变，拒绝授权")
    root = media / "BlitzDownloader" / "v1"
    if root.resolve(strict=True) != root:
        raise ValueError("拒绝重定向的存储路径")
    # 与 Android Account.destination、Config.destination 一致。查询只返回库授权摘要。
    db.create_function("destination_key", 2, lambda user, lib: sha(sha(f"https://{site}/dav/\n{user}") + lib))
    db.create_function("sha", 1, sha)
    matches = []
    for child in root.iterdir():
        if child.is_symlink() or not child.is_dir() or not re.fullmatch("[A-Za-z0-9_-]{1,80}", child.name):
            continue
        matches.extend(db.execute("""
            SELECT sha(sha(username) || char(10) || :library) FROM x_users
            WHERE disabled=0 AND role=0 AND base_path='/BlitzDownloader'
              AND (permission & 768)=768 AND destination_key(username,:library)=:target AND sha(username)<>:primary
        """, {"library": child.name, "target": target, "primary": primary}))
    if len(matches) != 1:
        raise ValueError("未唯一匹配具备 WebDAV 读写权限的附加账号及备份库")
    return matches[0][0]


if __name__ == "__main__":
    # 通过标准输入接收目的地摘要，新配置只写到 root 私有的候选文件。
    os.chdir("/var/lib/openlist")
    config = json.loads(Path("config.json").read_text())["database"]
    if config["type"] != "sqlite3" or config["table_prefix"] != "x_":
        raise ValueError("不支持当前数据库配置")
    db = sqlite3.connect(Path(config["db_file"]).absolute().as_uri() + "?mode=ro", uri=True)
    db.execute("PRAGMA query_only=ON")
    original = Path("/opt/blitz-checksum/account.env").read_text().strip()
    if not re.fullmatch(r"BLITZ_ACCOUNT=[a-f0-9]{64}", original):
        raise ValueError("原配置已更新，拒绝覆盖")
    key = find_binding(db, Path("/data/blitz"), sys.argv[1], input().strip(), original.split("=")[1])
    os.umask(0o077)
    with open("/opt/blitz-checksum/account.env.next", "x") as f:
        f.write(original + "\nBLITZ_LIBRARY_BINDING=" + key + "\n")
