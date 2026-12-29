import json
import os
import shutil
import subprocess

import pytest
from indexer import manager, scan, volume
from indexer.manager import Manager
from indexer.publish import Publisher, verify
from indexer.volume import Problem
from PIL import Image


@pytest.fixture
def env(tmp_path, monkeypatch):
    root = tmp_path / "disk"
    for s in (*volume.SOURCES, "Cinema", "BlitzDownloader"):
        (root / s).mkdir(parents=True)
    monkeypatch.setattr(manager, "identity", lambda path: "fake")
    m = Manager(tmp_path / "work")
    m.command("bind", root=str(root))
    return root, m


def enable(m, s="Media"):
    m.command("enable", s, audience_checked=True, atomic_checked=True)


def run(m, s="Media", action="incremental", **kwargs):
    j = m.command(action, s, **kwargs)
    assert j["state"] == "已完成", j
    return j


def test_inventory(env, tmp_path, monkeypatch):
    root, m = env
    with pytest.raises(Problem):
        volume.identity(root)
    folder = root / "Media" / ("中文" * 35)
    folder.mkdir()
    (folder / "1.mp4").write_bytes(b"123")
    for k in ("a.part.mp4", ".a.mp4", "a.exe"):
        (folder / k).touch()
    folder.chmod(0o555)
    try:
        r = run(m, action="inventory")["report"]
        assert (
            r["count"] == 1
            and r["bytes"] == 3
            and r["depth"] == 1
            and r["skipped"] == 3
        )
        assert (
            r["groups"]["format:mp4"]["bytes"] == 3 and not (root / ".blitz").exists()
        )
    finally:
        folder.chmod(0o755)
    (folder / "link").symlink_to(tmp_path)
    assert m.command("inventory", "Media")["state"] == "失败"
    monkeypatch.setattr(manager, "identity", lambda p: "other")
    with pytest.raises(Problem):
        m.command("inventory", "Media")


def test_identity(env, monkeypatch):
    root, m = env
    enable(m)
    p = root / "Media/a.jpg"
    Image.new("RGB", (1200, 200), "red").save(p)
    first = run(m, action="full")
    _, rows = verify(root, "Media")
    assert rows[p.name]["info"]["width"] == 1200
    assert run(m)["revision"] == first["revision"]
    new = p.rename(p.with_name("b.jpg"))
    run(m)
    assert verify(root, "Media")[1][new.name]["id"] == rows["a.jpg"]["id"]
    shutil.copy(new, p)
    assert run(m)["duplicates"]
    Image.new("RGB", (24, 24), "blue").save(p)
    run(m)
    assert verify(root, "Media")[1][p.name]["version"] != rows[p.name]["version"]
    p.unlink()
    assert run(m)["counts"]["missing"] == 1
    run(m, action="rollback")
    assert not verify(root, "Media")[1]["a.jpg"].get("missing")
    old = verify(root, "Media")[0]
    monkeypatch.setattr(
        scan, "inventory", lambda *a: (_ for _ in ()).throw(PermissionError())
    )
    assert m.command("full", "Media")["state"] == "失败"
    assert verify(root, "Media")[0] == old


def test_album(env):
    root, m = env
    s = "Collections"
    enable(m, s)
    a = root / s / "剪辑"
    a.mkdir()
    subprocess.run(
        [
            "ffmpeg",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=320x240:rate=10",
            "-t",
            "1",
            "-pix_fmt",
            "yuv420p",
            str(a / "10.mp4"),
        ],
        check=True,
    )
    shutil.copy(a / "10.mp4", a / "2.mp4")
    Image.new("RGB", (30, 20), "red").save(a / "2.jpg")
    (a / "bad.mp4").touch()
    j = run(m, s)
    assert len(j["errors"]) == 1, j
    meta, rows = verify(root, s)
    assert meta["albums"]["剪辑"]["videos"][:2] == ["剪辑/2.mp4", "剪辑/10.mp4"]
    assert Image.open(root / rows["剪辑/2.mp4"]["previews"][0]["path"]).width == 30
    (a / "collection.json").write_text(
        json.dumps({"order": ["10.mp4", "10.mp4", "../x"]})
    )
    assert len(run(m, s, "retry", item="剪辑/bad.mp4")["report"]["warnings"]) == 2
    assert verify(root, s)[0]["albums"]["剪辑"]["videos"][0] == "剪辑/10.mp4"


