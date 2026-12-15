"""Принципы семьи (ADR-016 п.2): родитель пишет их обычным текстом. Удаления нет, только active=0.
Текст принципа пишет родитель, поэтому он попадает в аудит."""
from __future__ import annotations

import sqlite3
import uuid

from . import audit, clock
from .advice_limits import MAX_ACTIVE_PRINCIPLES, PRINCIPLE_TEXT_MAX
from .errors import ApiError


def _view(r: sqlite3.Row) -> dict:
    return {"id": r["id"], "text": r["text"], "active": bool(r["active"]), "created_at": r["created_at"],
            "updated_at": r["updated_at"]}


def _clean(text: str | None) -> str:
    t = " ".join((text or "").split()) if text is not None else ""
    if not t or len(t) > PRINCIPLE_TEXT_MAX:
        raise ApiError(422, "validation_error", f"text: от 1 до {PRINCIPLE_TEXT_MAX} знаков.")
    return t


def list_(con: sqlite3.Connection, family_id: str, include_inactive: bool = False) -> list[dict]:
    sql = "SELECT * FROM principle WHERE family_id=?" + ("" if include_inactive else " AND active=1")
    return [_view(r) for r in con.execute(sql + " ORDER BY created_at, id", (family_id,))]


def get_active(con: sqlite3.Connection, family_id: str, principle_id: str) -> sqlite3.Row | None:
    return con.execute("SELECT * FROM principle WHERE id=? AND family_id=? AND active=1", (principle_id, family_id)).fetchone()


def _active_count(con: sqlite3.Connection, family_id: str) -> int:
    return con.execute("SELECT COUNT(*) FROM principle WHERE family_id=? AND active=1", (family_id,)).fetchone()[0]


def add(con: sqlite3.Connection, *, family_id: str, parent_id: str, text: str, request_id: str | None) -> dict:
    t = _clean(text)
    if _active_count(con, family_id) >= MAX_ACTIVE_PRINCIPLES:
        raise ApiError(409, "limit_reached", f"Уже {MAX_ACTIVE_PRINCIPLES} действующих принципов. Выключите ненужный.")
    pid = str(uuid.uuid4())
    con.execute("INSERT INTO principle(id, family_id, text, active, created_by_parent_id, created_at) VALUES(?,?,?,1,?,?)",
                (pid, family_id, t, parent_id, clock.iso(clock.now())))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="principle.add",
                object_type="principle", object_id=pid, request_id=request_id, details={"text": t})
    return _view(con.execute("SELECT * FROM principle WHERE id=?", (pid,)).fetchone())


def update(con: sqlite3.Connection, *, family_id: str, parent_id: str, principle_id: str, text: str | None,
           active: bool | None, request_id: str | None) -> dict:
    row = con.execute("SELECT * FROM principle WHERE id=? AND family_id=?", (principle_id, family_id)).fetchone()
    if row is None:
        raise ApiError(404, "not_found", "Принцип не найден.")
    if text is None and active is None:
        raise ApiError(422, "validation_error", "Нечего менять: укажите text или active.")
    new_text = _clean(text) if text is not None else row["text"]
    new_active = int(active) if active is not None else row["active"]
    if new_active and not row["active"] and _active_count(con, family_id) >= MAX_ACTIVE_PRINCIPLES:
        raise ApiError(409, "limit_reached", f"Уже {MAX_ACTIVE_PRINCIPLES} действующих принципов. Выключите ненужный.")
    con.execute("UPDATE principle SET text=?, active=?, updated_by_parent_id=?, updated_at=? WHERE id=?",
                (new_text, new_active, parent_id, clock.iso(clock.now()), principle_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="principle.update",
                object_type="principle", object_id=principle_id, request_id=request_id,
                details={"text": new_text if text is not None else None, "active": bool(new_active)})
    return _view(con.execute("SELECT * FROM principle WHERE id=?", (principle_id,)).fetchone())
