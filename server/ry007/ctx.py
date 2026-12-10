"""Контекст приложения: настройки, база, ключ подписи, лимитер. Лежит в `app.state.ctx`."""
from __future__ import annotations

import threading
import time
from collections import defaultdict, deque
from dataclasses import dataclass, field

from fastapi import Request

from .config import Settings
from .db import Database
from .signing import Signer


class RateLimiter:
    """Скользящее окно в памяти процесса: не больше `limit` обращений за 60 секунд на ключ."""

    def __init__(self, limit: int) -> None:
        self.limit = limit
        self._hits: dict[str, deque[float]] = defaultdict(deque)
        self._lock = threading.Lock()

    def allow(self, key: str) -> bool:
        now = time.monotonic()
        with self._lock:
            hits = self._hits[key]
            while hits and now - hits[0] > 60:
                hits.popleft()
            if len(hits) >= self.limit:
                return False
            hits.append(now)
            return True

    def reset(self) -> None:
        with self._lock:
            self._hits.clear()


@dataclass
class Ctx:
    settings: Settings
    db: Database
    signer: Signer | None
    next_signer: Signer | None = None   # ключ-преемник (ADR-009): объявляется в политике, подписывать им нельзя
    enroll_limiter: RateLimiter = field(init=False)
    mcp_limiter: RateLimiter = field(init=False)
    ui_limiter: RateLimiter = field(init=False)

    def __post_init__(self) -> None:
        self.enroll_limiter = RateLimiter(self.settings.enroll_attempts_per_minute)
        self.mcp_limiter = RateLimiter(self.settings.mcp_failed_auth_per_minute)   # считает только неверные токены
        self.ui_limiter = RateLimiter(self.settings.ui_events_per_minute)    # пакетов событий интерфейса на родителя


def get_ctx(request: Request) -> Ctx:
    return request.app.state.ctx
