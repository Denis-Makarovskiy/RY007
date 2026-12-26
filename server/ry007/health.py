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

FEATURES = ("enroll", "policy", "signals", "bot", "mcp", "notify", "miniapp", "agent", "vpn_config", "consent", "access_code", "red_flags", "location", "advice", "collect", "vpn_server", "day_goal", "measures", "group_limit")
# Пороги флажков для нас (RY007-ASSUMPTION: числа подберём по первым данным).
ENROLL_MIN_ATTEMPTS = 5
ENROLL_FAILURE_RATE = 0.5
SILENT_DEVICE_HOURS = 24
NOTIFY_STUCK_MINUTES = 60          # уведомление не ушло больше часа
FEATURE_MIN_EVENTS = 10            # бот и MCP: от 10 событий, больше трети отказов -> флажок
FEATURE_FAILURE_RATE = 0.34
VPN_DOWN_MINUTES = 15              # приложение VPN неисправно, пока оно нужно, дольше 15 минут -> флажок нам (ADR-008)
FRP_BAD_HOURS = 1                  # FRP настроен на сервере, а устройство сообщает failed/unsupported/off дольше часа -> флажок нам (ADR-010)
FRP_BAD = ("failed", "unsupported", "off")
COLLECT_NO_SESSIONS_HOURS = 6      # ADR-017: есть device_state, а app_session нет столько часов днём при выданном доступе -> флажок нам
COLLECT_DAY_FROM, COLLECT_DAY_TO = 8, 23   # RY007-ASSUMPTION: «днём» — с 8:00 до 23:00 по времени семьи; окно в 6 часов целиком внутри
COLLECT_DUPES_MIN_EVENTS = 50      # меньше событий за сутки — доля дублей ничего не значит
COLLECT_DUPES_SHARE = 0.05         # больше 5% событий за сутки — дубли
COLLECT_SILENCE_MIN_PAUSES = 4     # за неделю меньше пауз — доля ничего не значит (RY007-ASSUMPTION)
VPN_SERVER_DOWN_MINUTES = 10       # монитор на сервере: все точки VPN недоступны с сервера дольше 10 минут -> флажок нам (ADR-008, 16.12.2026)
VPN_PROBE_STALE_MINUTES = 15       # монитор не отмечался дольше (таймер раз в 2 минуты): «неизвестно», а не «всё хорошо» (RY007-ASSUMPTION)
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
    out["vpn_server"] = vpn_server_summary(con)
    out["frp"] = frp_summary(con)
    from . import redflags
    out["red_flags"] = {**out["features"]["red_flags"], **redflags.fleet(con)}   # ADR-013
    from . import location
    out["location"] = {**out["features"]["location"], **location.fleet(con)}   # ADR-015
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


def frp_summary(con: sqlite3.Connection) -> dict:
    """ADR-010: сколько активных устройств в каком состоянии защиты от сброса (по свежему device_state). Нет данных или поле
    не пришло (старый агент) — `unknown`, а не `on`. ID аккаунтов нигде не фигурируют."""
    cut = clock.iso(clock.now() - timedelta(hours=VPN_STATE_FRESH_HOURS))
    counts = {k: 0 for k in ("on", "off", "unsupported", "failed", "unknown")}
    for d in con.execute("SELECT id FROM device WHERE status='active'").fetchall():
        r = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                        "ORDER BY received_at DESC, rowid DESC LIMIT 1", (d["id"],)).fetchone()
        v = json.loads(r["payload_json"]).get("frp") if r is not None and r["received_at"] >= cut else None
        counts[v if v in counts else "unknown"] += 1
    return counts


