"""API родителя (Mini App, бот и MCP будут вызывать эти же рычаги). Вход — Telegram initData."""
from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Header, Query, Request
from fastapi.responses import JSONResponse

from . import clock, devices, families, measures, signals
from .api_common import run_idempotent
from .auth_parent import ParentPrincipal, require_parent
from .ctx import Ctx, get_ctx
from .errors import ApiError
from .schemas import EnrollCodeIn, FamilySettingsIn, MeasureIn, RevokeIn

router = APIRouter(prefix="/v1/parent", tags=["parent"])
IdemKey = Annotated[str | None, Header(alias="Idempotency-Key")]
Parent = Annotated[ParentPrincipal, Depends(require_parent)]
Context = Annotated[Ctx, Depends(get_ctx)]


@router.get("/me")
def me(ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return families.overview(con, p.family_id, p.parent_id)


@router.post("/family/settings")
def family_settings(body: FamilySettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, families.set_show_reasons(
                              con, family_id=p.family_id, parent_id=p.parent_id, value=body.show_reasons_to_teen, request_id=rid)))


# --- устройства -------------------------------------------------------------------------------------------------------
@router.post("/devices/enroll-codes")
def enroll_code(body: EnrollCodeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    ttl = ctx.settings.enroll_code_ttl_seconds
    return run_idempotent(
        ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
        handler=lambda con, rid: (201, devices.issue_code(con, family_id=p.family_id, teen_id=body.teen_id,
                                                          parent_id=p.parent_id, ttl_seconds=ttl, request_id=rid)),
        # код (секрет) в журнал ключей не пишем; повтор запроса гасит прежний код и выдаёт новый
        redact=lambda resp: {"code_id": resp["code_id"], "expires_at": resp["expires_at"]},
        reissue=lambda con, stored, rid: devices.reissue_code(con, stored, parent_id=p.parent_id, family_id=p.family_id,
                                                              ttl_seconds=ttl, request_id=rid))


@router.get("/devices")
def list_devices(ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return {"devices": devices.list_devices(con, p.family_id)}


@router.post("/devices/{device_id}/revoke")
def revoke_device(device_id: str, body: RevokeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, devices.revoke(
                              con, family_id=p.family_id, device_id=device_id, parent_id=p.parent_id, reason=body.reason, request_id=rid)))


@router.get("/devices/{device_id}/state")
def device_state(device_id: str, ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        state = signals.device_state(con, p.family_id, device_id, ctx.settings.unknown_after_seconds)
    if state is None:
        raise ApiError(404, "not_found", "Устройство не найдено.")
    return state


# --- меры -------------------------------------------------------------------------------------------------------------
@router.post("/measures")
def create_measure(body: MeasureIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(
        ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
        handler=lambda con, rid: (201, measures.create(
            con, family_id=p.family_id, device_id=body.device_id, target_kind=body.target_kind, target=body.target,
            kind=body.kind, params=body.params, reason=body.reason, expires_at=body.expires_at, created_by="parent",
            created_by_id=p.parent_id, max_days=ctx.settings.measure_max_days, principle_ref=body.principle_ref,
            request_id=rid)))


@router.get("/measures")
def list_measures(ctx: Context, p: Parent, device_id: str | None = None) -> dict:
    with ctx.db.read() as con:
        return {"measures": measures.list_active(con, p.family_id, device_id), "server_time": clock.iso(clock.now())}


@router.post("/measures/{measure_id}/revoke")
def revoke_measure(measure_id: str, body: RevokeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, measures.revoke(
                              con, family_id=p.family_id, measure_id=measure_id, actor_type="parent", actor_id=p.parent_id,
                              reason=body.reason, request_id=rid)))


# --- сигналы ----------------------------------------------------------------------------------------------------------
@router.get("/signals")
def list_signals(ctx: Context, p: Parent, device_id: str | None = None, type: str | None = None,
                 limit: Annotated[int, Query(ge=1, le=signals.LIST_LIMIT_MAX)] = 50) -> dict:
    with ctx.db.read() as con:
        return {"signals": signals.list_signals(con, p.family_id, device_id=device_id, type_=type, limit=limit)}


@router.get("/red-flags")
def list_red_flags(ctx: Context, p: Parent, device_id: str | None = None,
                   limit: Annotated[int, Query(ge=1, le=signals.LIST_LIMIT_MAX)] = 50) -> dict:
    with ctx.db.read() as con:
        return {"red_flags": signals.list_red_flags(con, p.family_id, device_id=device_id, limit=limit)}
