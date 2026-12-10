"""Петля обратной связи: события работы функций (успех или сбой с причиной) и сводка для администратора.

Измеряем: enroll (привязка устройства), policy (выдача политики), signals (приём сигналов). Успех пишется в той же
транзакции, что и действие; сбой — отдельной транзакцией (основная откатилась). Сводка (`summary`) — функция для
администратора, HTTP пока нет; `flags` — пороги, при которых флажок получаем мы, а не родитель."""
from __future__ import annotations

import json
import sqlite3
import uuid
from datetime import datetime, timedelta

from . import clock
from .db import Database

FEATURES = ("enroll", "policy", "signals", "bot", "mcp", "notify", "miniapp", "agent", "vpn_config", "consent")
# Пороги флажков для нас (RY007-ASSUMPTION: числа подберём по первым данным).
ENROLL_MIN_ATTEMPTS = 5
ENROLL_FAILURE_RATE = 0.5
SILENT_DEVICE_HOURS = 24
NOTIFY_STUCK_MINUTES = 60          # уведомление не ушло больше часа
FEATURE_MIN_EVENTS = 10            # бот и MCP: от 10 событий, больше трети отказов -> флажок
FEATURE_FAILURE_RATE = 0.34
VPN_DOWN_MINUTES = 15              # приложение VPN неисправно, пока оно нужно, дольше 15 минут -> флажок нам (ADR-008)
VPN_STATE_FRESH_HOURS = 2          # свежее device_state: старее — «неизвестно», флажком молчащего устройства занимается silent_devices


def record(con: sqlite3.Connection, feature: str, outcome: str, *, reason: str | None = None,
           family_id: str | None = None, device_id: str | None = None, count: int = 1) -> None:
    if feature not in FEATURES or outcome not in ("success", "failure"):
        raise ValueError("неизвестная функция или исход")
    con.execute(
        "INSERT INTO feature_event(id, feature, outcome, reason, family_id, device_id, count, created_at) VALUES(?,?,?,?,?,?,?,?)",
        (str(uuid.uuid4()), feature, outcome, reason, family_id, device_id, count, clock.iso(clock.now())))


def record_success(db: Database, feature: str, reason: str | None = None, *, family_id: str | None = None,
                   device_id: str | None = None) -> None:
    """Успех отдельной транзакцией (для чтений, где основной записи нет). Сам сбой записи ответ не ломает."""
    try:
        with db.transaction() as con:
            record(con, feature, "success", reason=reason, family_id=family_id, device_id=device_id)
    except Exception:  # noqa: BLE001
        pass


def record_failure(db: Database, feature: str, reason: str, *, family_id: str | None = None,
                   device_id: str | None = None) -> None:
    """Сбой пишем отдельной транзакцией: основная откатилась. Сам сбой записи не должен ломать ответ."""
    try:
        with db.transaction() as con:
            record(con, feature, "failure", reason=reason, family_id=family_id, device_id=device_id)
    except Exception:  # noqa: BLE001
        pass


def cleanup(con: sqlite3.Connection, keep_days: int = 90) -> int:
    return con.execute("DELETE FROM feature_event WHERE created_at < ?",
                       (clock.iso(clock.now() - timedelta(days=keep_days)),)).rowcount