def frp_bad_long(con: sqlite3.Connection, env_configured: bool = True) -> int:
    """Устройства, у которых подряд идущие свежие device_state с frp in failed/unsupported/off тянутся больше FRP_BAD_HOURS.
    Считаются устройства семей, где ID заданы в Mini App (ADR-012), а при `env_configured` — все (общий список на сервере)."""
    now = clock.now()
    cut = clock.iso(now - timedelta(hours=VPN_STATE_FRESH_HOURS))
    n = 0
    for d in con.execute("SELECT id, family_id FROM device WHERE status='active'").fetchall():
        if not env_configured and not con.execute("SELECT 1 FROM family_frp_account WHERE family_id=?", (d["family_id"],)).fetchone():
            continue
        rows = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                           "ORDER BY received_at DESC, rowid DESC LIMIT 500", (d["id"],)).fetchall()
        if not rows or rows[0]["received_at"] < cut:
            continue   # молчащим устройством занимается silent_devices
        since = None
        for r in rows:
            if json.loads(r["payload_json"]).get("frp") not in FRP_BAD:
                break
            since = r["received_at"]
        if since is not None and now - clock.parse_iso(since) > timedelta(hours=FRP_BAD_HOURS):
            n += 1
    return n


ACCESS_CODE_PENDING_HOURS = 24   # код задан или убран больше суток назад, а свежее device_state сообщает другое -> флажок нам (ADR-012)


def access_code_pending_long(con: sqlite3.Connection) -> int:
    """Активные устройства с свежим device_state, где код доступа не совпадает с заданным в семье, дольше ACCESS_CODE_PENDING_HOURS."""
    from . import access_code
    now = clock.now()
    cut = clock.iso(now - timedelta(hours=VPN_STATE_FRESH_HOURS))
    n = 0
    for d in con.execute("SELECT id, family_id FROM device WHERE status='active'").fetchall():
        r = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='device_state' "
                        "ORDER BY received_at DESC, rowid DESC LIMIT 1", (d["id"],)).fetchone()
        if r is None or r["received_at"] < cut:
            continue   # молчащим устройством занимается silent_devices
        payload = json.loads(r["payload_json"])
        if payload.get("access_code") not in ("set", "none"):
            continue   # старый агент: «неизвестно», не флажок
        rec = access_code.get(con, d["family_id"])
        same = (rec is None and payload["access_code"] == "none") or (
            rec is not None and payload["access_code"] == "set" and payload.get("access_code_ref") == access_code.ref_of(rec["salt"]))
        changed_at = (rec or {}).get("updated_at")
        if not same and (rec is None or now - clock.parse_iso(changed_at) > timedelta(hours=ACCESS_CODE_PENDING_HOURS)):
            if rec is not None or con.execute("SELECT 1 FROM audit_log WHERE family_id=? AND action='family.access_code_removed' AND created_at<?",
                                              (d["family_id"], clock.iso(now - timedelta(hours=ACCESS_CODE_PENDING_HOURS)))).fetchone():
                n += 1
    return n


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


def vpn_server_summary(con: sqlite3.Connection) -> dict:
    """ADR-008: проба с сервера RY007 до точек VPN. `known=False` — монитор не настроен или давно не отмечался («неизвестно»)."""
    now = clock.now()
    row = con.execute("SELECT * FROM vpn_probe_state WHERE label='_all'").fetchone()
    day = clock.iso(now - timedelta(hours=24))
    fails = con.execute("SELECT COALESCE(SUM(count),0) FROM feature_event WHERE feature='vpn_server' AND outcome='failure' AND created_at>=?",
                        (day,)).fetchone()[0]
    if row is None:
        return {"known": False, "last_ok_at": None, "down_since": None, "failing_endpoints": [], "failures_24h": fails}
    stale = row["last_run_at"] is None or clock.parse_iso(row["last_run_at"]) < now - timedelta(minutes=VPN_PROBE_STALE_MINUTES)
    failing = [r["label"] + ":" + (r["last_code"] or "?") for r in con.execute(
        "SELECT label, last_code FROM vpn_probe_state WHERE label<>'_all' AND first_fail_at IS NOT NULL ORDER BY label")]
    return {"known": not stale, "last_run_at": row["last_run_at"], "last_ok_at": row["last_ok_at"],
            "down_since": row["first_fail_at"], "failing_endpoints": failing, "failures_24h": fails}


