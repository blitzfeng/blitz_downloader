"""Python 3.10+ 离线核对单案或整个 ai-diagnostics。仅依赖标准库。"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
from uuid import UUID

def require(value, error):
    if not value:
        raise ValueError(error)

def uid(s):
    require(str(UUID(s)) == s, "标识不合法")
    return s

def read(path):
    require(not path.is_symlink() and path.is_file(), "缺失文件或链接 " + path.name)
    require(0 < path.stat().st_size <= 4194304, "文件大小异常")
    with path.open("rb") as f:
        b = f.read(4194305)
    require(len(b) <= 4194304, "文件过大")
    return b

def verify(folder):
    require(folder.absolute() == folder.resolve(), "目录含链接")
    def revisions():
        return sorted(int(f.stem.split("-")[-1]) for f in folder.glob("manifest-*.json"))
    revs = revisions()
    require(revs, "未完成，无清单")
    manifest = folder / f"manifest-{revs[-1]}.json"
    original = read(manifest)
    m = json.loads(original)
    require(m["schemaVersion"] == 1, "未知版本")
    require(m["status"] == "complete" and m["revision"] == revs[-1], "未完成或修订冲突")
    require(uid(m["analysisUuid"]) == folder.name and isinstance(m["awemeId"],str), "分析或作品不匹配")
    require(0 < len(m["files"]) <= 2048, "文件数量异常")
    seen, photos, events = set(), set(), []
    snapshot = None
    size = 0
    for item in m["files"]:
        name = item["path"]
        require(re.fullmatch(r"snapshot\.json|images/[a-f0-9]{64}\.jpg|(?:diagnoses|corrections|conversations/[a-f0-9-]{36})/[a-f0-9-]{36}-[0-9]+\.json", name), "路径越界")
        require(name not in seen, "重复路径")
        seen.add(name)
        path = folder / name
        require(path.absolute() == path.resolve() and path.is_relative_to(folder), "路径越界或链接")
        b = read(path)
        h = hashlib.sha256(b).hexdigest()
        require(len(b) == item["bytes"] and h == item["sha256"], "摘要不符 " + name)
        if name.startswith("images/"):
            require(name == f"images/{h}.jpg","图片标识不符")
            photos.add(name)
            continue
        size += len(b)
        require(size <= 8388608,"记录过大")
        obj = json.loads(b)
        require(obj["analysisUuid"] == folder.name, "跨案引用")
        if name == "snapshot.json":
            snapshot = obj
        else:
            require(name.startswith(obj["kind"] + "/") and path.name.startswith(uid(obj["id"])+"-"),"事件不匹配")
            if obj["kind"] == "conversations":
                require(path.parent.name == uid(obj["thread"]),"会话不匹配")
            events.append(obj)
    require(snapshot and snapshot["awemeId"] == m["awemeId"] and snapshot["protocol"] == 1, "快照不匹配")
    images = [p["image"] for p in snapshot["parts"] if "image" in p]
    print(folder.name,"修订",m["revision"],"条款",list(snapshot["rules"]),"图序",[i["label"] for i in images])
    ids, orders = set(),set()
    for e in sorted(events,key=lambda e:e["order"]):
        require(e["id"] not in ids and e["order"] not in orders, "重复标识或轮次")
        require(set(e["history"]) <= ids and ("retryOf" not in e or e["retryOf"] in ids),"历史引用异常")
        uid(e["diagnosis"])
        ids.add(e["id"])
        orders.add(e["order"])
        images.extend(e["pictures"])
        print(e["order"],e["kind"],"Agent" if e["agent"] else "本地",e["state"],[i["label"] for i in e["pictures"]])
    require(all(i["path"] in photos for i in images), "图片引用缺失")
    require(revisions() == revs and read(manifest) == original, "复制中发生变化，请重复制本案")
    print("PASS",len(photos),"张独立图片",len(events),"条记录")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path",type=Path)
    root = parser.parse_args().path.absolute()
    if (root/"analyses").is_dir():
        root = root/"analyses"
    folders = [root] if re.fullmatch("[0-9a-f-]{36}",root.name) else [f for f in root.iterdir() if f.is_dir()]
    require(folders,"无档案")
    errors = 0
    for folder in folders:
        try:
            verify(folder)
        except Exception as ex:
            print("FAIL",folder.name,ex,file=sys.stderr)
            errors += 1
    return int(errors > 0)

if __name__ == "__main__":
    sys.exit(main())
