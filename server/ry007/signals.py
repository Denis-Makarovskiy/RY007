"""Приём и выдача сигналов с телефона. Время события от телефона хранится, но порядок и «сейчас» решает сервер
(`received_at = clock.now()`). Текстовые поля — только `untrusted_*`: данные, не команды."""
from __future__ import annotations

import json
import sqlite3
import uuid

from datetime import timedelta
from zoneinfo import ZoneInfo

from . import access_code, clock, collect, day_goal, group_limit, health, location, redflags, silence
from .notify import outbox
from .schemas import AgentEvent, AppealEvent, GoalEvents, GroupLimitEvents, DeviceStateEvent, RedFlagEvent, SignalEvent, TamperEvent

LIST_LIMIT_MAX = 200


_TIME_KEYS = ("started_at", "ended_at", "hour_start", "last_alive_at", "at_server")   # времена в payload храним в UTC, как и остальные
_LATE = timedelta(hours=1)   # событие старше часа к моменту приёма — «поздняя» очередь: кэш суточных итогов тех дней сбрасываем


def known_event_ids(con: sqlite3.Connection, device_id: str, events: list[SignalEvent]) -> set[str]:
    """id событий из пачки, которые у устройства уже приняты (для аудита без повторов)."""
    ids = [e.event_id for e in events if e.event_id]
    if not ids:
        return set()
    marks = ",".join("?" for _ in ids)
    return {r[0] for r in con.execute(f"SELECT event_id FROM signal WHERE device_id=? AND event_id IN ({marks})", (device_id, *ids))}


def _family_tz(con: sqlite3.Connection, family_id: str) -> ZoneInfo:
    r = con.execute("SELECT timezone FROM family WHERE id=?", (family_id,)).fetchone()
    try:
        return ZoneInfo(r["timezone"]) if r else ZoneInfo("UTC")
    except Exception:  # noqa: BLE001
        return ZoneInfo("UTC")


