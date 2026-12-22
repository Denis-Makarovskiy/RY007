"""API родителя (Mini App, бот и MCP будут вызывать эти же рычаги). Вход — Telegram initData."""
from __future__ import annotations

import base64
from typing import Annotated

from fastapi import APIRouter, Depends, Header, Query, Request
from fastapi.responses import JSONResponse

from . import access_code, advice_limits, clock, health, parent_service, provisioning, signals
from .api_common import run_idempotent
from .auth_parent import ParentPrincipal, require_parent
from .ctx import Ctx, get_ctx
from .errors import ApiError
from .schemas import (AccessCodeIn, CollectSettingsIn, EnrollCodeIn, NightSettingsIn, FrpAccountsIn, FamilySettingsIn, LocationSettingsIn, MeasureIn, PrincipleIn, PrincipleUpdateIn, RedFlagsSettingsIn, RevokeIn,
                      DayGoalClearIn, DayGoalIn, DayGoalMarkIn, GoalClaimDecideIn, UiEventsIn)

router = APIRouter(prefix="/v1/parent", tags=["parent"])
IdemKey = Annotated[str | None, Header(alias="Idempotency-Key")]
Parent = Annotated[ParentPrincipal, Depends(require_parent)]
Context = Annotated[Ctx, Depends(get_ctx)]


def _actor(p: ParentPrincipal) -> parent_service.Actor:
    return parent_service.Actor(family_id=p.family_id, parent_id=p.parent_id, channel="http")


@router.get("/me")
def me(ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return parent_service.overview(con, _actor(p))


@router.post("/family/settings")
def family_settings(body: FamilySettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.set_show_reasons(
                              con, _actor(p), value=body.show_reasons_to_teen, request_id=rid)))


