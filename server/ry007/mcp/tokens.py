"""Токены доступа родителя для MCP. Выдаёт бот (/mcp_token), показывается один раз, в БД только SHA-256, отзывается
командой /mcp_revoke. OAuth пока нет (ADR-003). Токен даёт те же права, что и сам родитель, поэтому его владелец —
родитель, и каждое действие по нему пишется в аудит с каналом mcp."""
from __future__ import annotations

import sqlite3
import uuid
from dataclasses import dataclass
from datetime import timedelta

from .. import audit, clock
from ..db import Database
from ..errors import ApiError
from ..parent_service import Actor
from ..tokens import hash_token, new_token

PREFIX = "ry7m_"
ROLES = ("parent", "advisor")   # ADR-016: advisor только читает и предлагает (advice_create); parent — все права
LAST_USED_REFRESH = timedelta(minutes=1)   # last_used_at обновляем не чаще раза в минуту: чтение не должно писать каждый раз


@dataclass(frozen=True)
class McpPrincipal:
    token_id: str
    parent_id: str
    family_id: str
    role: str = "parent"

    def actor(self) -> Actor:
        return Actor(family_id=self.family_id, parent_id=self.parent_id, channel="mcp")


class AuthFailure(Exception):
    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason   # no_token | invalid_token | token_revoked


def issue(con: sqlite3.Connection, actor: Actor, *, max_active: int, request_id: str | None, role: str = "parent") -> dict:
    if role not in ROLES:
        raise ValueError("role: parent или advisor")
    active = con.execute("SELECT COUNT(*) FROM mcp_token WHERE parent_id=? AND revoked_at IS NULL", (actor.parent_id,)).fetchone()[0]
    if active >= max_active:
        raise ApiError(409, "conflict", f"Уже выдано {active} токенов. Отзовите их командой /mcp_revoke и выдайте новый.")
    token = new_token(PREFIX)
    token_id = str(uuid.uuid4())
    con.execute("INSERT INTO mcp_token(id, family_id, parent_id, token_hash, created_at, role) VALUES(?,?,?,?,?,?)",
                (token_id, actor.family_id, actor.parent_id, hash_token(token), clock.iso(clock.now()), role))
    with audit.channel(actor.channel):
        audit.write(con, family_id=actor.family_id, actor_type="parent", actor_id=actor.parent_id, action="mcp_token.issue",
                    object_type="mcp_token", object_id=token_id, request_id=request_id, details={"role": role})
    return {"token_id": token_id, "token": token, "role": role}


def revoke_all(con: sqlite3.Connection, actor: Actor, *, request_id: str | None) -> int:
    ids = [r["id"] for r in con.execute("SELECT id FROM mcp_token WHERE parent_id=? AND revoked_at IS NULL", (actor.parent_id,))]
    now = clock.iso(clock.now())
    for token_id in ids:
        con.execute("UPDATE mcp_token SET revoked_at=? WHERE id=?", (now, token_id))
        with audit.channel(actor.channel):
            audit.write(con, family_id=actor.family_id, actor_type="parent", actor_id=actor.parent_id,
                        action="mcp_token.revoke", object_type="mcp_token", object_id=token_id, request_id=request_id,
                        details={})
    return len(ids)


def authenticate(db: Database, header: str | None) -> McpPrincipal:
    """Bearer-токен -> родитель. Любой отказ — AuthFailure с причиной для журнала работы."""
    scheme, _, raw = (header or "").partition(" ")
    if scheme.lower() != "bearer" or not raw.strip():
        raise AuthFailure("no_token")
    token = raw.strip()
    if not token.startswith(PREFIX) or len(token) > 200:
        raise AuthFailure("invalid_token")
    with db.read() as con:
        row = con.execute("SELECT id, parent_id, family_id, revoked_at, last_used_at, role FROM mcp_token WHERE token_hash=?",
                          (hash_token(token),)).fetchone()
    if row is None:
        raise AuthFailure("invalid_token")
    if row["revoked_at"] is not None:
        raise AuthFailure("token_revoked")
    now = clock.now()
    if row["last_used_at"] is None or now - clock.parse_iso(row["last_used_at"]) >= LAST_USED_REFRESH:
        with db.transaction() as con:
            con.execute("UPDATE mcp_token SET last_used_at=? WHERE id=? AND revoked_at IS NULL", (clock.iso(now), row["id"]))
    return McpPrincipal(token_id=row["id"], parent_id=row["parent_id"], family_id=row["family_id"], role=row["role"])
