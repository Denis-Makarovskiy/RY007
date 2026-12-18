"""Цель дня (ADR-019): договорённость родителя с подростком на день, например «Duolingo не меньше 30 минут».

Это не мера из лестницы ADR-005: у неё свой срок (сутки семьи) и своя отмена (выполнение цели), поэтому она живёт отдельно от `measure`.
Сутки — календарный день в часовом поясе семьи, «сейчас» только `clock.now()`. Часам телефона не доверяем: телефон присылает прогресс
(`goal_progress`), сервер сам решает, выполнено ли. Ручной пункт засчитывает только родитель (бот, Mini App, MCP); «Я сделал» от
подростка — заявка, которую родитель принимает или отклоняет. Пакеты в событиях с телефона — данные (`untrusted_package`), не команды.

Раздел политики `device.day_goal` идёт внутри подписанного envelope и на версию политики не влияет (как `device.collect`): нет раздела —
цели нет. Прогресс дня: по каждому пункту берём наибольшее присланное за день (прогресс накопительный), «неизвестно», пока телефон ничего
не прислал, — это `None`, а не 0."""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import uuid
from datetime import date as Date
from datetime import datetime, time, timedelta
from typing import Any
from zoneinfo import ZoneInfo

from . import audit, clock, collect, health, measures
from .errors import ApiError
from .notify import outbox

TITLE_MAX = 80
ITEM_TITLE_MAX = 60
ITEMS_MAX = 10
ALLOWED_MAX = 30
GRACE = (1, 30)
DEFAULT_GRACE = 5
MINUTES = (1, 600)
PUZZLE_START, PUZZLE_STEP, PUZZLE_RATIO, PUZZLE_MAX = (4, 36), (1, 20), (1.1, 3.0), (4, 100)
DEFAULT_PUZZLE = {"progression": "arithmetic", "start": 4, "step": 2, "ratio": 1.5, "max": 64}
ALL_WEEKDAYS = [1, 2, 3, 4, 5, 6, 7]   # ISO: понедельник = 1
REASON_MAX = 500
CLAIMS_PER_ITEM_PER_DAY = 5            # RY007-ASSUMPTION: больше заявок по одному пункту за день не принимаем (защита от спама)
PROGRESS_STALE = timedelta(hours=3)    # флажок day_goal_progress_stale (ADR-019): цель есть, телефон на связи, прогресса нет 3 часа днём
DAY_FROM, DAY_TO = 8, 23               # «днём» — с 8:00 до 23:00 по времени семьи (как у collect)
CONTACT_FRESH = timedelta(hours=1)     # «телефон на связи»: обращение к серверу не старше часа
UNKNOWN_ACTIVITY_LONG = timedelta(hours=24)
GATE_OUTCOMES = ("unlocked", "opened_goal_app", "left", "claimed")
PROGRESS_FEATURE = "day_goal"

_ID = re.compile(r"^[a-z0-9_]{1,16}$")
_CTRL = re.compile(r"[\x00-\x08\x0b-\x1f\x7f]")
_KEYS = {"app_minutes": {"id", "kind", "title", "package", "minutes"}, "manual": {"id", "kind", "title"}}


def _bad(detail: str) -> ApiError:
    return ApiError(422, "validation_error", detail)


# --- проверка входа -------------------------------------------------------------------------------------------------------
def _text(value: Any, name: str, max_len: int) -> str:
    if not isinstance(value, str):
        raise _bad(f"{name}: текст от 1 до {max_len} знаков.")
    t = " ".join(value.split())
    if not t or len(t) > max_len or _CTRL.search(value.replace("\n", " ").replace("\t", " ")):
        raise _bad(f"{name}: текст от 1 до {max_len} знаков без служебных символов.")
    return t


def _int_in(value: Any, name: str, lo_hi: tuple[int, int]) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or not lo_hi[0] <= value <= lo_hi[1]:
        raise _bad(f"{name}: целое от {lo_hi[0]} до {lo_hi[1]}.")
    return value


def _package(value: Any, name: str) -> str:
    if not isinstance(value, str) or len(value) > 255 or not measures._PACKAGE.match(value):  # noqa: SLF001
        raise _bad(f"{name}: имя пакета Android вида com.example.app.")
    return value


