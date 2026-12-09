"""Семья, родитель, подросток. Создание — только dev-эндпоинтом или фикстурой тестов (Telegram-бот будет позже)."""
from __future__ import annotations

import sqlite3
import uuid
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from . import audit, clock
from .errors import ApiError


def create_family(con: sqlite3.Connection, *, name: str, timezone: str, parent_telegram_user_id: int,
                  parent_display_name: str, teen_display_name: str, actor_type: str = "dev",
                  request_id: str | None = None) -> dict:
    try:
        ZoneInfo(timezone)
    except (ZoneInfoNotFoundError, ValueError, OSError):
        raise ApiError(422, "validation_error", "Неизвестный часовой пояс.") from None
    if con.execute("SELECT 1 FROM parent WHERE telegram_user_id=?", (parent_telegram_user_id,)).fetchone():
        raise ApiError(409, "conflict", "Этот Telegram-аккаунт уже привязан к семье.")
    now = clock.iso(clock.now())
    family_id, parent_id, teen_id = (str(uuid.uuid4()) for _ in range(3))
    con.execute("INSERT INTO family(id, name, timezone, created_at) VALUES(?,?,?,?)", (family_id, name, timezone, now))
    con.execute("INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES(?,?,?,?,?)",
                (parent_id, family_id, parent_telegram_user_id, parent_display_name, now))
    con.execute("INSERT INTO teen(id, family_id, display_name, created_at) VALUES(?,?,?,?)",
                (teen_id, family_id, teen_display_name, now))
    audit.write(con, family_id=family_id, actor_type=actor_type, actor_id=None, action="family.create",
                object_type="family", object_id=family_id, request_id=request_id,
                details={"parent_id": parent_id, "teen_id": teen_id})
    return {"family_id": family_id, "parent_id": parent_id, "teen_id": teen_id}


def set_show_reasons(con: sqlite3.Connection, *, family_id: str, parent_id: str, value: bool,
                     request_id: str | None = None) -> dict:
    con.execute("UPDATE family SET show_reasons_to_teen=? WHERE id=?", (1 if value else 0, family_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.show_reasons_set",
                object_type="family", object_id=family_id, request_id=request_id,
                details={"show_reasons_to_teen": value})
    return {"show_reasons_to_teen": value}


def overview(con: sqlite3.Connection, family_id: str, parent_id: str) -> dict:
    fam = con.execute("SELECT id, name, timezone, show_reasons_to_teen FROM family WHERE id=?", (family_id,)).fetchone()
    teens = con.execute("SELECT id, display_name FROM teen WHERE family_id=? ORDER BY created_at, id", (family_id,)).fetchall()
    return {
        "parent_id": parent_id,
        "family": {"id": fam["id"], "name": fam["name"], "timezone": fam["timezone"],
                   "show_reasons_to_teen": bool(fam["show_reasons_to_teen"])},
        "teens": [{"id": t["id"], "display_name": t["display_name"]} for t in teens],
    }
