"""Кабинет в Telegram (ADR-011): кнопка меню, QR установки в Mini App, отвязка телефона, состояние телефона. Данные выдуманные."""
from __future__ import annotations

import asyncio
import base64

import pytest

from ry007 import health, vpn
from ry007.bot import transport
from ry007.bot.handler import BotHandler
from ry007.config import Settings

from conftest import PARENT_TG, idem, tg_update
from test_bot import NEW_TG, SIG, _qr_settings
from test_signals import T0, _post, _state, _vpn_state

URL = "https://ry007.example.invalid/app/"


# ---- 1. кнопка меню «Семья» ----
def test_start_asks_transport_for_menu_button_only_with_url(env):
    r = BotHandler(env.ctx).handle_update(tg_update(1, NEW_TG, "/start"))
    assert r[0].menu_button is False
    env.ctx.settings = _qr_settings(env)
    bot = BotHandler(env.ctx)
    assert bot.handle_update(tg_update(2, NEW_TG + 1, "/start"))[0].menu_button is True
    assert bot.handle_update(tg_update(3, NEW_TG + 1, "/start"))[0].menu_button is True   # уже зарегистрирован: тоже
    assert bot.handle_update(tg_update(4, NEW_TG + 1, "/help"))[0].menu_button is False


def test_parent_chat_ids_for_startup(env):
    assert BotHandler(env.ctx).parent_chat_ids() == [PARENT_TG]


class FakeBot:
    def __init__(self, fail=False):
        self.calls, self.fail = [], fail

    async def set_chat_menu_button(self, chat_id, menu_button):
        if self.fail:
            raise RuntimeError("сеть")
        self.calls.append((chat_id, menu_button))


def _reasons(env, outcome):
    with env.ctx.db.read() as con:
        return health.summary(con)["features"]["bot"][f"{outcome}_reasons"]


def test_transport_sets_menu_button_and_records_health(env):
    env.ctx.settings = _qr_settings(env)
    bot = FakeBot()
    assert asyncio.run(transport.set_menu_button(bot, env.ctx, PARENT_TG)) is True
    chat_id, mb = bot.calls[0]
    assert chat_id == PARENT_TG and mb.text == "Семья" and mb.web_app.url == env.ctx.settings.miniapp_url
    assert _reasons(env, "success").get("menu_button_set") == 1


def test_transport_menu_button_failure_is_not_fatal(env):
    env.ctx.settings = _qr_settings(env)
    assert asyncio.run(transport.set_menu_button(FakeBot(fail=True), env.ctx, PARENT_TG)) is False
    assert _reasons(env, "failure").get("menu_button_failed") == 1


def test_transport_menu_button_skipped_without_url(env):
    bot = FakeBot()
    assert asyncio.run(transport.set_menu_button(bot, env.ctx, PARENT_TG)) is False and bot.calls == []


# ---- 2. QR установки в Mini App ----
def _qr(env, **kw):
    return env.client.get("/v1/parent/install-qr", headers=env.parent_headers(key=None, **kw))


def test_install_qr_endpoint_ready(env):
    env.ctx.settings = _qr_settings(env)
    r = _qr(env)
    assert r.status_code == 200 and r.json()["ready"] is True and r.json()["reason"] is None
    png = base64.b64decode(r.json()["png_data_url"].removeprefix("data:image/png;base64,"))
    assert png.startswith(b"\x89PNG")
    with env.ctx.db.read() as con:
        assert health.summary(con)["features"]["miniapp"]["success_reasons"].get("install_qr_served") == 1


def test_install_qr_endpoint_not_ready_names_reason(env):
    env.ctx.settings = _qr_settings(env, agent_apk_url="")
    r = _qr(env)
    assert r.status_code == 200 and r.json() == {"ready": False, "reason": "no_apk_url", "png_data_url": None}
    with env.ctx.db.read() as con:
        assert health.summary(con)["features"]["miniapp"]["failure_reasons"].get("install_qr_unavailable:no_apk_url") == 1


def test_install_qr_endpoint_requires_parent(env):
    assert env.client.get("/v1/parent/install-qr").status_code == 401
    assert _qr(env, tamper=True).status_code == 401