def validate_items(raw: Any) -> list[dict]:
    if not isinstance(raw, list) or not 1 <= len(raw) <= ITEMS_MAX:
        raise _bad(f"items: от 1 до {ITEMS_MAX} пунктов.")
    used: set[str] = set()
    for it in raw:
        if isinstance(it, dict) and isinstance(it.get("id"), str):
            if not _ID.match(it["id"]) or it["id"] in used:
                raise _bad("items.id: уникальный код из латиницы, цифр и «_», до 16 знаков.")
            used.add(it["id"])
    out: list[dict] = []
    counter = 0
    packages: set[str] = set()
    for it in raw:
        if not isinstance(it, dict) or it.get("kind") not in _KEYS:
            raise _bad("items: каждый пункт {kind: app_minutes | manual, title, ...}.")
        extra = set(it) - _KEYS[it["kind"]]
        if extra:
            raise _bad(f"items: неизвестные поля {sorted(extra)}.")
        if "id" in it and it["id"] is not None:
            iid = it["id"]
            if not isinstance(iid, str):
                raise _bad("items.id: строка.")
        else:
            while True:
                counter += 1
                iid = f"i{counter}"
                if iid not in used:
                    used.add(iid)
                    break
        item: dict[str, Any] = {"id": iid, "kind": it["kind"], "title": _text(it.get("title"), "items.title", ITEM_TITLE_MAX)}
        if it["kind"] == "app_minutes":
            item["package"] = _package(it.get("package"), "items.package")
            if item["package"] in packages:
                raise _bad("items: приложение не может быть в двух пунктах.")
            packages.add(item["package"])
            item["minutes"] = _int_in(it.get("minutes"), "items.minutes", MINUTES)
        out.append(item)
    return out


def validate_puzzle(raw: Any) -> dict:
    if raw is None:
        return dict(DEFAULT_PUZZLE)
    if not isinstance(raw, dict):
        raise _bad("puzzle: объект {progression, start, step, ratio, max}.")
    extra = set(raw) - set(DEFAULT_PUZZLE)
    if extra:
        raise _bad(f"puzzle: неизвестные поля {sorted(extra)}.")
    p = {**DEFAULT_PUZZLE, **raw}
    if p["progression"] not in ("arithmetic", "geometric"):
        raise _bad("puzzle.progression: arithmetic или geometric.")
    start = _int_in(p["start"], "puzzle.start", PUZZLE_START)
    step = _int_in(p["step"], "puzzle.step", PUZZLE_STEP)
    top = _int_in(p["max"], "puzzle.max", PUZZLE_MAX)
    ratio = p["ratio"]
    if isinstance(ratio, bool) or not isinstance(ratio, (int, float)) or not PUZZLE_RATIO[0] <= ratio <= PUZZLE_RATIO[1]:
        raise _bad(f"puzzle.ratio: число от {PUZZLE_RATIO[0]} до {PUZZLE_RATIO[1]}.")
    if top < start:
        raise _bad("puzzle.max не может быть меньше puzzle.start.")
    return {"progression": p["progression"], "start": start, "step": step, "ratio": round(float(ratio), 2), "max": top}


def validate(*, title: Any, items: Any, weekdays: Any = None, allowed: Any = None, grace_minutes: Any = None, puzzle: Any = None) -> dict:
    """Единственное место, где живут пределы цели (HTTP, MCP и бот идут сюда). Возвращает очищенную цель."""
    if weekdays is None:
        wd = list(ALL_WEEKDAYS)
    else:
        if not isinstance(weekdays, list) or not weekdays or any(isinstance(d, bool) or not isinstance(d, int) or not 1 <= d <= 7 for d in weekdays) \
                or len(set(weekdays)) != len(weekdays):
            raise _bad("weekdays: непустой список дней недели 1..7 (понедельник = 1) без повторов.")
        wd = sorted(weekdays)
    if allowed is None:
        al: list[str] = []
    else:
        if not isinstance(allowed, list) or len(allowed) > ALLOWED_MAX:
            raise _bad(f"allowed: список пакетов, не больше {ALLOWED_MAX}.")
        al = []
        for pkg in allowed:
            pkg = _package(pkg, "allowed")
            if pkg not in al:
                al.append(pkg)
    grace = DEFAULT_GRACE if grace_minutes is None else _int_in(grace_minutes, "grace_minutes", GRACE)
    return {"title": _text(title, "title", TITLE_MAX), "items": validate_items(items), "weekdays": wd, "allowed": al,
            "grace_minutes": grace, "puzzle": validate_puzzle(puzzle)}


def _reason(reason: str | None, default: str) -> str:
    r = " ".join((reason or "").split())
    if len(r) > REASON_MAX:
        raise _bad(f"reason: до {REASON_MAX} знаков.")
    return r or default


