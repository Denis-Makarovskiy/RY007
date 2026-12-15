"""Общие фикстуры. Все данные выдуманные; токен бота и ключи создаются на лету."""
from __future__ import annotations

import hashlib
import hmac
import json
import secrets
import time
import uuid
from datetime import timedelta
from urllib.parse import urlencode

import pytest
from fastapi.testclient import TestClient

from ry007 import clock, families, signing
from ry007.app import create_app
from ry007.config import Settings

PARENT_TG = 700001
OTHER_TG = 700002


def make_init_data(bot_token: str, user_id: int, auth_date: int | None = None, *, tamper: bool = False) -> str:
    fields = {"auth_date": str(auth_date if auth_date is not None else int(clock.now().timestamp())),
              "query_id": "AAtest", "user": json.dumps({"id": user_id, "first_name": "Тест"}, ensure_ascii=False)}
    check = "\n".join(f"{k}={fields[k]}" for k in sorted(fields))
    secret = hmac.new(b"WebAppData", bot_token.encode(), hashlib.sha256).digest()
    fields["hash"] = hmac.new(secret, check.encode(), hashlib.sha256).hexdigest()
    if tamper:
        fields["user"] = json.dumps({"id": user_id + 1, "first_name": "Тест"}, ensure_ascii=False)
    return urlencode(fields)


def idem() -> dict:
    return {"Idempotency-Key": str(uuid.uuid4())}


class Env:
    def __init__(self, client: TestClient, settings: Settings, signer: signing.Signer, ids: dict) -> None:
        self.client, self.settings, self.signer = client, settings, signer
        self.family_id, self.parent_id, self.teen_id = ids["family_id"], ids["parent_id"], ids["teen_id"]
        self.ctx = client.app.state.ctx

    def parent_headers(self, user_id: int = PARENT_TG, *, key: str | None = "new", **kw) -> dict:
        h = {"X-Telegram-Init-Data": make_init_data(self.settings.telegram_bot_token, user_id, **kw)}
        if key == "new":
            h.update(idem())
        elif key:
            h["Idempotency-Key"] = key
        return h

    def enroll_device(self, label: str = "Телефон") -> dict:
        r = self.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": self.teen_id}, headers=self.parent_headers())
        assert r.status_code == 201, r.text
        r2 = self.client.post("/v1/device/enroll", json={"code": r.json()["code"], "untrusted_label": label}, headers=idem())
        assert r2.status_code == 201, r2.text
        return r2.json()

    def device_headers(self, token: str, *, key: bool = False) -> dict:
        h = {"Authorization": f"Bearer {token}"}
        if key:
            h.update(idem())
        return h

    def fetch_policy(self, token: str) -> dict:
        r = self.client.get("/v1/device/policy", headers=self.device_headers(token))
        assert r.status_code == 200, r.text
        body = r.json()
        assert signing.verify(self.signer.public_info()["public_key"], body["envelope"], body["signature"])
        return json.loads(signing.b64u_decode(body["envelope"]))

    def new_measure(self, device_id: str, **over) -> dict:
        body = {"device_id": device_id, "target_kind": "app", "target": "com.example.game", "kind": "block_app",
                "params": {}, "reason": "Ночная игра вместо сна",
                "expires_at": clock.iso(clock.now() + timedelta(days=1))}
        body.update(over)
        return body


@pytest.fixture()
def env(tmp_path):
    pem = signing.generate_private_pem()
    settings = Settings(
        env="test", db_path=tmp_path / "t.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
        signing_key_pem=pem.decode(), dev_endpoints=True, enroll_attempts_per_minute=1000)
    app = create_app(settings)
    with TestClient(app) as client:
        with app.state.ctx.db.transaction() as con:
            ids = families.create_family(con, name="Семья Тест", timezone="Europe/Belgrade",
                                         parent_telegram_user_id=PARENT_TG, parent_display_name="Мама",
                                         teen_display_name="Подросток")
        yield Env(client, settings, app.state.ctx.signer, ids)


@pytest.fixture()
def device(env):
    return env.enroll_device()


# --- бот и MCP --------------------------------------------------------------------------------------------------------
class FakeSender:
    """Заглушка отправки: запоминает сообщения; `fail` — список исключений на ближайшие отправки."""

    def __init__(self) -> None:
        self.sent: list[tuple[int, str]] = []
        self.keyboards: list = []
        self.fail: list[Exception] = []

    async def send(self, chat_id: int, text: str, *, button=None, buttons=None) -> None:  # noqa: ANN001
        if self.fail:
            raise self.fail.pop(0)
        self.sent.append((chat_id, text))
        self.keyboards.append(buttons)


def tg_update(update_id: int, user_id: int, text: str, *, chat_type: str = "private", is_bot: bool = False,
              first_name: str = "Мама") -> dict:
    return {"update_id": update_id,
            "message": {"message_id": update_id, "date": 1, "text": text,
                        "from": {"id": user_id, "is_bot": is_bot, "first_name": first_name},
                        "chat": {"id": user_id, "type": chat_type}}}


class McpClient:
    def __init__(self, env: Env, token: str | None) -> None:
        self.env, self.token, self._id = env, token, 0

    def post(self, payload: dict):  # noqa: ANN201
        h = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json"}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        return self.env.client.post("/mcp", headers=h, json=payload)

    def rpc(self, method: str, params: dict | None = None, *, rid: int | None = None):  # noqa: ANN201
        if rid is None:
            self._id += 1
            rid = self._id
        return self.post({"jsonrpc": "2.0", "id": rid, "method": method, "params": params or {}})

    def call(self, tool: str, args: dict | None = None, *, rid: int | None = None) -> tuple[bool, dict | str]:
        r = self.rpc("tools/call", {"name": tool, "arguments": args or {}}, rid=rid)
        assert r.status_code == 200, r.text
        res = r.json()["result"]
        text = res["content"][0]["text"]
        if res.get("isError"):
            return True, text
        return False, json.loads(text)


@pytest.fixture()
def mcp_token(env):
    """Токен MCP, выданный так же, как ботом (/mcp_token)."""
    from ry007.mcp import tokens
    from ry007.parent_service import Actor
    with env.ctx.db.transaction() as con:
        return tokens.issue(con, Actor(env.family_id, env.parent_id, "bot"), max_active=5, request_id="t")["token"]


@pytest.fixture()
def mcp(env, mcp_token):
    return McpClient(env, mcp_token)