def vpn_server_flags(con: sqlite3.Connection) -> list[str]:
    """`vpn_server_down_long` (все точки недоступны с сервера 10 минут и больше), `vpn_probe_stale` (монитор настроен, но не отмечается)."""
    s = vpn_server_summary(con)
    out = []
    if s["down_since"] and clock.now() - clock.parse_iso(s["down_since"]) >= timedelta(minutes=VPN_SERVER_DOWN_MINUTES):
        out.append("vpn_server_down_long")
    if s.get("last_run_at") is not None and not s["known"]:
        out.append("vpn_probe_stale")
    return out


def _miniapp_usage(item: dict) -> dict:
    """Использование Mini App из событий интерфейса: открытия экранов, меры, брошенные формы, ошибки по кодам."""
    ok = item["success_reasons"]
    screens = {k.split(":", 1)[1]: v for k, v in ok.items() if k.startswith("screen:")}
    abandoned = {k.split(":", 1)[1]: v for k, v in ok.items() if k.startswith("abandoned:")}
    return {"screens_opened": screens, "measures_created": ok.get("measure_created", 0),
            "measures_revoked": ok.get("measure_revoked", 0), "enroll_codes_shown": ok.get("enroll_code_shown", 0),
            "settings_changed": ok.get("settings_changed", 0), "forms_abandoned": abandoned,
            "measure_forms_opened": screens.get("new_measure", 0), "errors": dict(item["failure_reasons"])}


def advice_flags(con: sqlite3.Connection) -> list[str]:
    """ADR-016: `advice_noisy` (за 7 суток отклонено больше половины или не отвечено больше трети, не меньше 5 предложений),
    `advice_invalid_high` (отказ invalid_measure больше 20% попыток: ИИ-клиенту не хватает описания инструмента)."""
    from . import advice_limits as lim
    now = clock.now()
    since = clock.iso(now - lim.NOISY_WINDOW)
    r = con.execute("SELECT COUNT(*) AS n, SUM(status='rejected') AS rej, SUM(status='expired' OR (status='pending' AND expires_at<=?)) AS exp "
                    "FROM advice WHERE created_at>=?", (clock.iso(now), since)).fetchone()
    out: list[str] = []
    if r["n"] >= lim.NOISY_MIN_ADVICE and ((r["rej"] or 0) / r["n"] > lim.NOISY_REJECTED_SHARE
                                           or (r["exp"] or 0) / r["n"] > lim.NOISY_EXPIRED_SHARE):
        out.append("advice_noisy")
    rows = con.execute("SELECT outcome, reason, SUM(count) AS n FROM feature_event WHERE feature='advice' AND created_at>=? "
                       "GROUP BY outcome, reason", (since,)).fetchall()
    attempts = sum(x["n"] for x in rows if (x["outcome"] == "success" and x["reason"] == "created")
                   or (x["outcome"] == "failure" and not (x["reason"] or "").startswith("cannot_accept:")))
    invalid = sum(x["n"] for x in rows if x["outcome"] == "failure" and x["reason"] == "invalid_measure")
    if attempts >= lim.NOISY_MIN_ADVICE and invalid / attempts > lim.INVALID_HIGH_SHARE:
        out.append("advice_invalid_high")
    return out


