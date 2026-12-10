"""Сборка приложения. Dev-сервер: `uvicorn --factory ry007.app:create_app`."""
from __future__ import annotations

from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from starlette.routing import Route

from . import api_dev, api_device, api_miniapp, api_parent, api_public_frp, errors, migrations, signing, trust
from .mcp import server as mcp_server
from .config import Settings
from .ctx import Ctx
from .db import Database


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    if settings.dev_endpoints and settings.env == "prod":
        raise RuntimeError("RY007_DEV_ENDPOINTS нельзя включать при RY007_ENV=prod")
    db = Database(settings.db_path)
    with db.read() as con:
        migrations.run(con)
    ctx = Ctx(settings=settings, db=db, signer=signing.load_signer(settings),
              next_signer=trust.load_next_signer(settings))
    gateway, mcp = mcp_server.build_mount(ctx)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):  # noqa: ANN202
        async with mcp_server.running(mcp):   # менеджер сессий MCP должен жить, пока живёт приложение
            yield

    app = FastAPI(title="RY007 server", lifespan=lifespan, docs_url="/docs" if settings.env != "prod" else None, redoc_url=None,
                  openapi_url="/openapi.json" if settings.env != "prod" else None)
    app.state.ctx = ctx
    errors.install(app)

    @app.middleware("http")
    async def _limit_body(request: Request, call_next):  # noqa: ANN001, ANN202
        length = request.headers.get("content-length", "")
        if length.isdigit() and int(length) > settings.max_body_bytes:
            return errors.error_response(request, 413, "payload_too_large", "Запрос слишком большой.")
        return await call_next(request)

    @app.get("/healthz")
    def healthz() -> dict:
        return {"status": "ok"}

    app.router.routes.append(Route("/mcp", endpoint=gateway))   # MCP для Claude/GPT: Bearer-токен родителя
    app.include_router(api_parent.router)
    app.include_router(api_device.router)
    app.include_router(api_miniapp.router)
    app.include_router(api_public_frp.router)   # ADR-014: вход Google для защиты от сброса
    if settings.dev_endpoints:
        app.include_router(api_dev.router)
    return app
