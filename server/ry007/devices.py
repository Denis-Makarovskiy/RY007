"""Устройства: одноразовый код привязки (родитель) -> токен устройства (телефон). В БД только хеши."""
from __future__ import annotations

import secrets
import sqlite3
import uuid
from datetime import timedelta

from . import audit, clock, health, vpn
from .errors import ApiError
from .tokens import hash_token, new_token

# Без похожих знаков (0/O, 1/I).
_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
CODE_LEN = 10
# RY007-ASSUMPTION: повтор enroll тем же Idempotency-Key выдаёт новый токен только пока устройство ни разу не обращалось
# к серверу и прошло не больше 10 минут (потерянный ответ), иначе 409.
REISSUE_WINDOW = timedelta(minutes=10)


def normalize_code(raw: str) -> str:
    return "".join(ch for ch in raw.upper() if ch.isalnum())


def _new_code() -> str:
    return "".join(secrets.choice(_ALPHABET) for _ in range(CODE_LEN))


def format_code(code: str) -> str:
    return f"{code[:5]}-{code[5:]}"


def issue_code(con: sqlite3.Connection, *, family_id: str, teen_id: str, parent_id: str, ttl_seconds: int,
               request_id: str | None = None, replaces: str | None = None) -> dict:
    if con.execute("SELECT 1 FROM teen WHERE id=? AND family_id=?", (teen_id, family_id)).fetchone() is None:
        raise ApiError(404, "not_found", "Подросток не найден.")
    now = clock.now()
    if replaces:   # повтор запроса: прежний неиспользованный код гасим
        con.execute("UPDATE enroll_code SET expires_at=? WHERE id=? AND used_at IS NULL", (clock.iso(now), replaces))
    code = _new_code()
    code_id = str(uuid.uuid4())
    expires = clock.iso(now + timedelta(seconds=ttl_seconds))
    con.execute(
        "INSERT INTO enroll_code(id, family_id, teen_id, code_hash, created_by, created_at, expires_at) VALUES(?,?,?,?,?,?,?)",
        (code_id, family_id, teen_id, hash_token(code), parent_id, clock.iso(now), expires))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="device.enroll_code_issued",
                object_type="enroll_code", object_id=code_id, request_id=request_id,
                details={"teen_id": teen_id, "expires_at": expires})
    return {"code_id": code_id, "code": format_code(code), "expires_at": expires}


def reissue_code(con: sqlite3.Connection, stored: dict, *, parent_id: str, family_id: str, ttl_seconds: int,
                 request_id: str | None) -> tuple[int, dict]:
    row = con.execute("SELECT teen_id FROM enroll_code WHERE id=? AND family_id=?", (stored["code_id"], family_id)).fetchone()
    if row is None:
        raise ApiError(404, "not_found", "Код не найден.")
    return 201, issue_code(con, family_id=family_id, teen_id=row["teen_id"], parent_id=parent_id, ttl_seconds=ttl_seconds,
                           request_id=request_id, replaces=stored["code_id"])


def enroll(con: sqlite3.Connection, *, code: str, label: str, agent_version: str, request_id: str | None = None,
           terms_version: int | None = None, terms_phone_accepted_at: str | None = None) -> tuple[int, dict]:
    """Меняет код на токен устройства. Ошибка — ApiError с `reason` для журнала работы (в `.error`)."""
    row = con.execute("SELECT * FROM enroll_code WHERE code_hash=?", (hash_token(normalize_code(code)),)).fetchone()
    if row is None:
        raise ApiError(400, "enroll_code_invalid", "Код не подходит.")
    if row["used_at"] is not None:
        raise ApiError(400, "enroll_code_invalid", "Код не подходит.")
    now = clock.now()
    if clock.iso(now) >= row["expires_at"]:
        raise ApiError(410, "enroll_code_expired", "Срок кода истёк. Попросите родителя выдать новый.")
    token = new_token("ry7d_")
    device_id = str(uuid.uuid4())
    con.execute(
        "INSERT INTO device(id, family_id, teen_id, label, token_hash, status, agent_version, enrolled_at) VALUES(?,?,?,?,?,?,?,?)",
        (device_id, row["family_id"], row["teen_id"], label or "Телефон", hash_token(token), "active", agent_version or None,
         clock.iso(now)))
    con.execute("UPDATE enroll_code SET used_at=?, device_id=? WHERE id=? AND used_at IS NULL", (clock.iso(now), device_id, row["id"]))
    if terms_version is not None:   # согласие подростка: время принятия — серверное, время телефона только для справки
        con.execute("UPDATE device SET terms_version=?, terms_accepted_at=?, terms_phone_accepted_at=? WHERE id=?",
                    (terms_version, clock.iso(now), terms_phone_accepted_at, device_id))
        audit.write(con, family_id=row["family_id"], actor_type="device", actor_id=device_id, action="device.terms_accepted",
                    object_type="device", object_id=device_id, request_id=request_id,
                    details={"terms_version": terms_version, "phone_accepted_at": terms_phone_accepted_at})
    health.record(con, "consent", "success" if terms_version is not None else "failure",
                  reason=f"v{terms_version}" if terms_version is not None else "not_reported",
                  family_id=row["family_id"], device_id=device_id)
    audit.write(con, family_id=row["family_id"], actor_type="device", actor_id=device_id, action="device.enroll",
                object_type="device", object_id=device_id, request_id=request_id,
                details={"teen_id": row["teen_id"], "code_id": row["id"]})
    health.record(con, "enroll", "success", family_id=row["family_id"], device_id=device_id)
    return 201, {"device_id": device_id, "family_id": row["family_id"], "teen_id": row["teen_id"], "device_token": token}


