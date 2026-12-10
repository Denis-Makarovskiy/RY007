"""Геолокация (ADR-015): период семьи, раздел политики `device.location`, последняя точка и её свежесть, флажок «нет точек».

Точки приходят сигналом `location` (координаты и точность с телефона; время приёма ставит сервер). Период решает сервер и отдаёт в
подписанной политике; телефон читает его только из проверенного раздела. Нет точки или она старше трёх периодов — «неизвестно» или
«устарело», а не «где-то там»."""
from __future__ import annotations

import json
import sqlite3
from datetime import timedelta

from . import audit, clock, health

DEFAULT_INTERVAL_MIN = 30
MIN_INTERVAL_MIN = 5
MAX_INTERVAL_MIN = 1440
STALE_FACTOR = 3                         # точка старше трёх периодов — «устарело»
STATE_FRESH_HOURS = 2                    # свежее device_state: старее — «неизвестно»
REASONS = ("location_permission_missing", "location_off")   # причины, которые агент присылает событием enforcement_degraded


def valid_interval(v: object) -> bool:
    return isinstance(v, int) and not isinstance(v, bool) and (v == 0 or MIN_INTERVAL_MIN <= v <= MAX_INTERVAL_MIN)


def interval(con: sqlite3.Connection, family_id: str) -> int:
    r = con.execute("SELECT location_interval_min FROM family WHERE id=?", (family_id,)).fetchone()
    return int(r["location_interval_min"]) if r else DEFAULT_INTERVAL_MIN


def section(con: sqlite3.Connection, family_id: str) -> dict:
    """Раздел `device.location` для envelope. Всегда есть: 0 явно выключает; на версию политики не влияет."""
    return {"interval_min": interval(con, family_id)}


def set_interval(con: sqlite3.Connection, *, family_id: str, parent_id: str, value: int, request_id: str | None = None) -> dict:
    if not valid_interval(value):
        raise ValueError("location_interval_min")
    old = interval(con, family_id)
    con.execute("UPDATE family SET location_interval_min=? WHERE id=?", (value, family_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.location_interval_set",
                object_type="family", object_id=family_id, request_id=request_id, details={"from": old, "to": value})
    health.record(con, "location", "success", reason="enabled" if value else "disabled", family_id=family_id)
    return {"location_interval_min": value}


def _last_point(con: sqlite3.Connection, device_id: str) -> dict | None:
    r = con.execute("SELECT payload_json, received_at, phone_occurred_at FROM signal WHERE device_id=? AND type='location' "
                    "ORDER BY received_at DESC, rowid DESC LIMIT 1", (device_id,)).fetchone()
    if r is None:
        return None
    p = json.loads(r["payload_json"])
    return {"lat": p.get("lat"), "lon": p.get("lon"), "accuracy_m": p.get("accuracy_m"), "received_at": r["received_at"]}


def _agent_reason(con: sqlite3.Connection, device_id: str, since: str | None, fresh: dict) -> str | None:
    """Почему точек нет, если телефон сказал: блок device_state (свежий) или событие агента новее последней точки."""
    block = fresh.get("location") if fresh else None
    if isinstance(block, dict):
        if block.get("permission") is False:
            return "location_permission_missing"
        if block.get("services_on") is False:
            return "location_off"
    r = con.execute("SELECT json_extract(payload_json, '$.reason') AS reason FROM signal WHERE device_id=? AND type='agent_event' "
                    "AND json_extract(payload_json, '$.name')='enforcement_degraded' "
                    "AND json_extract(payload_json, '$.reason') IN ('location_permission_missing', 'location_off') "
                    "AND (? IS NULL OR received_at>?) ORDER BY received_at DESC, rowid DESC LIMIT 1",
                    (device_id, since, since)).fetchone()
    return r["reason"] if r else None


def device_status(con: sqlite3.Connection, family_id: str, device_id: str, fresh: dict) -> dict:
    """Для экрана телефона. status: off (выключено) | ok | stale (устарело) | unknown (точек нет). `last` — последняя точка и её возраст."""
    iv = interval(con, family_id)
    pt = _last_point(con, device_id)
    now = clock.now()
    last = None
    age = None
    if pt is not None:
        age = max(int((now - clock.parse_iso(pt["received_at"])).total_seconds()), 0)
        last = {**pt, "age_seconds": age}
    out: dict = {"interval_min": iv, "last": last, "reason": None}
    if iv == 0:
        out["status"] = "off"
    elif pt is None:
        out.update(status="unknown", reason=_agent_reason(con, device_id, None, fresh) or "no_point")
    elif age is not None and age > STALE_FACTOR * iv * 60:
        out.update(status="stale", reason=_agent_reason(con, device_id, pt["received_at"], fresh) or "old_point")
    else:
        out["status"] = "ok"
    return out


def missing_devices(con: sqlite3.Connection) -> list[dict]:
    """Активные телефоны, у которых период больше нуля, а точки нет дольше трёх периодов (с учётом того, что телефон привязан давно)."""
    now = clock.now()
    cut_state = clock.iso(now - timedelta(hours=STATE_FRESH_HOURS))
    out = []
    for d in con.execute("SELECT d.id, d.family_id, d.enrolled_at, f.location_interval_min AS iv FROM device d "
                         "JOIN family f ON f.id=d.family_id WHERE d.status='active' AND f.location_interval_min>0").fetchall():
        window = timedelta(minutes=STALE_FACTOR * d["iv"])
        if d["enrolled_at"] and now - clock.parse_iso(d["enrolled_at"]) <= window:
            continue   # телефон привязан недавно: точку ещё можно не ждать
        pt = _last_point(con, d["id"])
        if pt is not None and now - clock.parse_iso(pt["received_at"]) <= window:
            continue
        r = con.execute("SELECT payload_json FROM signal WHERE device_id=? AND type='device_state' AND received_at>=? "
                        "ORDER BY received_at DESC, rowid DESC LIMIT 1", (d["id"], cut_state)).fetchone()
        fresh = json.loads(r["payload_json"]) if r else {}
        out.append({"device_id": d["id"], "reason": _agent_reason(con, d["id"], pt["received_at"] if pt else None, fresh) or "no_point"})
    return out


def fleet(con: sqlite3.Connection) -> dict:
    """Сводка для «Здоровье функций»: у скольких семей включено, сколько телефонов без точек и по каким причинам."""
    on = con.execute("SELECT COUNT(*) FROM family WHERE location_interval_min>0").fetchone()[0]
    reasons: dict[str, int] = {}
    miss = missing_devices(con)
    for m in miss:
        reasons[m["reason"]] = reasons.get(m["reason"], 0) + 1
    points = con.execute("SELECT COUNT(*) FROM signal WHERE type='location'").fetchone()[0]
    return {"families_enabled": on, "devices_missing": len(miss), "missing_reasons": reasons, "points_received": points}
