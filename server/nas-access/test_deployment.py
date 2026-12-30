import json
import os
import tempfile
import unittest
from pathlib import Path

from aiohttp.test_utils import TestClient, TestServer

from init_config import create
from serve import application


class DeploymentTest(unittest.IsolatedAsyncioTestCase):
    async def test_templates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)/"private"
            mask = os.umask(0o077)
            try:
                create(root, "https://vps.invalid/files", 7, "https://home.invalid:5245/")
            finally:
                os.umask(mask)
            with self.assertRaises(FileExistsError):
                create(root, "https://vps.invalid/files", 7, "https://home.invalid:5245/")
            for role in ("vps","home"):
                path = root/(role+".json")
                self.assertEqual(path.stat().st_mode & 0o077,0)
                cfg = json.loads(path.read_text())
                cfg["database"] = str(root/(role+".sqlite"))
                if role == "home":
                    self.assertNotIn("signing",cfg)
                    self.assertNotIn("ownerKey",cfg)
                    cfg.update(read={"username":"reader","password":"synthetic"}, dav=["backup","synthetic"],
                               vps="http://127.0.0.1:1")
                async with TestClient(TestServer(await application(cfg))) as client:
                    if role == "vps":
                        self.assertFalse(cfg["p2pVerified"])
                        res = await client.get("/files/nas-api/v1/manage")
                        self.assertEqual(res.status,200)
                        self.assertNotIn(cfg["ownerKey"],await res.text())
                        self.assertEqual((await client.post("/files/nas-api/v1/login")).status,503)
                    else:
                        self.assertEqual((await client.get("/nas-access/v1/api/me")).status,401)
