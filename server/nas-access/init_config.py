"""在可信管理机生成一次性部署模板，不打印密钥，不覆盖既有文件。"""
import argparse
import base64
import json
import os
from pathlib import Path
from urllib.parse import urlsplit

from cryptography.fernet import Fernet
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from protocol import endpoint, random_id


def create(directory, vps, owner, site, manager=None):
    if manager is not None and (manager <= 0 or manager == owner):
        raise ValueError('读写所有者与只读账号必须是不同的普通用户 ID')
    vps,site = endpoint(vps), endpoint(site)
    root,home = urlsplit(vps),urlsplit(site)
    if (root.scheme != "https" or home.scheme != "https" or home.port not in (5245,5246) or
            home.path or owner <= 0 or any(p in (".","..") for p in root.path.split("/"))):
        raise ValueError("请提供 HTTPS VPS、正整数用户编号、端口 5245 或 5246 的家庭站点根地址")
    directory.mkdir(mode=0o700)
    key = Ed25519PrivateKey.generate()
    common = dict(issuer=vps, site=site+"/", home=random_id(), agentKey=random_id(),
                  database="/var/lib/blitz-nas/access.db",openlist="http://127.0.0.1:5244")
    configs = {
        "vps": dict(common, port=18081, owner=owner, prefix=root.path, ownerKey=random_id(),
                    signing=base64.b64encode(key.private_bytes_raw()).decode(),
                    pool=list(range(101,121)), reserved=[], maxDevices=8,
                    issuing=False, p2pVerified=False),
        "home": dict(common, port=18082, vps=vps, sources=["BlitzDownloader","Collections","Media"],
                     verification=base64.b64encode(key.public_key().public_bytes_raw()).decode(),
                     read={"username":"","password":""}, dav=["",""]),
    }
    if manager is not None:
        configs["vps"].pop("ownerKey")
        configs["vps"].update(managerId=manager,sessionKey=Fernet.generate_key().decode())
    for role,config in configs.items():
        with (directory/(role+".json")).open("x") as stream:
            json.dump(dict(config,role=role),stream,indent=2)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory",type=Path)
    parser.add_argument("vps")
    parser.add_argument("owner",type=int)
    parser.add_argument("site")
    parser.add_argument("--manager",type=int,help="家庭所有者的普通读写账号 ID，启用 App 内管理")
    args = parser.parse_args()
    create(args.directory,args.vps,args.owner,args.site,args.manager)
