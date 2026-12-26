"""Предложения ИИ родителю и прецеденты семьи (ADR-016).

ИИ предлагает через MCP (`advice_create`), сервер проверяет и хранит, родитель отвечает кнопкой в боте или формой Mini App.
Предложение умеет только создать меру. Фоновых задач нет: просроченные `pending` переводятся в `expired` лениво
(в начале создания, списка и обработки ответа). Здесь же прецеденты: запись создаётся в той же транзакции, что и ответ."""
from __future__ import annotations

import json
import re
import sqlite3
import uuid
from datetime import timedelta
from typing import Any

from . import audit, clock, health, measures, principles
from . import advice_limits as lim
from .config import Settings
from .errors import ApiError

_CLIENT_REF = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
STATUSES = ("pending", "accepted", "rejected", "changed", "expired")


def _bad(detail: str) -> ApiError:
    return ApiError(422, "validation_error", detail)


def _text(value: Any, name: str, max_len: int) -> str:
    t = value.strip() if isinstance(value, str) else ""
    if not t or len(t) > max_len:
        raise _bad(f"{name}: от 1 до {max_len} знаков.")
    return t


# --- ленивое истечение -------------------------------------------------------------------------------------------------
def expire_pending(con: sqlite3.Connection, family_id: str | None = None) -> int:
    now = clock.iso(clock.now())
    sql = "SELECT id, family_id FROM advice WHERE status='pending' AND expires_at<=?"
    args: list[Any] = [now]
    if family_id:
        sql += " AND family_id=?"
        args.append(family_id)
    rows = con.execute(sql, args).fetchall()
    for r in rows:
        if con.execute("UPDATE advice SET status='expired' WHERE id=? AND status='pending'", (r["id"],)).rowcount:
            health.record(con, "advice", "success", reason="expired", family_id=r["family_id"])
    return len(rows)


# --- представления ----------------------------------------------------------------------------------------------------
def view(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "status": r["status"], "device_id": r["device_id"], "principle_id": r["principle_id"],
            "kind": r["kind"], "target_kind": r["target_kind"], "target": r["target"], "params": json.loads(r["params_json"]),
            "duration_minutes": r["duration_minutes"], "reason": r["reason"], "skipped_soft": bool(r["skipped_soft"]),
            "created_at": r["created_at"], "expires_at": r["expires_at"], "decided_at": r["decided_at"],
            "decided_channel": r["decided_channel"], "parent_reason": r["parent_reason"], "measure_id": r["measure_id"]}


def draft(con: sqlite3.Connection, family_id: str, advice_id: str) -> dict:
    """Черновик для формы меры в Mini App. Тексты ИИ (situation, why, consequences) не отдаём: форма их не показывает."""
    expire_pending(con, family_id)
    r = con.execute("SELECT * FROM advice WHERE id=? AND family_id=?", (advice_id, family_id)).fetchone()
    if r is None:
        raise ApiError(404, "not_found", "Предложение не найдено.")
    v = view(r)
    return {k: v[k] for k in ("id", "status", "device_id", "kind", "target_kind", "target", "params", "duration_minutes",
                              "reason", "principle_id", "expires_at", "skipped_soft")}


def list_(con: sqlite3.Connection, family_id: str, *, status: str | None = None, device_id: str | None = None,
          limit: int = lim.LIST_LIMIT_MAX) -> list[dict]:
    expire_pending(con, family_id)
    sql, args = "SELECT * FROM advice WHERE family_id=?", [family_id]
    if status:
        if status not in STATUSES:
            raise _bad(f"status: одно из {list(STATUSES)}.")
        sql += " AND status=?"
        args.append(status)
    if device_id:
        sql += " AND device_id=?"
        args.append(device_id)
    rows = con.execute(sql + " ORDER BY created_at DESC, rowid DESC LIMIT ?", args + [max(1, min(int(limit), lim.LIST_LIMIT_MAX))])
    return [view(r) for r in rows]


