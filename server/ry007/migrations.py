"""Раннер миграций: файлы `migrations/NNNN_slug.sql` по возрастанию номера, каждый один раз, в своей транзакции.
Ведётся `schema_migrations(version, name, applied_at, checksum)`. Применённая миграция изменена — RuntimeError."""
from __future__ import annotations

import hashlib
import re
import sqlite3
from pathlib import Path

from . import clock

MIGRATIONS_DIR = Path(__file__).resolve().parent / "migrations"
NO_FK_DIRECTIVE = "-- ry007:foreign_keys=off"   # первая строка миграции: выполнить с выключенными внешними ключами (с проверкой в конце)
_NAME = re.compile(r"^(\d{4})_([a-z0-9_]+)\.sql$")


def _statements(script: str) -> list[str]:
    """Делит SQL на операторы (триггеры с `;` внутри BEGIN..END учитываются)."""
    result: list[str] = []
    buf = ""
    for line in script.splitlines(keepends=True):
        buf += line
        if sqlite3.complete_statement(buf):
            if buf.strip():
                result.append(buf.strip())
            buf = ""
    if buf.strip():
        raise RuntimeError(f"миграция заканчивается незавершённым оператором: {buf.strip()[:80]!r}")
    return result


def discover(directory: Path | None = None) -> list[tuple[int, str, str, bytes]]:
    found: list[tuple[int, str, str, bytes]] = []
    for path in sorted((directory or MIGRATIONS_DIR).glob("*.sql")):
        match = _NAME.match(path.name)
        if not match:
            raise RuntimeError(f"имя миграции не подходит под NNNN_slug.sql: {path.name}")
        found.append((int(match.group(1)), match.group(2), path.name, path.read_bytes()))
    versions = [item[0] for item in found]
    if len(versions) != len(set(versions)):
        raise RuntimeError("в каталоге миграций повторяется номер версии")
    return sorted(found)


def run(con: sqlite3.Connection, directory: Path | None = None) -> list[int]:
    """Применяет неприменённые миграции, возвращает номера применённых сейчас. Идемпотентна."""
    applied_now: list[int] = []
    prev = con.isolation_level
    try:
        con.commit()
        con.isolation_level = None  # ручное управление транзакциями
        con.execute("PRAGMA foreign_keys = ON")
        con.execute(
            "CREATE TABLE IF NOT EXISTS schema_migrations("
            "version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL, checksum TEXT NOT NULL)"
        )
        for version, slug, filename, data in discover(directory):
            checksum = hashlib.sha256(data).hexdigest()
            fk_off = False
            con.execute("BEGIN IMMEDIATE")  # два процесса не применят миграцию дважды
            try:
                row = con.execute("SELECT checksum FROM schema_migrations WHERE version=?", (version,)).fetchone()
                if row is not None:
                    con.execute("ROLLBACK")
                    if row[0] != checksum:
                        raise RuntimeError(f"миграция {filename} изменена после применения")
                    continue
                text = data.decode("utf-8")
                if text.startswith(NO_FK_DIRECTIVE):
                    # Пересоздание таблицы, на которую ссылаются другие (12 шагов из документации SQLite): внешние ключи на время
                    # миграции выключаются (внутри транзакции PRAGMA не действует, поэтому переключаем до неё), а целостность
                    # проверяется до COMMIT: нарушение откатывает миграцию целиком.
                    con.execute("ROLLBACK")
                    con.execute("PRAGMA foreign_keys = OFF")
                    fk_off = True
                    con.execute("BEGIN IMMEDIATE")
                    if con.execute("SELECT 1 FROM schema_migrations WHERE version=?", (version,)).fetchone() is not None:
                        con.execute("ROLLBACK")
                        continue
                for statement in _statements(text):
                    con.execute(statement)
                if fk_off and con.execute("PRAGMA foreign_key_check").fetchall():
                    raise RuntimeError(f"миграция {filename}: нарушены внешние ключи, откат")
                con.execute(
                    "INSERT INTO schema_migrations(version, name, applied_at, checksum) VALUES(?,?,?,?)",
                    (version, slug, clock.iso(clock.now()), checksum),
                )
                con.execute("COMMIT")
                applied_now.append(version)
            except Exception:
                if con.in_transaction:
                    con.execute("ROLLBACK")
                raise
            finally:
                if fk_off:
                    con.execute("PRAGMA foreign_keys = ON")
        return applied_now
    finally:
        con.isolation_level = prev
