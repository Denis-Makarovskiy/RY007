"""Идемпотентность изменяющих запросов (заголовок Idempotency-Key, UUID).

    key = idempotency.require_key(header)
    with ctx.db.transaction() as con:
        result = idempotency.execute(con, scope="parent:<id>", key=key, endpoint="POST /path", body=payload,
                                     handler=lambda: (201, {...}))

Повтор того же ключа с тем же телом возвращает сохранённый ответ и статус, `handler` не вызывается. Тот же ключ с другим
телом или на другом эндпоинте — 409 `idempotency_key_reused`. Выполнение и запись ключа идут в одной транзакции.
Ошибки `handler` не сохраняются (транзакция откатывается, ключ свободен).

Режим «ответ с секретом» (`redact` + `reissue`): в БД пишется не ответ, а `redact(ответ)`; повтор ключа секрет не
воспроизводит, а вызывает `reissue(сохранённое)`, который выпускает новый секрет взамен прежнего."""
from __future__ import annotations

import hashlib
import json
import sqlite3
import uuid
from dataclasses import dataclass
from datetime import timedelta
from typing import Any, Callable

from . import clock
from .errors import ApiError

RETENTION = timedelta(days=7)


@dataclass(frozen=True)
class IdempotentResult:
    status_code: int
    body: Any
    replayed: bool


def require_key(value: str | None) -> str:
    if not value or not value.strip():
        raise ApiError(400, "bad_request", "Нужен заголовок Idempotency-Key.")
    try:
        return str(uuid.UUID(value.strip()))
    except ValueError:
        raise ApiError(422, "validation_error", "Idempotency-Key должен быть UUID.") from None


def canonical_json(value: Any) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, default=str)


def request_hash(body: Any, endpoint: str = "") -> str:
    return hashlib.sha256(canonical_json({"endpoint": endpoint, "body": body}).encode("utf-8")).hexdigest()


def execute(
    con: sqlite3.Connection,
    *,
    scope: str,
    key: str,
    body: Any,
    handler: Callable[[], tuple[int, Any]],
    endpoint: str = "",
    redact: Callable[[Any], Any] | None = None,
    reissue: Callable[[Any], tuple[int, Any]] | None = None,
) -> IdempotentResult:
    if (redact is None) != (reissue is None):
        raise ValueError("redact и reissue задаются только вместе")
    digest = request_hash(body, endpoint)
    row = con.execute("SELECT request_hash, response_json, status_code FROM idempotency_keys WHERE scope=? AND key=?",
                      (scope, key)).fetchone()
    if row is not None:
        if row[0] != digest:
            raise ApiError(409, "idempotency_key_reused", "Этот Idempotency-Key уже использован с другим запросом.")
        if reissue is not None and redact is not None:
            status_code, response = reissue(json.loads(row[1]))
            con.execute("UPDATE idempotency_keys SET response_json=?, status_code=? WHERE scope=? AND key=?",
                        (canonical_json(redact(response)), status_code, scope, key))
            return IdempotentResult(status_code, json.loads(canonical_json(response)), True)
        return IdempotentResult(int(row[2]), json.loads(row[1]), True)
    status_code, response = handler()
    stored = redact(response) if redact is not None else response
    con.execute(
        "INSERT INTO idempotency_keys(scope, key, request_hash, response_json, status_code, created_at) VALUES(?,?,?,?,?,?)",
        (scope, key, digest, canonical_json(stored), status_code, clock.iso(clock.now())),
    )
    return IdempotentResult(status_code, json.loads(canonical_json(response)), False)


def cleanup(con: sqlite3.Connection) -> int:
    """Удаляет ключи старше 7 суток. Возвращает число удалённых."""
    return con.execute("DELETE FROM idempotency_keys WHERE created_at < ?", (clock.iso(clock.now() - RETENTION),)).rowcount
