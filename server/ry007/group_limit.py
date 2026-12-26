"""Общий дневной лимит на развлечения с подменой на Duolingo, мера `group_limit` (ADR-023): пределы, раздел политики, приём
событий телефона и прогресс для родителя.

Мера в список `measures` политики не попадает: телефон получает раздел `device.group_limit`. Сутки — календарный день в поясе
семьи, отрезки в UTC считает сервер (по `zoneinfo`, с переходом на летнее время). Счёт ведёт телефон и присылает его событиями:
пакеты в них — данные (`untrusted_package`), не команды. Нет данных — `unknown`, а не 0.

Модуль не импортирует `measures` (тот импортирует отсюда пределы и прогресс)."""
from __future__ import annotations

import hashlib
import json
import sqlite3
from datetime import UTC, date as Date, datetime, time, timedelta
from typing import Any
from zoneinfo import ZoneInfo

from . import clock, health, slowdown

KIND = "group_limit"
MINUTES = (1, 600)
PACKAGES_MAX = 60
EXCLUDE_MAX = 30
CATEGORIES = ("game", "video")
DEFAULT_REDIRECT = "com.duolingo"
PARAMS_JSON_MAX = 25_000          # 90 пакетов по 255 знаков: общий предел params в 1000 знаков здесь мал
HORIZON_DAYS = 14                 # сегодня и ещё 13 суток: лимит обновляется в полночь и без сети
PROGRESS_STALE = timedelta(hours=3)   # флажок group_limit_stale: мера есть, телефон на связи, прогресса нет 3 часа днём
DAY_FROM, DAY_TO = 8, 23
CONTACT_FRESH = timedelta(hours=1)
REDIRECT_FAIL_WINDOW = timedelta(hours=24)   # RY007-ASSUMPTION: флажок по сбою подмены держится сутки
FEATURE = "group_limit"

# Группа по умолчанию (игры и видео телефон добавляет сам по категории). Здесь нет WhatsApp, Messenger, Chrome, Телемоста,
# Google Play и Duolingo. RY007-ASSUMPTION: имена пакетов взяты из общих знаний, на телефоне не проверены.
DEFAULT_PACKAGES = (
    "com.zhiliaoapp.musically", "com.zhiliaoapp.musically.go", "com.ss.android.ugc.trill", "com.ss.android.ugc.aweme",   # TikTok
    "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.messenger.beta", "org.telegram.plus",
    "org.thunderdog.challegram",   # Telegram и Telegram X
    "com.facebook.katana", "com.facebook.lite", "com.instagram.android", "com.instagram.lite",
    "com.google.android.youtube", "com.google.android.apps.youtube.kids", "com.snapchat.android", "com.discord",
    "tv.twitch.android.app", "sg.bigo.live", "sg.bigo.live.lite", "video.like", "video.like.lite", "com.pinterest",
    "com.reddit.frontpage", "com.twitter.android", "com.twitter.android.lite", "com.vkontakte.android", "com.vk.vkvideo",
    "com.netflix.mediaclient",
)


# --- раздел политики ------------------------------------------------------------------------------------------------------
def days(tz: ZoneInfo, now: datetime, expires_at: str) -> list[dict]:
    """Сегодня и ещё 13 суток семьи: {day, start, end} в UTC. Сутки, начинающиеся после конца меры (или в него), не попадают;
    день создания меры считается целиком."""
    expires = clock.parse_iso(expires_at)
    today = now.astimezone(tz).date()

    def midnight(d: Date) -> datetime:
        return datetime.combine(d, time(0), tzinfo=tz).astimezone(UTC)

    out = []
    for i in range(HORIZON_DAYS):
        d = today + timedelta(days=i)
        start = midnight(d)
        if start >= expires:
            break
        out.append({"day": d.isoformat(), "start": clock.iso(start), "end": clock.iso(midnight(d + timedelta(days=1)))})
    return out


def active_row(con: sqlite3.Connection, device_id: str) -> sqlite3.Row | None:
    return con.execute("SELECT * FROM measure WHERE device_id=? AND kind=? AND status='active' AND expires_at>? "
                       "ORDER BY created_at DESC, id LIMIT 1", (device_id, KIND, clock.iso(clock.now()))).fetchone()