# --- создание ---------------------------------------------------------------------------------------------------------
def _check_evidence(con: sqlite3.Connection, family_id: str, device_id: str, evidence: Any) -> list[dict]:
    if evidence is None:
        return []
    if not isinstance(evidence, list) or len(evidence) > lim.MAX_EVIDENCE:
        raise ApiError(422, "bad_evidence", f"evidence: список не длиннее {lim.MAX_EVIDENCE}.")
    out: list[dict] = []
    for e in evidence:
        if not isinstance(e, dict) or set(e) != {"type", "id"} or e["type"] not in ("signal", "red_flag") or not isinstance(e["id"], str):
            raise ApiError(422, "bad_evidence", "evidence: элементы вида {type: signal|red_flag, id}.")
        table = "signal" if e["type"] == "signal" else "red_flag"
        if con.execute(f"SELECT 1 FROM {table} WHERE id=? AND family_id=? AND device_id=?", (e["id"], family_id, device_id)).fetchone() is None:
            raise ApiError(422, "bad_evidence", "evidence: сигнал или флажок не найден у этого устройства.")
        item = {"type": e["type"], "id": e["id"]}
        if item not in out:
            out.append(item)
    return out


def _check_precedents(con: sqlite3.Connection, family_id: str, ids: Any) -> list[str]:
    if ids is None:
        return []
    if not isinstance(ids, list) or len(ids) > lim.MAX_PRECEDENT_REFS or not all(isinstance(i, str) for i in ids):
        raise ApiError(422, "bad_evidence", f"precedent_ids: список не длиннее {lim.MAX_PRECEDENT_REFS}.")
    out: list[str] = []
    for i in ids:
        if con.execute("SELECT 1 FROM precedent WHERE id=? AND family_id=?", (i, family_id)).fetchone() is None:
            raise ApiError(422, "bad_evidence", "precedent_ids: прецедент не найден в этой семье.")
        if i not in out:
            out.append(i)
    return out


