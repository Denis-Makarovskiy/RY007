"""Итог по мерам за сутки (ADR-022): `report(con, family_id, device_id, date)`. Сработали ли паузы, держалось ли ночное
замедление, что изменилось в пользовании.

Период — 24 часа, кончающиеся в 09:00 по часам семьи в день `date` (сутки с переводом часов — 23 или 25 часов). Только чтение,
кэша нет. Нет данных — `unknown` или `null`, а не «всё хорошо»; отсутствие подтверждения — не доказательство, что мера не
работала, и не доказательство, что работала.

Меры берутся все, действовавшие хоть миг периода (по `created_at`, `expires_at`, `revoked_at`, независимо от `status`).
Продлённая мера (тот же вид и цель) — один пункт, но каждый запуск проверяется по мере, действовавшей в его момент.

Времена мер — часы сервера, времена сеансов и часов трафика — со слов телефона: при сбитых часах телефона сопоставление
может ошибаться. Всё, что пришло с телефона, и цели мер лежат в `untrusted_*`."""
from __future__ import annotations

import json
import sqlite3
from datetime import UTC, date as Date, datetime, time, timedelta
from statistics import median
from zoneinfo import ZoneInfo

from . import clock, group_limit, silence, slowdown
from .day import BadDate
from .system_apps import is_system

PERIOD_END = time(9, 0)
MAX_DAYS_BACK = 30
GRACE = timedelta(seconds=30)              # LaunchGate.GRACE_MS агента: быстрый возврат без повторной паузы
AGENT_PACKAGE = "org.ry007.agent"          # экран паузы — сеанс самого агента
PAUSE_GAP = timedelta(seconds=10)          # сеанс агента кончился не раньше чем за столько до запуска
PAUSE_OVERLAP = timedelta(seconds=3)       # ...или чуть позже его начала
PAUSE_SLACK = 3                            # секунд: сеанс агента может быть чуть короче ожидания
FLASH_SECONDS = 3                          # приложение мелькнуло, и его накрыл экран паузы: это не отдельный запуск
SHAPING_TOLERANCE = 1.15                   # среднее за час выше предела на 15% — замедление точно не держалось
BASELINE_DAYS = 7
BASELINE_LATE_START = timedelta(hours=3)   # данные начались позже начала суток больше чем на столько: сутки неполные
LIMIT_SLACK_MIN = 2                        # ADR-023: успех — не больше лимита плюс 2 минуты
MIN_DAYS = 3                               # меньше стольких суток до мер или с мерами — «рано судить»
CHAIN_GAP = timedelta(hours=24)            # перерыв между мерами не больше суток — одна цепочка
NEW_APP_SECONDS = 300
NEW_APPS_MAX = 3
SHAPED_LAG = timedelta(hours=2)            # агент передаёт счётчик замедления с опозданием: он растёт только под замедлением
_MARGIN = timedelta(days=1)

Span = tuple[datetime, datetime]


def period_bounds(d: Date, tz: ZoneInfo) -> Span:
    """[09:00 дня d-1, 09:00 дня d) по часам семьи, в UTC."""
    a = datetime.combine(d - timedelta(days=1), PERIOD_END, tzinfo=tz)
    b = datetime.combine(d, PERIOD_END, tzinfo=tz)
    return a.astimezone(UTC), b.astimezone(UTC)


def latest_date(now: datetime, tz: ZoneInfo) -> Date:
    """Дата последнего уже закончившегося периода."""
    local = now.astimezone(tz)
    return local.date() if local.time() >= PERIOD_END else local.date() - timedelta(days=1)


