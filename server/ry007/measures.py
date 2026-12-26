"""Меры — главная сущность. Лестница: warn, pause_before_launch, app_slowdown, device_slowdown, block_app / block_site / block_device;
вне лестницы — group_limit (общий дневной лимит на развлечения, ADR-023).

`target` пришёл не из доверенного источника (имя пакета или домен): проверяем формат и храним как данные.
Мера со сроком в прошлом считается истёкшей по `clock.now()`: фоновых задач нет, статус вычисляется при чтении."""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import uuid
from datetime import datetime, timedelta
from typing import Any

from . import audit, clock, collect, group_limit, slowdown
from .errors import ApiError

KINDS = ("warn", "pause_before_launch", "app_slowdown", "device_slowdown", "block_app", "block_site", "block_device", "group_limit")
# Меры, которых нет в списке `measures` подписанной политики агента: старый агент их не знает и пометил бы неизвестными.
# device_slowdown выполняет только приложение VPN (ADR-021), group_limit идёт разделом `device.group_limit` (ADR-023).
NOT_IN_POLICY_MEASURES = ("device_slowdown", "group_limit")
KIND_TARGET = {"warn": "app", "pause_before_launch": "app", "app_slowdown": "app", "device_slowdown": "device", "block_app": "app",
               "block_site": "site", "block_device": "device",
               "group_limit": "device"}