# --- сутки семьи ----------------------------------------------------------------------------------------------------------
def _tz(con: sqlite3.Connection, family_id: str) -> ZoneInfo:
    r = con.execute("SELECT timezone FROM family WHERE id=?", (family_id,)).fetchone()
    try:
        return ZoneInfo(r["timezone"]) if r else ZoneInfo("UTC")
    except Exception:  # noqa: BLE001
        return ZoneInfo("UTC")


def day_bounds(d: Date, tz: ZoneInfo) -> tuple[datetime, datetime]:
    return (datetime.combine(d, time(0), tzinfo=tz), datetime.combine(d + timedelta(days=1), time(0), tzinfo=tz))


def today(con: sqlite3.Connection, family_id: str) -> dict:
    """Текущие сутки семьи: дата, границы (UTC), день недели ISO."""
    tz = _tz(con, family_id)
    d = clock.now().astimezone(tz).date()
    start, end = day_bounds(d, tz)
    return {"date": d, "day": d.isoformat(), "day_start": clock.iso(start), "day_end": clock.iso(end), "weekday": d.isoweekday(),
            "timezone": tz.key}


# --- чтение ---------------------------------------------------------------------------------------------------------------
def _device(con: sqlite3.Connection, family_id: str, device_id: str) -> sqlite3.Row:
    dev = con.execute("SELECT id, status, label, teen_id FROM device WHERE id=? AND family_id=?", (device_id, family_id)).fetchone()
    if dev is None:
        raise ApiError(404, "not_found", "Устройство не найдено.")
    return dev


def active_row(con: sqlite3.Connection, device_id: str) -> sqlite3.Row | None:
    return con.execute("SELECT * FROM day_goal WHERE device_id=? AND active=1", (device_id,)).fetchone()


def _config(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "title": r["title"], "items": json.loads(r["items_json"]), "weekdays": json.loads(r["weekdays_json"]),
            "allowed": json.loads(r["allowed_json"]), "grace_minutes": r["grace_minutes"], "puzzle": json.loads(r["puzzle_json"])}


def _marks(con: sqlite3.Connection, goal_id: str, day: str) -> dict[str, bool]:
    return {r["item_id"]: bool(r["done"]) for r in con.execute("SELECT item_id, done FROM day_goal_mark WHERE goal_id=? AND day=?", (goal_id, day))}


def _progress(con: sqlite3.Connection, device_id: str, goal_id: str, day: str) -> dict | None:
    """Прогресс дня из `goal_progress`: по каждому пункту наибольшее присланное (накопительные секунды), активность и число
    разблокировок — по последнему сообщению. Нет сообщений — None («неизвестно»)."""
    rows = con.execute("SELECT payload_json, received_at FROM signal WHERE device_id=? AND type='goal_progress' "
                       "AND json_extract(payload_json, '$.goal_id')=? AND json_extract(payload_json, '$.day')=? "
                       "ORDER BY received_at, rowid", (device_id, goal_id, day)).fetchall()
    if not rows:
        return None
    items: dict[str, dict] = {}
    unlocks = 0
    for r in rows:
        p = json.loads(r["payload_json"])
        unlocks = max(unlocks, int(p.get("unlocks") or 0))
        for it in p.get("items", []):
            cur = items.setdefault(it["id"], {"counted_s": 0, "open_s": 0, "idle_s": 0})
            for k in cur:
                cur[k] = max(cur[k], int(it.get(k) or 0))
    last = json.loads(rows[-1]["payload_json"])
    return {"items": items, "unlocks": unlocks, "activity": last.get("activity", "unknown"), "received_at": rows[-1]["received_at"],
            "phone_completed": any(json.loads(r["payload_json"]).get("completed") for r in rows)}


def _item_views(cfg: dict, marks: dict[str, bool], prog: dict | None) -> list[dict]:
    out = []
    for it in cfg["items"]:
        v = dict(it)
        if it["kind"] == "manual":
            v["done"] = bool(marks.get(it["id"]))
        else:
            rep = (prog or {}).get("items", {}).get(it["id"])
            v.update(counted_s=rep["counted_s"] if rep else None, open_s=rep["open_s"] if rep else None,
                     idle_s=rep["idle_s"] if rep else None,
                     done=bool(rep and rep["counted_s"] >= it["minutes"] * 60))
        out.append(v)
    return out


def _is_done(cfg: dict, marks: dict[str, bool], prog: dict | None) -> bool:
    return all(v["done"] for v in _item_views(cfg, marks, prog))