def ingest(con: sqlite3.Connection, *, family_id: str, device_id: str, events: list[SignalEvent]) -> dict:
    received = clock.iso(clock.now())
    flags = 0
    rf_on: bool | None = None
    cf: dict | None = None
    ok_kinds: dict[str, int] = {}
    dropped: dict[str, int] = {}
    dupes = 0
    late_times: list[str] = []
    for ev in events:
        if isinstance(ev, RedFlagEvent):
            # Семья выключила распознавание, а телефон ещё не получил политику: флажок не сохраняем и родителей не уведомляем
            # (решение родителя действует сразу; потеря редкая и ограничена временем до следующей синхронизации). Считаем в здоровье.
            if rf_on is None:
                rf_on = redflags.enabled(con, family_id)
            if not rf_on:
                health.record(con, "red_flags", "success", reason="dropped_disabled", family_id=family_id, device_id=device_id)
                continue
        if ev.type in collect.DOMAINS_TYPES or ev.type in collect.COMMS_TYPES:   # ADR-017: выключатели сбора, как у красных флажков
            if cf is None:
                cf = collect.flags(con, family_id)
            if not cf["domains" if ev.type in collect.DOMAINS_TYPES else "comms"]:
                dropped[ev.type] = dropped.get(ev.type, 0) + 1
                continue
        sid = str(uuid.uuid4())
        phone_time = clock.iso(ev.occurred_at)
        payload = ev.model_dump(mode="json", exclude={"type", "occurred_at", "event_id"})
        for k in _TIME_KEYS:
            if payload.get(k):
                payload[k] = clock.iso(clock.parse_iso(payload[k]))
        fragment = payload.pop("untrusted_fragment", None) if isinstance(ev, RedFlagEvent) else None   # фрагмент лежит только в red_flag
        cur = con.execute(   # OR IGNORE только при event_id: без него молчаливый пропуск скрыл бы настоящую ошибку ограничений
            ("INSERT OR IGNORE" if ev.event_id else "INSERT") + " INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id) "
            "VALUES(?,?,?,?,?,?,?,?)",
            (sid, family_id, device_id, ev.type, phone_time, received, json.dumps(payload, ensure_ascii=False, sort_keys=True), ev.event_id))
        if cur.rowcount == 0:   # тот же event_id уже принят: повтор очереди, не ошибка и не побочных эффектов (уведомлений, флажков)
            dupes += 1
            continue
        if ev.type in collect.KIND:
            ok_kinds[collect.KIND[ev.type]] = ok_kinds.get(collect.KIND[ev.type], 0) + 1
        if ev.type in collect.DETAIL_TYPES or ev.type == "location":
            t = min([phone_time] + [payload[k] for k in ("started_at", "hour_start") if payload.get(k)])
            if t < clock.iso(clock.parse_iso(received) - _LATE):
                late_times.append(t)
        if isinstance(ev, RedFlagEvent):
            flag_id = str(uuid.uuid4())
            con.execute(
                "INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, "
                "phone_occurred_at, received_at, untrusted_fragment, conversation_ref) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                (flag_id, sid, family_id, device_id, ev.topic, ev.severity, ev.untrusted_app, phone_time,
                 received, fragment, ev.conversation_ref))
            flags += 1
            health.record(con, "red_flags", "success", reason=f"flag:{ev.topic}", family_id=family_id, device_id=device_id)   # использование
            # в очередь уведомлений, в той же транзакции; от Telegram приём не зависит
            outbox.enqueue_red_flag(con, family_id=family_id, device_id=device_id, red_flag_id=flag_id, topic=ev.topic)
        elif ev.type == "location":
            health.record(con, "location", "success", reason="point", family_id=family_id, device_id=device_id)   # использование
        elif isinstance(ev, AppealEvent):
            outbox.enqueue_appeal(con, family_id=family_id, device_id=device_id, signal_id=sid, measure_id=ev.measure_id)
        elif isinstance(ev, GoalEvents):   # ADR-019: цель дня; пакеты в payload уже называются untrusted_*
            day_goal.on_signal(con, family_id=family_id, device_id=device_id, ev=ev, signal_id=sid)
        elif isinstance(ev, GroupLimitEvents):   # ADR-023: общий лимит
            group_limit.on_signal(con, family_id=family_id, device_id=device_id, ev=ev)
        elif isinstance(ev, AgentEvent):
            _record_agent_event(con, family_id, device_id, ev, sid, phone_time)
        elif isinstance(ev, DeviceStateEvent) and ev.agent_version:
            # карточка устройства: версия агента раньше писалась только при привязке и застревала (0.1.3 при агенте 0.1.7)
            con.execute("UPDATE device SET agent_version=? WHERE id=? AND family_id=? AND agent_version IS NOT ?",
                        (ev.agent_version, device_id, family_id, ev.agent_version))
        elif isinstance(ev, TamperEvent):
            outbox.enqueue_tamper(con, family_id=family_id, device_id=device_id, signal_id=sid, kind=ev.kind,
                                  occurred_at=phone_time)
    for ev in events:   # ADR-013: напоминание родителю о невыданных доступах (после записи device_state)
        if isinstance(ev, DeviceStateEvent):
            redflags.remind_setup(con, family_id=family_id, device_id=device_id,
                                  block=ev.red_flags.model_dump(mode="json") if ev.red_flags else None)
    health.record(con, "signals", "success", family_id=family_id, device_id=device_id, count=len(events))
    if dupes:
        health.record(con, "signals", "success", reason="duplicate_dropped", family_id=family_id, device_id=device_id, count=dupes)
    for kind, n in ok_kinds.items():   # ADR-017: признак работы по видам
        health.record(con, "collect", "success", reason=kind, family_id=family_id, device_id=device_id, count=n)
    for typ, n in dropped.items():
        health.record(con, "collect", "success", reason=f"dropped_disabled:{typ}", family_id=family_id, device_id=device_id, count=n)
    if late_times:   # поздние события меняют уже посчитанные дни (и ночи, которые их касаются): сбрасываем кэш на три дня вокруг
        tz = _family_tz(con, family_id)
        days = [clock.parse_iso(t).astimezone(tz).date() for t in late_times]
        collect.drop_cache(con, family_id, device_id, ((min(days) - timedelta(days=1)).isoformat(), (max(days) + timedelta(days=1)).isoformat()))
    if any(e.type in collect.DETAIL_TYPES for e in events):
        collect.cleanup_if_due(con, family_id)
    return {"accepted": len(events), "red_flags": flags, "server_time": received}


# Успехи работы агента; остальные имена — сбои с причиной (в журнале работы функции `agent`).
# vpn_applied: туннель поднят; vpn_dns_blocked и vpn_window_switches — счётчики использования (сколько имён закрыто, сколько раз переключились окна).
# S1F (приложение VPN): vpn_closed_site, vpn_closed_window, vpn_shaped — счётчики использования мер; vpn_config_applied — принята
# новая версия конфигурации (причина: tunnel | controls_only). S3-RELEASE: vpn_install_ok / agent_update_ok (причина vNN: какая версия
# встала), сбои vpn_install_failed / agent_update_failed идут как сбой с причиной (digest_mismatch, cert_mismatch, install_blocked...).
_AGENT_OK = {"access_code_applied", "policy_applied", "signals_sent", "safe_mode_exited", "vpn_applied", "vpn_dns_blocked", "vpn_window_switches",
             "vpn_config_applied", "vpn_closed_site", "vpn_closed_window", "vpn_shaped", "vpn_device_shaped", "vpn_install_ok", "agent_update_ok",
             "key_rotated", "server_moved", "frp_applied", "location_policy_applied", "location_services_enabled",
             "collect_policy_applied"}   # ADR-009: смена ключа подписи и адреса сервера (причина: planned_N | failover_N)
