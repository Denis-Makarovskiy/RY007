"""Авторизация устройства: `Authorization: Bearer <токен>`. В БД лежит только SHA-256 токена."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Annotated, Callable

from fastapi import Depends, Header, Request

from . import health
from .ctx import Ctx, get_ctx
from .errors import ApiError
from .tokens import hash_token


@dataclass(frozen=True)
class DevicePrincipal:
    device_id: str
    family_id: str
    teen_id: str


def require_device(feature: str) -> Callable[..., DevicePrincipal]:
    """Зависимость; `feature` нужен, чтобы отказ попал в журнал работы нужной функции (policy | signals)."""

    def dep(ctx: Annotated[Ctx, Depends(get_ctx)], request: Request,
            authorization: Annotated[str | None, Header()] = None) -> DevicePrincipal:
        scheme, _, token = (authorization or "").partition(" ")
        if scheme.lower() != "bearer" or not token.strip():
            health.record_failure(ctx.db, feature, "no_token")
            raise ApiError(401, "auth_required", "Нужен токен устройства.")
        with ctx.db.read() as con:
            row = con.execute("SELECT id, family_id, teen_id, status FROM device WHERE token_hash=?",
                              (hash_token(token.strip()),)).fetchone()
        if row is None:
            health.record_failure(ctx.db, feature, "invalid_token")
            raise ApiError(401, "auth_required", "Токен устройства не подходит.")
        if row["status"] != "active":
            health.record_failure(ctx.db, feature, "device_revoked", family_id=row["family_id"], device_id=row["id"])
            raise ApiError(401, "device_revoked", "Устройство отозвано.")
        return DevicePrincipal(device_id=row["id"], family_id=row["family_id"], teen_id=row["teen_id"])

    return dep