def section(con: sqlite3.Connection, family_id: str, device_id: str) -> dict | None:
    """Раздел политики `device.day_goal` на текущие сутки семьи. Нет действующей цели или сегодня не её день недели — None."""
    row = active_row(con, device_id)
    if row is None or row["family_id"] != family_id:
        return None
    cfg = _config(row)
    t = today(con, family_id)
    if t["weekday"] not in cfg["weekdays"]:
        return None
    marks = _marks(con, cfg["id"], t["day"])
    prog = _progress(con, device_id, cfg["id"], t["day"])
    items = []
    for it in cfg["items"]:
        if it["kind"] == "manual":
            items.append({"id": it["id"], "kind": "manual", "title": it["title"], "done": bool(marks.get(it["id"]))})
        else:
            items.append({k: it[k] for k in ("id", "kind", "title", "package", "minutes")})
    body = {"id": cfg["id"], "day": t["day"], "day_start": t["day_start"], "day_end": t["day_end"], "title": cfg["title"],
            "grace_minutes": cfg["grace_minutes"], "items": items, "allowed": cfg["allowed"], "puzzle": cfg["puzzle"],
            "server_done": _is_done(cfg, marks, prog)}
    rev = hashlib.sha256(json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()[:16]
    return {**body, "rev": rev}


def _claims(con: sqlite3.Connection, goal_id: str, day: str, cfg: dict) -> list[dict]:
    titles = {i["id"]: i["title"] for i in cfg["items"]}
    return [{"id": r["id"], "item_id": r["item_id"], "item_title": titles.get(r["item_id"], ""), "day": r["day"],
             "created_at": r["created_at"]}
            for r in con.execute("SELECT * FROM day_goal_claim WHERE goal_id=? AND day=? AND status='pending' ORDER BY created_at, id", (goal_id, day))]


def status(con: sqlite3.Connection, family_id: str, device_id: str) -> dict:
    """Цель и прогресс за сегодня для родителя (Mini App, бот, MCP). Нет данных с телефона — `progress.data: "unknown"`, а не нули."""
    _device(con, family_id, device_id)
    t = today(con, family_id)
    out: dict[str, Any] = {"device_id": device_id, "server_time": clock.iso(clock.now()), "timezone": t["timezone"], "goal": None,
                           "today": {"day": t["day"], "day_start": t["day_start"], "day_end": t["day_end"], "weekday": t["weekday"], "applies": False},
                           "progress": None, "pending_claims": []}
    row = active_row(con, device_id)
    if row is None:
        return out
    cfg = _config(row)
    out["goal"] = {**cfg, "created_at": row["created_at"], "updated_at": row["updated_at"]}
    applies = t["weekday"] in cfg["weekdays"]
    out["today"]["applies"] = applies
    if not applies:
        return out
    marks = _marks(con, cfg["id"], t["day"])
    prog = _progress(con, device_id, cfg["id"], t["day"])
    views = _item_views(cfg, marks, prog)
    for v in views:   # минуты для людей; None остаётся None
        if v["kind"] == "app_minutes":
            v["counted_minutes"] = None if v["counted_s"] is None else v["counted_s"] // 60
            v["idle_minutes"] = None if v["idle_s"] is None else v["idle_s"] // 60
    out["progress"] = {"day": t["day"], "data": "reported" if prog else "unknown", "items": views,
                       "completed": all(v["done"] for v in views), "unlocks": prog["unlocks"] if prog else None,
                       "activity": prog["activity"] if prog else "unknown", "progress_at": prog["received_at"] if prog else None}
    out["pending_claims"] = _claims(con, cfg["id"], t["day"], cfg)
    return out


# --- изменения ------------------------------------------------------------------------------------------------------------
def _after_change(con: sqlite3.Connection, family_id: str, device_id: str, request_id: str | None = None) -> bool:
    """Сервер пересчитывает выполнение; первый раз за сутки — одно уведомление «цель выполнена». Возвращает «выполнено»."""
    sec = section(con, family_id, device_id)
    if sec is None or not sec["server_done"]:
        return False
    n = outbox.enqueue_goal_done(con, family_id=family_id, device_id=device_id, goal_id=sec["id"], day=sec["day"])
    if n:
        health.record(con, PROGRESS_FEATURE, "success", reason="completed", family_id=family_id, device_id=device_id)
    return True


def set_goal(con: sqlite3.Connection, *, family_id: str, parent_id: str, device_id: str, title: Any, items: Any, weekdays: Any = None,
             allowed: Any = None, grace_minutes: Any = None, puzzle: Any = None, reason: str | None = None,
             request_id: str | None = None) -> dict:
    """Задать или заменить цель устройства. Действующая цель обновляется на месте (id и отметки дня сохраняются)."""
    dev = _device(con, family_id, device_id)
    if dev["status"] != "active":
        raise ApiError(409, "conflict", "Устройство отозвано.")
    clean = validate(title=title, items=items, weekdays=weekdays, allowed=allowed, grace_minutes=grace_minutes, puzzle=puzzle)
    why = _reason(reason, "Цель дня задана родителем.")
    now = clock.iso(clock.now())
    row = active_row(con, device_id)
    cols = (clean["title"], json.dumps(clean["items"], ensure_ascii=False, sort_keys=True), json.dumps(clean["weekdays"]),
            json.dumps(clean["allowed"]), clean["grace_minutes"], json.dumps(clean["puzzle"], sort_keys=True))
    if row is None:
        goal_id = str(uuid.uuid4())
        con.execute("INSERT INTO day_goal(id, family_id, device_id, title, items_json, weekdays_json, allowed_json, grace_minutes, "
                    "puzzle_json, active, created_by_parent_id, created_at, updated_by_parent_id, updated_at) VALUES(?,?,?,?,?,?,?,?,?,1,?,?,?,?)",
                    (goal_id, family_id, device_id, *cols, parent_id, now, parent_id, now))
        action = "created"
    else:
        goal_id = row["id"]
        con.execute("UPDATE day_goal SET title=?, items_json=?, weekdays_json=?, allowed_json=?, grace_minutes=?, puzzle_json=?, "
                    "updated_by_parent_id=?, updated_at=? WHERE id=?", (*cols, parent_id, now, goal_id))
        action = "updated"
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="day_goal.set", object_type="day_goal",
                object_id=goal_id, reason=why, request_id=request_id,
                details={"device_id": device_id, "change": action, "title": clean["title"], "items": clean["items"],
                         "weekdays": clean["weekdays"], "allowed": clean["allowed"], "grace_minutes": clean["grace_minutes"],
                         "puzzle": clean["puzzle"]})
    health.record(con, PROGRESS_FEATURE, "success", reason="set", family_id=family_id, device_id=device_id)
    collect.drop_cache(con, family_id, device_id)
    _after_change(con, family_id, device_id, request_id)   # правка могла сделать цель выполненной (например, убрали пункт)
    return status(con, family_id, device_id)