def reissue_token(con: sqlite3.Connection, stored: dict, request_id: str | None) -> tuple[int, dict]:
    dev = con.execute("SELECT * FROM device WHERE id=?", (stored["device_id"],)).fetchone()
    fresh = dev is not None and dev["status"] == "active" and dev["last_seen_at"] is None and \
        clock.now() - clock.parse_iso(dev["enrolled_at"]) <= REISSUE_WINDOW
    if not fresh:
        raise ApiError(409, "enroll_replay_refused", "Повтор привязки больше недоступен. Попросите родителя выдать новый код.")
    token = new_token("ry7d_")
    con.execute("UPDATE device SET token_hash=? WHERE id=?", (hash_token(token), dev["id"]))
    audit.write(con, family_id=dev["family_id"], actor_type="device", actor_id=dev["id"], action="device.enroll_replay",
                object_type="device", object_id=dev["id"], request_id=request_id, details={})
    return 201, {"device_id": dev["id"], "family_id": dev["family_id"], "teen_id": dev["teen_id"], "device_token": token}


def revoke(con: sqlite3.Connection, *, family_id: str, device_id: str, parent_id: str, reason: str,
           request_id: str | None = None) -> dict:
    dev = con.execute("SELECT status FROM device WHERE id=? AND family_id=?", (device_id, family_id)).fetchone()
    if dev is None:
        raise ApiError(404, "not_found", "Устройство не найдено.")
    if dev["status"] == "revoked":
        raise ApiError(409, "conflict", "Устройство уже отозвано.")
    now = clock.iso(clock.now())
    con.execute("UPDATE device SET status='revoked', revoked_at=?, revoked_by=? WHERE id=?", (now, parent_id, device_id))
    audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="device.revoke",
                object_type="device", object_id=device_id, reason=reason or None, request_id=request_id, details={})
    # VPN-клиент устройства гасим в нашей базе в той же транзакции. С сервера VPN его уберёт оператор при ближайшей
    # синхронизации (`vpn_admin`, см. docs/deploy.md); сюда никаких обращений к серверу VPN нет.
    vpn_revoked = vpn.revoke_client(con, device_id)
    if vpn_revoked:
        audit.write(con, family_id=family_id, actor_type="parent", actor_id=parent_id, action="vpn_client.revoke",
                    object_type="device", object_id=device_id, reason="устройство отвязано", request_id=request_id, details={})
    return {"device_id": device_id, "status": "revoked", "revoked_at": now, "vpn_client_revoked": vpn_revoked}


def list_devices(con: sqlite3.Connection, family_id: str) -> list[dict]:
    rows = con.execute("SELECT id, teen_id, label, status, agent_version, enrolled_at, last_seen_at, revoked_at, "
                       "terms_version, terms_accepted_at FROM device WHERE family_id=? ORDER BY enrolled_at, id",
                       (family_id,)).fetchall()
    return [dict(r) for r in rows]


def terms_text(terms_version: int | None, terms_accepted_at: str | None, tz) -> str:  # noqa: ANN001
    """«Условия приняты: версия X, <время>» или «неизвестно» (для бота и текстов). tz — ZoneInfo семьи."""
    if terms_version is None or not terms_accepted_at:
        return "Условия приняты: неизвестно"
    local = clock.parse_iso(terms_accepted_at).astimezone(tz).strftime("%d.%m.%Y %H:%M")
    return f"Условия приняты: версия {terms_version}, {local}"