def create(con: sqlite3.Connection, *, settings: Settings, family_id: str, token_id: str, device_id: str, principle_id: str,
           situation: str, why: str, consequences: str, kind: str, target: str, params: dict | None, duration_minutes: int,
           reason: str, evidence: Any, precedent_ids: Any, client_ref: str, request_id: str | None = None) -> tuple[dict, bool]:
    """(предложение, создано_ли_сейчас). Повтор `client_ref` возвращает прежнее предложение. Отказ — ApiError с кодом из ADR-016 п.3."""
    expire_pending(con, family_id)
    if not isinstance(client_ref, str) or not _CLIENT_REF.match(client_ref):
        raise _bad("client_ref: 1-64 знака [A-Za-z0-9_-].")
    prior = con.execute("SELECT * FROM advice WHERE family_id=? AND client_ref=?", (family_id, client_ref)).fetchone()
    if prior is not None:
        return view(prior), False
    dev = con.execute("SELECT status FROM device WHERE id=? AND family_id=?", (device_id, family_id)).fetchone()
    if dev is None or dev["status"] != "active":
        raise ApiError(404, "not_found", "Устройство не найдено или отозвано.")
    pr = principles.get_active(con, family_id, principle_id)
    if pr is None:
        raise ApiError(422, "no_principle", "Принцип не найден или выключен: сверьтесь с principles_list.")
    situation, why, consequences, reason = (_text(situation, "situation", lim.SITUATION_MAX), _text(why, "why", lim.WHY_MAX),
                                            _text(consequences, "consequences", lim.CONSEQUENCES_MAX), _text(reason, "reason", lim.REASON_MAX))
    if kind not in measures.KINDS:
        raise ApiError(422, "invalid_measure", f"kind: одно из {list(measures.KINDS)}.")
    if kind in lim.FORBIDDEN_KINDS:
        raise ApiError(403, "forbidden_kind", "Блок, замедление всего телефона и общий лимит на развлечения ИИ не предлагает: это решает родитель.")
    try:
        target_kind, clean_target = measures.validate_target(kind, measures.KIND_TARGET[kind], target or "")
        clean_params = measures.validate_params(kind, params or {})
    except ApiError as e:
        raise ApiError(422, "invalid_measure", e.detail) from None
    if isinstance(duration_minutes, bool) or not isinstance(duration_minutes, int) or not 1 <= duration_minutes <= settings.measure_max_days * 1440:
        raise ApiError(422, "invalid_measure", f"duration_minutes: целое от 1 до {settings.measure_max_days * 1440}.")
    ev = _check_evidence(con, family_id, device_id, evidence)
    prec = _check_precedents(con, family_id, precedent_ids)
    now = clock.now()
    now_s = clock.iso(now)
    sent = con.execute("SELECT COUNT(*) FROM advice WHERE device_id=? AND created_at>?",
                       (device_id, clock.iso(now - lim.ADVICE_RATE_WINDOW))).fetchone()[0]
    if sent >= lim.ADVICE_PER_DEVICE_PER_DAY:
        raise ApiError(429, "rate_limited", f"Не больше {lim.ADVICE_PER_DEVICE_PER_DAY} предложений в сутки на устройство.")
    if con.execute("SELECT 1 FROM advice WHERE device_id=? AND target_kind=? AND target=? AND status='pending'",
                   (device_id, target_kind, clean_target)).fetchone():
        raise ApiError(409, "duplicate_target", "По этой цели уже есть открытое предложение: дождитесь ответа родителя.")
    if con.execute("SELECT 1 FROM advice WHERE device_id=? AND kind=? AND target_kind=? AND target=? AND status='rejected' AND decided_at>?",
                   (device_id, kind, target_kind, clean_target, clock.iso(now - lim.REJECT_COOLDOWN))).fetchone():
        raise ApiError(409, "cooldown", "Родитель отклонил такое предложение меньше 7 суток назад: не предлагайте снова.")
    skipped = 0
    if lim.LADDER_RANK[kind] >= lim.HARD_RANK and target_kind == "app":   # у сайтов мягких ступеней нет: пометку не ставим
        soft = [k for k, rank in lim.LADDER_RANK.items() if rank < lim.HARD_RANK]
        marks = ",".join("?" * len(soft))
        had_soft = con.execute(f"SELECT 1 FROM measure WHERE device_id=? AND target_kind=? AND target=? AND kind IN ({marks}) AND created_at>?",
                               [device_id, target_kind, clean_target, *soft, clock.iso(now - lim.SKIPPED_SOFT_LOOKBACK)]).fetchone()
        skipped = 0 if had_soft else 1
    advice_id = str(uuid.uuid4())
    try:
        con.execute(
            "INSERT INTO advice(id, family_id, token_id, device_id, principle_id, principle_text, situation, why, consequences, kind, "
            "target_kind, target, params_json, duration_minutes, reason, evidence_json, precedent_ids_json, client_ref, skipped_soft, "
            "status, created_at, expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'pending',?,?)",
            (advice_id, family_id, token_id, device_id, principle_id, pr["text"], situation, why, consequences, kind, target_kind,
             clean_target, json.dumps(clean_params, sort_keys=True), duration_minutes, reason, json.dumps(ev), json.dumps(prec),
             client_ref, skipped, now_s, clock.iso(now + lim.ADVICE_TTL)))
    except sqlite3.IntegrityError:   # страховка: частичный уникальный индекс по открытым целям
        raise ApiError(409, "duplicate_target", "По этой цели уже есть открытое предложение: дождитесь ответа родителя.") from None
    audit.write(con, family_id=family_id, actor_type="ai", actor_id=token_id, action="advice.create", object_type="advice",
                object_id=advice_id, request_id=request_id,
                details={"device_id": device_id, "principle_id": principle_id, "kind": kind, "target_kind": target_kind,
                         "target": clean_target, "params": clean_params, "duration_minutes": duration_minutes,
                         "skipped_soft": bool(skipped), "evidence": ev, "precedent_ids": prec, "client_ref": client_ref, "channel": "mcp"})
    from .notify import outbox   # поздний импорт: outbox использует эту же схему
    outbox.enqueue_advice(con, family_id=family_id, advice_id=advice_id)
    health.record(con, "advice", "success", reason="created", family_id=family_id, device_id=device_id)
    return view(con.execute("SELECT * FROM advice WHERE id=?", (advice_id,)).fetchone()), True


# --- прецеденты -------------------------------------------------------------------------------------------------------
def _precedent(con: sqlite3.Connection, adv: sqlite3.Row, decision: str, measure_id: str | None) -> None:
    con.execute(
        "INSERT INTO precedent(id, family_id, advice_id, measure_id, device_id, principle_id, principle_text, situation, decision, "
        "measure_kind, target_kind, target, parent_reason, outcome, created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?, 'unknown', ?)",
        (str(uuid.uuid4()), adv["family_id"], adv["id"], measure_id, adv["device_id"], adv["principle_id"], adv["principle_text"],
         adv["situation"], decision, adv["kind"], adv["target_kind"], adv["target"], adv["parent_reason"], clock.iso(clock.now())))