def clear_goal(con: sqlite3.Connection, *, family_id: str, parent_id: str, device_id: str, reason: str | None = None,
               request_id: str | None = None) -> dict:
    _device(con, family_id, device_id)
    row = active_row(con, device_id)
    if row is None:
        raise ApiError(404, "not_found", "У устройства нет цели дня.")
    why = _reason(reason, "Цель дня снята родителем.")
    now = clock.iso(clock.now())
    con.execute("UPDATE day_goal SET active=0, cleared_by_parent_id=?, cleared_at=?, updated_at=? WHERE id=?", (parent_id, now, now, row["id"]))
    con.execute("UPDATE day_goal_claim SET status='expired', decided_at=? WHERE goal_id=? AND status='pending'", (now, row["id"]))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="day_goal.clear", object_type="day_goal",
                object_id=row["id"], reason=why, request_id=request_id, details={"device_id": device_id, "title": row["title"]})
    health.record(con, PROGRESS_FEATURE, "success", reason="clear", family_id=family_id, device_id=device_id)
    collect.drop_cache(con, family_id, device_id)
    return {"cleared": True, "device_id": device_id, "goal_id": row["id"]}


def _mark_row(con: sqlite3.Connection, *, goal_id: str, day: str, item_id: str, done: bool, parent_id: str, channel: str | None) -> None:
    con.execute("INSERT OR REPLACE INTO day_goal_mark(goal_id, day, item_id, done, marked_by_parent_id, channel, marked_at) VALUES(?,?,?,?,?,?,?)",
                (goal_id, day, item_id, int(done), parent_id, channel, clock.iso(clock.now())))


