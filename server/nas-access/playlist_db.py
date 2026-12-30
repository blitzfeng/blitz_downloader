"""家庭列表的本地数据库和单次迁移。迁移过程只接触私有快照和已发布的 v1 目录。"""
import hashlib
import os
import re
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace

# 开发使用仓库原件。路由器将同版本的三个纯 Python 模块放到只读 app/watch 中。
_here = Path(__file__).resolve().parent
_core = _here / "watch"
if not _core.is_dir():
    _core = _here.parent / "blitzwatch-server"
sys.path.insert(0, str(_core))
try:
    import backup
    import model
    import store
finally:
    sys.path.pop(0)


def settings(site, library, directory):
    model.check(model.key(library) and directory.is_absolute())
    return SimpleNamespace(site=site.rstrip("/"), scopes={library + "/personal"},
                           path=directory / "watch.db", root=directory / "backup")


def read_public(root, rel, limit):
    file = root / rel
    model.check(file.resolve() == file and file.is_file() and 0 < file.stat().st_size <= limit)
    return file.read_bytes()


def catalog(root):
    """只能接受唯一最高序号的完整发布，避免静默回退旧版本。"""
    model.check(model.key(root.name) and root.is_dir() and not root.is_symlink())
    root = root.resolve()
    markers = []
    for p in (root / "commits").glob("*.json"):
        m = re.fullmatch(r"([1-9][0-9]{0,18})-([A-Za-z0-9_-]{1,80})\.json", p.name)
        model.check(m)
        markers.append((int(m[1]), m[2], p.name))
    model.check(markers)
    seq, version, name = max(markers)
    model.check(sum(n == seq for n, _, _ in markers) == 1)
    marker = model.decode(read_public(root, "commits/" + name, 4 * 1024 * 1024))
    model.check(marker["schemaVersion"] == 1 and marker["sequence"] == seq and marker["versionId"] == version
                and marker["libraryId"] == root.name and marker["completedAt"] > 0)
    ref = marker["catalog"]
    model.check(ref["path"] == f"versions/{version}/catalog.json")
    raw = read_public(root, ref["path"], 16 * 1024 * 1024)
    model.check(len(raw) == ref["size"] and hashlib.sha256(raw).hexdigest() == ref["sha256"])
    doc = model.decode(raw)
    model.check(doc["libraryId"] == root.name and doc["versionId"] == version and doc["schemaVersion"] == 1)
    rows = {item["id"]: item for item in doc["items"]}
    model.check(len(rows) == len(doc["items"]))
    return version, rows


def match_videos(root, data):
    version, rows = catalog(root)
    count = 0
    for item in data["playlists"]:
        for entry in item["members"]:
            row = rows.get(entry["videoId"])
            model.check(row and row["type"] == "video" and len(row["members"]) == 1)
            video = row["members"][0]
            sha = video["sha256"]
            model.check(video["role"] == "video" and video["ordinal"] == 1
                        and re.fullmatch("[0-9a-f]{64}", sha)
                        and re.fullmatch("media/" + sha[:2] + "/" + sha + r"(-[a-f0-9-]+)?\.mp4", video["path"]))
            file = root.resolve() / video["path"]
            model.check(file.resolve() == file and file.is_file() and file.stat().st_size == video["size"] > 0)
            count += 1
    return version, count


def import_once(snapshot, source_site, source_scope, library, target_site, directory):
    """显式指定源站点和空间，校验后仅修改快照副本的绑定并生成新代次。"""
    source = SimpleNamespace(site=source_site, scopes={source_scope})
    data = backup.validate(snapshot.read_bytes(), source, store.now_ms())
    model.check(data["playlists"] and any(p["deletedAt"] is None for p in data["playlists"]))
    version, count = match_videos(library, data)
    model.check(not directory.exists() and not directory.is_symlink())
    with tempfile.TemporaryDirectory(dir=directory.parent) as tmp:
        stage = Path(tmp) / "db"
        cfg = settings(target_site, library.name, stage)
        scope, = cfg.scopes
        rebound = dict(data, scope=scope, siteHash=model.digest(cfg.site))
        stage.mkdir(mode=0o700)
        cfg.root.mkdir(mode=0o700)
        prepared = Path(tmp) / "snapshot.json"
        prepared.write_bytes(model.encode(dict(data=rebound, sha256=model.digest(rebound))))
        backup.restore(cfg, [prepared], cfg.path)
        db = store.Store(cfg.path, cfg.site, cfg.scopes)
        model.check(backup.Backup(cfg, db).tick(force=True))
        saved = backup.validate((cfg.root / scope / "latest.json").read_bytes(), cfg, store.now_ms())
        model.check(dict(saved, exportedAt=data["exportedAt"]) == rebound)
        model.check(version == catalog(library)[0])
        model.check(not directory.exists() and not directory.is_symlink())
        stage.rename(directory)
    return dict(head=data["head"], lists=len(data["playlists"]), members=count,
                receipts=len(data["receipts"]))


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("source_site")
    parser.add_argument("source_scope")
    parser.add_argument("library", type=Path)
    parser.add_argument("target_site")
    parser.add_argument("directory", type=Path)
    os.umask(0o077)
    print(import_once(**vars(parser.parse_args())))
