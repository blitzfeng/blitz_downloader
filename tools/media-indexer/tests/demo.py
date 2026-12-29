"""仅给 Playwright 提供临时合成卷。"""

import tempfile
from pathlib import Path

import uvicorn
from indexer import manager
from indexer.api import create

with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp) / "disk"
    for s in ("Media", "Collections"):
        (root / s).mkdir(parents=True)
    for n in range(11):
        (root / "Media" / f"{n}.mp4").touch()
    manager.identity = lambda path: "synthetic"
    m = manager.Manager(Path(tmp) / "work")
    m.command("bind", root=str(root))
    uvicorn.run(create(m), host="127.0.0.1", port=8731, access_log=False)
