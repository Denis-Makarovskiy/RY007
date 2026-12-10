"""Публичные страницы входа Google для защиты от сброса (ADR-014). Без initData Mini App: их открывает внешний браузер.

GET /v1/public/frp/google/start?ticket=…      переход на вход Google (OpenID Connect, PKCE, state = билет, nonce)
GET /v1/public/frp/google/callback?code&state  обмен кода, проверка токена, запись аккаунта, страница «Аккаунт добавлен»

В адресе нет данных семьи, кроме билета. Неверный, чужой, использованный, просроченный билет и чужой браузер отвечают одной и той
же страницей. Билет гасится до обращения к Google. Токены Google не хранятся, почта в журналы и аудит не пишется."""
from __future__ import annotations

import html
import logging
from typing import Annotated

from fastapi import APIRouter, Depends, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response

from . import audit, frp, frp_google, health
from .ctx import Ctx, get_ctx

log = logging.getLogger(__name__)
router = APIRouter(prefix="/v1/public/frp/google", tags=["public-frp"])
Context = Annotated[Ctx, Depends(get_ctx)]

COOKIE = "ry007_frp_b"
COOKIE_PATH = "/v1/public/frp/google"
SECURITY_HEADERS = {
    "Cache-Control": "no-store", "Referrer-Policy": "no-referrer", "X-Content-Type-Options": "nosniff",
    "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
}
_PAGE = ("<!doctype html><html lang=\"ru\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
         "<title>{title}</title><style>body{{font:18px/1.45 system-ui,sans-serif;margin:0;padding:32px 20px;max-width:30em;margin-inline:auto}}"
         "h1{{font-size:1.3em}}</style></head><body><h1>{title}</h1><p>{text}</p></body></html>")


def _page(title: str, text: str, status: int = 200) -> HTMLResponse:
    return HTMLResponse(_PAGE.format(title=html.escape(title), text=html.escape(text)), status_code=status, headers=SECURITY_HEADERS)


def _invalid() -> HTMLResponse:
    return _page("Ссылка не действует", "Она устарела или уже использована. Вернитесь в Telegram и нажмите «Привязать аккаунт» ещё раз.", 400)


def _disabled() -> HTMLResponse:
    return _page("Пока недоступно", "Вход через Google для защиты от сброса ещё не настроен.", 503)


def _throttled(ctx: Ctx, request: Request) -> HTMLResponse | None:
    if ctx.enroll_limiter.allow(f"frp-public:{request.client.host if request.client else 'unknown'}"):
        return None
    return HTMLResponse(_PAGE.format(title="Слишком часто", text="Подождите минуту и попробуйте снова."), status_code=429,
                        headers={**SECURITY_HEADERS, "Retry-After": "60"})


@router.get("/start")
def start(request: Request, ctx: Context, ticket: str = "") -> Response:
    s = ctx.settings
    if not frp_google.enabled(s):
        return _disabled()
    if (limited := _throttled(ctx, request)) is not None:
        return limited
    with ctx.db.transaction() as con:
        opened = frp_google.open_ticket(con, ticket, request.cookies.get(COOKIE))
    if opened is None:
        return _invalid()
    row, mark = opened
    url = frp_google.authorization_url(client_id=s.google_oauth_client_id, redirect_uri=frp_google.redirect_uri(s), state=ticket,
                                       nonce=row["nonce"], verifier=frp_google.verifier_of(ticket))
    response = RedirectResponse(url, status_code=302, headers=SECURITY_HEADERS)
    if mark is not None:
        response.set_cookie(COOKIE, mark, max_age=int(frp_google.TICKET_TTL.total_seconds()), path=COOKIE_PATH, httponly=True,
                            secure=True, samesite="lax")
    return response


@router.get("/callback")
def callback(request: Request, ctx: Context, state: str = "", code: str = "", error: str = "") -> Response:
    s = ctx.settings
    if not frp_google.enabled(s):
        return _disabled()
    if (limited := _throttled(ctx, request)) is not None:
        return limited
    with ctx.db.transaction() as con:   # 1) билет гасится до обращения к Google
        row = frp_google.consume_ticket(con, state, request.cookies.get(COOKIE))
    if row is None:
        return _invalid()
    family_id, parent_id = row["family_id"], row["parent_id"]

    def failed(reason: str) -> HTMLResponse:
        with ctx.db.transaction() as con:
            audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.frp_google_failed",
                        object_type="family", object_id=family_id, details={"reason": reason})
            health.record(con, "miniapp", "failure", reason=f"frp_google_{reason}", family_id=family_id)
        return _page("Аккаунт не добавлен", "Не удалось подтвердить аккаунт Google. Вернитесь в Telegram и попробуйте ещё раз.", 400)

    if error or not code:
        return failed("denied" if error == "access_denied" else "no_code")
    try:   # 2) сеть: обмен кода и проверка токена; ни токены, ни ответ Google дальше не идут
        claims = frp_google.complete(code=code, verifier=frp_google.verifier_of(state), nonce=row["nonce"],
                                     client_id=s.google_oauth_client_id, client_secret=s.google_oauth_client_secret,
                                     redirect_uri=frp_google.redirect_uri(s))
    except frp_google.GoogleError as exc:
        return failed(exc.code)
    except Exception:  # noqa: BLE001  (подробности не пишем: в них могут быть токены)
        log.warning("frp: неожиданный сбой входа Google")
        return failed("internal")
    with ctx.db.transaction() as con:   # 3) запись аккаунта
        result = frp.add_google_account(con, family_id=family_id, parent_id=parent_id, account_id=claims.sub, email=claims.email)
    if result == "limit":
        return _page("Аккаунтов уже пять", f"Больше {frp.MAX_ACCOUNTS} аккаунтов указать нельзя. Уберите лишние в Mini App и повторите.", 409)
    if result == "exists":
        return _page("Аккаунт уже в списке", "Этот аккаунт Google уже привязан. Эту вкладку можно закрыть.")
    return _page("Аккаунт привязан", "Готово, эту вкладку можно закрыть. Телефон включит защиту от сброса при ближайшей связи.")