def summary(con: sqlite3.Connection, since: datetime | None = None, unknown_after_seconds: int = 1800) -> dict:
    """Счётчики по функциям за период (по умолчанию за всё время) и воронка привязки."""
    since_s = clock.iso(since) if since else "0000-01-01T00:00:00Z"
    now_s = clock.iso(clock.now())
    out: dict = {"since": since_s, "features": {}}
    for feature in FEATURES:
        rows = con.execute(
            "SELECT outcome, reason, SUM(count) AS n FROM feature_event WHERE feature=? AND created_at>=? GROUP BY outcome, reason",
            (feature, since_s)).fetchall()
        item = {"success": 0, "failure": 0, "failure_reasons": {}, "success_reasons": {}}
        for r in rows:
            item[r["outcome"]] += r["n"]
            if r["outcome"] == "failure":
                item["failure_reasons"][r["reason"] or "unspecified"] = r["n"]
            elif r["reason"]:   # успех с пометкой: команда бота, инструмент MCP, тип уведомления
                item["success_reasons"][r["reason"]] = r["n"]
        out["features"][feature] = item
    issued = con.execute("SELECT COUNT(*) FROM enroll_code WHERE created_at>=?", (since_s,)).fetchone()[0]
    used = con.execute("SELECT COUNT(*) FROM enroll_code WHERE created_at>=? AND used_at IS NOT NULL", (since_s,)).fetchone()[0]
    abandoned = con.execute("SELECT COUNT(*) FROM enroll_code WHERE created_at>=? AND used_at IS NULL AND expires_at<=?",
                            (since_s, now_s)).fetchone()[0]
    out["enroll_funnel"] = {"codes_issued": issued, "codes_used": used, "codes_expired_unused": abandoned}
    out["events_received"] = con.execute("SELECT COUNT(*) FROM signal WHERE received_at>=?", (since_s,)).fetchone()[0]
    stale = clock.iso(clock.now() - timedelta(seconds=unknown_after_seconds))
    out["devices"] = {
        "active": con.execute("SELECT COUNT(*) FROM device WHERE status='active'").fetchone()[0],
        "unknown_state": con.execute(
            "SELECT COUNT(*) FROM device WHERE status='active' AND (last_seen_at IS NULL OR last_seen_at<?)", (stale,)).fetchone()[0],
    }
    out["notifications"] = {st: con.execute("SELECT COUNT(*) FROM notification_outbox WHERE status=?", (st,)).fetchone()[0]
                            for st in ("pending", "held", "sending", "sent", "dead")}
    out["miniapp"] = _miniapp_usage(out["features"]["miniapp"])
    out["vpn"] = _vpn_summary(con)
    out["mcp_tokens_active"] = con.execute("SELECT COUNT(*) FROM mcp_token WHERE revoked_at IS NULL").fetchone()[0]
    return out


def vpn_devices(con: sqlite3.Connection) -> list[dict]:
    """Блок vpn из последнего device_state каждого активного устройства (только свежие). Нет блока или нет данных — устройства нет в списке."""
    cut = clock.iso(clock.now() - timedelta(hours=VPN_STATE_FRESH_HOURS))
    rows = con.execute(
        "SELECT s.device_id, s.payload_json FROM signal s JOIN device d ON d.id=s.device_id "
        "WHERE d.status='active' AND s.type='device_state' AND s.received_at>=? AND s.rowid=("
        "SELECT s2.rowid FROM signal s2 WHERE s2.device_id=s.device_id AND s2.type='device_state' "
        "ORDER BY s2.received_at DESC, s2.rowid DESC LIMIT 1)", (cut,)).fetchall()
    out = []
    for r in rows:
        vpn = json.loads(r["payload_json"]).get("vpn")
        if isinstance(vpn, dict):
            out.append({"device_id": r["device_id"], **vpn})
    return out


def trust_summary(con: sqlite3.Connection, *, current_key_id: str | None, next_key_id: str | None,
                  primary_url: str | None) -> dict:
    """ADR-009: можно ли менять ключ подписи и основной адрес. По последнему device_state каждого активного устройства
    (старый агент или устройство без поля — «неизвестно», а не «знает»): сколько знают ключ-преемник, сколько уже закрепили
    его, сколько ходят не на основной адрес. Безопасно менять ключ, когда `successor_known == active` и `unknown == 0`."""
    rows = con.execute(
        "SELECT s.payload_json FROM signal s JOIN device d ON d.id=s.device_id WHERE d.status='active' AND s.type='device_state' "
        "AND s.rowid=(SELECT s2.rowid FROM signal s2 WHERE s2.device_id=s.device_id AND s2.type='device_state' "
        "ORDER BY s2.received_at DESC, s2.rowid DESC LIMIT 1)").fetchall()
    active = con.execute("SELECT COUNT(*) FROM device WHERE status='active'").fetchone()[0]
    known = pinned_next = other_url = reporting = 0
    for r in rows:
        p = json.loads(r["payload_json"])
        if "pinned_key_id" not in p:
            continue
        reporting += 1
        if next_key_id and (p.get("successor_key_id") == next_key_id or p.get("pinned_key_id") == next_key_id):
            known += 1
        if next_key_id and p.get("pinned_key_id") == next_key_id:
            pinned_next += 1
        if primary_url and p.get("server_url") != primary_url:
            other_url += 1
    return {"active": active, "reporting": reporting, "unknown": active - reporting, "current_key_id": current_key_id,
            "next_key_id": next_key_id, "successor_known": known if next_key_id else None,
            "pinned_next_key": pinned_next if next_key_id else None,
            "non_primary_url": other_url if primary_url else None}


