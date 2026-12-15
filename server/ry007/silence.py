"""Причины молчания телефона (ADR-017 п. 4).

Пауза связи — промежуток больше 30 минут между двумя приёмами сигналов от устройства. Границы паузы считаем по **времени приёма**
(`received_at`, часы сервера): телефон в паузе ничего не присылает, а его часам не доверяем.

События жизненного цикла (`lifecycle`) во время паузы копятся в очереди телефона и приходят первой пачкой после неё (или несколькими
подряд). Поэтому для паузы `(a, b)` берём события, принятые в первые 15 минут после `b`, а порядок событий внутри паузы определяем по
времени телефона (`phone_occurred_at`): оно честно только относительно самих событий одной очереди, и ровно этого нам хватает
(«был shutdown, потом boot»). События со временем телефона старше `a` больше чем на 6 часов — хвост прежних очередей — отбрасываем.
Заряд перед паузой берём из последнего `device_state`, принятого не позже `a`.

Правила (проверяем по порядку, первое сработавшее):
1. есть `boot`: `battery_dead`, если последний заряд перед паузой <= 3% без зарядки; иначе `powered_off`, если перед `boot` был
   `shutdown`. (Разряженный телефон иногда успевает прислать `shutdown`: разряд конкретнее, поэтому проверяем его первым.)
2. есть `airplane_on` -> `airplane`.
3. есть `network_lost` -> `no_network`.
4. есть `agent_start` с `reason=restart` и не было `boot` -> `agent_stopped` (систему выгружала процесс агента).
5. иначе `unknown`.

Текущая пауза (после неё сигналов ещё нет): очередь на телефоне, её событий мы не видим, поэтому причина `unknown`. Это честнее
догадки. Когда телефон выйдет на связь, причина вычислится по событиям."""
from __future__ import annotations

import json
import sqlite3
from datetime import timedelta

from . import clock

PAUSE_MIN_SECONDS = 30 * 60
QUEUE_WINDOW = timedelta(minutes=15)       # события очереди принимаются первой пачкой в течение этого окна после паузы
OLD_QUEUE_SLACK = timedelta(hours=6)
LOW_BATTERY = 3
REASONS = ("powered_off", "battery_dead", "airplane", "no_network", "agent_stopped", "unknown")


def _last_state_before(con: sqlite3.Connection, device_id: str, a: str) -> dict | None:
    r = con.execute("SELECT payload_json FROM signal WHERE device_id=? AND type='device_state' AND received_at<=? "
                    "ORDER BY received_at DESC, rowid DESC LIMIT 1", (device_id, a)).fetchone()
    return json.loads(r["payload_json"]) if r else None


def classify(con: sqlite3.Connection, device_id: str, a: str, b: str | None) -> str:
    """Причина паузы между приёмами `a` и `b` (ISO UTC). `b=None` — пауза ещё идёт: `unknown`."""
    if b is None:
        return "unknown"
    lo = clock.iso(clock.parse_iso(b))
    hi = clock.iso(clock.parse_iso(b) + QUEUE_WINDOW)
    rows = con.execute("SELECT payload_json, phone_occurred_at FROM signal WHERE device_id=? AND type='lifecycle' "
                       "AND received_at>=? AND received_at<=? ORDER BY phone_occurred_at, rowid", (device_id, lo, hi)).fetchall()
    old = clock.iso(clock.parse_iso(a) - OLD_QUEUE_SLACK)
    events = []
    for r in rows:
        if r["phone_occurred_at"] < old:
            continue
        p = json.loads(r["payload_json"])
        events.append((p.get("kind"), p.get("reason")))
    kinds = [k for k, _ in events]
    if "boot" in kinds:
        st = _last_state_before(con, device_id, a)
        if st and isinstance(st.get("battery_percent"), int) and st["battery_percent"] <= LOW_BATTERY and st.get("charging") is False:
            return "battery_dead"
        boot_at = kinds.index("boot")
        if "shutdown" in kinds[:boot_at]:
            return "powered_off"
    if "airplane_on" in kinds:
        return "airplane"
    if "network_lost" in kinds:
        return "no_network"
    if "boot" not in kinds and ("agent_start", "restart") in events:
        return "agent_stopped"
    return "unknown"


def pauses(con: sqlite3.Connection, device_id: str, since: str, until: str, now_iso: str | None = None) -> list[dict]:
    """Паузы связи, пересекающие `[since, until]` (ISO UTC): `{start, end, minutes, reason}`. `end=None` — пауза идёт.
    Паузы не обрезаются по границам; обрезает вызывающий. Если до `since` сигналов не было, паузы с начала нет."""
    now_iso = now_iso or clock.iso(clock.now())
    prev = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=? AND received_at<?", (device_id, since)).fetchone()[0]
    inside = [r[0] for r in con.execute("SELECT DISTINCT received_at FROM signal WHERE device_id=? AND received_at>=? AND received_at<=? "
                                        "ORDER BY received_at", (device_id, since, until))]
    nxt = con.execute("SELECT MIN(received_at) FROM signal WHERE device_id=? AND received_at>?", (device_id, until)).fetchone()[0]
    points = ([prev] if prev else []) + inside + ([nxt] if nxt else [])
    out: list[dict] = []
    for a, b in zip(points, points[1:]):
        gap = (clock.parse_iso(b) - clock.parse_iso(a)).total_seconds()
        if gap > PAUSE_MIN_SECONDS:
            out.append({"start": a, "end": b, "minutes": int(gap // 60), "reason": classify(con, device_id, a, b)})
    if points and not nxt:   # после последнего приёма тишина: идущая пауза
        last = points[-1]
        gap = (clock.parse_iso(now_iso) - clock.parse_iso(last)).total_seconds()
        if gap > PAUSE_MIN_SECONDS and last < until:
            out.append({"start": last, "end": None, "minutes": int(gap // 60), "reason": "unknown"})
    return out


def current(con: sqlite3.Connection, device_id: str, now_iso: str | None = None) -> dict | None:
    """Идущая пауза `{since, reason}` или None, если сигналы свежие (или их не было вовсе)."""
    now_iso = now_iso or clock.iso(clock.now())
    last = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=?", (device_id,)).fetchone()[0]
    if last is None:
        return None
    if (clock.parse_iso(now_iso) - clock.parse_iso(last)).total_seconds() <= PAUSE_MIN_SECONDS:
        return None
    return {"since": last, "reason": "unknown"}
