"""Авторизация родителя по Telegram initData (Mini App). Берём только проверку подписи и срока.

Заголовок `X-Telegram-Init-Data`. Идентификатор родителя берётся только из проверенной подписи: `telegram_id` в теле
запроса не доверяем (схемы с `extra=forbid` такие тела отвергают). Без сессий: initData проверяется на каждом запросе.
RY007-ASSUMPTION: вторую подпись Telegram (Ed25519 `signature`, для сторонней проверки) не требуем, достаточно HMAC
по токену бота; повторное предъявление одного initData до истечения срока допустимо."""
from __future__ import annotations

import hashlib
import hmac
import json
from dataclasses import dataclass
from typing import Annotated
from urllib.parse import parse_qsl

from fastapi import Depends, Header

from . import clock
from .ctx import Ctx, get_ctx
from .errors import ApiError

FUTURE_SKEW_SECONDS = 60


@dataclass(frozen=True)
class InitData:
    auth_date: int
    user_id: int
    display_name: str


@dataclass(frozen=True)
class ParentPrincipal:
    parent_id: str
    family_id: str
    display_name: str


def _invalid() -> ApiError:
    return ApiError(401, "init_data_invalid", "Не удалось проверить вход через Telegram.")


def verify_init_data(init_data: str, bot_token: str, max_age_seconds: int) -> InitData:
    """Проверяет HMAC и срок. Подпись неверна — 401 `init_data_invalid`, устарело — 401 `init_data_expired`."""
    if not bot_token or ":" not in bot_token:
        raise ApiError(503, "temporarily_unavailable", "Вход временно недоступен.")
    if len(init_data) > 4096:
        raise _invalid()
    try:
        pairs = parse_qsl(init_data, keep_blank_values=True, strict_parsing=True, max_num_fields=50)
    except ValueError:
        raise _invalid() from None
    fields: dict[str, str] = {}
    for key, value in pairs:
        if key in fields:
            raise _invalid()
        fields[key] = value
    received = fields.get("hash")
    if not received or "auth_date" not in fields or "user" not in fields:
        raise _invalid()
    check = "\n".join(f"{k}={fields[k]}" for k in sorted(fields) if k != "hash")
    secret = hmac.new(b"WebAppData", bot_token.encode(), hashlib.sha256).digest()
    expected = hmac.new(secret, check.encode(), hashlib.sha256).hexdigest()
    # сравнение байтов: не-ASCII в `hash` не должен дать 500
    if not hmac.compare_digest(expected.encode(), received.lower().encode("utf-8", "replace")):
        raise _invalid()
    try:
        auth_date = int(fields["auth_date"])
    except ValueError:
        raise _invalid() from None
    now_ts = int(clock.now().timestamp())
    if now_ts - auth_date > max_age_seconds or auth_date - now_ts > FUTURE_SKEW_SECONDS:
        raise ApiError(401, "init_data_expired", "Вход устарел. Закройте и откройте приложение заново.")
    try:
        user = json.loads(fields["user"])
        user_id = int(user["id"])
    except (ValueError, KeyError, TypeError):
        raise _invalid() from None
    name = " ".join(p for p in (str(user.get("first_name") or "").strip(), str(user.get("last_name") or "").strip()) if p)
    return InitData(auth_date=auth_date, user_id=user_id, display_name=(name or "Родитель")[:100])


def require_parent(
    ctx: Annotated[Ctx, Depends(get_ctx)],
    x_telegram_init_data: Annotated[str | None, Header()] = None,
) -> ParentPrincipal:
    if not x_telegram_init_data:
        raise ApiError(401, "auth_required", "Нужен вход через Telegram.")
    data = verify_init_data(x_telegram_init_data, ctx.settings.telegram_bot_token, ctx.settings.init_data_max_age_seconds)
    with ctx.db.read() as con:
        row = con.execute("SELECT id, family_id, display_name FROM parent WHERE telegram_user_id=?", (data.user_id,)).fetchone()
    if row is None:
        raise ApiError(403, "forbidden", "Этот Telegram-аккаунт не привязан к семье.")
    return ParentPrincipal(parent_id=row["id"], family_id=row["family_id"], display_name=row["display_name"])