def _parse_date(date: str | Date | None, latest: Date) -> Date:
    if date is None:
        return latest
    if isinstance(date, Date) and not isinstance(date, datetime):
        d = date
    else:
        try:
            d = Date.fromisoformat(str(date))
        except ValueError:
            raise BadDate("Дата: ГГГГ-ММ-ДД.") from None
    if d > latest:
        raise BadDate("Эти сутки ещё не закончились: итог по мерам считается с 09:00 до 09:00.")
    if d < latest - timedelta(days=MAX_DAYS_BACK):
        raise BadDate(f"Итог доступен за последние {MAX_DAYS_BACK} суток.")
    return d


def _clip(spans: list[Span], a: datetime, b: datetime) -> list[Span]:
    return [(max(s, a), min(e, b)) for s, e in spans if max(s, a) < min(e, b)]


def _union(spans: list[Span]) -> list[Span]:
    out: list[Span] = []
    for a, b in sorted(spans):
        if out and a <= out[-1][1]:
            out[-1] = (out[-1][0], max(out[-1][1], b))
        else:
            out.append((a, b))
    return out


def _overlap(a0: datetime, a1: datetime, b0: datetime, b1: datetime) -> float:
    return max((min(a1, b1) - max(a0, b0)).total_seconds(), 0.0)


# --- меры -------------------------------------------------------------------------------------------------------------
def _device_measures(con: sqlite3.Connection, device_id: str) -> list[dict]:
    out = []
    for r in con.execute("SELECT * FROM measure WHERE device_id=? ORDER BY created_at, rowid", (device_id,)):
        start, end = clock.parse_iso(r["created_at"]), clock.parse_iso(r["expires_at"])
        if r["revoked_at"]:
            end = min(end, clock.parse_iso(r["revoked_at"]))
        if start < end:
            out.append({"row": r, "start": start, "end": end, "kind": r["kind"], "target": r["target"],
                        "target_kind": r["target_kind"], "params": json.loads(r["params_json"])})
    return out


def _chain_start(all_measures: list[dict], ps: datetime, pe: datetime) -> datetime | None:
    """Начало непрерывной цепочки мер (перерывы не больше суток), которая касается периода."""
    start = end = None
    for m in all_measures:
        if start is None or m["start"] > end + CHAIN_GAP:
            if start is not None and start < pe and end > ps:
                return start
            start, end = m["start"], m["end"]
        else:
            end = max(end, m["end"])
    return start if start is not None and start < pe and end > ps else None


# --- сигналы ----------------------------------------------------------------------------------------------------------
def _signals(con: sqlite3.Connection, device_id: str, types: tuple[str, ...], a: datetime, b: datetime) -> list[sqlite3.Row]:
    """События по времени телефона в [a, b)."""
    marks = ",".join("?" for _ in types)
    return con.execute(f"SELECT type, phone_occurred_at, received_at, payload_json FROM signal WHERE device_id=? AND type IN ({marks}) "
                       "AND received_at>=? AND phone_occurred_at>=? AND phone_occurred_at<? ORDER BY phone_occurred_at, rowid",
                       (device_id, *types, clock.iso(a - timedelta(hours=6)), clock.iso(a), clock.iso(b))).fetchall()


def _agent_events(con: sqlite3.Connection, device_id: str, name: str, spans: list[Span]) -> bool:
    """Пришло ли событие агента `name` внутри хоть одного отрезка (по времени приёма, часы сервера)."""
    return any(con.execute("SELECT 1 FROM signal WHERE device_id=? AND type='agent_event' AND received_at>=? AND received_at<=? "
                           "AND json_extract(payload_json, '$.name')=? LIMIT 1", (device_id, clock.iso(a), clock.iso(b), name)).fetchone()
               for a, b in spans)


