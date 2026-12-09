"""Служебный вход для разработки: создание семьи и привязка родителя (Telegram-бот будет позже).
Подключается только при RY007_DEV_ENDPOINTS=1 и никогда при RY007_ENV=prod."""
from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Header, Request
from fastapi.responses import JSONResponse

from . import families
from .api_common import run_idempotent
from .ctx import Ctx, get_ctx
from .schemas import DevFamilyIn

router = APIRouter(prefix="/dev", tags=["dev"])


@router.post("/families")
def create_family(body: DevFamilyIn, request: Request, ctx: Annotated[Ctx, Depends(get_ctx)],
                  key: Annotated[str | None, Header(alias="Idempotency-Key")] = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope="dev", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (201, families.create_family(
                              con, name=body.name, timezone=body.timezone, parent_telegram_user_id=body.parent_telegram_user_id,
                              parent_display_name=body.parent_display_name, teen_display_name=body.teen_display_name,
                              request_id=rid)))
