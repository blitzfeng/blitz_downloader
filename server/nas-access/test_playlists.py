"""使用合成媒体、两个独立签名身份与临时目录验证家庭列表。"""
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import test_gateway
from playlist_db import backup, import_once, model, settings, store

ROOT = "/watch-api/v1/libraries/nas/"


def create(generation):
    oid = model.fresh()
    return dict(format=1, generation=generation, operationId=oid, playlistId=model.fresh(),
                baseVersion=None, kind="create", name="测试", manual=0,
                arguments=[dict(videoId="v1", relation=oid, ordinal=0)])


def prepare(cfg, root):
    path = root / "lists"
    cfg["playlists"] = dict(libraryId="nas", directory=str(path), accounts={"4": True})
    target = settings(cfg["site"], "nas", path)
    target.root.mkdir(parents=True)
    backup.initialize(target)


class PlaylistTest(test_gateway.GatewayTest):
    test_limited_network = test_wss_capability = None
    test_lease_expiry = test_sources = test_rollback = test_grants = None
    test_other_installation = test_play = test_webdav = None

    def configure_home(self, cfg):
        prepare(cfg, self.root)

    async def test_sync(self):
        await self.setup_device()
        await self.exchange()
        info = json.loads(await self.go("GET", ROOT + "access"))
        self.assertTrue(info["canEdit"])
        gen = info["generation"]
        op = create(gen)
        post = ROOT + "operations"
        await self.go("POST", post, dict(op, generation=model.fresh()), 409)
        await self.go("POST", post, op, 401, c=test_gateway.base.Client())
        raw = b" " * 70000 + model.encode(op)
        result = await self.go("POST", post, raw)
        self.assertEqual(result, await self.go("POST", post, op))
        await self.go("POST", post, dict(op, name="冲突"), 409)
        self.c = test_gateway.base.Client()
        await self.setup_device()
        await self.exchange()
        snapshot = json.loads(await self.go("GET", ROOT + "snapshot"))
        self.assertEqual(snapshot["cursor"], 1)
        changes = ROOT + f"changes?generation={gen}&after=0&limit=100"
        page = json.loads(await self.go("GET", changes))
        self.assertEqual(snapshot["playlists"], [page["changes"][0]["playlist"]])
        await self.go("GET", changes + "&limit=1", expect=400)
        await self.go("GET", ROOT + "snapshot?x=1", expect=400)
        await self.action("revoke", 1)
        await self.agent.sync()
        await self.go("GET", ROOT + "access", expect=403)

    async def test_permissions(self):
        await self.setup_device()
        await self.exchange()
        await self.go("GET", ROOT.replace("/nas/", "/other/") + "access", expect=403)
        self.gateway.playlists.accounts = {"4": False}
        info = json.loads(await self.go("GET", ROOT + "access"))
        self.assertFalse(info["canEdit"])
        await self.go("POST", ROOT + "operations", create(info["generation"]), 403)
        self.gateway.playlists.accounts = {"5": True}
        await self.go("GET", ROOT + "access", expect=403)

    async def test_downloader(self):
        await self.setup_device("downloader")
        await self.exchange()
        await self.go("GET", ROOT + "access", expect=403)


class MigrationTest(unittest.TestCase):
    def test_migration(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = settings("https://vps.invalid", "vps", root)
            src.root.mkdir()
            backup.initialize(src)
            db = store.Store(src.path, src.site, src.scopes)
            with db.transaction("vps/personal") as tx:
                gen = tx.gen
                tx.write(create(gen))
            self.assertTrue(backup.Backup(src, db).tick(force=True))
            source = src.root / "vps/personal/latest.json"
            before = source.read_bytes()
            library = root / "nas"
            sha = hashlib.sha256(b"1").hexdigest()
            media = f"media/{sha[:2]}/{sha}.mp4"
            video = dict(ordinal=1, role="video", path=media, size=1, sha256=sha)
            row = dict(id="v1", type="video", members=[video])
            meta = dict(schemaVersion=1, libraryId="nas", versionId="v2")
            data = model.encode(dict(meta, items=[row]))
            path = "versions/v2/catalog.json"
            ref = dict(path=path, size=len(data), sha256=hashlib.sha256(data).hexdigest())
            marker = model.encode(dict(meta, completedAt=1, sequence=1, catalog=ref))
            for name, value in [(media, b"12"), (path, data), ("commits/1-v2.json", marker)]:
                (library / name).parent.mkdir(parents=True)
                (library / name).write_bytes(value)
            dest = root / "restored"
            args = source, src.site, "vps/personal", library, "https://nas.invalid", dest
            with self.assertRaises(model.Error):
                import_once(*args)
            self.assertFalse(dest.exists())
            (library / media).write_bytes(b"1")
            self.assertEqual(import_once(*args), dict(head=1, lists=1, members=1, receipts=1))
            with self.assertRaises(model.Error):
                import_once(*args)
            target = settings(args[-2], "nas", dest)
            restored = store.Store(target.path, target.site, target.scopes, readonly=True)
            self.assertNotEqual(restored.generations["nas/personal"], gen)
            self.assertEqual(source.read_bytes(), before)