# не сбой и не успех работы: measure_deferred (мера принята, применить нечем, ADR-006), vpn_route (смена пути VPN: app | local | none),
# vpn_name_unknown и vpn_uid_unknown (доля соединений, которым не нашли имя или владельца: меры обходятся или не видны)
_AGENT_INFO = {"measure_deferred", "vpn_route", "vpn_name_unknown", "vpn_uid_unknown",
               # ADR-012: подросток ввёл код (access_code_ok, не чаще раза в час) / упёрся в паузу после неверных вводов (lockout)
               "access_code_ok", "access_code_lockout",
               # ADR-013: сколько текстов просмотрено (использование), потолок флажков, показан экран поддержки
               "rf_scan_stats", "rf_flag_capped", "rf_support_shown",
               # ADR-005 п. 12: выдача права агенту; поток каждые 15 минут значит, что выдача не держится
               "permission_grant_applied",
               # ADR-015: какой источник дал точку (fused | network | gps | last); не сбой и не «успех функции»
               "location_fix",
               # ADR-017: сколько соединений не уложилось в лимиты учёта сети (данные неполные, но это не сбой)
               "vpn_net_overflow",
               # ADR-008: причина неудачной пробы сервера при переходе в open (timeout | refused | tls | ...): диагностика, не сбой
               "vpn_probe_error",
               # ADR-017 п. 5: запасной путь звонков включён (phone_state_listening) - не сбой; зарегистрировать не удалось - register_failed
               "comms_fallback"}
_AGENT_REASON_KEPT = {"comms_fallback", "collect_policy_applied", "vpn_route", "vpn_probe_error", "vpn_config_applied", "vpn_install_ok", "agent_update_ok", "server_moved"}   # успех, у которого причина — часть смысла: name:reason
# vpn_state: переход состояния приложения VPN; эти причины — «работает» (туннель, только меры, сервер лёг но меры идут), остальные — сбой
VPN_STATE_OK = {"up", "controls_only", "open"}


def _record_agent_event(con: sqlite3.Connection, family_id: str, device_id: str, ev: AgentEvent, signal_id: str = "",
                        phone_time: str = "") -> None:
    if ev.name in ("access_code_ok", "access_code_lockout"):   # использование функции: видно в «Здоровье функций»
        health.record(con, "access_code", "success", reason="unlock_ok" if ev.name == "access_code_ok" else "lockout",
                      family_id=family_id, device_id=device_id, count=ev.count if ev.name == "access_code_lockout" else 1)
    if ev.name == "goal_gate_failed":   # ADR-019: окно цели не открылось (Activity не стартовала); причина — короткий код
        health.record(con, "day_goal", "failure", reason=f"gate_failed:{ev.reason}" if ev.reason else "gate_failed",
                      family_id=family_id, device_id=device_id, count=ev.count)
    if ev.name == "group_limit_install":   # ADR-023: clicked и installed — работает, остальное — сбой установки
        health.record(con, "group_limit", "success" if ev.reason in ("clicked", "installed") else "failure",
                      reason=f"install:{ev.reason}" if ev.reason else "install", family_id=family_id, device_id=device_id, count=ev.count)
        return
    if ev.name == "access_code_lockout":   # родителю: сколько раз ввели неверный код (кода и текста ввода у нас нет)
        outbox.enqueue_code_lockout(con, family_id=family_id, device_id=device_id, signal_id=signal_id, wrong=ev.count,
                                    occurred_at=phone_time)
    elif ev.name == "access_code_bad_params":
        health.record(con, "access_code", "failure", reason="bad_params", family_id=family_id, device_id=device_id)
    if ev.name.startswith("rf_"):   # красные флажки: видны в «Здоровье функций» отдельной функцией
        ok = ev.name in ("rf_scan_stats", "rf_flag_capped", "rf_support_shown")
        reason = f"{ev.name}:{ev.reason}" if ev.reason else ev.name
        health.record(con, "red_flags", "success" if ok else "failure", reason=reason, family_id=family_id, device_id=device_id, count=ev.count)
    if ev.name == "vpn_state":
        ok = ev.reason in VPN_STATE_OK
        health.record(con, "agent", "success" if ok else "failure", reason=f"vpn_state:{ev.reason}" if ev.reason else "vpn_state",
                      family_id=family_id, device_id=device_id, count=ev.count)
    elif ev.name in _AGENT_OK or ev.name in _AGENT_INFO:
        reason = f"{ev.name}:{ev.reason}" if ev.name in _AGENT_REASON_KEPT and ev.reason else ev.name
        health.record(con, "agent", "success", reason=reason, family_id=family_id, device_id=device_id, count=ev.count)
    else:
        health.record(con, "agent", "failure", reason=f"{ev.name}:{ev.reason}" if ev.reason else ev.name,
                      family_id=family_id, device_id=device_id, count=ev.count)