def mark(con: sqlite3.Connection, *, family_id: str, parent_id: str, device_id: str, item_id: Any, done: Any = True,
         reason: str | None = None, request_id: str | None = None, channel: str | None = None) -> dict:
    """Родитель отмечает ручной пункт выполненным (или снимает отметку) за сегодняшние сутки семьи."""
    _device(con, family_id, device_id)
    if not isinstance(done, bool):
        raise _bad("done: true или false.")
    row = active_row(con, device_id)
    if row is None:
        raise ApiError(404, "not_found", "У устройства нет цели дня.")
    cfg = _config(row)
    item = next((i for i in cfg["items"] if i["id"] == item_id), None) if isinstance(item_id, str) else None
    if item is None:
        raise ApiError(404, "not_found", "Пункт не найден.")
    if item["kind"] != "manual":
        raise _bad("Отметить можно только ручной пункт: минуты приложения считает телефон.")
    t = today(con, family_id)
    if t["weekday"] not in cfg["weekdays"]:
        raise ApiError(409, "conflict", "Сегодня цели нет (не её день недели).")
    why = _reason(reason, "Пункт отмечен родителем." if done else "Отметка снята родителем.")
    _mark_row(con, goal_id=cfg["id"], day=t["day"], item_id=item_id, done=done, parent_id=parent_id, channel=channel)
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="day_goal.mark", object_type="day_goal",
                object_id=cfg["id"], reason=why, request_id=request_id,
                details={"device_id": device_id, "item_id": item_id, "day": t["day"], "done": done})
    health.record(con, PROGRESS_FEATURE, "success", reason="mark", family_id=family_id, device_id=device_id)
    if done:   # отметка закрывает заявку подростка по этому пункту
        con.execute("UPDATE day_goal_claim SET status='accepted', decided_at=?, decided_by_parent_id=?, decided_channel=? "
                    "WHERE goal_id=? AND day=? AND item_id=? AND status='pending'",
                    (clock.iso(clock.now()), parent_id, channel, cfg["id"], t["day"], item_id))
    _after_change(con, family_id, device_id, request_id)
    return status(con, family_id, device_id)


def _claim_view(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "device_id": r["device_id"], "goal_id": r["goal_id"], "day": r["day"], "item_id": r["item_id"],
            "status": r["status"], "created_at": r["created_at"], "decided_at": r["decided_at"]}


def claim_decide(con: sqlite3.Connection, *, family_id: str, parent_id: str, channel: str, claim_id: str, accept: bool,
                 request_id: str | None = None) -> dict:
    """Ответ родителя на «Я сделал». Штатные исходы не бросают ошибку (транзакция должна закрепить уже сделанное):
    `result`: accepted | rejected | already_decided | expired | not_found."""
    with audit.channel(channel):
        r = con.execute("SELECT * FROM day_goal_claim WHERE id=? AND family_id=?", (claim_id, family_id)).fetchone()
        if r is None:
            return {"result": "not_found"}
        if r["status"] == "expired":
            return {"result": "expired", "claim": _claim_view(r)}
        if r["status"] != "pending":
            return {"result": "already_decided", "claim": _claim_view(r)}
        goal = con.execute("SELECT * FROM day_goal WHERE id=?", (r["goal_id"],)).fetchone()
        now = clock.iso(clock.now())
        if goal is None or not goal["active"] or today(con, family_id)["day"] != r["day"]:   # день прошёл или цель сняли
            con.execute("UPDATE day_goal_claim SET status='expired', decided_at=? WHERE id=?", (now, claim_id))
            health.record(con, PROGRESS_FEATURE, "success", reason="claim_expired", family_id=family_id, device_id=r["device_id"])
            return {"result": "expired", "claim": _claim_view(con.execute("SELECT * FROM day_goal_claim WHERE id=?", (claim_id,)).fetchone())}
        status_new = "accepted" if accept else "rejected"
        con.execute("UPDATE day_goal_claim SET status=?, decided_at=?, decided_by_parent_id=?, decided_channel=? WHERE id=? AND status='pending'",
                    (status_new, now, parent_id, channel, claim_id))
        if accept:
            _mark_row(con, goal_id=r["goal_id"], day=r["day"], item_id=r["item_id"], done=True, parent_id=parent_id, channel=channel)
        audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="day_goal.claim_decide",
                    object_type="day_goal_claim", object_id=claim_id,
                    reason="Родитель засчитал пункт." if accept else "Родитель не засчитал пункт.", request_id=request_id,
                    details={"device_id": r["device_id"], "goal_id": r["goal_id"], "item_id": r["item_id"], "day": r["day"],
                             "accepted": accept})
        health.record(con, PROGRESS_FEATURE, "success", reason=f"claim_{status_new}", family_id=family_id, device_id=r["device_id"])
        completed = _after_change(con, family_id, r["device_id"], request_id) if accept else False
        out = {"result": status_new, "claim": _claim_view(con.execute("SELECT * FROM day_goal_claim WHERE id=?", (claim_id,)).fetchone()),
               "completed": completed}
        cfg = _config(goal)
        out["item_title"] = next((i["title"] for i in cfg["items"] if i["id"] == r["item_id"]), "")
        out["goal_title"] = cfg["title"]
        return out