def list_precedents(con: sqlite3.Connection, family_id: str, *, principle_id: str | None = None, target: str | None = None,
                    limit: int = lim.LIST_LIMIT_MAX) -> list[dict]:
    sql, args = "SELECT * FROM precedent WHERE family_id=?", [family_id]
    if principle_id:
        sql += " AND principle_id=?"
        args.append(principle_id)
    if target:
        sql += " AND target=?"
        args.append(target)
    rows = con.execute(sql + " ORDER BY created_at DESC, rowid DESC LIMIT ?", args + [max(1, min(int(limit), lim.LIST_LIMIT_MAX))])
    return [{"id": r["id"], "advice_id": r["advice_id"], "measure_id": r["measure_id"], "device_id": r["device_id"],
             "principle_id": r["principle_id"], "principle_text": r["principle_text"], "untrusted_situation": r["situation"],
             "decision": r["decision"], "measure_kind": r["measure_kind"], "target_kind": r["target_kind"], "target": r["target"],
             "parent_reason": r["parent_reason"], "outcome": r["outcome"], "created_at": r["created_at"]} for r in rows]


def delete_precedent(con: sqlite3.Connection, *, family_id: str, parent_id: str, precedent_id: str, request_id: str | None) -> dict:
    """Настоящее удаление строки. В аудит только id."""
    if con.execute("DELETE FROM precedent WHERE id=? AND family_id=?", (precedent_id, family_id)).rowcount == 0:
        raise ApiError(404, "not_found", "Прецедент не найден.")
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="precedent.delete",
                object_type="precedent", object_id=precedent_id, request_id=request_id, details={})
    return {"deleted": precedent_id}


# --- ответ родителя ---------------------------------------------------------------------------------------------------
def require_pending(con: sqlite3.Connection, family_id: str, advice_id: str) -> sqlite3.Row:
    """Для формы «Другая мера»: предложение этой семьи и ещё открыто, иначе понятный отказ."""
    expire_pending(con, family_id)
    r = con.execute("SELECT * FROM advice WHERE id=? AND family_id=?", (advice_id, family_id)).fetchone()
    if r is None:
        raise ApiError(404, "not_found", "Предложение не найдено.")
    if r["status"] == "expired":
        raise ApiError(409, "advice_expired", "Срок ответа на предложение истёк.")
    if r["status"] != "pending":
        raise ApiError(409, "advice_already_decided", "На это предложение уже ответили.")
    return r


def _close(con: sqlite3.Connection, adv_id: str, status: str, parent_id: str, channel: str) -> bool:
    now = clock.iso(clock.now())
    return con.execute(
        "UPDATE advice SET status=?, decided_at=?, decided_by_parent_id=?, decided_channel=? WHERE id=? AND status='pending' AND expires_at>?",
        (status, now, parent_id, channel, adv_id, now)).rowcount == 1


def finish_changed(con: sqlite3.Connection, *, family_id: str, parent_id: str, channel: str, advice_id: str, measure_id: str,
                   request_id: str | None) -> None:
    """Родитель создал другую меру через Mini App: предложение -> changed, прецедент changed (в той же транзакции)."""
    if not _close(con, advice_id, "changed", parent_id, channel):
        raise ApiError(409, "advice_already_decided", "На это предложение уже ответили или срок ответа истёк.")
    con.execute("UPDATE advice SET measure_id=? WHERE id=?", (measure_id, advice_id))
    adv = con.execute("SELECT * FROM advice WHERE id=?", (advice_id,)).fetchone()
    _precedent(con, adv, "changed", measure_id)
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="advice.change", object_type="advice",
                object_id=advice_id, request_id=request_id, details={"advice_id": advice_id, "measure_id": measure_id, "channel": channel})
    health.record(con, "advice", "success", reason="changed", family_id=family_id, device_id=adv["device_id"])


def decide(con: sqlite3.Connection, *, settings: Settings, family_id: str, parent_id: str, channel: str, advice_id: str,
           accept: bool, request_id: str | None = None) -> dict:
    with audit.channel(channel):
        return _decide(con, settings=settings, family_id=family_id, parent_id=parent_id, channel=channel,
                       advice_id=advice_id, accept=accept, request_id=request_id)