def _setup_state(con: sqlite3.Connection, device_id: str) -> dict:
    """Что телефон последним сообщил как «не настроено» (событие агента setup_incomplete; коды через «_»).
    Нет такого события — «none_reported»: это не гарантия, что всё настроено (агент шлёт его не чаще раза в сутки)."""
    r = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='agent_event' "
                    "AND json_extract(payload_json, '$.name')='setup_incomplete' ORDER BY received_at DESC, rowid DESC LIMIT 1",
                    (device_id,)).fetchone()
    if r is None:
        return {"status": "none_reported", "missing": [], "reported_at": None}
    code = json.loads(r["payload_json"]).get("reason") or ""
    return {"status": "reported", "missing": [c for c in code.split("_") if c] if code else [], "reported_at": r["received_at"]}


def _access_code_state(con: sqlite3.Connection, family_id: str, fresh: dict) -> dict:
    """Код доступа к приложению (ADR-012): что задано у семьи и применено ли на телефоне.
    applied: код задан и телефон сообщает тот же; pending: задан, а на телефоне ещё нет (или другой); pending_removal: убран,
    а телефон ещё держит старый; none: кода нет нигде; unknown: телефон не сообщал (старый агент или нет свежих данных)."""
    rec = access_code.get(con, family_id)
    reported = fresh.get("access_code") if fresh else None
    out = {"server_set": rec is not None, "reported": reported if reported in ("set", "none") else None}
    if reported not in ("set", "none"):
        out["status"] = "unknown"
    elif rec is not None:
        out["status"] = "applied" if reported == "set" and fresh.get("access_code_ref") == access_code.ref_of(rec["salt"]) else "pending"
    else:
        out["status"] = "none" if reported == "none" else "pending_removal"
    return out


def list_signals(con: sqlite3.Connection, family_id: str, *, device_id: str | None = None, type_: str | None = None,
                 limit: int = 50) -> list[dict]:
    sql = "SELECT * FROM signal WHERE family_id=?"
    args: list = [family_id]
    if device_id:
        sql += " AND device_id=?"
        args.append(device_id)
    if type_:
        sql += " AND type=?"
        args.append(type_)
    rows = con.execute(sql + " ORDER BY received_at DESC, rowid DESC LIMIT ?", args + [min(max(limit, 1), LIST_LIMIT_MAX)]).fetchall()
    return [{"id": r["id"], "device_id": r["device_id"], "type": r["type"], "phone_occurred_at": r["phone_occurred_at"],
             "received_at": r["received_at"], "payload": json.loads(r["payload_json"])} for r in rows]


def list_red_flags(con: sqlite3.Connection, family_id: str, *, device_id: str | None = None, limit: int = 50) -> list[dict]:
    sql = "SELECT * FROM red_flag WHERE family_id=?"
    args: list = [family_id]
    if device_id:
        sql += " AND device_id=?"
        args.append(device_id)
    rows = con.execute(sql + " ORDER BY received_at DESC, rowid DESC LIMIT ?", args + [min(max(limit, 1), LIST_LIMIT_MAX)]).fetchall()
    return [{"id": r["id"], "device_id": r["device_id"], "topic": r["topic"], "severity": r["severity"],
             "untrusted_app": r["untrusted_app"], "untrusted_fragment": r["untrusted_fragment"],
             "conversation_ref": r["conversation_ref"], "phone_occurred_at": r["phone_occurred_at"], "received_at": r["received_at"]} for r in rows]


def _tz_differs(con: sqlite3.Connection, family_id: str, phone_tz: str | None, now) -> bool | None:  # noqa: ANN001
    """Часовой пояс телефона отличается от пояса семьи по смещению на текущий момент. Нет данных или пояс неизвестен — None."""
    if not phone_tz:
        return None
    try:
        phone = ZoneInfo(phone_tz).utcoffset(now)
        fam = _family_tz(con, family_id).utcoffset(now)
    except Exception:  # noqa: BLE001
        return None
    return phone != fam


