import hashlib
import json
import os
import re
import uuid
from datetime import UTC

from .volume import SOURCES, SplitRoot, check, inside


def encode(data):
    return json.dumps(
        data, sort_keys=True, ensure_ascii=False, allow_nan=False, separators=(",", ":")
    ).encode()


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def prefix(source):
    check(source in SOURCES, "未知来源")
    return ".blitz/indexes/" + source.lower() + "/"


def thumbnail_dir(source):
    return ".blitz/thumbnails/" + source.lower() + "/"


def fetch(root, ref, start):
    check(ref["path"].startswith(start), "引用越界")
    data = inside(root, ref["path"]).read_bytes()
    check(
        len(data) == ref["bytes"] and sha(data) == ref["sha256"], "索引或预览校验失败"
    )
    return data


def verify(root, source, manifest=None):
    directory = prefix(source)
    if manifest is None:
        manifest = json.loads(inside(root, directory + "manifest.json").read_bytes())
    check(
        manifest["format"] == "blitz.home"
        and manifest["schemaVersion"] == 1
        and manifest["sourceId"] == source,
        "索引格式错误",
    )
    check(re.fullmatch("[a-f0-9]{32}", manifest["revision"]), "无效版本号")
    rows = {}
    ids = set()
    for ref in manifest["parts"]:
        for row in json.loads(fetch(root, ref, directory + manifest["revision"] + "/")):
            key = row["path"]
            inside(root, source + "/" + key)
            check(
                row["kind"] in ("video", "image")
                and (source == "Media" or row["kind"] == "video")
                and re.fullmatch("[0-9a-f]{32}", row["id"])
                and re.fullmatch("[0-9a-f]{64}", row["version"]),
                "媒体记录无效",
            )
            check(key not in rows and row["id"] not in ids, "重复条目")
            ids.add(row["id"])
            rows[key] = row
            for image in row["previews"]:
                fetch(root, image, thumbnail_dir(source))
    for name, album in manifest["albums"].items():
        check(
            source == "Collections"
            and all(
                k.startswith(name + "/") and k in rows and not rows[k].get("missing")
                for k in album["videos"]
            ),
            "合集引用错误",
        )
        for ref in album["previews"]:
            fetch(root, ref, thumbnail_dir(source))
    check(len(rows) == manifest["count"], "条数不符")
    return manifest, rows


class Publisher:
    def __init__(self, root, source, guard):
        self.root = root
        self.source = source
        self.guard = guard
        self.start = prefix(source)

    def write(self, key, data, replace=False):
        self.guard()
        check(
            key.startswith((self.start, thumbnail_dir(self.source))), "禁止写入来源目录"
        )
        p = inside(self.root, key)
        parent = self.root.output if isinstance(self.root, SplitRoot) else self.root
        for part in p.parent.relative_to(parent).parts:
            parent = parent / part
            if not parent.exists():
                self.guard()
                parent.mkdir()
        self.guard()
        tmp = p.with_name("." + uuid.uuid4().hex)
        with tmp.open("xb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        check(tmp.read_bytes() == data, "回读失败")
        self.guard()
        if not replace:
            check(not p.exists(), "版本已存在")
        os.replace(tmp, p)

    def store(self, key, data):
        ref = {"path": key, "bytes": len(data), "sha256": sha(data)}
        if not inside(self.root, key).exists():
            self.write(key, data)
        fetch(self.root, ref, "")
        return ref

    def images(self, images):
        return [
            self.store(thumbnail_dir(self.source) + sha(raw) + ".jpg", raw)
            for raw in images
        ]

    def switch(self, current, new):
        verify(self.root, self.source, new)
        if current:
            self.write(self.start + "previous.json", encode(current), True)
        self.write(self.start + "manifest.json", encode(new), True)

    def publish(self, current, rows, albums):
        from datetime import datetime

        rev = uuid.uuid4().hex
        groups = {}
        for k in sorted(rows):
            groups.setdefault(k.split("/")[0] if "/" in k else "", []).append(rows[k])
        parts = []
        for group in groups.values():
            for i in range(0, len(group), 500):
                parts.append(
                    self.store(
                        self.start + rev + "/" + str(len(parts)) + ".json",
                        encode(group[i : i + 500]),
                    )
                )
        manifest = {
            "format": "blitz.home",
            "schemaVersion": 1,
            "sourceId": self.source,
            "revision": rev,
            "generated": datetime.now(UTC).isoformat(),
            "parts": parts,
            "count": len(rows),
            "albums": albums,
        }
        self.switch(current, manifest)
        return manifest
