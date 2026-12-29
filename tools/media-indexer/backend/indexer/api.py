import secrets
import threading
from contextlib import asynccontextmanager
from datetime import datetime
from pathlib import Path
from typing import Literal

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, ConfigDict

from .manager import Manager, diagnosis


class Command(BaseModel):
    model_config = ConfigDict(extra="forbid")
    source: Literal["Media", "Collections"]
    action: Literal[
        "inventory",
        "full",
        "incremental",
        "pause",
        "resume",
        "cancel",
        "retry",
        "enable",
        "schedule",
    ]
    item: str | None = None
    time: str | None = None
    audience_checked: bool = False
    atomic_checked: bool = False


def create(manager):
    token = secrets.token_urlsafe()

    @asynccontextmanager
    async def lifespan(app):
        stop = threading.Event()

        def timer():
            while not stop.is_set():
                manager.tick(datetime.now())
                stop.wait(10)

        thread = threading.Thread(target=timer, daemon=True)
        thread.start()
        yield
        stop.set()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.middleware("http")
    async def local(request: Request, call_next):
        headers = request.headers
        host = headers.get("host")
        if (
            host != "127.0.0.1:8731"
            or headers.get("origin", "http://" + host) != "http://" + host
            or headers.get("sec-fetch-site", "none") not in ("none", "same-origin")
            or (request.method != "GET" and headers.get("x-blitz-token") != token)
        ):
            return JSONResponse({"detail": "仅限本机同源管理页"}, 403)
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; frame-ancestors 'none'; object-src 'none'"
        )
        return response

    @app.get("/api/status")
    def status(source: Literal["Media", "Collections"] = "Media", page: int = 0):
        result = manager.status()
        for name, j in result["sources"].items():
            for field in ("duplicates", "errors"):
                entries = j.get(field, [])
                j[field + "Total"] = len(entries)
                offset = max(0, page) * 10
                j[field] = entries[offset : offset + 10] if source == name else []
        return dict(result, token=token)

    @app.post("/api/command")
    def control(body: Command):
        try:
            return manager.command(**body.model_dump())
        except Exception as e:  # noqa: BLE001 - 在任务边界统一脱敏，避免暴露真实路径和凭据
            raise HTTPException(409, diagnosis(e))

    dist = Path(__file__).resolve().parents[2] / "frontend/dist"
    if dist.is_dir():
        app.mount("/", StaticFiles(directory=dist, html=True))
    return app


def build():
    return create(Manager())
