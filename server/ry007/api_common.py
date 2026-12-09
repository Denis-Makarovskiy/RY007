from __future__ import annotations

from typing import Any, Callable

from fastapi import Request
from fastapi.responses import JSONResponse

from . import idempotency
from .ctx import Ctx
from .errors import request_id_of


def run_idempotent(ctx: Ctx, request: Request, *, scope: str, key_header: str | None, body: Any,
                   handler: Callable[..., tuple[int, Any]], redact: Callable | None = None,
                   reissue: Callable | None = None) -> JSONResponse:
    """Общая обвязка изменяющего запроса: ключ -> транзакция -> идемпотентное выполнение. `handler(con, request_id)`."""
    key = idempotency.require_key(key_header)
    rid = request_id_of(request)
    endpoint = f"{request.method} {request.url.path}"
    with ctx.db.transaction() as con:
        result = idempotency.execute(
            con, scope=scope, key=key, body=body, endpoint=endpoint, handler=lambda: handler(con, rid),
            redact=redact, reissue=(lambda stored: reissue(con, stored, rid)) if reissue else None)
    return JSONResponse(result.body, status_code=result.status_code,
                        headers={"Idempotent-Replayed": "true"} if result.replayed else {})