def _load_usage(con: sqlite3.Connection, device_id: str, ps: datetime, pe: datetime) -> tuple[list[dict], bool]:
    """(сеансы с запасом в сутки по обе стороны, есть ли в самом периоде сеансы или события экрана)."""
    sessions, known = [], False
    for r in _signals(con, device_id, ("app_session", "screen"), ps - _MARGIN, pe + _MARGIN):
        if r["type"] == "screen":
            known = known or ps <= clock.parse_iso(r["phone_occurred_at"]) < pe
            continue
        p = json.loads(r["payload_json"])
        try:
            start = clock.parse_iso(p.get("started_at") or r["phone_occurred_at"])
        except (ValueError, TypeError):
            continue
        secs = int(p.get("seconds") or 0)
        pkg = p.get("untrusted_package", "")
        end = start + timedelta(seconds=secs)
        sessions.append({"pkg": pkg, "label": p.get("untrusted_app_label", ""), "start": start, "end": end, "secs": secs,
                         "system": is_system(pkg, p.get("system"))})
        known = known or _overlap(start, end, ps, pe) > 0 or ps <= start < pe
    sessions.sort(key=lambda s: (s["start"], s["end"]))
    return sessions, known


def _night_spans(d: Date, tz: ZoneInfo, start: str, end: str, ps: datetime, pe: datetime) -> list[Span]:
    s_t, e_t = slowdown._hm(start), slowdown._hm(end)
    out = []
    for day in (d - timedelta(days=2), d - timedelta(days=1), d):
        a = datetime.combine(day, s_t, tzinfo=tz).astimezone(UTC)
        b = datetime.combine(day if s_t < e_t else day + timedelta(days=1), e_t, tzinfo=tz).astimezone(UTC)
        out.append((a, b))
    return _clip(out, ps, pe)


def _totals(sessions: list[dict], ps: datetime, pe: datetime, night: list[Span]) -> tuple[dict[str, int], int, int]:
    """(секунды по несистемным приложениям, экранное время, секунды ночью)."""
    by: dict[str, float] = {}
    night_s = 0.0
    for s in sessions:
        if s["system"]:
            continue
        c = _overlap(s["start"], s["end"], ps, pe)
        if c > 0:
            by[s["pkg"]] = by.get(s["pkg"], 0) + c
        night_s += sum(_overlap(s["start"], s["end"], a, b) for a, b in night)
    return {k: int(v) for k, v in by.items()}, int(sum(by.values())), int(night_s)


# --- паузы перед запуском ---------------------------------------------------------------------------------------------
def _pause_item(group: list[dict], sessions: list[dict], ps: datetime, pe: datetime, known: bool) -> dict:
    pkg = group[0]["target"]
    agent = [s for s in sessions if s["pkg"] == AGENT_PACKAGE]
    mine = [s for s in sessions if s["pkg"] == pkg]
    counts = {"paused": 0, "returned": 0, "not_confirmed": 0}
    waits: set[int] = set()
    for m in group:
        if m["start"] < pe and m["end"] > ps:
            waits.add(int(m["params"].get("wait_seconds", 0)))
    prev_end: datetime | None = None     # конец прошлого запуска под мерой: только после пройденной паузы возврат её не повторяет
    for s in mine:
        at = s["start"]
        force = [int(m["params"].get("wait_seconds", 0)) for m in group if m["start"] <= at < m["end"]]
        if at >= pe:
            break
        if not force:
            prev_end = None
            continue
        wait = max(force)                # строже — главнее, как в агенте
        long_enough = max(wait - PAUSE_SLACK, 1)
        if s["secs"] < FLASH_SECONDS and any(a["secs"] >= long_enough and -PAUSE_OVERLAP <= a["start"] - s["end"] <= PAUSE_OVERLAP
                                             for a in agent):
            continue                     # мелькнуло перед экраном паузы
        if any(a["secs"] >= long_enough and -PAUSE_OVERLAP <= at - a["end"] <= PAUSE_GAP for a in agent):
            verdict = "paused"
        elif prev_end is not None and at - prev_end <= GRACE:
            verdict = "returned"
        else:
            verdict = "not_confirmed"
        prev_end = s["end"]
        if at >= ps:
            counts[verdict] += 1
    paused, missed = counts["paused"], counts["not_confirmed"]
    if not known:
        v = "unknown"
    elif paused and not missed:
        v = "works"
    elif paused:
        v = "partial"
    elif missed:
        v = "not_confirmed"
    else:
        v = "not_tested"
    return {"verdict": v, "launches": sum(counts.values()) if known else None, **{k: (n if known else None) for k, n in counts.items()},
            "wait_seconds": sorted(waits)}