def collect_flags(con: sqlite3.Connection) -> list[str]:
    """ADR-017: `collect_sessions_missing` (телефон на связи, доступ к истории выдан, а сеансов нет 6 часов днём),
    `collect_dupes_high` (дубли больше 5% событий за сутки: очередь агента пересылает лишнее),
    `collect_silence_unknown` (больше половины пауз за неделю без причины)."""
    from datetime import UTC
    from zoneinfo import ZoneInfo
    from . import silence
    now = clock.now()
    now_s = clock.iso(now)
    out: list[str] = []
    since6 = clock.iso(now - timedelta(hours=COLLECT_NO_SESSIONS_HOURS))
    since7d = clock.iso(now - timedelta(days=7))
    for d in con.execute("SELECT d.id, f.timezone FROM device d JOIN family f ON f.id=d.family_id WHERE d.status='active'").fetchall():
        try:
            local = now.astimezone(ZoneInfo(d["timezone"]))
        except Exception:  # noqa: BLE001
            local = now.astimezone(UTC)
        if not (COLLECT_DAY_FROM + COLLECT_NO_SESSIONS_HOURS <= local.hour < COLLECT_DAY_TO):
            continue   # окно в 6 часов должно целиком лежать днём
        if not con.execute("SELECT 1 FROM signal WHERE device_id=? AND type='device_state' AND received_at>=? LIMIT 1", (d["id"], since6)).fetchone():
            continue   # телефон молчит: этим занимается silent_devices
        last = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=? AND type='app_session'", (d["id"],)).fetchone()[0]
        if last is None or last >= since6 or last < since7d:
            continue   # сеансов у агента не было никогда (старый агент: в отчёте old_agent) или они идут
        revoked = con.execute("SELECT 1 FROM signal WHERE device_id=? AND type='tamper_attempt' AND received_at>? "
                              "AND json_extract(payload_json, '$.kind')='usage_access_revoked' LIMIT 1", (d["id"], last)).fetchone()
        if not revoked:
            out.append("collect_sessions_missing")
            break
    day_ago = clock.iso(now - timedelta(days=1))
    rows = con.execute("SELECT reason, SUM(count) AS n FROM feature_event WHERE feature='signals' AND outcome='success' AND created_at>=? "
                       "AND (reason IS NULL OR reason='duplicate_dropped') GROUP BY reason", (day_ago,)).fetchall()
    total = sum(r["n"] for r in rows if r["reason"] is None)
    dup = sum(r["n"] for r in rows if r["reason"] == "duplicate_dropped")
    if total >= COLLECT_DUPES_MIN_EVENTS and dup / total > COLLECT_DUPES_SHARE:
        out.append("collect_dupes_high")
    pauses = unknown = 0
    for d in con.execute("SELECT id FROM device WHERE status='active'").fetchall():
        for p in silence.pauses(con, d["id"], since7d, now_s, now_s):
            if p["end"] is None:
                continue   # идущая пауза всегда «unknown», пока телефон не вышел на связь
            pauses += 1
            unknown += p["reason"] == "unknown"
    if pauses >= COLLECT_SILENCE_MIN_PAUSES and unknown / pauses > 0.5:
        out.append("collect_silence_unknown")
    return out


def flags(con: sqlite3.Connection, *, frp_configured: bool = False) -> list[str]:
    """Флажки для администратора (без тревоги родителям). `frp_configured`: на сервере заданы аккаунты защиты от сброса (ADR-010)."""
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
    result.extend(vpn_server_flags(con))
    if frp_bad_long(con, env_configured=frp_configured):
        result.append("frp_not_active")
    if access_code_pending_long(con):
        result.append("access_code_not_applied")
    from . import redflags   # ADR-013: слепые телефоны при включённом распознавании
    blind, silent = redflags.blind_devices(con)
    if blind:
        result.append("red_flags_blind")        # включено, а ни доступа к уведомлениям, ни службы специальных возможностей нет
    if silent:
        result.append("red_flags_no_text")      # включено и выдано, но ни одного текста за NO_TEXT_DAYS суток: «неизвестно», не «всё хорошо»
    from . import location   # ADR-015: период больше нуля, а точек нет дольше трёх периодов
    if location.missing_devices(con):
        result.append("location_missing")
    result.extend(advice_flags(con))
    result.extend(collect_flags(con))
    from . import day_goal   # ADR-019: цель дня
    result.extend(day_goal.health_flags(con))
    from . import group_limit   # ADR-023: общий лимит на развлечения
    result.extend(group_limit.health_flags(con))
    totals = summary(con)["features"]
    for feat, flag in (("bot", "bot_error_rate_high"), ("mcp", "mcp_error_rate_high"), ("miniapp", "miniapp_error_rate_high"),
                        ("agent", "agent_error_rate_high")):
        n = totals[feat]["success"] + totals[feat]["failure"]
        if n >= FEATURE_MIN_EVENTS and totals[feat]["failure"] / n > FEATURE_FAILURE_RATE:
            result.append(flag)
    return result
