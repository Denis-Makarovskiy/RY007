"""Раздача Mini App (`/app/`): статика из каталога `miniapp/` и заголовки безопасности.

Отдаём только `index.html`, `css/`, `js/` и (не в prod) `mock/`; тесты и README наружу не выходят."""
from __future__ import annotations

import mimetypes
from pathlib import Path

from fastapi import APIRouter, Request
from fastapi.responses import FileResponse, RedirectResponse, Response

from .ctx import Ctx

router = APIRouter(tags=["miniapp"])

CSP = ("default-src 'self'; script-src 'self' https://telegram.org; connect-src 'self'; img-src 'self' data:; "
       "style-src 'self'; frame-ancestors https://web.telegram.org https://*.telegram.org")
SECURITY_HEADERS = {
    "Content-Security-Policy": CSP,
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Cache-Control": "no-cache",
}
_ALLOWED_TOP = {"css", "js"}
_TYPES = {".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8", ".html": "text/html; charset=utf-8",
          ".json": "application/json; charset=utf-8", ".svg": "image/svg+xml"}


def miniapp_root(ctx: Ctx) -> Path:
    if ctx.settings.miniapp_dir:
        return Path(ctx.settings.miniapp_dir).resolve()
    return Path(__file__).resolve().parents[2] / "miniapp"


def _not_found() -> Response:
    return Response("Не найдено", status_code=404, media_type="text/plain; charset=utf-8", headers=SECURITY_HEADERS)


@router.get("/app")
def app_redirect() -> RedirectResponse:
    return RedirectResponse("/app/", status_code=308)


@router.get("/app/{path:path}")
def app_file(path: str, request: Request) -> Response:
    ctx: Ctx = request.app.state.ctx
    root = miniapp_root(ctx)
    rel = path or "index.html"
    parts = Path(rel).parts
    dirs = _ALLOWED_TOP | ({"mock"} if ctx.settings.env != "prod" else set())
    if not ((len(parts) == 1 and parts[0] == "index.html") or (len(parts) > 1 and parts[0] in dirs)):
        return _not_found()
    target = (root / rel).resolve()
    if root not in target.parents or not target.is_file():
        return _not_found()
    media = _TYPES.get(target.suffix) or mimetypes.guess_type(target.name)[0] or "application/octet-stream"
    return FileResponse(target, media_type=media, headers=SECURITY_HEADERS)
