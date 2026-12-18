"""Суточный отчёт по устройству (ADR-017 п. 7): `report(con, family_id, device_id, date)`.

Сутки — календарный день в часовом поясе семьи (`zoneinfo`), а не UTC. Время в ответе — ISO UTC (`...Z`), пояс отдаётся полем `timezone`,
интерфейс переводит сам. Всё, что пришло с телефона, остаётся в полях `untrusted_*`. Нет данных — `null` или `unknown`, не 0.

Источник экранного времени: сеансы (`app_session`); если сеансов в этот день нет, но есть старые часовые итоги `app_usage`
(агент < 0.1.11), итоги берутся из них с дедупликацией одинаковых записей (время + пакет + секунды) и `source: "app_usage"`.
Сеанс считается отрезком `[started_at, started_at + seconds]` и режется по границам суток (сеанс через полночь делится).
Системные приложения (флаг `system` или список `system_apps`) не входят в экранное время, их секунды — отдельно (`system_s`).

Ночь. Окно семьи (`night_start`..`night_end`, по умолчанию 23:00..07:00) может переходить через полночь. Для дня D отчёт показывает
оба отрезка, которые касаются этого дня: «ночь, начавшаяся вчера» (вчера `night_start` .. сегодня `night_end`, целиком) и «ночь,
начинающаяся сегодня» (сегодня `night_start` .. завтра `night_end`; пока она не прошла, считается до текущего момента). Одна и та же
ночь поэтому видна в отчётах двух соседних дней, но внутри одного отчёта отрезки не пересекаются и ничего не считается дважды.
Если окно не переходит через полночь (например 01:00..06:00), отрезок один: `within_day`. Отрезок, который ещё не начался, `pending`
и в итог не входит.

Кэш (`day_summary`): только для дней, которые прошли целиком вместе со своими ночными отрезками и у которых нет паузы связи, идущей
через границу суток. Сбрасывается при приёме поздних событий (см. `signals.ingest`) и при смене настроек семьи."""
from __future__ import annotations

import json
import re
import sqlite3
from datetime import date as Date
from datetime import datetime, time, timedelta
from zoneinfo import ZoneInfo

from . import clock, day_goal, silence
from .system_apps import is_system

MAX_DAYS_BACK = 31
TOP_APPS, TOP_NET_APPS, TOP_DOMAINS = 15, 10, 15
TIMELINE_MAX = 3000
NIGHT_SESSIONS_MAX = 50
UNKNOWN_CONTACTS_MAX = 30
OLD_AGENT_BELOW = (0, 1, 11)       # агент старше не шлёт app_session
_TYPES = ("app_session", "screen", "call", "sms", "net_usage", "msg_count", "location", "device_state", "app_usage", "tamper_attempt")


class BadDate(ValueError):
    pass


def _version(v: str | None) -> tuple[int, ...] | None:
    nums = re.findall(r"\d+", v or "")[:3]
    return tuple(int(n) for n in nums) if len(nums) == 3 else None


def _hm(s: str) -> time:
    return time(int(s[:2]), int(s[3:5]))


def _overlap(a0: datetime, a1: datetime, b0: datetime, b1: datetime) -> float:
    return max((min(a1, b1) - max(a0, b0)).total_seconds(), 0.0)


def _iso(dt: datetime) -> str:
    return clock.iso(dt)


def _p(payload: dict, key: str, fallback: str) -> datetime:
    try:
        return clock.parse_iso(payload.get(key) or fallback)
    except (ValueError, TypeError):
        return clock.parse_iso(fallback)


def _parse_date(date: str | Date | None, today: Date) -> Date:
    if date is None:
        return today
    if isinstance(date, Date) and not isinstance(date, datetime):
        d = date
    else:
        try:
            d = Date.fromisoformat(str(date))
        except ValueError:
            raise BadDate("Дата: ГГГГ-ММ-ДД.") from None
    if d > today:
        raise BadDate("Эта дата ещё не наступила.")
    if d < today - timedelta(days=MAX_DAYS_BACK):
        raise BadDate(f"Отчёт доступен за последние {MAX_DAYS_BACK} суток.")
    return d