def _decide(con: sqlite3.Connection, *, settings: Settings, family_id: str, parent_id: str, channel: str, advice_id: str,
            accept: bool, request_id: str | None) -> dict:
    """Ответ «Да» или «Нет». Не бросает ApiError для штатных исходов (иначе откатилось бы ленивое истечение):
    `result`: accepted | rejected | already_decided | expired | not_found | cannot_accept (с `reason`:
    device_gone | principle_inactive | duplicate_measure; предложение остаётся открытым, его можно отклонить)."""
    expire_pending(con, family_id)
    adv = con.execute("SELECT * FROM advice WHERE id=? AND family_id=?", (advice_id, family_id)).fetchone()
    if adv is None:
        return {"result": "not_found"}
    if adv["status"] == "expired":
        return {"result": "expired"}
    if adv["status"] != "pending":
        return {"result": "already_decided"}
    if not accept:
        if not _close(con, advice_id, "rejected", parent_id, channel):
            return {"result": "already_decided"}
        _precedent(con, con.execute("SELECT * FROM advice WHERE id=?", (advice_id,)).fetchone(), "rejected", None)
        audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="advice.reject", object_type="advice",
                    object_id=advice_id, request_id=request_id, details={"advice_id": advice_id, "channel": channel})
        health.record(con, "advice", "success", reason="rejected", family_id=family_id, device_id=adv["device_id"])
        return {"result": "rejected"}
    # «Да»: заново проверяем, что предложение ещё осмысленно
    dev = con.execute("SELECT status FROM device WHERE id=? AND family_id=?", (adv["device_id"], family_id)).fetchone()
    if dev is None or dev["status"] != "active":
        return _cannot(con, family_id, adv, "device_gone")
    if principles.get_active(con, family_id, adv["principle_id"]) is None:
        return _cannot(con, family_id, adv, "principle_inactive")
    params = json.loads(adv["params_json"])
    if any(m["kind"] == adv["kind"] and m["target"] == adv["target"] and m["params"] == params
           for m in measures.list_active(con, family_id, adv["device_id"])):
        return _cannot(con, family_id, adv, "duplicate_measure")
    if not _close(con, advice_id, "accepted", parent_id, channel):
        return {"result": "already_decided"}
    m = measures.create(
        con, family_id=family_id, device_id=adv["device_id"], target_kind=adv["target_kind"], target=adv["target"],
        kind=adv["kind"], params=params, reason=adv["reason"],
        expires_at=clock.now() + timedelta(minutes=adv["duration_minutes"]),   # срок отсчитывается от нажатия
        created_by="parent", created_by_id=parent_id, max_days=settings.measure_max_days,
        principle_id=adv["principle_id"], advice_id=advice_id, request_id=request_id)
    con.execute("UPDATE advice SET measure_id=? WHERE id=?", (m["id"], advice_id))
    _precedent(con, con.execute("SELECT * FROM advice WHERE id=?", (advice_id,)).fetchone(), "accepted", m["id"])
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="advice.accept", object_type="advice",
                object_id=advice_id, request_id=request_id, details={"advice_id": advice_id, "measure_id": m["id"], "channel": channel})
    health.record(con, "advice", "success", reason="accepted", family_id=family_id, device_id=adv["device_id"])
    return {"result": "accepted", "measure": m}


def _cannot(con: sqlite3.Connection, family_id: str, adv: sqlite3.Row, reason: str) -> dict:
    health.record(con, "advice", "failure", reason=f"cannot_accept:{reason}", family_id=family_id, device_id=adv["device_id"])
    return {"result": "cannot_accept", "reason": reason}


def set_parent_reason(con: sqlite3.Connection, *, family_id: str, parent_id: str, advice_id: str, text: str) -> bool:
    """Необязательная фраза «почему» после ответа: в предложение и в прецедент. Только тому, кто ответил, и только один раз."""
    t = " ".join((text or "").split())[:lim.PARENT_REASON_MAX]
    if not t:
        return False
    n = con.execute("UPDATE advice SET parent_reason=? WHERE id=? AND family_id=? AND decided_by_parent_id=? AND parent_reason IS NULL "
                    "AND status IN ('accepted','rejected','changed')", (t, advice_id, family_id, parent_id)).rowcount
    if n:
        con.execute("UPDATE precedent SET parent_reason=? WHERE advice_id=? AND family_id=?", (t, advice_id, family_id))
    return bool(n)
