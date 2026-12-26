"""Сбор данных версии 2 (ADR-017): выключатели семьи, раздел политики `device.collect`, ночное окно, хранение подробных событий.

Раздел политики идёт внутри подписанного envelope и на версию политики не влияет (как `device.red_flags`). Он всегда есть:
телефон без раздела (старый сервер) или с негодным разделом считает сбор выключенным. Выключили — сервер сразу перестаёт сохранять
такие события (`dropped_disabled`), телефон перестаёт собирать после получения политики."""
from __future__ import annotations

import re
import sqlite3
from datetime import timedelta
from zoneinfo import ZoneInfo

from . import audit, clock, health

RETENTION_DAYS = 30                     # подробные события хранятся 30 суток
CLEANUP_EVERY = timedelta(days=1)       # ленивая уборка при приёме: не чаще раза в сутки на семью
DETAIL_TYPES = ("app_session", "screen", "net_usage", "call", "sms", "msg_count", "lifecycle",
                "goal_progress", "goal_unlock", "goal_gate", "goal_claim", "goal_completed",   # ADR-019: подробности цели дня тоже 30 суток
                "group_limit_progress", "group_limit_redirect")   # ADR-023
# какой выключатель гасит какие события
DOMAINS_TYPES = ("net_usage",)
COMMS_TYPES = ("call", "sms", "msg_count")
# вид события в журнале работы функции `collect`
KIND = {"app_session": "session", "screen": "screen", "lifecycle": "lifecycle", "net_usage": "net_usage",
        "call": "call", "sms": "sms", "msg_count": "msg_count"}
HHMM = re.compile(r"^([01][0-9]|2[0-3]):[0-5][0-9]$")
TZ_NAME = re.compile(r"^[A-Za-z_]+(/[A-Za-z0-9_+-]+){0,2}$")   # как в схеме создания семьи


def flags(con: sqlite3.Connection, family_id: str) -> dict:
    r = con.execute("SELECT collect_domains, collect_comms FROM family WHERE id=?", (family_id,)).fetchone()
    if r is None:
        return {"domains": False, "comms": False}
    return {"domains": bool(r["collect_domains"]), "comms": bool(r["collect_comms"])}


def night(con: sqlite3.Connection, family_id: str) -> dict:
    r = con.execute("SELECT night_start, night_end FROM family WHERE id=?", (family_id,)).fetchone()
    return {"start": r["night_start"], "end": r["night_end"]} if r else {"start": "23:00", "end": "07:00"}


def section(con: sqlite3.Connection, family_id: str) -> dict:
    """Раздел `device.collect` для envelope: всегда есть, `false` явно выключает."""
    return flags(con, family_id)


def drop_cache(con: sqlite3.Connection, family_id: str, device_id: str | None = None, dates: tuple[str, str] | None = None) -> None:
    """Сбросить кэш суточных итогов: у всей семьи, у устройства или у устройства за диапазон дат (включительно)."""
    if device_id is None:
        con.execute("DELETE FROM day_summary WHERE family_id=?", (family_id,))
    elif dates is None:
        con.execute("DELETE FROM day_summary WHERE device_id=?", (device_id,))
    else:
        con.execute("DELETE FROM day_summary WHERE device_id=? AND date BETWEEN ? AND ?", (device_id, dates[0], dates[1]))


def set_flags(con: sqlite3.Connection, *, family_id: str, parent_id: str, domains: bool | None, comms: bool | None,
              request_id: str | None = None) -> dict:
    old = flags(con, family_id)
    new = {"domains": old["domains"] if domains is None else domains, "comms": old["comms"] if comms is None else comms}
    con.execute("UPDATE family SET collect_domains=?, collect_comms=? WHERE id=?",
                (1 if new["domains"] else 0, 1 if new["comms"] else 0, family_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.collect_set",
                object_type="family", object_id=family_id, request_id=request_id, details={"from": old, "to": new})
    for key in ("domains", "comms"):
        if new[key] != old[key]:   # сколько семей выключили сбор: признак использования и неудобства (ADR-017)
            health.record(con, "collect", "success", reason=f"toggle:{key}_{'on' if new[key] else 'off'}", family_id=family_id)
    drop_cache(con, family_id)   # покрытие в отчётах зависит от выключателей
    return {"collect_domains": new["domains"], "collect_comms": new["comms"]}


def set_night(con: sqlite3.Connection, *, family_id: str, parent_id: str, start: str | None, end: str | None,
              request_id: str | None = None) -> dict:
    old = night(con, family_id)
    new = {"start": old["start"] if start is None else start, "end": old["end"] if end is None else end}
    for v in new.values():
        if not HHMM.match(v):
            raise ValueError("night")
    if new["start"] == new["end"]:
        raise ValueError("night")
    con.execute("UPDATE family SET night_start=?, night_end=? WHERE id=?", (new["start"], new["end"], family_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.night_set",
                object_type="family", object_id=family_id, request_id=request_id, details={"from": old, "to": new})
    health.record(con, "collect", "success", reason="night_set", family_id=family_id)
    drop_cache(con, family_id)
    return {"night_start": new["start"], "night_end": new["end"]}


def set_timezone(con: sqlite3.Connection, *, family_id: str, parent_id: str, tz: str, request_id: str | None = None) -> dict:
    """Часовой пояс семьи (IANA). От него считаются сутки и ночь в отчёте дня. Аудит пишем только при изменении."""
    if not isinstance(tz, str) or len(tz) > 64 or not TZ_NAME.match(tz):
        raise ValueError("timezone")
    try:
        ZoneInfo(tz)
    except (KeyError, ValueError, OSError):   # ZoneInfoNotFoundError — наследник KeyError
        raise ValueError("timezone") from None
    r = con.execute("SELECT timezone FROM family WHERE id=?", (family_id,)).fetchone()
    old = r["timezone"] if r else "UTC"
    if old != tz:
        con.execute("UPDATE family SET timezone=? WHERE id=?", (tz, family_id))
        audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.timezone_set",
                    object_type="family", object_id=family_id, request_id=request_id, details={"from": old, "to": tz})
        health.record(con, "collect", "success", reason="timezone_set", family_id=family_id)
        drop_cache(con, family_id)
    return {"timezone": tz}


def cleanup_if_due(con: sqlite3.Connection, family_id: str) -> int:
    """Ленивая уборка при приёме: подробные события старше RETENTION_DAYS (по времени приёма), не чаще раза в сутки на семью."""
    now = clock.now()
    r = con.execute("SELECT detail_cleanup_at FROM family WHERE id=?", (family_id,)).fetchone()
    if r is None or (r["detail_cleanup_at"] and now - clock.parse_iso(r["detail_cleanup_at"]) < CLEANUP_EVERY):
        return 0
    cut = clock.iso(now - timedelta(days=RETENTION_DAYS))
    marks = ",".join("?" for _ in DETAIL_TYPES)
    n = con.execute(f"DELETE FROM signal WHERE family_id=? AND type IN ({marks}) AND received_at<?",
                    (family_id, *DETAIL_TYPES, cut)).rowcount
    con.execute("UPDATE family SET detail_cleanup_at=? WHERE id=?", (clock.iso(now), family_id))
    return n