def test_safe_publish(env, monkeypatch):
    root, m = env
    with pytest.raises(Problem):
        m.command("full", "Media")
    enable(m)
    first = run(m)
    Image.new("RGB", (50, 50)).save(root / "Media/a.png")
    with monkeypatch.context() as patch:
        patch.setattr(
            Publisher, "switch", lambda *args: (_ for _ in ()).throw(OSError())
        )
        assert m.command("full", "Media")["state"] == "失败"
    assert verify(root, "Media")[0]["revision"] == first["revision"]
    run(m)
    meta, _rows = verify(root, "Media")
    (root / meta["parts"][0]["path"]).write_text("[]")
    with pytest.raises(Problem):
        verify(root, "Media")


def test_lock_and_restart(env):
    _root, m = env
    enable(m)
    with m.lock(), pytest.raises(Problem):
        m.command("full", "Media")
    m.put("Media", {"state": "运行中", "action": "full"})
    assert m.status()["sources"]["Media"]["state"] == "已暂停"
    run(m, action="resume")


def test_api(env):
    from fastapi.testclient import TestClient
    from indexer.api import create

    _root, m = env
    with TestClient(create(m), base_url="http://127.0.0.1:8731") as client:
        assert (
            client.get("/api/status", headers={"host": "external"}).status_code == 403
        )
        headers = {"X-Blitz-Token": client.get("/api/status").json()["token"]}
        url = "/api/command"
        body = {"action": "inventory", "source": "Media"}
        assert client.post(url, json=body).status_code == 403
        assert (
            client.post(
                url, json=body, headers={**headers, "Origin": "https://external.test"}
            ).status_code
            == 403
        )
        assert (
            client.post(url, json=dict(body, root="/"), headers=headers).status_code
            == 422
        )
        assert client.post(url, json=body, headers=headers).json()["state"] == "已完成"
        assert m.status()["sources"]["Media"]["report"]["count"] == 0
        m.put("Media", {"errors": [["bad", "解码失败"]] * 13})
        assert (
            len(client.get("/api/status?page=1").json()["sources"]["Media"]["errors"])
            == 3
        )


def test_schedule(env, monkeypatch):
    from datetime import datetime, timedelta

    _root, m = env
    enable(m)
    plan = m.command("schedule", "Media", time="02:00")
    due = datetime.fromisoformat(plan["next"])
    m.tick(due)
    m.tick(due)
    assert m.get("planMedia")["result"] == "已完成"
    m.tick(due + timedelta(days=2, hours=2))
    assert "错过" in m.get("planMedia")["result"]
    monkeypatch.setattr(manager, "identity", lambda p: "other")
    m.tick(due + timedelta(days=3))
    assert "卷" in m.get("planMedia")["result"]
    assert m.command("schedule", "Media") == {}


def test_change_during_scan(env, monkeypatch):
    root, m = env
    enable(m)
    p = root / "Media/x.jpg"
    Image.new("RGB", (2, 4)).save(p)
    original = scan.process

    def changed(*args):
        result = original(*args)
        p.write_bytes(b"xy")
        return result

    monkeypatch.setattr(scan, "process", changed)
    assert m.command("full", "Media")["state"] == "失败"
    assert not (root / ".blitz/indexes/media/manifest.json").exists()


def test_photo_and_limits(env, monkeypatch):
    from indexer import media

    root, _m = env
    p = root / "Media/a.jpg"
    exif = Image.Exif()
    exif[274] = 6
    exif[306] = "2020:02:01"
    Image.new("RGB", (30, 60)).save(p, exif=exif)
    info, img = media.probe(p, "image")
    assert img.size == (60, 30) and info["date"] == "2020:02:01"
    monkeypatch.setattr(media.Image, "MAX_IMAGE_PIXELS", 100)
    with pytest.raises(Image.DecompressionBombError):
        media.photo(p)

    def timeout(cmd, **opts):
        assert (
            opts["timeout"] == 25
            and cmd[cmd.index("-protocol_whitelist") + 1] == "file"
        )
        raise subprocess.TimeoutExpired(cmd, 25)

    monkeypatch.setattr(media.subprocess, "run", timeout)
    assert scan.process(p, {"kind": "video"}, None) == []


