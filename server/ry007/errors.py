"""Формат ошибок `{"error", "detail", "request_id"}` и сквозной X-Request-Id."""
from __future__ import annotations

import re
import sqlite3
import uuid

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

_REQUEST_ID_RE = re.compile(r"^[A-Za-z0-9._\-]{1,64}$")
_DEFAULT = {400: "bad_request", 401: "auth_required", 403: "forbidden", 404: "not_found", 405: "method_not_allowed",
            409: "conflict", 413: "payload_too_large", 422: "validation_error", 429: "rate_limited",
            503: "temporarily_unavailable"}


class ApiError(Exception):
    def __init__(self, status: int, error: str, detail: str = "", headers: dict[str, str] | None = None) -> None:
        super().__init__(f"{status} {error}: {detail}")
        self.status, self.error, self.detail, self.headers = status, error, detail, headers or {}


def request_id_of(request: Request) -> str:
    rid = getattr(request.state, "request_id", None)
    if not rid:
        incoming = request.headers.get("X-Request-Id", "")
        rid = incoming if _REQUEST_ID_RE.match(incoming) else str(uuid.uuid4())
        request.state.request_id = rid
    return rid


def error_response(request: Request, status: int, error: str, detail: str,
                   headers: dict[str, str] | None = None, extra: dict | None = None) -> JSONResponse:
    rid = request_id_of(request)
    body = {"error": error, "detail": detail, "request_id": rid, **(extra or {})}
    return JSONResponse(body, status_code=status, headers={"X-Request-Id": rid, **(headers or {})})


def install(app: FastAPI) -> None:
    @app.middleware("http")
    async def _request_id(request: Request, call_next):  # noqa: ANN001
        rid = request_id_of(request)
        response = await call_next(request)
        response.headers.setdefault("X-Request-Id", rid)
        return response

    @app.exception_handler(ApiError)
    async def _api(request: Request, exc: ApiError):  # noqa: ANN202
        return error_response(request, exc.status, exc.error, exc.detail, exc.headers)

    @app.exception_handler(StarletteHTTPException)
    async def _http(request: Request, exc: StarletteHTTPException):  # noqa: ANN202
        detail = exc.detail if isinstance(exc.detail, str) else "Ошибка запроса"
        return error_response(request, exc.status_code, _DEFAULT.get(exc.status_code, "error"), detail)

    @app.exception_handler(RequestValidationError)
    async def _validation(request: Request, exc: RequestValidationError):  # noqa: ANN202
        # Только место и тип ошибки; значения (они могут быть недоверенным текстом) в ответ не возвращаем.
        problems = [{"loc": [str(p) for p in e.get("loc", ())], "type": e.get("type", "")} for e in exc.errors()]
        return error_response(request, 422, "validation_error", "Запрос не прошёл проверку.", extra={"problems": problems[:20]})

    @app.exception_handler(sqlite3.OperationalError)
    async def _db(request: Request, exc: sqlite3.OperationalError):  # noqa: ANN202
        return error_response(request, 503, "temporarily_unavailable", "Временная ошибка хранилища. Повторите запрос.",
                              {"Retry-After": "1"})