@router.post("/family/red-flags")
def family_red_flags(body: RedFlagsSettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Включить или выключить распознавание красных флажков на телефонах семьи (ADR-013). По умолчанию включено."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.set_red_flags(con, _actor(p), value=body.enabled, request_id=rid)))


@router.post("/family/location")
def family_location(body: LocationSettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Период геолокации на телефонах семьи, минуты (ADR-015): 0 — выключено, иначе 5..1440. По умолчанию 30."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.set_location_interval(con, _actor(p), value=body.interval_min, request_id=rid)))


@router.post("/family/collect")
def family_collect(body: CollectSettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Выключатели сбора данных (ADR-017): `domains` (домены и трафик по приложениям), `comms` (звонки, SMS, счётчики мессенджеров). По умолчанию включено."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.set_collect(con, _actor(p), domains=body.domains, comms=body.comms, request_id=rid)))


@router.post("/family/night")
def family_night(body: NightSettingsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Ночное окно семьи для суточного отчёта (ADR-017): «ЧЧ:ММ», может переходить через полночь. По умолчанию 23:00-07:00."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.set_night(con, _actor(p), start=body.start, end=body.end, request_id=rid)))


@router.get("/family/protection")
def family_protection(ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return parent_service.protection(con, _actor(p), ctx.settings)


@router.post("/family/access-code")
def set_access_code(body: AccessCodeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Задать или сменить код доступа к приложению на телефоне. Код нигде не хранится и не пишется: ни в БД, ни в аудите, ни в
    журнале ключей (там только отпечаток, привязанный к ключу)."""
    k = key or ""
    fp = access_code.idem_fingerprint(body.code, p.parent_id, k)
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"code_fp": fp},
                          handler=lambda con, rid: (200, parent_service.set_access_code(con, _actor(p), code=body.code, request_id=rid)))


@router.post("/family/access-code/remove")
def remove_access_code(request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={},
                          handler=lambda con, rid: (200, parent_service.remove_access_code(con, _actor(p), request_id=rid)))


@router.post("/family/frp-accounts")
def set_frp_accounts(body: FrpAccountsIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Заменить список числовых ID Google-аккаунтов защиты от сброса. ID личные: в ответе и журналах их нет."""
    k = key or ""
    fp = [access_code.idem_fingerprint(i, p.parent_id, k) for i in body.account_ids]
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"ids_fp": fp},
                          handler=lambda con, rid: (200, parent_service.set_frp_accounts(con, _actor(p), ids=body.account_ids, request_id=rid)))


@router.post("/family/frp-google-link")
def frp_google_link(ctx: Context, p: Parent) -> dict:
    """Одноразовая ссылка входа Google для защиты от сброса (ADR-014). Не идемпотентна: каждый вызов — новый билет."""
    with ctx.db.transaction() as con:
        return parent_service.frp_google_link(con, _actor(p), ctx.settings)


@router.post("/family/frp-accounts/clear")
def clear_frp_accounts(request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={},
                          handler=lambda con, rid: (200, parent_service.clear_frp_accounts(con, _actor(p), request_id=rid)))


# --- устройства -------------------------------------------------------------------------------------------------------
@router.post("/devices/enroll-codes")
def enroll_code(body: EnrollCodeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    ttl = ctx.settings.enroll_code_ttl_seconds
    return run_idempotent(
        ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
        handler=lambda con, rid: (201, parent_service.issue_enroll_code(
            con, _actor(p), teen_id=body.teen_id, ttl_seconds=ttl, request_id=rid)),
        # код (секрет) в журнал ключей не пишем; повтор запроса гасит прежний код и выдаёт новый
        redact=parent_service.redact_enroll_code,
        reissue=lambda con, stored, rid: parent_service.reissue_enroll_code(con, _actor(p), stored, ttl_seconds=ttl,
                                                                           request_id=rid))


@router.get("/devices")
def list_devices(ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return {"devices": parent_service.list_devices(con, _actor(p))}


@router.get("/devices/overview")
def devices_overview(ctx: Context, p: Parent) -> dict:
    """Устройства семьи с состоянием и последним контактом (главный экран Mini App)."""
    with ctx.db.read() as con:
        return {"devices": parent_service.devices_overview(con, _actor(p), ctx.settings), "server_time": clock.iso(clock.now())}


@router.post("/devices/{device_id}/revoke")
def revoke_device(device_id: str, body: RevokeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.revoke_device(
                              con, _actor(p), device_id=device_id, reason=body.reason, request_id=rid)))


@router.get("/devices/{device_id}/state")
def device_state(device_id: str, ctx: Context, p: Parent) -> dict:
    with ctx.db.read() as con:
        return parent_service.device_state(con, _actor(p), device_id, ctx.settings)


@router.get("/devices/{device_id}/day")
def device_day(device_id: str, ctx: Context, p: Parent, date: Annotated[str | None, Query(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")] = None) -> dict:
    """Суточный отчёт (ADR-017 п. 7): день в часовом поясе семьи, по умолчанию сегодня. Дата не раньше 31 суток назад и не в будущем."""
    return parent_service.day_report(ctx, _actor(p), device_id, date)


@router.get("/devices/{device_id}/measures-report")
def device_measures_report(device_id: str, ctx: Context, p: Parent, date: Annotated[str | None, Query(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")] = None) -> dict:
    """Итог по мерам (ADR-022): 24 часа до 09:00 по часам семьи в дату `date`, по умолчанию последние закончившиеся."""
    return parent_service.measures_report(ctx, _actor(p), device_id, date)


# --- цель дня (ADR-019) -----------------------------------------------------------------------------------------------
@router.get("/devices/{device_id}/day-goal")
def day_goal_get(device_id: str, ctx: Context, p: Parent) -> dict:
    """Цель устройства и прогресс за сегодня (сутки семьи). Нет данных с телефона — `progress.data: "unknown"`, не нули."""
    with ctx.db.read() as con:
        return parent_service.day_goal_status(con, _actor(p), device_id)


@router.post("/devices/{device_id}/day-goal")
def day_goal_set(device_id: str, body: DayGoalIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Задать или заменить цель дня. Пределы проверяет сервер: пунктов до 10, пазл start 4-36, step 1-20, ratio 1.1-3.0, max 4-100."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key,
                          body={"device_id": device_id, **body.model_dump(mode="json")},
                          handler=lambda con, rid: (200, parent_service.set_day_goal(
                              con, _actor(p), device_id=device_id, title=body.title, items=body.items, weekdays=body.weekdays,
                              allowed=body.allowed, grace_minutes=body.grace_minutes, puzzle=body.puzzle, reason=body.reason,
                              request_id=rid)))


@router.post("/devices/{device_id}/day-goal/clear")
def day_goal_clear(device_id: str, body: DayGoalClearIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"device_id": device_id, **body.model_dump(mode="json")},
                          handler=lambda con, rid: (200, parent_service.clear_day_goal(
                              con, _actor(p), device_id=device_id, reason=body.reason, request_id=rid)))


@router.post("/devices/{device_id}/day-goal/mark")
def day_goal_mark(device_id: str, body: DayGoalMarkIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Отметить ручной пункт выполненным за сегодня (или снять отметку: done=false)."""
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"device_id": device_id, **body.model_dump(mode="json")},
                          handler=lambda con, rid: (200, parent_service.mark_day_goal(
                              con, _actor(p), device_id=device_id, item_id=body.item_id, done=body.done, reason=body.reason,
                              request_id=rid)))


@router.post("/day-goal/claims/{claim_id}/decide")
def day_goal_claim_decide(claim_id: str, body: GoalClaimDecideIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    """Решение по «Я сделал»: accept=true засчитывает пункт. Чужая или неизвестная заявка — 404."""
    def handler(con, rid):  # noqa: ANN001, ANN202
        res = parent_service.decide_goal_claim(con, _actor(p), claim_id=claim_id, accept=body.accept, request_id=rid)
        if res["result"] == "not_found":
            raise ApiError(404, "not_found", "Заявка не найдена.")
        return 200, res
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"claim_id": claim_id, **body.model_dump(mode="json")},
                          handler=handler)


@router.get("/install-qr")
def install_qr(ctx: Context, p: Parent) -> dict:
    """QR установки агента для Mini App: картинка data-URL (CSP Mini App разрешает `img-src data:`) или причина, почему не готов.
    В QR секретов нет (адрес сборки, подпись сборки, адрес сервера, отпечаток ключа политики); всё равно отдаём только родителю."""
    png, reason = provisioning.install_qr(ctx.settings, ctx.signer.public_raw if ctx.signer else None)
    if png is None:
        health.record_failure(ctx.db, "miniapp", f"install_qr_unavailable:{reason}", family_id=p.family_id)
        return {"ready": False, "reason": reason, "png_data_url": None}
    health.record_success(ctx.db, "miniapp", "install_qr_served", family_id=p.family_id)
    return {"ready": True, "reason": None, "png_data_url": "data:image/png;base64," + base64.b64encode(png).decode("ascii")}


# --- меры -------------------------------------------------------------------------------------------------------------
@router.post("/measures")
def create_measure(body: MeasureIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(
        ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
        handler=lambda con, rid: (201, parent_service.create_measure(
            con, _actor(p), ctx.settings, device_id=body.device_id, target_kind=body.target_kind, target=body.target,
            kind=body.kind, params=body.params, reason=body.reason, expires_at=body.expires_at,
            principle_ref=body.principle_ref, principle_id=body.principle_id, advice_id=body.advice_id,
            request_id=rid)))


@router.get("/measures")
def list_measures(ctx: Context, p: Parent, device_id: str | None = None) -> dict:
    with ctx.db.read() as con:
        return {"measures": parent_service.list_measures(con, _actor(p), device_id), "server_time": clock.iso(clock.now())}


@router.post("/measures/{measure_id}/revoke")
def revoke_measure(measure_id: str, body: RevokeIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (200, parent_service.revoke_measure(
                              con, _actor(p), measure_id=measure_id, reason=body.reason, request_id=rid)))


# --- принципы, предложения ИИ, прецеденты (ADR-016) -------------------------------------------------------------------
@router.get("/principles")
def list_principles(ctx: Context, p: Parent, include_inactive: bool = False) -> dict:
    with ctx.db.read() as con:
        return {"principles": parent_service.list_principles(con, _actor(p), include_inactive),
                "max_active": advice_limits.MAX_ACTIVE_PRINCIPLES}


@router.post("/principles")
def add_principle(body: PrincipleIn, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body=body.model_dump(mode="json"),
                          handler=lambda con, rid: (201, parent_service.add_principle(con, _actor(p), text=body.text, request_id=rid)))


@router.post("/principles/{principle_id}")
def update_principle(principle_id: str, body: PrincipleUpdateIn, request: Request, ctx: Context, p: Parent,
                     key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key,
                          body={"id": principle_id, **body.model_dump(mode="json")},
                          handler=lambda con, rid: (200, parent_service.update_principle(
                              con, _actor(p), principle_id=principle_id, text=body.text, active=body.active, request_id=rid)))


@router.get("/precedents")
def list_precedents(ctx: Context, p: Parent, principle_id: str | None = None, target: str | None = None,
                    limit: Annotated[int, Query(ge=1, le=advice_limits.LIST_LIMIT_MAX)] = advice_limits.LIST_LIMIT_MAX) -> dict:
    with ctx.db.read() as con:
        return {"precedents": parent_service.list_precedents(con, _actor(p), principle_id=principle_id, target=target, limit=limit)}


@router.post("/precedents/{precedent_id}/delete")
def delete_precedent(precedent_id: str, request: Request, ctx: Context, p: Parent, key: IdemKey = None) -> JSONResponse:
    return run_idempotent(ctx, request, scope=f"parent:{p.parent_id}", key_header=key, body={"id": precedent_id},
                          handler=lambda con, rid: (200, parent_service.delete_precedent(
                              con, _actor(p), precedent_id=precedent_id, request_id=rid)))


@router.get("/advice/{advice_id}")
def advice_draft(advice_id: str, ctx: Context, p: Parent) -> dict:
    """Черновик меры из предложения ИИ для формы Mini App («Другая мера»). Читает и лениво переводит просроченные в expired."""
    with ctx.db.transaction() as con:
        return parent_service.advice_draft(con, _actor(p), advice_id)


# --- сигналы ----------------------------------------------------------------------------------------------------------
@router.get("/signals")
def list_signals(ctx: Context, p: Parent, device_id: str | None = None, type: str | None = None,
                 limit: Annotated[int, Query(ge=1, le=signals.LIST_LIMIT_MAX)] = 50) -> dict:
    with ctx.db.read() as con:
        return {"signals": parent_service.list_signals(con, _actor(p), device_id=device_id, type_=type, limit=limit)}


@router.get("/red-flags")
def list_red_flags(ctx: Context, p: Parent, device_id: str | None = None,
                   limit: Annotated[int, Query(ge=1, le=signals.LIST_LIMIT_MAX)] = 50) -> dict:
    with ctx.db.read() as con:
        return {"red_flags": parent_service.list_red_flags(con, _actor(p), device_id=device_id, limit=limit)}


# --- события интерфейса Mini App (петля обратной связи) ---------------------------------------------------------------
@router.post("/ui-events")
def ui_events(body: UiEventsIn, ctx: Context, p: Parent) -> dict:
    """Лёгкие события интерфейса (экран открыт, мера создана, ошибка с кодом). Без Idempotency-Key: это счётчики, а не
    изменение мер; повтор пакета лишь увеличит счётчик. Не больше 20 событий в пакете и `ui_events_per_minute` пакетов в минуту."""
    if not ctx.ui_limiter.allow(p.parent_id):
        raise ApiError(429, "rate_limited", "Слишком много событий. Подождите минуту.", {"Retry-After": "60"})
    return {"accepted": parent_service.record_ui_events(ctx, _actor(p), body.events)}
