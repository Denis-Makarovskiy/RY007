"""Код доступа к приложению RY007 на телефоне подростка (ADR-012).

Код (4-8 цифр) родитель задаёт в Mini App. На сервере и в журналах его нет: хранится только солёный PBKDF2-HMAC-SHA256
(алгоритм, число итераций, соль, хеш). Параметры идут в подписанный envelope политики, раздел `device.access_code`; телефон
проверяет введённый код сам. RY007-ASSUMPTION: это защита от случайного и любопытного подбора, а не криптографическая стена:
хеш лежит на телефоне, и 4-8 цифр можно перебрать офлайн; сильнее защита не нужна, потому что приложение не меняет меры."""
from __future__ import annotations

import hashlib
import hmac
import re
import secrets
import sqlite3

from . import audit, clock, health
from .errors import ApiError
from .signing import b64u_decode, b64u_encode

ALG = "pbkdf2-sha256"
ITERATIONS = 150_000   # не меньше 100000; на телефоне проверка занимает доли секунды
SALT_BYTES = 16
CODE_RE = re.compile(r"^[0-9]{4,8}$")


def valid_code(code: str) -> bool:
    return bool(CODE_RE.match(code or ""))


def derive(code: str, salt: bytes, iterations: int = ITERATIONS) -> bytes:
    return hashlib.pbkdf2_hmac("sha256", code.encode("ascii"), salt, iterations)


def make_record(code: str) -> dict:
    salt = secrets.token_bytes(SALT_BYTES)
    return {"alg": ALG, "iter": ITERATIONS, "salt": b64u_encode(salt), "hash": b64u_encode(derive(code, salt))}


def verify_record(code: str, rec: dict) -> bool:
    """Для тестов и проверки согласованности с агентом."""
    return hmac.compare_digest(derive(code, b64u_decode(rec["salt"]), int(rec["iter"])), b64u_decode(rec["hash"]))


def idem_fingerprint(code: str, parent_id: str, key: str) -> str:
    """Отпечаток кода для тела запроса в журнале ключей идемпотентности (чтобы там не лежал ни код, ни его обычный хеш)."""
    return b64u_encode(hashlib.pbkdf2_hmac("sha256", code.encode("ascii"), f"ry007-idem:{parent_id}:{key}".encode(), 20_000))


def get(con: sqlite3.Connection, family_id: str) -> dict | None:
    r = con.execute("SELECT alg, iterations, salt, hash, updated_at FROM family_access_code WHERE family_id=?", (family_id,)).fetchone()
    return None if r is None else {"alg": r["alg"], "iter": r["iterations"], "salt": r["salt"], "hash": r["hash"],
                                   "updated_at": r["updated_at"]}


def section(con: sqlite3.Connection, family_id: str) -> dict | None:
    """Значение для `device.access_code` или None (кода нет)."""
    r = get(con, family_id)
    return None if r is None else {k: r[k] for k in ("alg", "iter", "salt", "hash")}


def ref_of(salt: str) -> str:
    """Короткая метка кода (начало соли, не секрет): телефон сообщает её в device_state, чтобы мы видели, какой именно код применён."""
    return salt[:8]


def status(con: sqlite3.Connection, family_id: str) -> dict:
    r = get(con, family_id)
    return {"set": r is not None, "updated_at": r["updated_at"] if r else None}


def set_code(con: sqlite3.Connection, *, family_id: str, parent_id: str, code: str, request_id: str | None) -> dict:
    if not valid_code(code):
        raise ApiError(422, "validation_error", "Код доступа: от 4 до 8 цифр.")
    rec = make_record(code)
    now = clock.iso(clock.now())
    had = get(con, family_id) is not None
    con.execute("INSERT INTO family_access_code(family_id, alg, iterations, salt, hash, updated_at, updated_by) VALUES(?,?,?,?,?,?,?) "
                "ON CONFLICT(family_id) DO UPDATE SET alg=excluded.alg, iterations=excluded.iterations, salt=excluded.salt, "
                "hash=excluded.hash, updated_at=excluded.updated_at, updated_by=excluded.updated_by",
                (family_id, rec["alg"], rec["iter"], rec["salt"], rec["hash"], now, parent_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id,
                action="family.access_code_changed" if had else "family.access_code_set", object_type="family",
                object_id=family_id, request_id=request_id, details={"iterations": rec["iter"]})   # самого кода и хеша в журнале нет
    health.record(con, "access_code", "success", reason="changed" if had else "set", family_id=family_id)
    return {"set": True, "updated_at": now}


def remove_code(con: sqlite3.Connection, *, family_id: str, parent_id: str, request_id: str | None) -> dict:
    gone = con.execute("DELETE FROM family_access_code WHERE family_id=?", (family_id,)).rowcount
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="family.access_code_removed",
                object_type="family", object_id=family_id, request_id=request_id, details={"was_set": bool(gone)})
    health.record(con, "access_code", "success", reason="removed", family_id=family_id)
    return {"set": False, "updated_at": None}