# --- приём событий с телефона ---------------------------------------------------------------------------------------------
def on_signal(con: sqlite3.Connection, *, family_id: str, device_id: str, ev: Any, signal_id: str) -> None:
    """Побочные действия приёма: сами события уже лежат в `signal`. Всё, что с телефона, сверяется с целью и сутками сервера."""
    row = active_row(con, device_id)
    t = today(con, family_id)
    goal_id = str(ev.goal_id).lower()
    if row is None or row["id"] != goal_id:
        health.record(con, PROGRESS_FEATURE, "failure", reason=f"{ev.type}_ignored:goal_mismatch", family_id=family_id, device_id=device_id)
        return
    if ev.type == "goal_progress":
        health.record(con, PROGRESS_FEATURE, "success", reason="progress" if ev.day == t["day"] else "progress_late",
                      family_id=family_id, device_id=device_id)
        if ev.day == t["day"]:
            _after_change(con, family_id, device_id)
    elif ev.type == "goal_unlock":
        health.record(con, PROGRESS_FEATURE, "success", reason=f"unlock:{ev.kind}", family_id=family_id, device_id=device_id)
    elif ev.type == "goal_gate":
        health.record(con, PROGRESS_FEATURE, "success", reason=f"gate:{ev.outcome}", family_id=family_id, device_id=device_id)
    elif ev.type == "goal_completed":
        if ev.day == t["day"] and _after_change(con, family_id, device_id):
            health.record(con, PROGRESS_FEATURE, "success", reason="completed_reported", family_id=family_id, device_id=device_id)
        else:   # телефон говорит «выполнено», а сервер по своим данным не согласен (или день не тот): решает сервер
            health.record(con, PROGRESS_FEATURE, "failure", reason="completed_unconfirmed", family_id=family_id, device_id=device_id)
    elif ev.type == "goal_claim":
        _on_claim(con, family_id, device_id, row, t, ev, signal_id)


def _on_claim(con: sqlite3.Connection, family_id: str, device_id: str, row: sqlite3.Row, t: dict, ev: Any, signal_id: str) -> None:
    def ignore(why: str) -> None:
        health.record(con, PROGRESS_FEATURE, "failure", reason=f"claim_ignored:{why}", family_id=family_id, device_id=device_id)

    cfg = _config(row)
    item = next((i for i in cfg["items"] if i["id"] == ev.item_id), None)
    if ev.day != t["day"] or t["weekday"] not in cfg["weekdays"]:
        return ignore("day")
    if item is None or item["kind"] != "manual":
        return ignore("item")
    if _marks(con, cfg["id"], t["day"]).get(item["id"]):
        return ignore("already_done")
    if con.execute("SELECT 1 FROM day_goal_claim WHERE goal_id=? AND day=? AND item_id=? AND status='pending'",
                   (cfg["id"], t["day"], item["id"])).fetchone():
        return ignore("pending_exists")
    if con.execute("SELECT COUNT(*) FROM day_goal_claim WHERE goal_id=? AND day=? AND item_id=?",
                   (cfg["id"], t["day"], item["id"])).fetchone()[0] >= CLAIMS_PER_ITEM_PER_DAY:
        return ignore("rate_limited")
    claim_id = str(uuid.uuid4())
    con.execute("INSERT INTO day_goal_claim(id, family_id, device_id, goal_id, day, item_id, status, created_at) VALUES(?,?,?,?,?,?, 'pending', ?)",
                (claim_id, family_id, device_id, cfg["id"], t["day"], item["id"], clock.iso(clock.now())))
    outbox.enqueue_goal_claim(con, family_id=family_id, claim_id=claim_id)
    health.record(con, PROGRESS_FEATURE, "success", reason="claim_created", family_id=family_id, device_id=device_id)


