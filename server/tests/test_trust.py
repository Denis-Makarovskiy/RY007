"""ADR-009: раздел доверия в подписанной политике (адреса сервера, ключ-преемник), prodcheck, сводка для оператора."""
from __future__ import annotations

import dataclasses
import json
import secrets
from pathlib import Path

from fastapi.testclient import TestClient

from conftest import Env, PARENT_TG
from ry007 import families, health, signing, trust
from ry007.app import create_app
from ry007.config import Settings

URLS = "https://a.test.invalid, https://B.test.invalid:8443/"


def _env(tmp_path: Path, **over):  # noqa: ANN202
    settings = Settings(
        env="test", db_path=tmp_path / "t.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
        signing_key_pem=signing.generate_private_pem().decode(), dev_endpoints=True, enroll_attempts_per_minute=1000, **over)
    app = create_app(settings)
    return app, settings


def _with_client(app, settings):  # noqa: ANN001, ANN202
    client = TestClient(app)
    client.__enter__()
    with app.state.ctx.db.transaction() as con:
        ids = families.create_family(con, name="Семья Тест", timezone="UTC", parent_telegram_user_id=PARENT_TG,
                                     parent_display_name="Мама", teen_display_name="Подросток")
    return client, Env(client, settings, app.state.ctx.signer, ids)


def test_no_trust_section_by_default(env, device) -> None:
    assert "trust" not in env.fetch_policy(device["device_token"])


def test_urls_and_next_key_in_signed_envelope(tmp_path: Path) -> None:
    nxt_pem = signing.generate_private_pem()
    nxt_file = tmp_path / "next.pem"
    nxt_file.write_bytes(nxt_pem)
    app, settings = _env(tmp_path, server_urls=URLS, signing_key_next_file=str(nxt_file), signing_key_next_id="next-1")
    client, env = _with_client(app, settings)
    try:
        dev = env.enroll_device()
        r = client.get("/v1/device/policy", headers=env.device_headers(dev["device_token"])).json()
        # подпись действующего ключа покрывает и раздел доверия
        assert signing.verify(env.signer.public_info()["public_key"], r["envelope"], r["signature"])
        tr = json.loads(signing.b64u_decode(r["envelope"]))["trust"]
        assert tr["server_urls"] == ["https://a.test.invalid", "https://b.test.invalid:8443"]
        nxt = signing.signer_from_pem(nxt_pem, "next-1")
        assert tr["next_key"] == {"key_id": "next-1", "public_key": signing.b64u_encode(nxt.public_raw)}
        # подделка раздела ломает подпись
        env_json = json.loads(signing.b64u_decode(r["envelope"]))
        env_json["trust"]["server_urls"] = ["https://evil.test.invalid"]
        forged = signing.b64u_encode(json.dumps(env_json, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode())
        assert not signing.verify(env.signer.public_info()["public_key"], forged, r["signature"])
    finally:
        client.__exit__(None, None, None)


def test_only_one_part_announced(tmp_path: Path) -> None:
    app, settings = _env(tmp_path, server_urls="https://a.test.invalid")
    client, env = _with_client(app, settings)
    try:
        dev = env.enroll_device()
        assert env.fetch_policy(dev["device_token"])["trust"] == {"server_urls": ["https://a.test.invalid"]}
    finally:
        client.__exit__(None, None, None)


def test_next_key_equal_to_current_is_not_announced(tmp_path: Path) -> None:
    pem = signing.generate_private_pem()
    f = tmp_path / "same.pem"
    f.write_bytes(pem)
    s = dataclasses.replace(_env(tmp_path)[1], signing_key_pem=pem.decode(), signing_key_next_file=str(f))
    cur = signing.load_signer(s)
    assert trust.section(s, cur, trust.load_next_signer(s)) is None


def test_bad_urls_are_not_announced() -> None:
    for raw in ("http://a.test.invalid", "https://a.test.invalid/path", "https://a.invalid, nope",
                ",".join(f"https://h{i}.test.invalid" for i in range(5))):
        urls, err = trust.parse_urls(raw)
        assert urls == [] and err, raw
    assert trust.parse_urls("") == ([], None)
    assert trust.parse_urls("https://a.test.invalid/,https://a.test.invalid") == (["https://a.test.invalid"], None)


# --- сводка для оператора ----------------------------------------------------------------------------------------------
def test_trust_summary_counts_successor_and_urls(tmp_path: Path) -> None:
    app, settings = _env(tmp_path)
    client, env = _with_client(app, settings)
    try:
        dev = env.enroll_device()
        hdr = env.device_headers(dev["device_token"], key=True)
        with app.state.ctx.db.read() as con:   # данных нет: «неизвестно», а не «знает»
            t = health.trust_summary(con, current_key_id="k-1", next_key_id="k-2", primary_url="https://a.test.invalid")
        assert (t["active"], t["reporting"], t["unknown"], t["successor_known"], t["non_primary_url"]) == (1, 0, 1, 0, 0)
        ev = {"type": "device_state", "occurred_at": "2026-12-09T10:00:00Z", "battery_percent": 50, "charging": False,
              "network": "wifi", "pinned_key_id": "k-1", "successor_key_id": "k-2", "server_url": "https://b.test.invalid"}
        assert client.post("/v1/device/signals", json={"events": [ev]}, headers=hdr).status_code == 202
        with app.state.ctx.db.read() as con:
            t = health.trust_summary(con, current_key_id="k-1", next_key_id="k-2", primary_url="https://a.test.invalid")
        assert (t["reporting"], t["unknown"], t["successor_known"], t["pinned_next_key"], t["non_primary_url"]) == (1, 0, 1, 0, 1)
        bad = dict(ev, server_url="javascript:alert(1)")
        assert client.post("/v1/device/signals", json={"events": [bad]}, headers=env.device_headers(dev["device_token"], key=True)).status_code == 422
    finally:
        client.__exit__(None, None, None)


def test_key_rotation_events_are_accepted_as_success(tmp_path: Path) -> None:
    app, settings = _env(tmp_path)
    client, env = _with_client(app, settings)
    try:
        dev = env.enroll_device()
        evs = [{"type": "agent_event", "occurred_at": "2026-12-09T10:00:00Z", "name": n, "reason": r}
               for n, r in (("key_rotated", None), ("server_moved", "failover_1"), ("server_move_failed", "key_mismatch"))]
        assert client.post("/v1/device/signals", json={"events": evs}, headers=env.device_headers(dev["device_token"], key=True)).status_code == 202
        with app.state.ctx.db.read() as con:
            a = health.summary(con)["features"]["agent"]
        assert a["success_reasons"]["key_rotated"] == 1 and a["success_reasons"]["server_moved:failover_1"] == 1
        assert a["failure_reasons"]["server_move_failed:key_mismatch"] == 1
    finally:
        client.__exit__(None, None, None)
