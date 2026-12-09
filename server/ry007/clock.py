"""Серверное время. Всё, что зависит от «сейчас», берёт его только из `clock.now()` (вызов как `clock.now()`,
а не `from .clock import now`), чтобы тесты могли подменить время через `frozen()`. Часам телефона не доверяем."""
from __future__ import annotations

import threading
from contextlib import contextmanager
from datetime import UTC, datetime
from typing import Iterator

_lock = threading.Lock()
_frozen: datetime | None = None


def _to_utc_seconds(dt: datetime) -> datetime:
    if dt.tzinfo is None:
        raise ValueError("нужно время с часовым поясом (aware datetime)")
    return dt.astimezone(UTC).replace(microsecond=0)


def now() -> datetime:
    """Текущее серверное время: aware UTC, точность до секунд."""
    frozen_value = _frozen
    if frozen_value is not None:
        return frozen_value
    return datetime.now(UTC).replace(microsecond=0)


@contextmanager
def frozen(dt: datetime | str) -> Iterator[datetime]:
    """Подменяет `now()` на время `dt` (aware datetime или ISO-строка с зоной). Вложение допустимо."""
    global _frozen
    value = parse_iso(dt) if isinstance(dt, str) else _to_utc_seconds(dt)
    with _lock:
        previous = _frozen
        _frozen = value
    try:
        yield value
    finally:
        with _lock:
            _frozen = previous


def iso(dt: datetime) -> str:
    """`YYYY-MM-DDTHH:MM:SSZ` (UTC, секунды). Строки такого вида сравнимы лексикографически."""
    return _to_utc_seconds(dt).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_iso(value: str) -> datetime:
    """Разбор ISO 8601 с `Z` или смещением в aware UTC."""
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    return _to_utc_seconds(datetime.fromisoformat(text))