# --- отчёт дня (day.py) ---------------------------------------------------------------------------------------------------
def report_block(con: sqlite3.Connection, family_id: str, device_id: str, d: Date) -> dict | None:
    """Блок `goal` суточного отчёта: цель, по которой телефон присылал прогресс в этот день, а для сегодняшнего дня — действующая цель.
    Нет цели и нет прогресса — None."""
    day = d.isoformat()
    ids = [r[0] for r in con.execute("SELECT DISTINCT json_extract(payload_json, '$.goal_id') FROM signal WHERE device_id=? AND type='goal_progress' "
                                     "AND json_extract(payload_json, '$.day')=?", (device_id, day))]
    row = None
    cur = active_row(con, device_id)
    if cur is not None and cur["family_id"] == family_id and (not ids or cur["id"] in ids) and d.isoweekday() in json.loads(cur["weekdays_json"]):
        row = cur
    elif ids:
        row = con.execute("SELECT * FROM day_goal WHERE id=? AND device_id=? AND family_id=?", (ids[-1], device_id, family_id)).fetchone()
    if row is None:
        return None
    cfg = _config(row)
    prog = _progress(con, device_id, cfg["id"], day)
    views = _item_views(cfg, _marks(con, cfg["id"], day), prog)
    unlocks = {"reminder": 0, "puzzle": 0, "max_pieces": None}
    gates = {k: 0 for k in GATE_OUTCOMES}
    for r in con.execute("SELECT type, payload_json FROM signal WHERE device_id=? AND type IN ('goal_unlock', 'goal_gate') "
                         "AND json_extract(payload_json, '$.goal_id')=? AND json_extract(payload_json, '$.day')=?", (device_id, cfg["id"], day)):
        p = json.loads(r["payload_json"])
        if r["type"] == "goal_unlock":
            unlocks[p["kind"]] += 1
            if p["kind"] == "puzzle" and (unlocks["max_pieces"] is None or p["pieces"] > unlocks["max_pieces"]):
                unlocks["max_pieces"] = p["pieces"]
        else:
            gates[p["outcome"]] += 1
    out_items = []
    for v in views:
        o = {"id": v["id"], "kind": v["kind"], "title": v["title"], "done": v["done"]}
        if v["kind"] == "app_minutes":
            o.update(minutes=v["minutes"], counted_s=v["counted_s"], open_s=v["open_s"], idle_s=v["idle_s"])
        out_items.append(o)
    return {"goal_id": cfg["id"], "title": cfg["title"], "day": day, "data": "reported" if prog else "unknown",
            "activity": prog["activity"] if prog else "unknown", "items": out_items, "completed": all(v["done"] for v in views),
            "unlocks": unlocks, "gates": gates, "phone_unlocks": prog["unlocks"] if prog else None}


# --- флажки здоровья ------------------------------------------------------------------------------------------------------
def health_flags(con: sqlite3.Connection) -> list[str]:
    """ADR-019: `day_goal_progress_stale` (цель есть, телефон на связи, а прогресса за день нет 3 часа днём) и
    `day_goal_activity_unknown` (проверка активности недоступна дольше суток: служба спецвозможностей выключена или снимки не работают)."""
    now = clock.now()
    out: list[str] = []
    rows = con.execute("SELECT g.*, f.timezone, d.last_seen_at FROM day_goal g JOIN family f ON f.id=g.family_id "
                       "JOIN device d ON d.id=g.device_id WHERE g.active=1 AND d.status='active'").fetchall()
    for g in rows:
        try:
            tz = ZoneInfo(g["timezone"])
        except Exception:  # noqa: BLE001
            tz = ZoneInfo("UTC")
        local = now.astimezone(tz)
        if "day_goal_progress_stale" not in out and local.isoweekday() in json.loads(g["weekdays_json"]) and DAY_FROM <= local.hour < DAY_TO \
                and g["last_seen_at"] and now - clock.parse_iso(g["last_seen_at"]) <= CONTACT_FRESH:
            since = max(clock.parse_iso(g["updated_at"]), day_bounds(local.date(), tz)[0])
            last = con.execute("SELECT MAX(received_at) FROM signal WHERE device_id=? AND type='goal_progress' "
                               "AND json_extract(payload_json, '$.goal_id')=?", (g["device_id"], g["id"])).fetchone()[0]
            if now - since >= PROGRESS_STALE and (last is None or now - clock.parse_iso(last) >= PROGRESS_STALE
                                                  or clock.parse_iso(last) < since):
                out.append("day_goal_progress_stale")
        if "day_goal_activity_unknown" not in out:
            rep = con.execute("SELECT json_extract(payload_json, '$.activity') AS a, received_at FROM signal WHERE device_id=? AND type='goal_progress' "
                              "AND received_at>=? ORDER BY received_at, rowid", (g["device_id"], clock.iso(now - timedelta(days=3)))).fetchall()
            tail: list[sqlite3.Row] = []
            for r in rep:   # хвост подряд идущих «unknown» до последнего сообщения
                tail = tail + [r] if r["a"] == "unknown" else []
            if tail and now - clock.parse_iso(tail[0]["received_at"]) >= UNKNOWN_ACTIVITY_LONG:
                out.append("day_goal_activity_unknown")
    return out
