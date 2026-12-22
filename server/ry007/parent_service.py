"""Сервисный слой родителя: одна реализация операций для HTTP (Mini App), бота и MCP (и будущего ИИ).

Каналы (`Actor.channel`: http | bot | mcp) отличаются только пометкой в аудите; права и проверки одни и те же.
Функции без `ctx` работают в уже открытой транзакции (`con`); изменяющие вызывающий оборачивает идемпотентностью
(`api_common.run_idempotent` для HTTP, `call` для бота и MCP)."""
from __future__ import annotations

import hashlib
import sqlite3
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Callable

from . import access_code, advice, audit, collect, day, day_goal, principles, clock, devices, families, frp, health, location, measures, outcomes, redflags, signals
from . import api_common, idempotency
from .config import Settings
from .ctx import Ctx
from .errors import ApiError


@dataclass(frozen=True)
class Actor:
    family_id: str
    parent_id: str
    channel: str   # http | bot | mcp

    def scope(self) -> str:
        return f"parent:{self.parent_id}"


def call(ctx: Ctx, actor: Actor, *, endpoint: str, key: str, body: Any, handler: Callable[..., tuple[int, Any]],
         rid: str, redact: Callable | None = None, reissue: Callable | None = None) -> idempotency.IdempotentResult:
    """Идемпотентное изменение не из HTTP (бот, MCP). Область ключа та же, что у HTTP: `parent:<id>`."""
    return api_common.call_idempotent(ctx, scope=actor.scope(), key=key, body=body, endpoint=endpoint, handler=handler,
                                      rid=rid, redact=redact, reissue=reissue)


# --- чтение -----------------------------------------------------------------------------------------------------------
def overview(con: sqlite3.Connection, actor: Actor) -> dict:
    return families.overview(con, actor.family_id, actor.parent_id)


def list_devices(con: sqlite3.Connection, actor: Actor) -> list[dict]:
    return devices.list_devices(con, actor.family_id)


def devices_overview(con: sqlite3.Connection, actor: Actor, settings: Settings) -> list[dict]:
    """Главный экран Mini App: устройства семьи с состоянием («ok» / «unknown» с причиной / «revoked»),
    последним контактом и числом действующих мер. Неизвестное остаётся «unknown»."""
    teens = {t["id"]: t["display_name"] for t in con.execute(
        "SELECT id, display_name FROM teen WHERE family_id=?", (actor.family_id,))}
    counts: dict[str, int] = {}
    for m in measures.list_active(con, actor.family_id):
        counts[m["device_id"]] = counts.get(m["device_id"], 0) + 1
    out = []
    for d in devices.list_devices(con, actor.family_id):
        st = signals.device_state(con, actor.family_id, d["id"], settings.unknown_after_seconds)
        out.append({"device_id": d["id"], "label": d["label"], "teen_id": d["teen_id"],
                    "teen_name": teens.get(d["teen_id"], ""), "status": st["status"], "reason": st["reason"],
                    "last_contact_at": st["last_contact_at"], "last_contact_age_seconds": st["last_contact_age_seconds"],
                    "active_measures": counts.get(d["id"], 0), "server_time": st["server_time"],
                    "terms": st["terms"]})
    return out


def record_ui_events(ctx: Ctx, actor: Actor, events: list[Any]) -> int:
    """События интерфейса -> `feature_event` (функция `miniapp`). Событие -> (исход, причина); персональных данных нет."""
    n = 0
    with ctx.db.transaction() as con:
        for e in events:
            scr = e.screen or "none"
            if e.name == "error":
                health.record(con, "miniapp", "failure", reason=e.code or "unspecified", family_id=actor.family_id)
            elif e.name == "screen_opened":
                health.record(con, "miniapp", "success", reason=f"screen:{scr}", family_id=actor.family_id)
            elif e.name == "form_abandoned":
                health.record(con, "miniapp", "success", reason=f"abandoned:{scr}", family_id=actor.family_id)
            else:
                health.record(con, "miniapp", "success", reason=e.name, family_id=actor.family_id)
            n += 1
    return n


def device_state(con: sqlite3.Connection, actor: Actor, device_id: str, settings: Settings) -> dict:
    state = signals.device_state(con, actor.family_id, device_id, settings.unknown_after_seconds)
    if state is None:
        raise ApiError(404, "not_found", "Устройство не найдено.")
    return state


def list_measures(con: sqlite3.Connection, actor: Actor, device_id: str | None = None) -> list[dict]:
    return measures.list_active(con, actor.family_id, device_id)


