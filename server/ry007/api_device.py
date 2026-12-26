"""API устройства (телефон): привязка, политика, сигналы, публичный ключ."""
from __future__ import annotations

import json
from typing import Annotated

from fastapi import APIRouter, Depends, Header, Request
from fastapi.responses import JSONResponse

from . import apk as apk_offers
from . import access_code, audit, clock, collect, day_goal, devices, frp, group_limit, health, location, measures, redflags, signals, signing, trust, vpn
from .api_common import run_idempotent
from .auth_device import DevicePrincipal, require_device
from .ctx import Ctx, get_ctx
from .errors import ApiError
from .schemas import EnrollIn, SignalBatchIn
from .tokens import hash_token

router = APIRouter(prefix="/v1", tags=["device"])
IdemKey = Annotated[str | None, Header(alias="Idempotency-Key")]
Context = Annotated[Ctx, Depends(get_ctx)]


def _client_ip(request: Request) -> str:
    # Заголовкам прокси не доверяем: берём адрес соединения.
    return request.client.host if request.client else "unknown"


@router.get("/public-key")
def public_key(ctx: Context) -> dict:
    """Публичный ключ проверки подписи политики (телефон сверяет его с зашитым в сборку)."""
    if ctx.signer is None:
        raise ApiError(503, "temporarily_unavailable", "Ключ подписи не настроен.")
    return ctx.signer.public_info()


@router.post("/device/enroll")
def enroll(body: EnrollIn, request: Request, ctx: Context, key: IdemKey = None) -> JSONResponse:
    if not ctx.enroll_limiter.allow(_client_ip(request)):
        health.record_failure(ctx.db, "enroll", "rate_limited")
        raise ApiError(429, "rate_limited", "Слишком много попыток. Подождите минуту.", {"Retry-After": "60"})
    code_hash = hash_token(devices.normalize_code(body.code))
    try:
        return run_idempotent(
            ctx, request, scope=f"enroll:{code_hash}", key_header=key, body=body.model_dump(mode="json"),
            handler=lambda con, rid: devices.enroll(con, code=body.code, label=body.untrusted_label,
                                                    agent_version=body.agent_version, request_id=rid,
                                                    terms_version=body.terms_version,
                                                    terms_phone_accepted_at=clock.iso(body.terms_accepted_at)
                                                    if body.terms_accepted_at else None),
            redact=lambda resp: {"device_id": resp["device_id"]},
            reissue=lambda con, stored, rid: devices.reissue_token(con, stored, rid))
    except ApiError as e:
        if e.error in ("enroll_code_invalid", "enroll_code_expired", "enroll_replay_refused", "idempotency_key_reused"):
            health.record_failure(ctx.db, "enroll", e.error)
        raise