def test_preflight_and_recover(env, monkeypatch):
    root, m = env
    with pytest.raises(Problem):
        m.command("enable", "Media", audience_checked=True)
    enable(m)
    with monkeypatch.context() as patch:
        patch.setattr(
            scan.shutil, "disk_usage", lambda p: type("Disk", (), {"free": 0})
        )
        assert m.command("full", "Media")["state"] == "失败"
    assert not (root / ".blitz").exists()
    Image.new("RGB", (5, 5)).save(root / "Media/a.jpg")
    with monkeypatch.context() as patch:
        patch.setattr(
            Publisher, "switch", lambda *args: (_ for _ in ()).throw(OSError())
        )
        assert m.command("full", "Media")["state"] == "失败"
    run(m)
    old = verify(root, "Media")
    fresh = Manager(m.home.parent / "fresh")
    fresh.command("bind", root=str(root))
    enable(fresh)
    assert run(fresh)["revision"] == old[0]["revision"]
    with pytest.raises(Problem):
        volume.inside(root, "../Media")
    old[0]["count"] = 98
    with pytest.raises(Problem):
        verify(root, "Media", old[0])


def test_suspended(env, monkeypatch):
    root, m = env
    enable(m)
    for name in ("a", "b"):
        Image.new("RGB", (8, 8), name == "a" and "red" or "blue").save(
            root / "Media" / (name + ".jpg")
        )
    process = scan.process

    def pause(*args):
        m.command("pause", "Media")
        return process(*args)

    monkeypatch.setattr(scan, "process", pause)
    assert m.command("full", "Media")["state"] == "已暂停"
    assert m.command("cancel", "Media")["state"] == "已取消"
    assert not (root / ".blitz/indexes/media/manifest.json").exists()


def test_normalization(env, monkeypatch):
    root, _m = env
    folder = root / "Media"
    (folder / "a.jpg").touch()
    it = type(folder).iterdir
    monkeypatch.setattr(
        type(folder),
        "iterdir",
        lambda p: iter([folder / "a.jpg", folder / "A.jpg"]) if p == folder else it(p),
    )
    with pytest.raises(Problem):
        volume.inventory(folder, "Media")


def test_manual_and_black(env):
    root, m = env
    s = "Collections"
    enable(m, s)
    a = root / s / "合集"
    a.mkdir()
    p = a / "clip.mp4"
    subprocess.run(
        [
            "ffmpeg",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=black:size=320x240:rate=10",
            "-t",
            "1",
            str(p),
        ],
        check=True,
    )
    assert run(m, s)["counts"]["failed"] == 1
    Image.new("RGB", (1400, 700), "red").save(a / "clip.png")
    assert run(m, s)["counts"]["updated"] == 1
    r = verify(root, s)[1]["合集/clip.mp4"]
    assert [Image.open(root / ref["path"]).width for ref in r["previews"]] == [360, 960]
    Image.new("RGB", (1400, 700), "blue").save(a / "clip.png")
    run(m, s)
    new = verify(root, s)[1]["合集/clip.mp4"]
    assert new["id"] == r["id"] and new["previews"] != r["previews"]


def test_cli(tmp_path):
    import os

    def call(*args):
        return subprocess.run(
            ["blitz-media", *args],
            check=False,
            capture_output=True,
            text=True,
            env={**os.environ, "HOME": str(tmp_path)},
        )

    assert json.loads(call("status").stdout)["sources"]["Media"]["enabled"] is False
    failure = call("inventory", "Media")
    assert failure.returncode == 1 and "error" in json.loads(failure.stdout)


def test_contract(env):
    root, m = env
    enable(m)
    (root / "Media/1.mp4").touch()
    run(m)
    doc, rows = verify(root, "Media")
    raw = json.dumps([doc, rows])
    assert str(root) not in raw and "https://" not in raw
    doc["parts"][0]["path"] = "../outside"
    with pytest.raises(Problem):
        verify(root, "Media", doc)


def test_documented_index(tmp_path):
    from pathlib import Path

    docs = Path(__file__).resolve().parents[3] / "docs/home-index-v1"
    target = tmp_path / ".blitz/indexes/media"
    part = target / ("0" * 32)
    part.mkdir(parents=True)
    shutil.copy(docs / "manifest.json", target)
    shutil.copy(docs / "0.json", part)
    assert verify(tmp_path, "Media")[1]["Videos/示例.mp4"]["error"]