def device_state(con: sqlite3.Connection, family_id: str, device_id: str, unknown_after_seconds: int) -> dict | None:
    """Состояние устройства для родителя. Нет данных или они старше порога — "unknown", а не "ok"."""
    dev = con.execute("SELECT id, status, last_seen_at, terms_version, terms_accepted_at, agent_version FROM device WHERE id=? AND family_id=?",
                      (device_id, family_id)).fetchone()
    if dev is None:
        return None
    now = clock.now()
    out: dict = {"device_id": device_id, "server_time": clock.iso(now), "unknown_after_seconds": unknown_after_seconds,
                 "last_contact_at": dev["last_seen_at"], "last_contact_age_seconds": None, "reason": None}
    if dev["status"] == "revoked":
        out.update(status="revoked")
    elif dev["last_seen_at"] is None:
        out.update(status="unknown", reason="never_contacted")
    else:
        age = int((now - clock.parse_iso(dev["last_seen_at"])).total_seconds())
        out["last_contact_age_seconds"] = max(age, 0)
        out.update(status="ok" if age <= unknown_after_seconds else "unknown", reason=None if age <= unknown_after_seconds else "stale")
    out["terms"] = ({"status": "accepted", "version": dev["terms_version"], "accepted_at": dev["terms_accepted_at"]}
                    if dev["terms_version"] is not None else {"status": "unknown", "version": None, "accepted_at": None})
    last = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=?", (device_id,)).fetchone()[0]
    out["last_signal_at"] = last
    ds = con.execute("SELECT payload_json, received_at, phone_occurred_at FROM signal WHERE device_id=? AND type='device_state' "
                     "ORDER BY received_at DESC, rowid DESC LIMIT 1", (device_id,)).fetchone()
    if ds is None:
        out["device_state"] = {"status": "unknown", "reason": "no_data"}
    else:
        age = int((now - clock.parse_iso(ds["received_at"])).total_seconds())
        if age > unknown_after_seconds:
            out["device_state"] = {"status": "unknown", "reason": "stale", "last_received_at": ds["received_at"]}
        else:
            out["device_state"] = {"status": "ok", "received_at": ds["received_at"],
                                   "phone_occurred_at": ds["phone_occurred_at"], **json.loads(ds["payload_json"])}
    # Сводка «состояние телефона» для экрана родителя. Нет данных — None (в интерфейсе «неизвестно»), а не «хорошо».
    fresh = out["device_state"] if out["device_state"].get("status") == "ok" else {}
    vpn_block = fresh.get("vpn") if isinstance(fresh.get("vpn"), dict) else None
    out["silence"] = silence.current(con, device_id, clock.iso(now)) if dev["status"] != "revoked" else None   # ADR-017: {since, reason} или None
    tz_name = fresh.get("timezone")
    out["phone"] = {
        "timezone": tz_name,                                                  # IANA-пояс телефона; нет данных — None («неизвестно»)
        "timezone_differs": _tz_differs(con, family_id, tz_name, now),        # True/False; нет данных — None
        "charging_source": fresh.get("charging_source"),                      # ac | usb | wireless | none | None
        "headphones": fresh.get("headphones"),                                # wired | bluetooth | none | unknown | None
        "comms": fresh.get("comms") if isinstance(fresh.get("comms"), dict) else None,       # {calls, sms}: ok | no_permission | off
        "collect": fresh.get("collect") if isinstance(fresh.get("collect"), dict) else None,   # что телефон применил: {domains, comms}
        "agent_version": fresh.get("agent_version") or dev["agent_version"] or None,
        "vpn_app_version": (vpn_block or {}).get("app_version"),
        "device_owner": fresh.get("device_owner"),
        "vpn": ({k: vpn_block.get(k) for k in ("route", "app_installed", "state", "reason")} if vpn_block else None),
        "setup": _setup_state(con, device_id),
        "frp": fresh.get("frp"),   # ADR-010: on | off | unsupported | failed | unknown; нет данных - None («неизвестно»)
        "access_code": _access_code_state(con, family_id, fresh),
        # ADR-013: состояние распознавания флажков; нет свежих данных или старый агент - unknown, а не on
        "red_flags": redflags.device_status(redflags.enabled(con, family_id), fresh),
        # ADR-015: период, последняя точка и её свежесть; нет точек — unknown, старее трёх периодов — stale
        "location": location.device_status(con, family_id, device_id, fresh),
    }
    return out
