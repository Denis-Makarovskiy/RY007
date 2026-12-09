"""Журнал аудита (audit_log, только INSERT; UPDATE и DELETE запрещены триггерами). Пишется в той же транзакции,
что и изменение: кто, что, почему, по какому принципу."""
from __future__ import annotations

import json
import sqlite3
import uuid
from contextlib import contextmanager
from contextvars import ContextVar
from typing import Any, Iterator

from . import clock

ACTOR_TYPES = ("parent", "ai", "system", "device", "dev")
CHANNELS = ("http", "bot", "mcp")
_channel: ContextVar[str | None] = ContextVar("audit_channel", default=None)


@contextmanager
def channel(name: str | None) -> Iterator[None]:
    """Помечает аудит внутри блока входом, через который пришло действие родителя: http, bot или mcp."""
    if name is not None and name not in CHANNELS:
        raise ValueError(f"неизвестный канал: {name}")
    token = _channel.set(name)
    try:
        yield
    finally:
        _channel.reset(token)


def write(
    con: sqlite3.Connection,
    *,
    family_id: str | None,
    actor_type: str,
    actor_id: str | None,
    action: str,
    object_type: str | None = None,
    object_id: str | None = None,
    reason: str | None = None,
    principle_ref: str | None = None,
    request_id: str | None = None,
    details: dict[str, Any] | None = None,
) -> str:
    """Добавляет строку аудита, возвращает её id. Коммит делает вызывающий."""
    if actor_type not in ACTOR_TYPES:
        raise ValueError(f"неизвестный actor_type: {actor_type}")
    audit_id = str(uuid.uuid4())
    con.execute(
        "INSERT INTO audit_log(id, family_id, actor_type, actor_id, action, object_type, object_id, reason, "
        "principle_ref, request_id, details_json, created_at, channel) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (audit_id, family_id, actor_type, actor_id, action, object_type, object_id, reason, principle_ref, request_id,
         json.dumps(details or {}, ensure_ascii=False, sort_keys=True), clock.iso(clock.now()), _channel.get()),
    )
    return audit_id