# --- замедление всего интернета ---------------------------------------------------------------------------------------
def _net_hours(con: sqlite3.Connection, device_id: str, ps: datetime, pe: datetime) -> dict[datetime, list[int]]:
    """{начало часа: [байт вниз, байт вверх]} по всем приложениям; несколько строк за час складываются (повторы по event_id
    отброшены ещё при приёме)."""
    out: dict[datetime, list[int]] = {}
    for r in _signals(con, device_id, ("net_usage",), ps, pe + _MARGIN):
        p = json.loads(r["payload_json"])
        try:
            h = clock.parse_iso(p["hour_start"])
        except (KeyError, ValueError, TypeError):
            continue
        if not (ps <= h and h + timedelta(hours=1) <= pe):
            continue
        e = out.setdefault(h, [0, 0])
        e[0] += int(p.get("bytes_down") or 0)
        e[1] += int(p.get("bytes_up") or 0)
    return out


def _kbps(b: int) -> int:
    return round(b * 8 / 3600 / 1000)


def _peak(hours: dict[datetime, list[int]]) -> dict | None:
    if not hours:
        return None
    h, v = max(hours.items(), key=lambda kv: (max(kv[1]), kv[0]))
    return {"hour_start": clock.iso(h), "down_kbps": _kbps(v[0]), "up_kbps": _kbps(v[1])}


def _device_slowdown_item(con: sqlite3.Connection, device_id: str, group: list[dict], tz: ZoneInfo, ps: datetime, pe: datetime) -> dict:
    spans: list[tuple[datetime, datetime, int]] = []
    for m in group:
        r = m["row"]
        # now=ps: расписание slowdown считается от «вчерашних» суток относительно now, значит, накрывает весь период
        pairs = slowdown.intervals(created_at=r["created_at"], expires_at=r["expires_at"], window=slowdown.params_window(m["params"]),
                                   tz=tz, now=ps)
        spans += [(a, b, int(m["params"]["kbps"])) for a, b in _clip(pairs, max(ps, m["start"]), min(pe, m["end"]))]
    active = _union([(a, b) for a, b, _ in spans])
    hours = _net_hours(con, device_id, ps, pe)
    hour = timedelta(hours=1)
    inside = {h: v for h, v in hours.items() if any(a <= h and h + hour <= b for a, b in active)}
    outside = {h: v for h, v in hours.items() if not any(_overlap(h, h + hour, a, b) > 0 for a, b in active)}

    def limit_at(h: datetime) -> int:   # на стыке двух мер берём больший предел: не обвиняем зря
        return max(k for a, b, k in spans if _overlap(h, h + hour, a, b) > 0)

    over = {h: v for h, v in inside.items() if max(_kbps(v[0]), _kbps(v[1])) > limit_at(h) * SHAPING_TOLERANCE}
    if not active:
        verdict = "not_tested"
    elif over:
        verdict = "exceeded"
    elif _agent_events(con, device_id, "vpn_device_shaped", [(a, b + SHAPED_LAG) for a, b in active]):
        verdict = "confirmed"
    elif any(v[0] or v[1] for v in inside.values()):
        verdict = "consistent"
    else:
        verdict = "unknown"
    peak = _peak(over or inside)
    limits = sorted({k for _, _, k in spans}) or sorted({int(m["params"]["kbps"]) for m in group})
    return {"verdict": verdict,
            "limit_kbps": limit_at(clock.parse_iso(peak["hour_start"])) if peak else limits[-1],
            "active": [[clock.iso(a), clock.iso(b)] for a, b in active],
            "hours_checked": len(inside), "hours_exceeded": len(over), "peak": peak,
            "bytes_down": sum(v[0] for v in inside.values()) if inside else None,
            "bytes_up": sum(v[1] for v in inside.values()) if inside else None,
            "outside_peak": _peak(outside)}


