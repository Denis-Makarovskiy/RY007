"""ADR-010: защита от сброса (FRP): ID аккаунтов внутри подписанной политики, prodcheck, события и флажок для оператора."""
from __future__ import annotations

import json
import secrets
from datetime import timedelta
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from conftest import Env, PARENT_TG
from ry007 import clock, families, frp, health, signing
from ry007.app import create_app
from ry007.config import Settings

IDS = "100000000000000001, 100000000000000002"


def _client(tmp_path: Path, **over):  # noqa: ANN202
    settings = Settings(env="test", db_path=tmp_path / "t.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
                        signing_key_pem=signing.generate_private_pem().decode(), dev_endpoints=True,
                        enroll_attempts_per_minute=1000, **over)
    app = create_app(settings)
    client = TestClient(app)
    client.__enter__()
    with app.state.ctx.db.transaction() as con:
        ids = families.create_family(con, name="Семья Тест", timezone="UTC", parent_telegram_user_id=PARENT_TG,
                                     parent_display_name="Мама", teen_display_name="Подросток")
    return app, client, Env(client, settings, app.state.ctx.signer, ids)


def test_no_frp_in_device_section_by_default(env, device) -> None:
    assert "frp_accounts" not in env.fetch_policy(device["device_token"]).get("device", {})   # раздел device теперь несёт и red_flags (ADR-013)


def test_accounts_in_signed_envelope(tmp_path: Path) -> None:
    app, client, env = _client(tmp_path, frp_account_ids=IDS)
    try:
        dev = env.enroll_device()
        r = client.get("/v1/device/policy", headers=env.device_headers(dev["device_token"])).json()
        assert signing.verify(env.signer.public_info()["public_key"], r["envelope"], r["signature"])
        pol = json.loads(signing.b64u_decode(r["envelope"]))
        assert pol["device"]["frp_accounts"] == ["100000000000000001", "100000000000000002"]
        # подделка списка ломает подпись
        pol["device"]["frp_accounts"] = ["999999999"]
        forged = signing.b64u_encode(json.dumps(pol, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode())
        assert not signing.verify(env.signer.public_info()["public_key"], forged, r["signature"])
    finally:
        client.__exit__(None, None, None)


@pytest.mark.parametrize("raw", ["owner-account-name", "1234", "12345,abc", "1" * 31, ",".join(str(10000 + i) for i in range(6))])
def test_bad_ids_not_announced(raw: str) -> None:
    ids, err = frp.parse(raw)
    assert ids == [] and err and raw not in err
    assert frp.section(Settings(frp_account_ids=raw)) is None


def test_parse_ok_dedup_and_settings_repr_hides_ids() -> None:
    assert frp.parse("12345, 12345,67890") == (["12345", "67890"], None)
    assert frp.parse("") == ([], None)
    assert "12345" not in repr(Settings(frp_account_ids="12345"))
    assert frp.configured(Settings(frp_account_ids="12345")) and not frp.configured(Settings())


def test_frp_events_and_state_accepted_and_counted(tmp_path: Path) -> None:
    app, client, env = _client(tmp_path)
    try:
        dev = env.enroll_device()

        def post(*evs):  # noqa: ANN002, ANN202
            return client.post("/v1/device/signals", json={"events": list(evs)}, headers=env.device_headers(dev["device_token"], key=True))

        ag = lambda n, r=None: {"type": "agent_event", "occurred_at": "2026-12-09T10:00:00Z", "name": n, "reason": r}  # noqa: E731
        ds = lambda f: {"type": "device_state", "occurred_at": "2026-12-09T10:00:00Z", "battery_percent": 50, "charging": False,  # noqa: E731
                        "network": "wifi", "frp": f}
        assert post(ag("frp_applied"), ag("frp_failed", "securityexception"), ag("frp_unsupported", "sdk_29")).status_code == 202
        assert post(ds("bogus")).status_code == 422
        with app.state.ctx.db.read() as con:
            a = health.summary(con)["features"]["agent"]
            assert health.summary(con)["frp"]["unknown"] == 1   # данных о frp нет: «неизвестно»
        assert a["success_reasons"]["frp_applied"] == 1
        assert a["failure_reasons"]["frp_failed:securityexception"] == 1 and a["failure_reasons"]["frp_unsupported:sdk_29"] == 1
        assert post(ds("on")).status_code == 202
        with app.state.ctx.db.read() as con:
            assert health.frp_summary(con)["on"] == 1
    finally:
        client.__exit__(None, None, None)


def test_flag_when_configured_and_bad_longer_than_hour(tmp_path: Path) -> None:
    app, client, env = _client(tmp_path)
    try:
        dev = env.enroll_device()
        with clock.frozen("2026-12-09T10:00:00Z"):
            def state(frp_value, at):  # noqa: ANN001, ANN202
                ev = {"type": "device_state", "occurred_at": at, "battery_percent": 50, "charging": False, "network": "wifi"}
                if frp_value:
                    ev["frp"] = frp_value
                r = client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(dev["device_token"], key=True))
                assert r.status_code == 202

            state("failed", "2026-12-09T10:00:00Z")
            with app.state.ctx.db.read() as con:
                assert "frp_not_active" not in health.flags(con, frp_configured=True)   # ещё не час
            with clock.frozen("2026-12-09T11:10:00Z"):
                state("failed", "2026-12-09T11:10:00Z")
                with app.state.ctx.db.read() as con:
                    assert "frp_not_active" in health.flags(con, frp_configured=True)
                    assert "frp_not_active" not in health.flags(con)   # FRP на сервере не настроен: не флажок
                state("on", "2026-12-09T11:11:00Z")
                with app.state.ctx.db.read() as con:
                    assert "frp_not_active" not in health.flags(con, frp_configured=True)
    finally:
        client.__exit__(None, None, None)
