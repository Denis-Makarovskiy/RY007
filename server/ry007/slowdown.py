"""Замедление всего интернета телефона, мера `device_slowdown` (ADR-021): расписание и признаки работы.

Суточное окно `daily_window {start, end}` («ЧЧ:ММ») трактуется в часовом поясе семьи (`family.timezone`) и может переходить
через полночь. Время решает сервер: конкретные отрезки в UTC считает он (по `zoneinfo`, с переходом на летнее время), телефон
получает готовые пары «с—по» в подписанной конфигурации VPN и сам часами пояса не пользуется.

Устойчивость конфигурации: отрезки считаются от начала *текущих семейных суток*, а не от «сейчас», и горизонт тоже привязан к
началу суток. Поэтому содержимое конфигурации (и её `content_version`) меняется не при каждом запросе, а в основном раз в сутки
(в полночь по часам семьи) и при смене мер."""
from __future__ import annotations

import json
import re
import sqlite3
from datetime import UTC, date, datetime, time, timedelta
from zoneinfo import ZoneInfo

from . import clock

HHMM = re.compile(r"^([01][0-9]|2[0-3]):[0-5][0-9]$")
HORIZON_DAYS = 14          # на сколько суток вперёд телефон получает готовые отрезки
MAX_INTERVALS = 20         # потолок на меру (15 суток подряд + запас); предел приложения VPN — 64
APPLIED_STATE_FRESH = timedelta(minutes=30)   # насколько свежим должно быть состояние телефона, чтобы по нему сказать «не применено»


def family_tz(con: sqlite3.Connection, family_id: str) -> ZoneInfo:
    r = con.execute("SELECT timezone FROM family WHERE id=?", (family_id,)).fetchone()
    try:
        return ZoneInfo(r["timezone"]) if r else ZoneInfo("UTC")
    except Exception:  # noqa: BLE001  — негодный пояс: UTC, как в signals._family_tz
        return ZoneInfo("UTC")


def _hm(value: str) -> time:
    return time(int(value[:2]), int(value[3:5]))


def intervals(*, created_at: str, expires_at: str, window: dict | None, tz: ZoneInfo, now: datetime) -> list[tuple[datetime, datetime]]:
    """Отрезки действия меры в UTC: [(с, по), ...] по возрастанию.

    Без `window` — один отрезок [created_at, expires_at] (устойчив во времени). С окном: ночи (или дни), которые начались в
    предыдущие сутки или позже, до `min(expires_at, начало_сегодняшних_суток + HORIZON_DAYS)`; начало не раньше `created_at`,
    конец не позже `expires_at`. Отрезок, закончившийся раньше начала сегодняшних суток, не попадает (кроме самих сегодняшних)."""
    created, expires = clock.parse_iso(created_at), clock.parse_iso(expires_at)
    if window is None:
        return [(created, expires)] if created < expires else []
    s_t, e_t = _hm(window["start"]), _hm(window["end"])
    today = now.astimezone(tz).date()
    day0 = datetime.combine(today, time(0, 0), tzinfo=tz).astimezone(UTC)
    horizon = min(expires, datetime.combine(today + timedelta(days=HORIZON_DAYS), time(0, 0), tzinfo=tz).astimezone(UTC))
    out: list[tuple[datetime, datetime]] = []
    day: date = today - timedelta(days=1)
    while day <= today + timedelta(days=HORIZON_DAYS):
        start = datetime.combine(day, s_t, tzinfo=tz).astimezone(UTC)
        end_day = day if s_t < e_t else day + timedelta(days=1)    # start != end гарантирует validate_params
        end = datetime.combine(end_day, e_t, tzinfo=tz).astimezone(UTC)
        day += timedelta(days=1)
        if end <= day0 or start >= horizon:
            continue
        lo, hi = max(start, created), min(end, expires)
        if lo < hi:
            out.append((lo, hi))
    return out[:MAX_INTERVALS]


def params_window(params: dict) -> dict | None:
    w = params.get("daily_window")
    return w if isinstance(w, dict) else None


def row_intervals(con: sqlite3.Connection, row: sqlite3.Row, now: datetime | None = None) -> list[tuple[datetime, datetime]]:
    params = json.loads(row["params_json"])
    return intervals(created_at=row["created_at"], expires_at=row["expires_at"], window=params_window(params),
                     tz=family_tz(con, row["family_id"]), now=now or clock.now())


def iso_pairs(pairs: list[tuple[datetime, datetime]]) -> list[list[str]]:
    return [[clock.iso(a), clock.iso(b)] for a, b in pairs]


def _applied(con: sqlite3.Connection, device_id: str, since: datetime, now: datetime) -> bool | str:
    """Подтверждено ли, что телефон замедляется: True — приложение VPN прислало счётчик `vpn_device_shaped` после начала
    текущего отрезка; False — состояние телефона свежее и говорит, что приложения VPN нет или оно не работает;
    "unknown" — иначе (старая версия не шлёт счётчик, телефон не пользовался сетью, нет свежих данных). Молчание телефона
    не равно «не применено»."""
    hit = con.execute("SELECT 1 FROM signal WHERE device_id=? AND type='agent_event' AND received_at>=? "
                      "AND json_extract(payload_json, '$.name')='vpn_device_shaped' LIMIT 1", (device_id, clock.iso(since))).fetchone()
    if hit is not None:
        return True
    ds = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                     "ORDER BY received_at DESC, rowid DESC LIMIT 1", (device_id,)).fetchone()
    if ds is None or now - clock.parse_iso(ds["received_at"]) > APPLIED_STATE_FRESH:
        return "unknown"
    vpn = json.loads(ds["payload_json"]).get("vpn")
    if not isinstance(vpn, dict):
        return "unknown"
    # «не применено» только по ясному признаку: приложения VPN нет или оно остановлено / в ошибке. starting и unknown — «неизвестно».
    if vpn.get("app_installed") is False or vpn.get("state") in ("stopped", "error"):
        return False
    return "unknown"


def view(con: sqlite3.Connection, row: sqlite3.Row) -> dict:
    """Расписание и признак работы для списка мер: `active_now` — по серверному расписанию; `applied` — True | False |
    "unknown" (None, если сейчас не действует); `next_change_at` — ближайшее включение или выключение."""
    now = clock.now()
    pairs = row_intervals(con, row, now)
    current = next(((a, b) for a, b in pairs if a <= now < b), None)
    upcoming = next((a for a, _ in pairs if a > now), None)
    active = current is not None
    nxt = current[1] if active else upcoming
    if nxt is not None and nxt > clock.parse_iso(row["expires_at"]):
        nxt = None
    return {"active_now": active, "next_change_at": clock.iso(nxt) if nxt else None,
            "applied": _applied(con, row["device_id"], current[0], now) if active else None}