def list_signals(con: sqlite3.Connection, actor: Actor, **kw: Any) -> list[dict]:
    return signals.list_signals(con, actor.family_id, **kw)


def list_red_flags(con: sqlite3.Connection, actor: Actor, **kw: Any) -> list[dict]:
    return signals.list_red_flags(con, actor.family_id, **kw)


# --- изменения (внутри транзакции) ------------------------------------------------------------------------------------
def set_show_reasons(con: sqlite3.Connection, actor: Actor, *, value: bool, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return families.set_show_reasons(con, family_id=actor.family_id, parent_id=actor.parent_id, value=value,
                                         request_id=request_id)


def set_red_flags(con: sqlite3.Connection, actor: Actor, *, value: bool, request_id: str | None) -> dict:
    """Включить или выключить распознавание красных флажков у семьи (ADR-013). Телефон узнает при ближайшей синхронизации политики."""
    with audit.channel(actor.channel):
        return redflags.set_enabled(con, family_id=actor.family_id, parent_id=actor.parent_id, value=value, request_id=request_id)


def set_location_interval(con: sqlite3.Connection, actor: Actor, *, value: int, request_id: str | None) -> dict:
    """Период геолокации у семьи (ADR-015): 0 — выключено, иначе 5..1440 минут. Телефон узнает при ближайшей синхронизации политики."""
    with audit.channel(actor.channel):
        return location.set_interval(con, family_id=actor.family_id, parent_id=actor.parent_id, value=value, request_id=request_id)


def set_collect(con: sqlite3.Connection, actor: Actor, *, domains: bool | None, comms: bool | None, request_id: str | None) -> dict:
    """Выключатели сбора данных семьи (ADR-017). Сервер перестаёт сохранять такие события сразу, телефон узнает с политикой."""
    with audit.channel(actor.channel):
        return collect.set_flags(con, family_id=actor.family_id, parent_id=actor.parent_id, domains=domains, comms=comms, request_id=request_id)


def set_night(con: sqlite3.Connection, actor: Actor, *, start: str | None, end: str | None, request_id: str | None) -> dict:
    """Ночное окно семьи «ЧЧ:ММ» (ADR-017)."""
    try:
        with audit.channel(actor.channel):
            return collect.set_night(con, family_id=actor.family_id, parent_id=actor.parent_id, start=start, end=end, request_id=request_id)
    except ValueError:
        raise ApiError(422, "validation_error", "Ночь: время «ЧЧ:ММ», начало и конец не совпадают.") from None


def set_timezone(con: sqlite3.Connection, actor: Actor, *, tz: str, request_id: str | None) -> dict:
    """Часовой пояс семьи, название IANA (ADR-017)."""
    try:
        with audit.channel(actor.channel):
            return collect.set_timezone(con, family_id=actor.family_id, parent_id=actor.parent_id, tz=tz, request_id=request_id)
    except ValueError:
        raise ApiError(422, "validation_error", "Часовой пояс: название IANA, например Europe/Podgorica.") from None


def day_report(ctx: Ctx, actor: Actor, device_id: str, date: str | None) -> dict:
    """Суточный отчёт устройства (ADR-017 п. 7). Чужое устройство — 404, дата дальше 31 суток назад или в будущем — 422.
    Пишет кэш прошедших дней, поэтому транзакция, а не чтение."""
    with ctx.db.transaction() as con:
        if con.execute("SELECT 1 FROM device WHERE id=? AND family_id=?", (device_id, actor.family_id)).fetchone() is None:
            raise ApiError(404, "not_found", "Устройство не найдено.")
        try:
            rep = day.report(con, actor.family_id, device_id, date)
        except day.BadDate as e:
            raise ApiError(422, "validation_error", str(e)) from None
        health.record(con, "collect", "success", reason="day_report", family_id=actor.family_id, device_id=device_id)
    return rep


def measures_report(ctx: Ctx, actor: Actor, device_id: str, date: str | None) -> dict:
    """Итог по мерам за сутки до 09:00 (ADR-022). Чужое устройство — 404, дата дальше 30 суток или незаконченные сутки — 422."""
    with ctx.db.read() as con:
        if con.execute("SELECT 1 FROM device WHERE id=? AND family_id=?", (device_id, actor.family_id)).fetchone() is None:
            raise ApiError(404, "not_found", "Устройство не найдено.")
        try:
            rep = outcomes.report(con, actor.family_id, device_id, date)
        except day.BadDate as e:
            raise ApiError(422, "validation_error", str(e)) from None
    health.record_success(ctx.db, "measures", f"report:{actor.channel}", family_id=actor.family_id, device_id=device_id)
    return rep


# --- цель дня (ADR-019) -----------------------------------------------------------------------------------------------
def day_goal_status(con: sqlite3.Connection, actor: Actor, device_id: str) -> dict:
    return day_goal.status(con, actor.family_id, device_id)


def set_day_goal(con: sqlite3.Connection, actor: Actor, *, device_id: str, title: Any, items: Any, weekdays: Any = None,
                 allowed: Any = None, grace_minutes: Any = None, puzzle: Any = None, reason: str | None = None,
                 request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return day_goal.set_goal(con, family_id=actor.family_id, parent_id=actor.parent_id, device_id=device_id, title=title,
                                 items=items, weekdays=weekdays, allowed=allowed, grace_minutes=grace_minutes, puzzle=puzzle,
                                 reason=reason, request_id=request_id)


def clear_day_goal(con: sqlite3.Connection, actor: Actor, *, device_id: str, reason: str | None, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return day_goal.clear_goal(con, family_id=actor.family_id, parent_id=actor.parent_id, device_id=device_id, reason=reason,
                                   request_id=request_id)


def mark_day_goal(con: sqlite3.Connection, actor: Actor, *, device_id: str, item_id: Any, done: Any = True,
                  reason: str | None = None, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return day_goal.mark(con, family_id=actor.family_id, parent_id=actor.parent_id, device_id=device_id, item_id=item_id,
                             done=done, reason=reason, request_id=request_id, channel=actor.channel)


def decide_goal_claim(con: sqlite3.Connection, actor: Actor, *, claim_id: str, accept: bool, request_id: str | None) -> dict:
    return day_goal.claim_decide(con, family_id=actor.family_id, parent_id=actor.parent_id, channel=actor.channel, claim_id=claim_id,
                                 accept=accept, request_id=request_id)


def protection(con: sqlite3.Connection, actor: Actor, settings: Settings) -> dict:
    """Что задано в семье: код доступа (только есть ли он) и ID защиты от сброса (скрыто)."""
    return {"access_code": access_code.status(con, actor.family_id), "frp": frp.view(con, settings, actor.family_id)}


def set_access_code(con: sqlite3.Connection, actor: Actor, *, code: str, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return access_code.set_code(con, family_id=actor.family_id, parent_id=actor.parent_id, code=code, request_id=request_id)


def remove_access_code(con: sqlite3.Connection, actor: Actor, *, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return access_code.remove_code(con, family_id=actor.family_id, parent_id=actor.parent_id, request_id=request_id)


def set_frp_accounts(con: sqlite3.Connection, actor: Actor, *, ids: list[str], request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return frp.set_family_ids(con, family_id=actor.family_id, parent_id=actor.parent_id,
                                  ids=frp.parse_family_input(ids), request_id=request_id)


def frp_google_link(con: sqlite3.Connection, actor: Actor, settings: Settings) -> dict:
    """Ссылка «Привязать аккаунт» (ADR-014): одноразовая, на 10 минут. Открывается во внешнем браузере."""
    from . import frp_google
    if not frp_google.enabled(settings):
        raise ApiError(503, "unavailable", "Вход через Google пока не настроен на сервере. Можно ввести ID вручную.")
    ticket, expires_at = frp_google.create_ticket(con, family_id=actor.family_id, parent_id=actor.parent_id)
    return {"url": frp_google.start_url(settings, ticket), "expires_at": expires_at}


def clear_frp_accounts(con: sqlite3.Connection, actor: Actor, *, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return frp.clear_family_ids(con, family_id=actor.family_id, parent_id=actor.parent_id, request_id=request_id)


def issue_enroll_code(con: sqlite3.Connection, actor: Actor, *, teen_id: str, ttl_seconds: int,
                      request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return devices.issue_code(con, family_id=actor.family_id, teen_id=teen_id, parent_id=actor.parent_id,
                                  ttl_seconds=ttl_seconds, request_id=request_id)


def redact_enroll_code(resp: dict) -> dict:
    """Код (секрет) в журнал ключей не пишем."""
    return {"code_id": resp["code_id"], "expires_at": resp["expires_at"]}


def reissue_enroll_code(con: sqlite3.Connection, actor: Actor, stored: dict, *, ttl_seconds: int,
                        request_id: str | None) -> tuple[int, dict]:
    """Повтор запроса гасит прежний код и выдаёт новый."""
    with audit.channel(actor.channel):
        return devices.reissue_code(con, stored, parent_id=actor.parent_id, family_id=actor.family_id,
                                    ttl_seconds=ttl_seconds, request_id=request_id)


def revoke_device(con: sqlite3.Connection, actor: Actor, *, device_id: str, reason: str, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return devices.revoke(con, family_id=actor.family_id, device_id=device_id, parent_id=actor.parent_id,
                              reason=reason, request_id=request_id)


def create_measure(con: sqlite3.Connection, actor: Actor, settings: Settings, *, device_id: str, target_kind: str,
                   target: str, kind: str, params: dict, reason: str, expires_at: datetime,
                   principle_ref: str | None = None, request_id: str | None = None,
                   reject_duplicate: bool = False, principle_id: str | None = None, advice_id: str | None = None) -> dict:
    """`reject_duplicate`: такая же действующая мера на том же устройстве — 409 (страховка от двойного вызова).
    `advice_id` (ADR-016): родитель создаёт другую меру вместо предложенной; в той же транзакции предложение становится `changed`."""
    if advice_id is not None:
        advice.require_pending(con, actor.family_id, advice_id)   # 404 / 409 до создания меры
    with audit.channel(actor.channel):
        created = measures.create(
            con, family_id=actor.family_id, device_id=device_id, target_kind=target_kind, target=target, kind=kind,
            params=params, reason=reason, expires_at=expires_at, created_by="parent", created_by_id=actor.parent_id,
            max_days=settings.measure_max_days, principle_ref=principle_ref, request_id=request_id,
            principle_id=principle_id, advice_id=advice_id)
        if advice_id is not None:
            advice.finish_changed(con, family_id=actor.family_id, parent_id=actor.parent_id, channel=actor.channel,
                                  advice_id=advice_id, measure_id=created["id"], request_id=request_id)
    if reject_duplicate:
        same = [m for m in measures.list_active(con, actor.family_id, device_id)
                if m["id"] != created["id"] and m["kind"] == created["kind"] and m["target"] == created["target"]
                and m["params"] == created["params"]]
        if same:
            raise ApiError(409, "conflict", "Такая мера на этом устройстве уже действует.")
    return created


def revoke_measure(con: sqlite3.Connection, actor: Actor, *, measure_id: str, reason: str, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return measures.revoke(con, family_id=actor.family_id, measure_id=measure_id, actor_type="parent",
                               actor_id=actor.parent_id, reason=reason, request_id=request_id)


# --- принципы, предложения, прецеденты (ADR-016) ----------------------------------------------------------------------
def list_principles(con: sqlite3.Connection, actor: Actor, include_inactive: bool = False) -> list[dict]:
    return principles.list_(con, actor.family_id, include_inactive)


def add_principle(con: sqlite3.Connection, actor: Actor, *, text: str, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return principles.add(con, family_id=actor.family_id, parent_id=actor.parent_id, text=text, request_id=request_id)


def update_principle(con: sqlite3.Connection, actor: Actor, *, principle_id: str, text: str | None, active: bool | None,
                     request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return principles.update(con, family_id=actor.family_id, parent_id=actor.parent_id, principle_id=principle_id,
                                 text=text, active=active, request_id=request_id)


def list_precedents(con: sqlite3.Connection, actor: Actor, **kw: Any) -> list[dict]:
    return advice.list_precedents(con, actor.family_id, **kw)


def delete_precedent(con: sqlite3.Connection, actor: Actor, *, precedent_id: str, request_id: str | None) -> dict:
    with audit.channel(actor.channel):
        return advice.delete_precedent(con, family_id=actor.family_id, parent_id=actor.parent_id, precedent_id=precedent_id,
                                       request_id=request_id)


def advice_draft(con: sqlite3.Connection, actor: Actor, advice_id: str) -> dict:
    return advice.draft(con, actor.family_id, advice_id)


def derived_key(*parts: Any) -> str:
    """UUID, одинаковый для одинаковых частей: ключ идемпотентности для входов без заголовка (бот, MCP)."""
    digest = hashlib.sha256(idempotency.canonical_json(list(parts)).encode("utf-8")).digest()
    import uuid
    return str(uuid.UUID(bytes=digest[:16], version=5))


__all__ = ["Actor", "call", "derived_key"]
