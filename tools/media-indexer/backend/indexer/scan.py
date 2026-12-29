import json
import shutil
import subprocess
import uuid
from collections import Counter, defaultdict
from time import monotonic

from PIL import Image

from .media import arrange, digest, frame, photo, probe, thumbnails
from .publish import Publisher, encode, sha, verify
from .volume import Problem, SplitRoot, check, inside, inventory


def process(path, row, manual):
    try:
        row["info"], img = probe(path, row["kind"])
        if manual:
            img = photo(manual)[0]
        if img is None:
            img = frame(path, row["info"]["duration"])
            img.thumbnail((row["info"]["width"], row["info"]["height"]))
        return list(thumbnails(img))
    except Problem as exc:
        row["error"] = str(exc)
        return []
    except (
        ValueError,
        Image.DecompressionBombError,
        KeyError,
        IndexError,
        subprocess.SubprocessError,
        OverflowError,
    ):
        pass
    except OSError as e:
        if e.errno:
            raise
    row["error"] = "解码失败、超时或无有效画面"
    return []


def scan(
    root,
    source,
    action,
    item,
    job,
    guard,
    update,
    cache,
    *,
    checkpoint=None,
    readonly_share=None,
):
    if readonly_share is None:
        base = inside(root, source)
    else:
        import os

        from .volume import identity

        base = readonly_share
        original_guard = guard
        binding = identity(base), base.stat().st_dev

        def guard():
            original_guard()
            check(
                os.statvfs(base).f_flag & os.ST_RDONLY
                and (identity(base), base.stat().st_dev) == binding,
                "只读来源挂载已改变",
            )

        guard()
    pub = Publisher(root, source, guard)

    def stage(name, **fields):
        job.update(stage=name, **fields)
        update()

    stage("枚举")
    items, covers, configs, report = inventory(base, source, update)
    guard()
    job.update(report=report)
    if action == "inventory":
        return
    check(
        shutil.which("ffmpeg") and shutil.which("ffprobe"), "请安装 FFmpeg 与 FFprobe"
    )
    check(
        shutil.disk_usage(root.output if isinstance(root, SplitRoot) else root).free
        > 1048576,
        "共享盘空间不足",
    )
    stage("校验")
    current = None
    old = {}
    if inside(root, pub.start + "manifest.json").exists():
        current, old = verify(root, source)
        job.update(
            revision=current["revision"], base=current["revision"], initializing=False
        )
    else:
        check(
            not job.get("revision")
            and (
                not inside(root, pub.start.rstrip("/")).exists()
                or job.get("initializing")
            ),
            "清单缺失，请检查旧版本",
        )
    if not current:
        job["initializing"] = True
        update()
    if action == "rollback":
        previous = json.loads(inside(root, pub.start + "previous.json").read_bytes())
        pub.switch(current, previous)
        job["revision"] = previous["revision"]
        return
    albums = (
        arrange(items, covers, configs, report["warnings"])
        if source == "Collections"
        else {}
    )
    counts = Counter(
        {
            "new": 0,
            "updated": 0,
            "reused": 0,
            "missing": 0,
            "failed": 0,
            "skipped": report["skipped"],
        }
    )
    stage("探测", total=len(items), done=0, counts=counts, duplicates=[], errors=[])
    absent = defaultdict(list)
    added = Counter()
    seen = defaultdict(list)
    for k, r in old.items():
        if k not in items:
            absent[r["version"]].append(k)
    job.update(
        hashedBytes=0,
        totalBytes=sum(r["size"] for r in items.values()),
        restoredFiles=0,
    )
    last_tick = monotonic()

    def progress(offset):
        nonlocal last_tick
        now = monotonic()
        if now - last_tick >= 1:
            job["currentBytes"] = offset
            update()
            last_tick = now

    for k, r in items.items():
        update()
        path = inside(base, k)
        prior = old.get(k, {})
        r["quick"] = digest(path, True)
        # 只在同一任务恢复时读取断点。路径、属性和三个采样区均须一致。
        key = sha(encode([k, r["size"], r["mtime"], r["quick"]]))
        saved = checkpoint(key) if checkpoint else None
        if saved:
            r["version"] = saved
            job["restoredFiles"] += 1
        elif action != "full" and all(
            prior.get(f) == r[f] for f in ("size", "mtime", "quick")
        ):
            r["version"] = prior["version"]
        else:
            r["version"] = digest(path, progress=progress)
            st = path.stat()
            check(
                (st.st_size, st.st_mtime_ns) == (r["size"], r["mtime"]),
                "文件正在变化，请稍后重试",
            )
            if checkpoint:
                checkpoint(key, r["version"])
        job["currentBytes"] = 0
        if k not in old:
            added[r["version"]] += 1
        seen[r["version"]].append(k)
        job["done"] += 1
        job["hashedBytes"] += r["size"]
    job["done"] = 0
    job["duplicates"] = [g for g in seen.values() if len(g) > 1]
    rows = {}
    moved = set()
    if action == "retry":
        check(
            set(items) == {k for k, v in old.items() if not v.get("missing")}
            and all(r["version"] == old[k]["version"] for k, r in items.items()),
            "原件已变化，请先增量扫描",
        )
        check(
            any(r.get("error") and (not item or item == k) for k, r in old.items()),
            "没有匹配的失败项",
        )
    for k, r in items.items():
        guard()
        stage("预览")
        path = inside(base, k)
        version = r["version"]
        prior = old.get(k)
        candidates = absent[version]
        if prior is None and candidates:
            if len(candidates) == added[version] == 1 and len(seen[version]) == 1:
                moved.add(candidates[0])
                prior = old[candidates[0]]
            else:
                report["warnings"].append([k, "有多个候选，请核对"])
        manual = r.pop("manual", None)
        key = sha(encode([version, digest(manual) if manual else None, 2]))
        r.update(id=prior["id"] if prior else uuid.uuid4().hex, recipe=key)
        if action == "retry" and item and item != k:
            rows[k] = prior
            counts["reused"] += 1
            job["done"] += 1
            if prior.get("error"):
                job["errors"].append([k, prior["error"]])
                counts["failed"] += 1
            continue
        retry = (
            action == "retry"
            and (not item or k == item)
            and prior
            and prior.get("error")
        )
        if prior and prior["recipe"] == key and not retry:
            for field in ("previews", "info", "error"):
                if field in prior:
                    r[field] = prior[field]
        else:
            saved = cache(k, key, None)
            if saved and not retry:
                r.update(saved)
            else:
                r["info"] = None
                raw = process(path, r, manual)
                r["previews"] = pub.images(raw)
                if raw:
                    cache(k, key, {"info": r["info"], "previews": r["previews"]})
        if r.get("error"):
            job["errors"].append([k, r["error"]])
            counts["failed"] += 1
        counts["new" if not prior else "reused" if r == prior else "updated"] += 1
        rows[k] = r
        job["done"] += 1
    for k, r in old.items():
        if k not in moved and k not in rows:
            rows[k] = dict(r, missing=True)
            counts["missing"] += 1
    for name, album in albums.items():
        cover = album.pop("manual")
        album["previews"] = next(
            (rows[k]["previews"] for k in album["videos"] if rows[k]["previews"]), []
        )
        if cover:
            try:
                raw = list(thumbnails(photo(cover)[0]))
            except (ValueError, OSError, Problem, Image.DecompressionBombError):
                report["warnings"].append([name, "合集封面不可用"])
            else:
                album["previews"] = pub.images(raw)
    stage("校验")
    check(inventory(base, source)[0].keys() == items.keys(), "目录正在变化，请稍后重试")
    for k, r in items.items():
        st = inside(base, k).stat()
        check(
            (st.st_size, st.st_mtime_ns) == (r["size"], r["mtime"]),
            "文件正在变化，请稍后重试",
        )
    guard()
    if current and rows == old and albums == current["albums"]:
        job["revision"] = current["revision"]
        return
    stage("发布")
    job["revision"] = pub.publish(current, rows, albums)["revision"]
