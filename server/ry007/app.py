"""Сборка приложения. Dev-сервер: `uvicorn --factory ry007.app:create_app`."""
from __future__ import annotations

from fastapi import FastAPI, Request

from . import api_dev, api_device, api_parent, errors, migrations, signing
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
    app = FastAPI(title="RY007 server", docs_url="/docs" if settings.env != "prod" else None, redoc_url=None,
                  openapi_url="/openapi.json" if settings.env != "prod" else None)
    app.state.ctx = Ctx(settings=settings, db=db, signer=signing.load_signer(settings))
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

    app.include_router(api_parent.router)
    app.include_router(api_device.router)
    if settings.dev_endpoints:
        app.include_router(api_dev.router)
    return app