# --- общий лимит на развлечения (ADR-023) -----------------------------------------------------------------------------
def _group_limit_item(con: sqlite3.Connection, device_id: str, group: list[dict], d: Date) -> dict:
    """Сутки семьи d-1 (большая часть периода 09:00–09:00): потраченное против лимита и подмены. Нет данных — unknown."""
    p = group_limit.progress(con, device_id, [m["row"]["id"] for m in group], group[-1]["params"]["minutes"],
                             (d - timedelta(days=1)).isoformat())
    if p["used_minutes"] is None:
        verdict = "unknown"
    elif p["used_minutes"] > p["limit_minutes"] + LIMIT_SLACK_MIN:
        verdict = "exceeded"
    elif not p["exhausted"]:
        verdict = "not_tested"
    else:
        verdict = "confirmed" if p["redirects"] else "consistent"
    return {"verdict": verdict, **{k: p[k] for k in ("day", "used_minutes", "limit_minutes", "exhausted", "redirects", "last_outcome")}}


# --- отчёт ------------------------------------------------------------------------------------------------------------
def report(con: sqlite3.Connection, family_id: str, device_id: str, date: str | Date | None = None) -> dict:
    now = clock.now()
    fam = con.execute("SELECT timezone, night_start, night_end FROM family WHERE id=?", (family_id,)).fetchone()
    tz = slowdown.family_tz(con, family_id)
    d = _parse_date(date, latest_date(now, tz))
    ps, pe = period_bounds(d, tz)
    every = _device_measures(con, device_id)
    current = [m for m in every if m["start"] < pe and m["end"] > ps]
    groups: dict[tuple[str, str, str], list[dict]] = {}
    for m in current:
        groups.setdefault((m["kind"], m["target_kind"], m["target"]), []).append(m)

    sessions, known = _load_usage(con, device_id, ps, pe)
    labels = {s["pkg"]: s["label"] for s in sessions if s["label"]}
    night = _night_spans(d, tz, fam["night_start"], fam["night_end"], ps, pe)
    by_app, screen_s, night_s = _totals(sessions, ps, pe, night)

    # --- пользование: базовые сутки до начала цепочки мер ---
    chain = _chain_start(every, ps, pe)
    base: list[tuple[dict[str, int], int, int]] = []
    measured_days = 0
    if chain is not None:
        first = latest_date(chain, tz) + timedelta(days=1)   # период, в котором цепочка началась: не «до» и не «с мерами»
        measured_days = max((d - first).days, 0)
        # сутки, в середине которых сбор сеансов только начался (или старое уже вычищено), неполные: в «до мер» их не берём
        since = con.execute("SELECT MIN(phone_occurred_at) FROM signal WHERE device_id=? AND type IN ('app_session', 'screen')",
                            (device_id,)).fetchone()[0]
        for k in range(1, BASELINE_DAYS + 1):
            bd = first - timedelta(days=k)
            a, b = period_bounds(bd, tz)
            if since is None or clock.parse_iso(since) > a + BASELINE_LATE_START:
                break
            past, has = _load_usage(con, device_id, a, b)
            if has:
                base.append(_totals(past, a, b, _night_spans(bd, tz, fam["night_start"], fam["night_end"], a, b)))
                labels = {**{s["pkg"]: s["label"] for s in past if s["label"]}, **labels}

    def compare(value: int, past: list[int]) -> dict:
        return {"seconds": value if known else None,
                "baseline": {"median": int(median(past)), "min": min(past), "max": max(past)} if past else None}

    measured_apps = sorted({m["target"] for m in current if m["target_kind"] == "app"})
    new_apps = []
    if known and len(base) >= MIN_DAYS:
        new_apps = [{"untrusted_package": p, "untrusted_app_label": labels.get(p, ""), "seconds": s}
                    for p, s in sorted(by_app.items(), key=lambda x: (-x[1], x[0]))
                    if s >= NEW_APP_SECONDS and p not in measured_apps and not any(t.get(p) for t, _, _ in base)][:NEW_APPS_MAX]
    usage = {"baseline": {"n": len(base), "enough": len(base) >= MIN_DAYS and measured_days >= MIN_DAYS,
                          "days_with_measures": measured_days, "chain_started_at": clock.iso(chain) if chain else None},
             "screen": compare(screen_s, [s for _, s, _ in base]),
             "night": {"window": {"start": fam["night_start"], "end": fam["night_end"]},
                       **compare(night_s, [n for _, _, n in base])},
             "targets": [{"untrusted_package": p, "untrusted_app_label": labels.get(p, ""),
                          **compare(by_app.get(p, 0), [t.get(p, 0) for t, _, _ in base])} for p in measured_apps],
             "new_without_measures": new_apps}

    # --- меры ---
    slowed = {m["target"] for m in current if m["kind"] == "app_slowdown"}
    items = []
    for (kind, target_kind, target), group in sorted(groups.items(), key=lambda kv: (kv[1][0]["start"], kv[0])):
        item = {"kind": kind, "target_kind": target_kind, "untrusted_target": target,
                "untrusted_app_label": labels.get(target, "") if target_kind == "app" else "",
                "measure_ids": [m["row"]["id"] for m in group]}
        if kind == "pause_before_launch":
            item |= _pause_item(group, sessions, ps, pe, known)
        elif kind == "device_slowdown":
            item |= _device_slowdown_item(con, device_id, group, tz, ps, pe)
        elif kind == "group_limit":
            item |= _group_limit_item(con, device_id, group, d)
        elif kind == "app_slowdown":
            force = _union(_clip([(m["start"], m["end"]) for m in group], ps, pe))
            launches = sum(1 for s in sessions if s["pkg"] == target and any(a <= s["start"] < b for a, b in force))
            # счётчик vpn_shaped общий: при нескольких замедленных приложениях его не к чему отнести
            shaped = None if len(slowed) > 1 else _agent_events(con, device_id, "vpn_shaped", force)
            if not known:
                verdict = "unknown"
            elif not launches:
                verdict = "not_tested"
            else:
                verdict = "confirmed" if shaped else "unknown"
            item |= {"verdict": verdict, "launches": launches if known else None, "shaped_reported": shaped}
        else:
            item["verdict"] = "unknown"   # предупреждения и блоки: по данным проверить нечем, доказательств не придумываем
        items.append(item)

    # --- покрытие ---
    silent = 0.0
    for p in silence.pauses(con, device_id, clock.iso(ps), clock.iso(pe), clock.iso(now)):
        silent += _overlap(ps, pe, clock.parse_iso(p["start"]), clock.parse_iso(p["end"]) if p["end"] else now)
    seen = con.execute("SELECT last_seen_at FROM device WHERE id=?", (device_id,)).fetchone()
    seen = seen["last_seen_at"] if seen else None
    after = bool(seen and clock.parse_iso(seen) >= pe)
    silent_min = int(silent // 60)
    coverage = {"status": "complete" if known and after and not silent_min else ("partial" if known else "unknown"),
                "data_in_period": known, "silence_minutes": silent_min, "last_contact_at": seen, "data_after_period_end": after}

    return {"device_id": device_id, "date": d.isoformat(), "timezone": fam["timezone"], "period_start": clock.iso(ps),
            "period_end": clock.iso(pe), "generated_at": clock.iso(now), "measures": items, "usage": usage, "coverage": coverage}
