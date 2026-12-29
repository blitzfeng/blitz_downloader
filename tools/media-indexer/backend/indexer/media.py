import hashlib
import io
import json
import subprocess
from pathlib import Path

from PIL import Image, ImageFilter, ImageOps, ImageStat

from .volume import PHOTO, check, natural

Image.MAX_IMAGE_PIXELS = 50000000


def digest(path, quick=False, *, progress=None):
    h = hashlib.sha256()
    with path.open("rb") as f:
        if quick:
            size = f.seek(0, 2)
            for pos in (0, size // 2, max(size - 65536, 0)):
                f.seek(pos)
                h.update(f.read(65536))
        else:
            for block in iter(lambda: f.read(1048576), b""):
                h.update(block)
                if progress:
                    progress(f.tell())
    return h.hexdigest()


def arrange(items, covers, configs, warnings):
    albums = {}

    def picture(stem):
        return next(
            (
                covers[stem + "." + ext]
                for ext in sorted(PHOTO)
                if stem + "." + ext in covers
            ),
            None,
        )

    for rel, entry in items.items():
        group, tail = rel.split("/", 1)
        album = albums.setdefault(
            group, {"title": group, "description": "", "videos": []}
        )
        album["videos"].append(tail)
        entry["group"] = group
        entry["title"] = Path(rel).stem
        entry["manual"] = picture(rel.rsplit(".", 1)[0].casefold())
    for name, album in albums.items():
        album["manual"] = picture(name.casefold() + "/cover")
        order = []
        if name in configs:
            try:
                cfg = configs[name]
                if cfg.stat().st_size > 1048576:
                    raise ValueError
                data = json.loads(cfg.read_text(encoding="utf-8"))
                if not isinstance(data, dict) or not isinstance(
                    data.get("order", []), list
                ):
                    raise TypeError
                for key in ("title", "description"):
                    if isinstance(data.get(key), str):
                        album[key] = data[key]
                for ref in data.get("order", []):
                    if ref in album["videos"] and ref not in order:
                        order.append(ref)
                    else:
                        warnings.append([name, "顺序中有重复或无效引用"])
            except (ValueError, TypeError):
                warnings.append([name, "合集配置无效"])
        album["videos"] = [
            name + "/" + v
            for v in order + sorted(set(album["videos"]) - set(order), key=natural)
        ]
    return albums


def command(tool, p, *args):
    return subprocess.run(
        [
            tool,
            "-v",
            "error",
            "-protocol_whitelist",
            "file",
            "-format_whitelist",
            "mov,matroska,webm,avi,mpegts,mpeg,flv,asf",
            "-threads",
            "1",
            *args[: args.index("-i")],
            "-i",
            str(p),
            *args[args.index("-i") + 1 :],
        ],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        timeout=25,
        check=True,
    ).stdout


def nef_preview(p):
    """优先使用相机内嵌的大图，不解码或修改 RAW 像素。"""
    import shutil

    tool = shutil.which("exiftool")
    check(tool, "NEF 预览需要 ExifTool")

    def read(*tags):
        return subprocess.run(
            [tool, "-config", "", *tags, str(p.absolute())],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            stdin=subprocess.DEVNULL,
            timeout=25,
            check=True,
        ).stdout

    metadata = json.loads(read("-j", "-n", "-IFD0:Orientation", "-DateTimeOriginal"))[0]
    for tag in ("-JpgFromRaw", "-PreviewImage", "-ThumbnailImage"):
        data = read("-b", tag)
        if not data.startswith(b"\xff\xd8"):
            continue
        try:
            with Image.open(io.BytesIO(data), formats=["JPEG"]) as image:
                check(image.width * image.height <= Image.MAX_IMAGE_PIXELS, "预览过大")
                exif = image.getexif()
                orientation = metadata.get("Orientation", exif.get(274, 1))
                exif[274] = orientation
                rgb = ImageOps.exif_transpose(image).convert("RGB")
                return rgb, orientation, metadata.get("DateTimeOriginal"), "NEF"
        except OSError:
            continue
    check(False, "NEF 缺少可解码的内嵌预览")


def photo(p):
    if p.suffix.lower() == ".nef":
        return nef_preview(p)
    with Image.open(p) as img:
        check(img.width * img.height <= Image.MAX_IMAGE_PIXELS, "图片过大")
        orient = img.getexif().get(274, 1)
        date = img.getexif().get(36867) or img.getexif().get(306)
        return (
            ImageOps.exif_transpose(img).convert("RGB"),
            orient,
            str(date) if date else None,
            img.format,
        )


def probe(p, kind):
    if kind == "image":
        img, rotation, date, codec = photo(p)
        return {
            "width": img.width,
            "height": img.height,
            "orientation": rotation,
            "date": date,
            "codec": codec,
            "duration": None,
        }, img
    data = json.loads(
        command(
            "ffprobe",
            p,
            "-i",
            "-select_streams",
            "V:0",
            "-show_streams",
            "-show_format",
            "-of",
            "json",
        )
    )
    s = data["streams"][0]
    check(s["width"] * s["height"] <= Image.MAX_IMAGE_PIXELS, "视频过大")
    fmt = data["format"]
    angle = next(
        (v["rotation"] for v in s.get("side_data_list", []) if "rotation" in v),
        s.get("tags", {}).get("rotate"),
    )
    return {
        "width": s["width"],
        "height": s["height"],
        "orientation": angle,
        "duration": float(fmt["duration"]) if fmt.get("duration") else None,
        "codec": s.get("codec_name"),
        "date": fmt.get("tags", {}).get("creation_time"),
    }, None


def frame(p, duration):
    best = None
    score = -1
    for offset in (0.15, 0.45, 0.75):
        try:
            raw = command(
                "ffmpeg",
                p,
                "-ss",
                str(offset * (duration or 0)),
                "-i",
                "-frames:v",
                "1",
                "-vf",
                "scale=960:960:force_original_aspect_ratio=decrease",
                "-c:v",
                "png",
                "-f",
                "image2pipe",
                "pipe:1",
            )
            img = Image.open(io.BytesIO(raw)).convert("RGB")
            gray = img.convert("L")
            stat = ImageStat.Stat(gray)
            if not 8 < stat.mean[0] < 247 or stat.stddev[0] < 3:
                continue
            value = ImageStat.Stat(gray.filter(ImageFilter.FIND_EDGES)).mean[0]
            if value > score:
                best = img
                score = value
        except (OSError, subprocess.CalledProcessError):
            continue
    check(best is not None, "没有可用帧")
    return best


def thumbnails(img):
    for size in (360, 960):
        thumb = img.copy()
        thumb.thumbnail((size, size), Image.Resampling.LANCZOS)
        buf = io.BytesIO()
        thumb.save(buf, "JPEG", quality=85)
        yield buf.getvalue()