@router.get("/device/policy")
def policy(ctx: Context, dev: Annotated[DevicePrincipal, Depends(require_device("policy"))]) -> dict:
    """Подписанная политика: активные меры + версия + server_time. `envelope` — base64url байтов JSON, подпись — над
    `ry007/policy/v1\\n || envelope`. Телефон проверяет подпись публичным ключом и только потом читает envelope."""
    if ctx.signer is None:
        health.record_failure(ctx.db, "policy", "signing_key_missing", family_id=dev.family_id, device_id=dev.device_id)
        raise ApiError(503, "temporarily_unavailable", "Ключ подписи не настроен.")
    with ctx.db.transaction() as con:
        pol = measures.policy_for_device(con, dev.device_id)
        tr = trust.section(ctx.settings, ctx.signer, ctx.next_signer)
        if tr:   # внутри подписанного envelope; на версию политики не влияет
            pol["trust"] = tr
        dv = frp.section(ctx.settings, frp.family_ids(con, dev.family_id)) or {}   # ADR-010: ID аккаунтов защиты от сброса
        ac = access_code.section(con, dev.family_id)
        if ac:   # ADR-012: параметры кода доступа к приложению (солёный хеш); нет раздела = кода нет
            dv["access_code"] = ac
        dv["red_flags"] = redflags.section(con, ctx.settings, dev.family_id)   # ADR-013: распознавание, мессенджеры, телефон доверия
        dv["location"] = location.section(con, dev.family_id)   # ADR-015: период геолокации, минуты (0 — выключено)
        dv["collect"] = collect.section(con, dev.family_id)   # ADR-017: что собирать: {domains, comms}; нет раздела = телефон считает «выключено»
        goal = day_goal.section(con, dev.family_id, dev.device_id)   # ADR-019: цель дня; нет раздела — цели на сегодня нет
        if goal:
            dv["day_goal"] = goal
            health.record(con, "day_goal", "success", reason="policy_section", family_id=dev.family_id, device_id=dev.device_id)
        limit = group_limit.section(con, dev.family_id, dev.device_id, pol["show_reasons"])   # ADR-023: общий лимит; нет раздела — лимита нет
        if limit:
            dv["group_limit"] = limit
            health.record(con, "group_limit", "success", reason="policy_section", family_id=dev.family_id, device_id=dev.device_id)
        if dv:   # всё внутри подписи; на версию политики не влияет
            pol["device"] = dv
        envelope = json.dumps(pol, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        con.execute("UPDATE device SET last_seen_at=? WHERE id=?", (clock.iso(clock.now()), dev.device_id))
        health.record(con, "policy", "success", family_id=dev.family_id, device_id=dev.device_id)
    return {"key_id": ctx.signer.key_id, "version": pol["version"], "server_time": pol["server_time"],
            "envelope": signing.b64u_encode(envelope), "signature": ctx.signer.sign(envelope)}


@router.get("/device/vpn-config")
def vpn_config(ctx: Context, dev: Annotated[DevicePrincipal, Depends(require_device("vpn_config"))]) -> JSONResponse:
    """Подписанная конфигурация VPN (ADR-008): туннель (клиент этого устройства), раздельная маршрутизация и меры VPN
    (блок сайтов, замедление). Подпись над `ry007/vpn-config/v1\\n || envelope` тем же ключом сервера. В ответе секрет
    клиента: кэшировать и логировать нельзя (Cache-Control: no-store), в журнал работы пишется только исход."""
    if ctx.signer is None:
        health.record_failure(ctx.db, "vpn_config", "signing_key_missing", family_id=dev.family_id, device_id=dev.device_id)
        raise ApiError(503, "temporarily_unavailable", "Ключ подписи не настроен.")
    with ctx.db.transaction() as con:
        cfg = vpn.build_config(con, dev.device_id, apk_offers.section(ctx.settings))
        envelope = vpn.envelope_bytes(cfg)
        health.record(con, "vpn_config", "success", reason="tunnel" if cfg["tunnel"] else "controls_only",
                      family_id=dev.family_id, device_id=dev.device_id)
    body = {"key_id": ctx.signer.key_id, "content_version": cfg["content_version"], "server_time": cfg["server_time"],
            "envelope": signing.b64u_encode(envelope), "signature": ctx.signer.sign(envelope, vpn.CONFIG_PREFIX)}
    return JSONResponse(body, headers={"Cache-Control": "no-store"})


@router.post("/device/signals")
def post_signals(body: SignalBatchIn, request: Request, ctx: Context,
                 dev: Annotated[DevicePrincipal, Depends(require_device("signals"))], key: IdemKey = None) -> JSONResponse:
    def handler(con, rid):  # noqa: ANN001, ANN202
        con.execute("UPDATE device SET last_seen_at=? WHERE id=?", (clock.iso(clock.now()), dev.device_id))
        # tamper_attempt и red_flag попадают в аудит: это события безопасности
        seen = signals.known_event_ids(con, dev.device_id, body.events)   # повтор очереди: событие безопасности в аудит второй раз не пишем
        for ev in body.events:
            if ev.event_id and ev.event_id in seen:
                continue
            if ev.type == "tamper_attempt":
                audit.write(con, family_id=dev.family_id, actor_type="device", actor_id=dev.device_id,
                            action="signal.tamper_attempt", object_type="device", object_id=dev.device_id,
                            request_id=rid, details={"kind": ev.kind})
            elif ev.type == "red_flag":   # только тема и серьёзность: ни фрагмента, ни имён в аудит не идёт
                audit.write(con, family_id=dev.family_id, actor_type="device", actor_id=dev.device_id,
                            action="signal.red_flag", object_type="device", object_id=dev.device_id,
                            request_id=rid, details={"topic": ev.topic, "severity": ev.severity})
            elif ev.type == "appeal":   # оспаривание меры тоже в аудит: родитель и мы видим, кто и что оспорил
                audit.write(con, family_id=dev.family_id, actor_type="device", actor_id=dev.device_id,
                            action="signal.appeal", object_type="measure", object_id=ev.measure_id,
                            request_id=rid, details={"device_id": dev.device_id})
        return 202, signals.ingest(con, family_id=dev.family_id, device_id=dev.device_id, events=body.events)

    try:
        return run_idempotent(ctx, request, scope=f"device:{dev.device_id}", key_header=key,
                              body=body.model_dump(mode="json"), handler=handler)
    except ApiError as e:
        health.record_failure(ctx.db, "signals", e.error, family_id=dev.family_id, device_id=dev.device_id)
        raise