def _vpn_down_long(item: dict) -> bool:
    d = item.get("down_seconds")
    return isinstance(d, int) and d >= VPN_DOWN_MINUTES * 60


def _vpn_summary(con: sqlite3.Connection) -> dict:
    """Сколько устройств сообщают о VPN, по путям и состояниям, у скольких приложение неисправно дольше порога."""
    items = vpn_devices(con)
    routes: dict[str, int] = {}
    states: dict[str, int] = {}
    for it in items:
        routes[it["route"]] = routes.get(it["route"], 0) + 1
        states[it["state"]] = states.get(it["state"], 0) + 1
    return {"devices_reporting": len(items), "routes": routes, "states": states,
            "app_installed": sum(1 for it in items if it.get("app_installed")),
            "down_long": sum(1 for it in items if _vpn_down_long(it))}


def _miniapp_usage(item: dict) -> dict:
    """Использование Mini App из событий интерфейса: открытия экранов, меры, брошенные формы, ошибки по кодам."""
    ok = item["success_reasons"]
    screens = {k.split(":", 1)[1]: v for k, v in ok.items() if k.startswith("screen:")}
    abandoned = {k.split(":", 1)[1]: v for k, v in ok.items() if k.startswith("abandoned:")}
    return {"screens_opened": screens, "measures_created": ok.get("measure_created", 0),
            "measures_revoked": ok.get("measure_revoked", 0), "enroll_codes_shown": ok.get("enroll_code_shown", 0),
            "settings_changed": ok.get("settings_changed", 0), "forms_abandoned": abandoned,
            "measure_forms_opened": screens.get("new_measure", 0), "errors": dict(item["failure_reasons"])}


def flags(con: sqlite3.Connection) -> list[str]:
    """Флажки для администратора (без тревоги родителям)."""
    result: list[str] = []
    enroll = summary(con)["features"]["enroll"]
    attempts = enroll["success"] + enroll["failure"]
    if attempts >= ENROLL_MIN_ATTEMPTS and enroll["failure"] / attempts > ENROLL_FAILURE_RATE:
        result.append("enroll_failure_rate_high")
    silent_cut = clock.iso(clock.now() - timedelta(hours=SILENT_DEVICE_HOURS))
    n = con.execute("SELECT COUNT(*) FROM device WHERE status='active' AND (last_seen_at IS NULL OR last_seen_at<?)",
                    (silent_cut,)).fetchone()[0]
    if n:
        result.append("silent_devices")
    if con.execute("SELECT COUNT(*) FROM enroll_code WHERE used_at IS NULL AND expires_at<=?", (clock.iso(clock.now()),)).fetchone()[0]:
        result.append("enroll_codes_abandoned")
    stuck_cut = clock.iso(clock.now() - timedelta(minutes=NOTIFY_STUCK_MINUTES))
    # согласие подростка не дошло: активное устройство, привязанное больше суток назад, без записи о принятых условиях
    if con.execute("SELECT COUNT(*) FROM device WHERE status='active' AND terms_version IS NULL AND enrolled_at<?",
                   (clock.iso(clock.now() - timedelta(hours=24)),)).fetchone()[0]:
        result.append("consent_unknown_devices")
    if con.execute("SELECT COUNT(*) FROM notification_outbox WHERE status IN ('pending','sending') AND created_at<?",
                   (stuck_cut,)).fetchone()[0]:
        result.append("notifications_stuck")
    if con.execute("SELECT COUNT(*) FROM notification_outbox WHERE status='dead'").fetchone()[0]:
        result.append("notifications_dead")
    if any(_vpn_down_long(it) for it in vpn_devices(con)):
        result.append("vpn_down_long")
    totals = summary(con)["features"]
    for feat, flag in (("bot", "bot_error_rate_high"), ("mcp", "mcp_error_rate_high"), ("miniapp", "miniapp_error_rate_high"),
                        ("agent", "agent_error_rate_high")):
        n = totals[feat]["success"] + totals[feat]["failure"]
        if n >= FEATURE_MIN_EVENTS and totals[feat]["failure"] / n > FEATURE_FAILURE_RATE:
            result.append(flag)
    return result
