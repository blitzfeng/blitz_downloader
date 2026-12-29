import hashlib
import os
import re
import subprocess
import sys
import unicodedata
from collections import Counter
from dataclasses import dataclass
from pathlib import Path


class Problem(Exception):
    pass


SOURCES = ("Media", "Collections")
VIDEO = {
    "mp4",
    "mov",
    "m4v",
    "mkv",
    "avi",
    "ts",
    "webm",
    "mpg",
    "mpeg",
    "flv",
    "wmv",
    "m2ts",
}
PHOTO = {
    "jpg",
    "jpeg",
    "png",
    "gif",
    "webp",
    "bmp",
    "tiff",
    "tif",
    "heic",
    "heif",
    "avif",
}
SKIP = {
    "inbox",
    "documents",
    "blitzdownloader",
    "cinema",
    "$recycle.bin",
    "cache",
    "tmp",
    "@eadir",
} | {"system volume information"}


def check(ok, message):
    if not ok:
        raise Problem(message)


@dataclass(frozen=True)
class SplitRoot:
    """多个独立挂载点组成的逻辑卷，所有生成物必须落在独立输出共享。"""

    source: str
    originals: Path
    output: Path

    def binding(self):
        check(self.source in SOURCES, "来源无效")
        source_id = identity(self.originals)
        output_id = identity(self.output)
        check(
            source_id != output_id
            and self.originals.stat().st_dev != self.output.stat().st_dev,
            "来源和输出必须分离",
        )
        check(os.statvfs(self.originals).f_flag & os.ST_RDONLY, "原件必须只读挂载")
        check(not os.statvfs(self.output).f_flag & os.ST_RDONLY, "索引共享不可写")
        return {"source": source_id, "output": output_id}


def inside(root, rel):
    if isinstance(root, SplitRoot):
        area, sep, key = rel.partition("/")
        if area == root.source:
            return inside(root.originals, key) if sep else root.originals
        check(area == ".blitz" and sep, "不允许的共享路径")
        return inside(root.output, key)

    check(
        isinstance(rel, str)
        and not set(rel) & set("\\:\x00")
        and not any(i in ("", ".", "..") for i in rel.split("/")),
        "非法相对路径",
    )
    p = root
    for part in rel.split("/"):
        p = p / part
        check(
            not p.is_symlink()
            and (not p.exists() or p.stat().st_dev == root.stat().st_dev),
            "拒绝链接或跨卷路径",
        )
    return p


def identity(path):
    root = Path(path)
    check(
        root.is_absolute()
        and root.resolve(strict=True) == root
        and root != Path("/")
        and root.is_dir(),
        "请选择真实卷根",
    )
    if sys.platform == "darwin":
        rows = subprocess.check_output(["/sbin/mount"], text=True).splitlines()
        token = " on " + str(root) + " ("
        row = next((x for x in rows if token in x), "")
        check(row, "共享未挂载，请先在访达连接服务器")
        name = row.split(token)[0]
        if name.startswith("/dev/"):
            import plistlib

            name = plistlib.loads(
                subprocess.check_output(["diskutil", "info", "-plist", str(root)])
            ).get("VolumeUUID")
            check(name, "无法确认卷标识")
    else:
        check(root.is_mount(), "请先挂载共享卷")
        name = subprocess.check_output(
            ["findmnt", "-n", "-o", "SOURCE", "--target", str(root)], text=True
        ).strip()
    return hashlib.sha256(name.encode()).hexdigest()


def natural(s):
    return [int(i) if i.isdigit() else i.casefold() for i in re.split(r"(\d+)", s)]


def inventory(base, source, tick=lambda: None):
    check(source in SOURCES and base.is_dir(), "来源目录不可用")
    items = {}
    covers = {}
    configs = {}
    stats = Counter()
    warnings = []
    groups = {}

    def walk(folder, depth):
        tick()
        stats["depth"] = max(depth, stats["depth"])
        names = set()
        for p in sorted(folder.iterdir(), key=lambda x: natural(x.name)):
            rel = p.relative_to(base).as_posix()
            name = unicodedata.normalize("NFC", p.name).casefold()
            check(name not in names, "目录存在规范化重名，请整理后重试")
            names.add(name)
            if (
                name.startswith((".", "~"))
                or name in SKIP
                or re.search(
                    r"\.(tmp|partial|part|download|crdownload|!qb)(\.|$)", name
                )
            ):
                stats["skipped"] += 1
                continue
            inside(base, rel)
            if p.is_dir():
                walk(p, depth + 1)
                continue
            check(p.is_file(), "存在非常规文件")
            ext = p.suffix.lower()[1:]
            if source == "Collections":
                if depth == 1 and name == "collection.json":
                    configs[p.parent.name] = p
                    continue
                if ext in PHOTO:
                    covers[rel.casefold()] = p
                    continue
                if ext in VIDEO and depth == 0:
                    warnings.append([rel, "请移入合集目录"])
                    stats["skipped"] += 1
                    continue
            if ext not in VIDEO | PHOTO and not (source == "Media" and ext == "nef"):
                stats["skipped"] += 1
                continue
            kind = "video" if ext in VIDEO else "image"
            st = p.stat()
            items[rel] = {
                "path": rel,
                "kind": kind,
                "size": st.st_size,
                "mtime": st.st_mtime_ns,
            }
            for key in (
                "directory:" + str(p.parent.relative_to(base)),
                kind,
                "format:" + ext,
            ):
                entry = groups.setdefault(key, {"count": 0, "bytes": 0})
                entry["count"] += 1
                entry["bytes"] += st.st_size
            stats["bytes"] += st.st_size

    walk(base, 0)
    return (
        items,
        covers,
        configs,
        dict(
            stats,
            count=len(items),
            groups=groups,
            estimatedBytes=len(items) * 180000,
            failed=0,
            skipped=stats["skipped"],
            warnings=warnings,
        ),
    )


def inventory_share(root, source):
    """盘点直接暴露来源的只读共享，不登记为可发布卷。"""

    def snapshot():
        share = identity(root)
        check(os.statvfs(root).f_flag & os.ST_RDONLY, "请以只读方式挂载来源共享")
        return share, root.stat().st_dev

    before = snapshot()
    files, covers, configs, report = inventory(root, source)
    check(snapshot() == before, "盘点时挂载发生变化，请重试")
    report.setdefault("bytes", 0)
    report.update(coverCandidates=len(covers), collectionConfigs=len(configs))
    sections = {}
    for name, row in files.items():
        parent, sep, _ = name.partition("/")
        key = parent if sep else "."
        section = sections.setdefault(key, {"count": 0, "bytes": 0})
        section["count"] += 1
        section["bytes"] += row["size"]
    report["sections"] = sections
    return report