def test_inventory_share(tmp_path, monkeypatch):
    import os
    from types import SimpleNamespace

    root = tmp_path / "Media"
    root.mkdir()
    (root / "照片").mkdir()
    (root / "照片" / "1.jpg").write_bytes(b"123")
    monkeypatch.setattr(volume, "identity", lambda path: "share")
    with pytest.raises(Problem):
        volume.inventory_share(root, "Media")
    monkeypatch.setattr(
        os, "statvfs", lambda path: SimpleNamespace(f_flag=os.ST_RDONLY)
    )
    result = volume.inventory_share(root, "Media")
    assert result["sections"]["照片"] == {"count": 1, "bytes": 3}
    assert not (root / ".blitz").exists()
    ids = iter(["a", "b"])
    monkeypatch.setattr(volume, "identity", lambda path: next(ids))
    with pytest.raises(Problem):
        volume.inventory_share(root, "Media")


def test_split_shares(tmp_path, monkeypatch):
    source = tmp_path / "Photos"
    output = tmp_path / "Index"
    source.mkdir()
    output.mkdir()
    original = source / "1.jpg"
    Image.new("RGB", (55, 25), "red").save(original)
    before = original.read_bytes()
    monkeypatch.setattr(
        volume.SplitRoot, "binding", lambda self: {"source": "media", "output": "index"}
    )
    m = Manager(tmp_path / "work")
    m.bind_shares("Media", source, output)
    enable(m)
    first = run(m)
    assert first["counts"]["new"] == 1
    assert (output / "indexes/media/manifest.json").is_file()
    assert list(source.iterdir()) == [original] and original.read_bytes() == before
    assert run(m)["revision"] == first["revision"]
    with pytest.raises(Problem):
        Publisher(m.root("Media"), "Media", lambda: None).write("Media/1.jpg", b"")
    monkeypatch.setattr(
        volume.SplitRoot, "binding", lambda self: {"source": "other", "output": "index"}
    )
    with pytest.raises(Problem):
        m.command("incremental", "Media")


def test_embedded_nef(tmp_path, monkeypatch):
    import io
    from types import SimpleNamespace

    from indexer import media

    p = tmp_path / "test.NEF"
    p.touch()
    doc = io.BytesIO()
    Image.new("RGB", (100, 150), "blue").save(doc, format="JPEG")

    def extract(cmd, **kwargs):
        assert cmd[-1] == str(p)
        if "-j" in cmd:
            return SimpleNamespace(stdout=b'[{"Orientation":6}]')
        return SimpleNamespace(stdout=doc.getvalue() if "-PreviewImage" in cmd else b"")

    monkeypatch.setattr(media.subprocess, "run", extract)
    monkeypatch.setattr(shutil, "which", lambda name: "exiftool")
    assert volume.inventory(tmp_path, "Media")[0][p.name]["kind"] == "image"
    info, img = media.probe(p, "image")
    assert info["codec"] == "NEF" and img.size == (150, 100)
    assert p.stat().st_size == 0


@pytest.mark.parametrize("reason", ["pause", "disconnect", "crash"])
def test_fingerprint_restart(env, monkeypatch, reason):
    root, m = env
    enable(m)
    for name in "abc":
        Image.new("RGB", (8, 8), "red").save(
            root / "Media" / (name + ".png"), compress_level=0
        )
    original = scan.digest
    hashed = []

    def interrupted(path, quick=False, **kwargs):
        if not quick:
            if len(hashed) == 2:
                if reason == "pause":
                    raise manager.Stop("pause")
                if reason == "crash":
                    raise SystemExit
                raise OSError()
            hashed.append(path)
        return original(path, quick, **kwargs)

    with monkeypatch.context() as patch:
        patch.setattr(scan, "digest", interrupted)
        if reason == "crash":
            with pytest.raises(SystemExit):
                m.command("full", "Media")
        else:
            job = m.command("full", "Media")
            assert job["state"] == ("已暂停" if reason == "pause" else "失败")
    assert not (root / ".blitz/indexes/media/manifest.json").exists()
    st = hashed[0].stat()
    Image.new("RGB", (8, 8), "blue").save(hashed[0], compress_level=0)
    assert hashed[0].stat().st_size == st.st_size
    os.utime(hashed[0], ns=(st.st_atime_ns, st.st_mtime_ns))
    fresh = Manager(m.home)
    fresh.status()
    resumed = run(fresh, action="resume")
    assert resumed["restoredFiles"] == 1
    rows = verify(root, "Media")[1]
    for name, row in rows.items():
        assert row["version"] == original(root / "Media" / name)
    assert run(fresh, action="full")["restoredFiles"] == 0