def _night_segments(d: Date, tz: ZoneInfo, start: str, end: str) -> list[tuple[str, datetime, datetime]]:
    s_t, e_t = _hm(start), _hm(end)

    def at(day: Date, t: time) -> datetime:
        return datetime.combine(day, t, tzinfo=tz)

    one = timedelta(days=1)
    if s_t < e_t:
        return [("within_day", at(d, s_t), at(d, e_t))]
    return [("started_yesterday", at(d - one, s_t), at(d, e_t)), ("starts_today", at(d, s_t), at(d + one, e_t))]


def report(con: sqlite3.Connection, family_id: str, device_id: str, date: str | Date | None = None) -> dict:
    now = clock.now()
    fam = con.execute("SELECT timezone, night_start, night_end, collect_domains, collect_comms FROM family WHERE id=?", (family_id,)).fetchone()
    tz = ZoneInfo(fam["timezone"])
    d = _parse_date(date, now.astimezone(tz).date())
    one = timedelta(days=1)
    ds = datetime.combine(d, time(0), tzinfo=tz)
    de = datetime.combine(d + one, time(0), tzinfo=tz)
    segs = _night_segments(d, tz, fam["night_start"], fam["night_end"])
    last_seg_end = max(s[2] for s in segs)
    cacheable = de <= now and last_seg_end <= now
    if cacheable:
        row = con.execute("SELECT json FROM day_summary WHERE device_id=? AND date=?", (device_id, d.isoformat())).fetchone()
        if row:
            return json.loads(row["json"])

    # --- загрузка событий: сутки с запасом в сутки по обе стороны (сеансы через границу, ночные отрезки) ---
    lo, hi = _iso(ds - one), _iso(de + one)
    marks = ",".join("?" for _ in _TYPES)
    rows = con.execute(f"SELECT type, phone_occurred_at, payload_json FROM signal WHERE device_id=? AND received_at>=? "
                       f"AND phone_occurred_at>=? AND phone_occurred_at<? AND type IN ({marks}) ORDER BY phone_occurred_at, rowid",
                       (device_id, _iso(ds - one - timedelta(hours=6)), lo, hi, *_TYPES)).fetchall()
    by: dict[str, list[tuple[str, dict]]] = {t: [] for t in _TYPES}
    for r in rows:
        by[r["type"]].append((r["phone_occurred_at"], json.loads(r["payload_json"])))

    def in_day(t: datetime) -> bool:
        return ds <= t < de

    # --- сеансы ---
    sessions = []
    for phone_at, p in by["app_session"]:
        st = _p(p, "started_at", phone_at)
        secs = int(p.get("seconds") or 0)
        pkg = p.get("untrusted_package", "")
        sessions.append({"pkg": pkg, "label": p.get("untrusted_app_label", ""), "start": st, "end": st + timedelta(seconds=secs),
                         "secs": secs, "system": is_system(pkg, p.get("system"))})
    day_sessions = [s for s in sessions if _overlap(s["start"], s["end"], ds, de) > 0 or (s["secs"] == 0 and in_day(s["start"]))]
    screens = [(clock.parse_iso(a), p.get("kind")) for a, p in by["screen"]]
    day_screens = [(t, k) for t, k in screens if in_day(t)]
    states = [(clock.parse_iso(a), p) for a, p in by["device_state"]]
    day_states = [(t, p) for t, p in states if in_day(t)]
    have_sessions = bool(day_sessions)
    source: str | None = None
    if have_sessions:
        source = "sessions"
    else:
        # старые часовые итоги: одинаковые записи (время, пакет, секунды) считаем одной
        seen: set[tuple] = set()
        usage = []
        for a, p in by["app_usage"]:
            if not in_day(clock.parse_iso(a)):
                continue
            key = (a, p.get("untrusted_package"), p.get("foreground_seconds"))
            if key in seen:
                continue
            seen.add(key)
            usage.append(p)
        if usage:
            source = "app_usage"
        elif day_screens:
            source = "sessions"   # события экрана есть, сеансов нет: доступ к истории работает, приложениями не пользовались (ноль, не неизвестно)

    # --- итоги ---
    apps: dict[str, dict] = {}
    screen_time = system_s = 0
    first = last = None
    if source == "sessions":
        for s in day_sessions:
            c = _overlap(s["start"], s["end"], ds, de)
            if s["system"]:
                system_s += c
                continue
            screen_time += c
            a = apps.setdefault(s["pkg"], {"untrusted_package": s["pkg"], "untrusted_app_label": s["label"], "seconds": 0, "sessions": 0})
            a["seconds"] += c
            a["sessions"] += 1
            if s["label"]:
                a["untrusted_app_label"] = s["label"]
            first = max(s["start"], ds) if first is None else min(first, max(s["start"], ds))
            last = min(s["end"], de) if last is None else max(last, min(s["end"], de))
        for t, k in day_screens:
            if k == "unlock":
                first = t if first is None else min(first, t)
                last = t if last is None else max(last, t)
    elif source == "app_usage":
        for p in usage:
            pkg, secs = p.get("untrusted_package", ""), int(p.get("foreground_seconds") or 0)
            if is_system(pkg):
                system_s += secs
                continue
            screen_time += secs
            a = apps.setdefault(pkg, {"untrusted_package": pkg, "untrusted_app_label": p.get("untrusted_app_label", ""), "seconds": 0, "sessions": 0})
            a["seconds"] += secs
            a["sessions"] += 1
    unlocks = sum(1 for _, k in day_screens if k == "unlock") if (day_screens and source == "sessions") else None
    totals = {
        "screen_time_s": int(screen_time) if source else None,
        "system_s": int(system_s) if source else None,
        "by_app": sorted(({**a, "seconds": int(a["seconds"])} for a in apps.values()), key=lambda x: (-x["seconds"], x["untrusted_package"]))[:TOP_APPS]
        if source else None,
        "unlocks": unlocks,
        "first_activity": _iso(first) if first else None,
        "last_activity": _iso(last) if last else None,
    }

    # --- паузы связи ---
    until = min(de, now)
    pauses = silence.pauses(con, device_id, _iso(ds), _iso(until), _iso(now)) if until > ds else []
    silent = []
    for p in pauses:
        a = max(clock.parse_iso(p["start"]), ds)
        b = min(clock.parse_iso(p["end"]) if p["end"] else now, de, now)
        if b > a:
            silent.append({"kind": "silence", "at": _iso(a), "end": _iso(b), "minutes": int((b - a).total_seconds() // 60),
                           "reason": p["reason"], "open": p["end"] is None})

    # --- ночь ---
    night_segments = []
    for kind, s0, s1 in segs:
        seg = {"kind": kind, "start": _iso(s0), "end": _iso(s1), "status": "done" if s1 <= now else ("ongoing" if s0 <= now else "pending"),
               "seconds": None, "unlocks": None, "sessions": [], "silent_minutes": None}
        if seg["status"] != "pending":
            e = min(s1, now)
            seg["silent_minutes"] = int(sum(_overlap(s0, e, clock.parse_iso(q["start"]), clock.parse_iso(q["end"]) if q["end"] else now)
                                            for q in pauses) // 60)
            if source == "sessions":
                secs, items = 0.0, []
                for s in sessions:
                    c = 0 if s["system"] else _overlap(s["start"], s["end"], s0, e)
                    if c > 0:
                        secs += c
                        items.append({"untrusted_package": s["pkg"], "untrusted_app_label": s["label"],
                                      "started_at": _iso(max(s["start"], s0)), "seconds": int(c)})
                seg["seconds"] = int(secs)
                seg["sessions"] = items[:NIGHT_SESSIONS_MAX]
                seg["unlocks"] = sum(1 for t, k in screens if k == "unlock" and s0 <= t < e) if screens else None
        night_segments.append(seg)
    known = [s for s in night_segments if s["seconds"] is not None]
    night = {"window": {"start": fam["night_start"], "end": fam["night_end"]}, "segments": night_segments,
             "seconds": sum(s["seconds"] for s in known) if known else None,
             "unlocks": sum(s["unlocks"] or 0 for s in known) if known and any(s["unlocks"] is not None for s in known) else None,
             "active": (any(s["seconds"] or s["unlocks"] for s in known)) if known else None}

    # --- сеть ---
    net_apps: dict[str, dict] = {}
    net_domains: dict[str, dict] = {}
    net_n = 0
    for a, p in by["net_usage"]:
        if not in_day(_p(p, "hour_start", a)):
            continue
        net_n += 1
        pkg = p.get("untrusted_package", "")
        e = net_apps.setdefault(pkg, {"untrusted_package": pkg, "bytes_up": 0, "bytes_down": 0, "connections": 0})
        e["bytes_up"] += int(p.get("bytes_up") or 0)
        e["bytes_down"] += int(p.get("bytes_down") or 0)
        e["connections"] += int(p.get("connections") or 0)
        for dom in p.get("domains") or []:
            x = net_domains.setdefault(dom["untrusted_domain"], {"untrusted_domain": dom["untrusted_domain"], "bytes": 0, "connections": 0})
            x["bytes"] += int(dom.get("bytes") or 0)
            x["connections"] += int(dom.get("connections") or 0)
    net = None
    if net_n:
        for e in net_apps.values():
            e["bytes"] = e["bytes_up"] + e["bytes_down"]
        net = {"total_up": sum(e["bytes_up"] for e in net_apps.values()), "total_down": sum(e["bytes_down"] for e in net_apps.values()),
               "apps": sorted(net_apps.values(), key=lambda x: (-x["bytes"], x["untrusted_package"]))[:TOP_NET_APPS],
               "domains": sorted(net_domains.values(), key=lambda x: (-x["bytes"], x["untrusted_domain"]))[:TOP_DOMAINS]}

    # --- связь ---
    latest_comms = None
    for t, p in states:
        if t < de and isinstance(p.get("comms"), dict):
            latest_comms = p["comms"]
    calls = [(_p(p, "started_at", a), p) for a, p in by["call"]]
    calls = [(t, p) for t, p in calls if in_day(t)]
    smss = [(clock.parse_iso(a), p) for a, p in by["sms"]]
    smss = [(t, p) for t, p in smss if in_day(t)]

    def status(kind: str) -> str:
        if not fam["collect_comms"]:
            return "off"
        v = (latest_comms or {}).get(kind)
        return v if v in ("ok", "no_permission", "off") else "unknown"

    def counts(items: list, dirs: tuple, st: str) -> dict:
        if not items and st != "ok":
            return {"status": st, "total": None, **{k: None for k in dirs}}
        return {"status": st, "total": len(items), **{k: sum(1 for _, p in items if p.get("direction") == k) for k in dirs}}

    c_calls = counts(calls, ("in", "out", "missed", "rejected"), status("calls"))
    c_calls["seconds"] = sum(int(p.get("seconds") or 0) for _, p in calls) if c_calls["total"] is not None else None
    unknown_contacts = [{"kind": k, "at": _iso(t), "direction": p.get("direction"), "number_masked": p.get("number_masked"),
                         "untrusted_contact_name": p.get("untrusted_contact_name")}
                        for k, items in (("call", calls), ("sms", smss)) for t, p in items if p.get("known_contact") is False]
    unknown_contacts.sort(key=lambda x: x["at"])
    msgs: dict[str, dict] = {}
    for a, p in by["msg_count"]:
        if not in_day(_p(p, "hour_start", a)):
            continue
        m = msgs.setdefault(p.get("untrusted_package", ""), {"untrusted_package": p.get("untrusted_package", ""), "incoming": 0,
                                                              "conversations": 0, "unknown_senders": 0})
        for k in ("incoming", "conversations", "unknown_senders"):
            m[k] += int(p.get(k) or 0)
    comms = {"calls": c_calls, "sms": counts(smss, ("in", "out"), status("sms")),
             "unknown_contacts": unknown_contacts[:UNKNOWN_CONTACTS_MAX],
             "messengers": sorted(msgs.values(), key=lambda x: (-x["incoming"], x["untrusted_package"])) if msgs else None}

    # --- таймлайн ---
    tl: list[dict] = []
    for s in day_sessions:
        a, b = max(s["start"], ds), min(s["end"], de)
        tl.append({"kind": "session", "at": _iso(a), "end": _iso(b), "seconds": int((b - a).total_seconds()), "system": s["system"],
                   "untrusted_package": s["pkg"], "untrusted_app_label": s["label"]})
    tl += [{"kind": "screen", "at": _iso(t), "screen": k} for t, k in day_screens]
    for t, p in calls:
        tl.append({"kind": "call", "at": _iso(t), "direction": p.get("direction"), "seconds": int(p.get("seconds") or 0),
                   "known_contact": p.get("known_contact"), "untrusted_contact_name": p.get("untrusted_contact_name"),
                   "number_masked": p.get("number_masked")})
    for t, p in smss:
        tl.append({"kind": "sms", "at": _iso(t), "direction": p.get("direction"), "known_contact": p.get("known_contact"),
                   "untrusted_contact_name": p.get("untrusted_contact_name"), "number_masked": p.get("number_masked")})
    for a, p in by["location"]:
        if in_day(clock.parse_iso(a)):
            tl.append({"kind": "location", "at": a, "lat": p.get("lat"), "lon": p.get("lon"), "accuracy_m": p.get("accuracy_m")})
    tl += silent
    tl.sort(key=lambda x: (x["at"], x["kind"]))

    # --- покрытие ---
    reasons: list[str] = []
    agent_v = None
    for _, p in (day_states or states)[-1:]:
        agent_v = p.get("agent_version")
    if agent_v is None:
        agent_v = (con.execute("SELECT agent_version FROM device WHERE id=?", (device_id,)).fetchone() or {"agent_version": None})["agent_version"]
    v = _version(agent_v)
    revoked = any(clock.parse_iso(a) >= ds and clock.parse_iso(a) < de and p.get("kind") == "usage_access_revoked" for a, p in by["tamper_attempt"])
    if not have_sessions:
        if v is not None and v < OLD_AGENT_BELOW:
            reasons.append("old_agent")
        elif day_states and not day_screens and source != "app_usage":
            reasons.append("no_usage_access")
    if revoked and "no_usage_access" not in reasons:
        reasons.append("no_usage_access")
    sil_min = sum(x["minutes"] for x in silent)
    if sil_min > 0:
        reasons.append(f"silence_minutes:{sil_min}")
    if not fam["collect_domains"]:
        reasons.append("collect_off:domains")
    if not fam["collect_comms"]:
        reasons.append("collect_off:comms")
    if not rows and not silent:
        reasons.append("no_data")

    out = {"device_id": device_id, "date": d.isoformat(), "timezone": fam["timezone"], "day_start": _iso(ds), "day_end": _iso(de),
           "day_complete": de <= now, "generated_at": _iso(now), "source": source,
           "timeline": tl[:TIMELINE_MAX], "timeline_truncated": len(tl) > TIMELINE_MAX,
           "totals": totals, "night": night, "net": net, "comms": comms,
           "coverage": {"status": "partial" if reasons else "complete", "reasons": reasons},
           "goal": day_goal.report_block(con, family_id, device_id, d)}   # ADR-019: цель дня и прогресс; None — цели в этот день не было
    if cacheable and not any(q["end"] is None or clock.parse_iso(q["end"]) > de for q in pauses):
        con.execute("INSERT OR REPLACE INTO day_summary(family_id, device_id, date, json, computed_at) VALUES(?,?,?,?,?)",
                    (family_id, device_id, d.isoformat(), json.dumps(out, ensure_ascii=False, sort_keys=True), _iso(now)))
    return out