# ---- 3. отвязка: VPN-клиент гасится в той же транзакции ----
def test_revoke_also_revokes_vpn_client_and_audits(env, device):
    with env.ctx.db.transaction() as con:
        vpn.ensure_client(con, device["device_id"])
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={"reason": "отвязано родителем"},
                        headers=env.parent_headers())
    assert r.status_code == 200 and r.json()["vpn_client_revoked"] is True
    with env.ctx.db.read() as con:
        assert con.execute("SELECT revoked_at FROM vpn_client WHERE device_id=?", (device["device_id"],)).fetchone()[0]
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='vpn_client.revoke'").fetchone()[0] == 1
        assert vpn.export_clients(con) == []


def test_revoke_without_vpn_client_is_fine(env, device):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={"reason": "x"}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json()["vpn_client_revoked"] is False
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='vpn_client.revoke'").fetchone()[0] == 0


def test_revoke_idempotent_replay_does_not_duplicate_audit(env, device):
    with env.ctx.db.transaction() as con:
        vpn.ensure_client(con, device["device_id"])
    h = env.parent_headers()
    url = f"/v1/parent/devices/{device['device_id']}/revoke"
    a = env.client.post(url, json={"reason": "r"}, headers=h)
    b = env.client.post(url, json={"reason": "r"}, headers=h)
    assert a.status_code == b.status_code == 200 and a.json() == b.json()
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='vpn_client.revoke'").fetchone()[0] == 1


# ---- 4. состояние телефона ----
def test_phone_state_unknown_without_data(env, device):
    ph = _state(env, device["device_id"])["phone"]
    assert ph["device_owner"] is None and ph["vpn"] is None and ph["vpn_app_version"] is None
    assert ph["setup"] == {"status": "none_reported", "missing": [], "reported_at": None}


def test_phone_state_from_signals(env, device):
    ev = _vpn_state(app_version="0.2.1")
    ev.update(agent_version="0.3.0", device_owner=True)
    ev["vpn"]["state"], ev["vpn"]["reason"] = "controls_only", "no_endpoint"
    setup = {"type": "agent_event", "occurred_at": T0, "name": "setup_incomplete", "reason": "usage_battery_autostart"}
    assert _post(env, device, [ev, setup]).status_code == 202
    ph = _state(env, device["device_id"])["phone"]
    assert ph["agent_version"] == "0.3.0" and ph["vpn_app_version"] == "0.2.1" and ph["device_owner"] is True
    assert ph["vpn"]["state"] == "controls_only" and ph["vpn"]["reason"] == "no_endpoint"
    assert ph["setup"]["status"] == "reported" and ph["setup"]["missing"] == ["usage", "battery", "autostart"]


def test_ui_events_new_names_accepted(env):
    r = env.client.post("/v1/parent/ui-events", headers=env.parent_headers(key=None),
                        json={"events": [{"name": "install_qr_shown", "screen": "add_phone"},
                                         {"name": "install_qr_unavailable", "screen": "add_phone", "code": "no_apk_url"},
                                         {"name": "device_revoked", "screen": "device"}]})
    assert r.status_code in (200, 202) and r.json()["accepted"] == 3


def test_ui_events_principles_precedents_advice_accepted(env):
    """ADR-016: события и экраны Mini App для принципов, прецедентов и черновика совета."""
    events = [{"name": "screen_opened", "screen": "principles"}, {"name": "screen_opened", "screen": "precedents"},
              {"name": "principle_added", "screen": "principles"}, {"name": "principle_updated", "screen": "principles"},
              {"name": "principle_disabled", "screen": "principles"}, {"name": "principle_enabled", "screen": "principles"},
              {"name": "precedent_deleted", "screen": "precedents"},
              {"name": "advice_draft_opened", "screen": "new_measure", "code": "pending"},
              {"name": "advice_draft_sent", "screen": "confirm"},
              {"name": "error", "screen": "confirm", "code": "advice_already_decided"}]
    r = env.client.post("/v1/parent/ui-events", headers=env.parent_headers(key=None), json={"events": events})
    assert r.status_code in (200, 202) and r.json()["accepted"] == len(events)