_PACKAGE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")
_LABEL = re.compile(r"^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

# Диапазоны params. RY007-ASSUMPTION: числа шире или уже ТЗ там, где ТЗ даёт только пример (подберём по опыту).
WAIT_SECONDS = (1, 120)            # pause_before_launch.wait_seconds, по умолчанию 10
SLOWDOWN_WINDOW_SECONDS = (5, 120)  # windows.window_seconds: сколько секунд сеть работает
SLOWDOWN_PERIODS_MIN = (2, 3, 5)    # windows.period_minutes: ТЗ «раз в 2, 3 или 5 минут»
SLOWDOWN_KBPS = (8, 2048)           # bandwidth.kbps: ТЗ «например 64 кбит/с»
SLOWDOWN_DELAY_MS = (100, 10000)    # latency.delay_ms: ТЗ «3–5 с»
DEFAULT_WAIT_SECONDS = 10


def _bad(detail: str) -> ApiError:
    return ApiError(422, "validation_error", detail)


def _int_in(params: dict, name: str, lo_hi: tuple[int, int]) -> int:
    value = params.get(name)
    if isinstance(value, bool) or not isinstance(value, int) or not lo_hi[0] <= value <= lo_hi[1]:
        raise _bad(f"params.{name}: целое от {lo_hi[0]} до {lo_hi[1]}.")
    return value


def _only_keys(params: dict, allowed: set[str]) -> None:
    extra = set(params) - allowed
    if extra:
        raise _bad(f"params: неизвестные поля {sorted(extra)}.")


def validate_target(kind: str, target_kind: str, target: str) -> tuple[str, str]:
    if KIND_TARGET[kind] != target_kind:
        raise _bad(f"мера {kind} применяется к target_kind={KIND_TARGET[kind]}.")
    if target_kind == "device":
        if target:
            raise _bad("для target_kind=device target должен быть пустым.")
        return target_kind, ""
    if target_kind == "app":
        if len(target) > 255 or not _PACKAGE.match(target):
            raise _bad("target: имя пакета Android вида com.example.app.")
        return target_kind, target
    domain = target.lower().rstrip(".")
    labels = domain.split(".")
    if not domain or len(domain) > 253 or len(labels) < 2 or not all(_LABEL.match(x) for x in labels) or labels[-1].isdigit():
        raise _bad("target: домен вида example.com.")
    return target_kind, domain


def validate_params(kind: str, params: dict[str, Any]) -> dict[str, Any]:
    if len(json.dumps(params, ensure_ascii=False)) > (group_limit.PARAMS_JSON_MAX if kind == "group_limit" else 1000):
        raise _bad("params слишком большие.")
    if kind == "group_limit":
        return _group_limit_params(params)
    if kind in ("warn", "block_app", "block_site", "block_device"):
        _only_keys(params, set())
        return {}
    if kind == "pause_before_launch":
        _only_keys(params, {"wait_seconds"})
        return {"wait_seconds": _int_in(params, "wait_seconds", WAIT_SECONDS) if "wait_seconds" in params else DEFAULT_WAIT_SECONDS}
    if kind == "device_slowdown":
        return _device_slowdown_params(params)
    # app_slowdown
    mode = params.get("mode")
    if mode == "windows":
        _only_keys(params, {"mode", "window_seconds", "period_minutes"})
        window = _int_in(params, "window_seconds", SLOWDOWN_WINDOW_SECONDS)
        period = params.get("period_minutes")
        if isinstance(period, bool) or period not in SLOWDOWN_PERIODS_MIN:
            raise _bad(f"params.period_minutes: одно из {list(SLOWDOWN_PERIODS_MIN)}.")
        if window >= period * 60:
            raise _bad("params.window_seconds должно быть меньше периода.")
        return {"mode": "windows", "window_seconds": window, "period_minutes": period}
    if mode == "bandwidth":
        _only_keys(params, {"mode", "kbps"})
        return {"mode": "bandwidth", "kbps": _int_in(params, "kbps", SLOWDOWN_KBPS)}
    if mode == "latency":
        _only_keys(params, {"mode", "delay_ms"})
        return {"mode": "latency", "delay_ms": _int_in(params, "delay_ms", SLOWDOWN_DELAY_MS)}
    raise _bad("params.mode: windows, bandwidth или latency.")


def _device_slowdown_params(params: dict[str, Any]) -> dict[str, Any]:
    """device_slowdown (ADR-021): только полоса пропускания, суточное окно необязательно (часы семьи, может переходить через полночь)."""
    _only_keys(params, {"mode", "kbps", "daily_window"})
    if params.get("mode") != "bandwidth":
        raise _bad("params.mode: для device_slowdown только bandwidth.")
    out: dict[str, Any] = {"mode": "bandwidth", "kbps": _int_in(params, "kbps", SLOWDOWN_KBPS)}
    if "daily_window" in params:
        w = params["daily_window"]
        if not isinstance(w, dict):
            raise _bad("params.daily_window: {start: ЧЧ:ММ, end: ЧЧ:ММ}.")
        _only_keys(w, {"start", "end"})
        for key in ("start", "end"):
            if not isinstance(w.get(key), str) or not slowdown.HHMM.match(w[key]):
                raise _bad(f"params.daily_window.{key}: время «ЧЧ:ММ», например 20:00.")
        if w["start"] == w["end"]:
            raise _bad("params.daily_window: начало и конец не должны совпадать.")
        out["daily_window"] = {"start": w["start"], "end": w["end"]}
    return out


def _packages(value: Any, name: str, limit: int) -> list[str]:
    if not isinstance(value, list):
        raise _bad(f"params.{name}: список имён пакетов.")
    out: list[str] = []
    for pkg in value:
        if not isinstance(pkg, str) or len(pkg) > 255 or not _PACKAGE.fullmatch(pkg):
            raise _bad(f"params.{name}: имя пакета Android вида com.example.app.")
        if pkg not in out:
            out.append(pkg)
    if len(out) > limit:
        raise _bad(f"params.{name}: не больше {limit} пакетов.")
    return out


def _group_limit_params(params: dict[str, Any]) -> dict[str, Any]:
    """group_limit (ADR-023): обязательны только `minutes`; остальное сервер подставляет и сохраняет."""
    _only_keys(params, {"minutes", "redirect_package", "auto_categories", "packages", "exclude"})
    redirect = params.get("redirect_package", group_limit.DEFAULT_REDIRECT)
    redirect = _packages([redirect], "redirect_package", 1)[0]
    categories = params.get("auto_categories", list(group_limit.CATEGORIES))
    if not isinstance(categories, list) or any(c not in group_limit.CATEGORIES for c in categories):
        raise _bad(f"params.auto_categories: подмножество {list(group_limit.CATEGORIES)}.")
    packages = _packages(params.get("packages", list(group_limit.DEFAULT_PACKAGES)), "packages", group_limit.PACKAGES_MAX)
    if redirect in packages:
        raise _bad("params.redirect_package не может быть в списке packages.")
    return {"minutes": _int_in(params, "minutes", group_limit.MINUTES), "redirect_package": redirect,
            "auto_categories": [c for c in group_limit.CATEGORIES if c in categories], "packages": packages,
            "exclude": _packages(params.get("exclude", []), "exclude", group_limit.EXCLUDE_MAX)}


def create(
    con: sqlite3.Connection,
    *,
    family_id: str,
    device_id: str,
    target_kind: str,
    target: str,
    kind: str,
    params: dict[str, Any],
    reason: str,
    expires_at: datetime,
    created_by: str,
    created_by_id: str | None,
    max_days: int,
    principle_ref: str | None = None,
    request_id: str | None = None,
    principle_id: str | None = None,
    advice_id: str | None = None,
) -> dict:
    """Создаёт меру. Для `created_by="ai"` вызывается только изнутри сервиса (HTTP-входа нет)."""
    if created_by not in ("parent", "ai"):
        raise ValueError("created_by: parent или ai")
    if kind not in KINDS:
        raise _bad("неизвестный kind.")
    reason = (reason or "").strip()
    if not reason or len(reason) > 500:
        raise _bad("reason обязателен (до 500 знаков).")
    if expires_at.tzinfo is None:
        raise _bad("expires_at: нужно время с часовым поясом.")
    now = clock.now()
    exp = clock.iso(expires_at)
    if exp <= clock.iso(now):
        raise _bad("expires_at должен быть в будущем.")
    if expires_at > now + timedelta(days=max_days):
        raise _bad(f"expires_at: не позже {max_days} суток от сейчас.")
    target_kind, target = validate_target(kind, target_kind, target)
    clean = validate_params(kind, params)
    dev = con.execute("SELECT status FROM device WHERE id=? AND family_id=?", (device_id, family_id)).fetchone()
    if dev is None:
        raise ApiError(404, "not_found", "Устройство не найдено.")
    if dev["status"] != "active":
        raise ApiError(409, "conflict", "Устройство отозвано.")
    if principle_id is not None and con.execute("SELECT 1 FROM principle WHERE id=? AND family_id=? AND active=1",
                                                (principle_id, family_id)).fetchone() is None:
        raise ApiError(422, "no_principle", "Принцип не найден или выключен.")
    if kind == "group_limit" and group_limit.active_row(con, device_id) is not None:
        raise ApiError(409, "conflict", "Общий лимит на этом устройстве уже действует: снимите его, чтобы задать новый.")
    measure_id = str(uuid.uuid4())
    con.execute(
        "INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, principle_ref, "
        "created_by, created_by_id, created_at, expires_at, status, principle_id, advice_id) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?, 'active', ?, ?)",
        (measure_id, family_id, device_id, target_kind, target, kind, json.dumps(clean, sort_keys=True), reason,
         principle_ref or None, created_by, created_by_id, clock.iso(now), exp, principle_id, advice_id))
    extra = {k: v for k, v in (("principle_id", principle_id), ("advice_id", advice_id)) if v is not None}
    audit.write(con, family_id=family_id, actor_type=created_by, actor_id=created_by_id, action="measure.create",
                object_type="measure", object_id=measure_id, reason=reason, principle_ref=principle_ref or None,
                request_id=request_id,
                details={"device_id": device_id, "kind": kind, "target_kind": target_kind, "target": target,
                         "params": clean, "expires_at": exp, **extra})
    if kind == "group_limit":
        collect.drop_cache(con, family_id, device_id)
    return get(con, measure_id)


def effective_status(row: sqlite3.Row) -> str:
    if row["status"] == "active" and row["expires_at"] <= clock.iso(clock.now()):
        return "expired"
    return row["status"]


def to_dict(row: sqlite3.Row) -> dict:
    return {
        "id": row["id"], "device_id": row["device_id"], "target_kind": row["target_kind"], "target": row["target"],
        "kind": row["kind"], "params": json.loads(row["params_json"]), "reason": row["reason"],
        "principle_ref": row["principle_ref"], "principle_id": row["principle_id"], "advice_id": row["advice_id"],
        "created_by": row["created_by"], "created_at": row["created_at"],
        "expires_at": row["expires_at"], "status": effective_status(row),
        "revoked_by": row["revoked_by"], "revoked_at": row["revoked_at"],
    }


def _with_schedule(con: sqlite3.Connection, row: sqlite3.Row) -> dict:
    d = to_dict(row)
    if row["kind"] == "device_slowdown":   # ADR-021: расписание по серверным часам и признак «подтверждено телефоном»
        d["schedule"] = slowdown.view(con, row)
    elif row["kind"] == "group_limit":     # ADR-023: сколько потрачено за сутки семьи со слов телефона
        d["progress"] = group_limit.view(con, row)
    return d


def get(con: sqlite3.Connection, measure_id: str) -> dict:
    return _with_schedule(con, con.execute("SELECT * FROM measure WHERE id=?", (measure_id,)).fetchone())


def list_active(con: sqlite3.Connection, family_id: str, device_id: str | None = None) -> list[dict]:
    sql = "SELECT * FROM measure WHERE family_id=? AND status='active' AND expires_at>?"
    args: list[Any] = [family_id, clock.iso(clock.now())]
    if device_id:
        sql += " AND device_id=?"
        args.append(device_id)
    rows = con.execute(sql + " ORDER BY created_at, id", args).fetchall()
    return [_with_schedule(con, r) for r in rows]


def revoke(con: sqlite3.Connection, *, family_id: str, measure_id: str, actor_type: str, actor_id: str | None,
           reason: str = "", request_id: str | None = None) -> dict:
    row = con.execute("SELECT * FROM measure WHERE id=? AND family_id=?", (measure_id, family_id)).fetchone()
    if row is None:
        raise ApiError(404, "not_found", "Мера не найдена.")
    status = effective_status(row)
    if status != "active":
        raise ApiError(409, "conflict", f"Мера уже не действует ({status}).")
    now = clock.iso(clock.now())
    con.execute("UPDATE measure SET status='revoked', revoked_by=?, revoked_at=? WHERE id=?",
                (f"{actor_type}:{actor_id}" if actor_id else actor_type, now, measure_id))
    audit.write(con, family_id=family_id, actor_type=actor_type, actor_id=actor_id, action="measure.revoke",
                object_type="measure", object_id=measure_id, reason=reason or None, request_id=request_id,
                details={"device_id": row["device_id"], "kind": row["kind"]})
    if row["kind"] == "group_limit":
        collect.drop_cache(con, family_id, row["device_id"])
    return get(con, measure_id)


def policy_for_device(con: sqlite3.Connection, device_id: str) -> dict:
    """Политика для телефона: активные меры + версия + server_time. Без reason, если семья отключила показ причин."""
    dev = con.execute("SELECT d.family_id, f.show_reasons_to_teen FROM device d JOIN family f ON f.id=d.family_id WHERE d.id=?",
                      (device_id,)).fetchone()
    show = bool(dev["show_reasons_to_teen"])
    # NOT_IN_POLICY_MEASURES: агент пропустил бы незнакомую меру с пометкой some_measures_unknown.
    marks = ",".join("?" * len(NOT_IN_POLICY_MEASURES))
    rows = con.execute(f"SELECT * FROM measure WHERE device_id=? AND status='active' AND expires_at>? AND kind NOT IN ({marks}) "
                       "ORDER BY created_at, id", (device_id, clock.iso(clock.now()), *NOT_IN_POLICY_MEASURES)).fetchall()
    items = []
    for r in rows:
        item = {"id": r["id"], "target_kind": r["target_kind"], "target": r["target"], "kind": r["kind"],
                "params": json.loads(r["params_json"]), "created_by": r["created_by"], "created_at": r["created_at"],
                "expires_at": r["expires_at"]}
        if show:
            item["reason"] = r["reason"]
        items.append(item)
    digest = hashlib.sha256(json.dumps({"m": items, "s": show}, sort_keys=True, separators=(",", ":"),
                                       ensure_ascii=False).encode()).hexdigest()[:16]
    return {"device_id": device_id, "version": digest, "server_time": clock.iso(clock.now()),
            "show_reasons": show, "measures": items}