def section(con: sqlite3.Connection, family_id: str, device_id: str, show_reasons: bool) -> dict | None:
    """Раздел политики `device.group_limit`; нет действующей меры — None. `rev` меняется с параметрами и раз в сутки."""
    row = active_row(con, device_id)
    if row is None or row["family_id"] != family_id:
        return None
    p = json.loads(row["params_json"])
    body: dict[str, Any] = {"id": row["id"], **{k: p[k] for k in ("minutes", "redirect_package", "auto_categories", "packages", "exclude")},
                            "expires_at": row["expires_at"],
                            "days": days(slowdown.family_tz(con, family_id), clock.now(), row["expires_at"])}
    if show_reasons:
        body["reason"] = row["reason"]
    rev = hashlib.sha256(json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()[:16]
    return {**body, "rev": rev}


# --- прогресс -------------------------------------------------------------------------------------------------------------
def today(con: sqlite3.Connection, family_id: str) -> str:
    return clock.now().astimezone(slowdown.family_tz(con, family_id)).date().isoformat()


def _events(con: sqlite3.Connection, device_id: str, type_: str, measure_ids: list[str], day: str) -> list[dict]:
    marks = ",".join("?" * len(measure_ids))
    return [json.loads(r["payload_json"]) for r in con.execute(
        f"SELECT payload_json FROM signal WHERE device_id=? AND type=? AND json_extract(payload_json, '$.measure_id') IN ({marks}) "
        "AND json_extract(payload_json, '$.day')=? ORDER BY received_at, rowid", (device_id, type_, *measure_ids, day))]


def progress(con: sqlite3.Connection, device_id: str, measure_ids: list[str], minutes: int, day: str) -> dict:
    """Итог за сутки семьи по присланному телефоном: наибольшие `used_s` и `redirects`. Нет сообщений или последнее говорит
    `no_usage_access` — «unknown» и None вместо минут."""
    reports = _events(con, device_id, "group_limit_progress", measure_ids, day)
    redirects = _events(con, device_id, "group_limit_redirect", measure_ids, day)
    used = [r["used_s"] for r in reports if r["access"] == "ok" and r["used_s"] is not None]
    known = bool(used) and reports[-1]["access"] == "ok"
    used_s = max(used) if known else None
    return {"day": day, "data": "reported" if known else "unknown",
            "used_minutes": used_s // 60 if known else None, "limit_minutes": minutes,
            "exhausted": used_s >= minutes * 60 if known else None,
            "redirects": max(r["redirects"] for r in reports) if reports else None,
            "last_outcome": redirects[-1]["outcome"] if redirects else None}


def view(con: sqlite3.Connection, row: sqlite3.Row) -> dict:
    """Поле `progress` в списке мер: текущие сутки семьи."""
    return progress(con, row["device_id"], [row["id"]], json.loads(row["params_json"])["minutes"], today(con, row["family_id"]))


# --- приём событий с телефона ---------------------------------------------------------------------------------------------
def on_signal(con: sqlite3.Connection, *, family_id: str, device_id: str, ev: Any) -> None:
    """Само событие уже лежит в `signal`; здесь только журнал работы. Мера сверяется с устройством: чужой id — сбой."""
    def record(outcome: str, reason: str) -> None:
        health.record(con, FEATURE, outcome, reason=reason, family_id=family_id, device_id=device_id)

    if con.execute("SELECT 1 FROM measure WHERE id=? AND device_id=? AND kind=?", (ev.measure_id, device_id, KIND)).fetchone() is None:
        record("failure", f"{ev.type}_ignored:measure_mismatch")
    elif ev.type == "group_limit_progress":
        record("success" if ev.access == "ok" else "failure", "progress" if ev.access == "ok" else "no_usage_access")
    else:
        record("success" if ev.outcome == "opened" else "failure", f"redirect:{ev.outcome}")


# --- флажки здоровья ------------------------------------------------------------------------------------------------------
def health_flags(con: sqlite3.Connection) -> list[str]:
    """`group_limit_redirect_failed` (за сутки была подмена не `opened`) и `group_limit_stale` (мера есть, телефон на связи,
    а прогресса нет 3 часа днём)."""
    now = clock.now()
    out: list[str] = []
    if con.execute("SELECT 1 FROM signal WHERE type='group_limit_redirect' AND received_at>=? "
                   "AND json_extract(payload_json, '$.outcome')!='opened' LIMIT 1",
                   (clock.iso(now - REDIRECT_FAIL_WINDOW),)).fetchone():
        out.append("group_limit_redirect_failed")
    rows = con.execute("SELECT m.id, m.device_id, m.family_id, m.created_at, d.last_seen_at FROM measure m "
                       "JOIN device d ON d.id=m.device_id WHERE m.kind=? AND m.status='active' AND m.expires_at>? AND d.status='active'",
                       (KIND, clock.iso(now))).fetchall()
    for m in rows:
        tz = slowdown.family_tz(con, m["family_id"])
        local = now.astimezone(tz)
        if not (DAY_FROM <= local.hour < DAY_TO and m["last_seen_at"] and now - clock.parse_iso(m["last_seen_at"]) <= CONTACT_FRESH):
            continue
        since = max(clock.parse_iso(m["created_at"]), datetime.combine(local.date(), time(0), tzinfo=tz).astimezone(UTC))
        last = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=? AND type='group_limit_progress' "
                           "AND json_extract(payload_json, '$.measure_id')=?", (m["device_id"], m["id"])).fetchone()[0]
        last_at = clock.parse_iso(last) if last else None
        if now - since >= PROGRESS_STALE and (last_at is None or last_at < since or now - last_at >= PROGRESS_STALE):
            out.append("group_limit_stale")
            break
    return out
