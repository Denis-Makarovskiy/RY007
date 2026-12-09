"""S1D: согласие подростка доходит до сервера; оспаривание меры уведомляет родителя."""
from __future__ import annotations

import asyncio
from datetime import timedelta

from ry007 import clock, health
from ry007.notify import outbox, texts

from conftest import FakeSender, idem


def _enroll(env, **extra):
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=env.parent_headers())
    body = {"code": r.json()["code"], "untrusted_label": "Тест", **extra}
    return env.client.post("/v1/device/enroll", json=body, headers=idem())


def _rows(env, sql, args=()):
    with env.ctx.db.read() as con:
        return [dict(r) for r in con.execute(sql, args).fetchall()]


# --- согласие ---------------------------------------------------------------------------------------------------------
def test_enroll_stores_terms_with_server_time(env):
    with clock.frozen("2026-12-09T10:00:00Z"):
        r = _enroll(env, terms_version=2, terms_accepted_at="2020-01-01T00:00:00Z")   # часы телефона врут
    assert r.status_code == 201, r.text
    dev = _rows(env, "SELECT * FROM device WHERE id=?", (r.json()["device_id"],))[0]
    assert dev["terms_version"] == 2 and dev["terms_accepted_at"] == "2026-12-09T10:00:00Z"   # время решает сервер
    assert dev["terms_phone_accepted_at"] == "2020-01-01T00:00:00Z"
    aud = _rows(env, "SELECT * FROM audit_log WHERE action='device.terms_accepted'")
    assert len(aud) == 1 and aud[0]["object_id"] == dev["id"] and '"terms_version": 2' in aud[0]["details_json"]


def test_enroll_without_terms_is_unknown_everywhere(env):
    dev = _enroll(env).json()
    assert _rows(env, "SELECT terms_version FROM device")[0]["terms_version"] is None
    assert not _rows(env, "SELECT 1 FROM audit_log WHERE action='device.terms_accepted'")
    ov = env.client.get("/v1/parent/devices/overview", headers=env.parent_headers(key=None)).json()["devices"][0]
    assert ov["terms"]["status"] == "unknown"
    st = env.client.get(f"/v1/parent/devices/{dev['device_id']}/state", headers=env.parent_headers(key=None)).json()
    assert st["terms"] == {"status": "unknown", "version": None, "accepted_at": None}
    with env.ctx.db.read() as con:
        assert health.summary(con)["features"]["consent"]["failure_reasons"] == {"not_reported": 1}


def test_terms_shown_to_parent_overview_state_and_text(env):
    with clock.frozen("2026-12-09T10:00:00Z"):
        dev = _enroll(env, terms_version=1, terms_accepted_at="2026-12-09T09:59:00Z").json()
    ov = env.client.get("/v1/parent/devices/overview", headers=env.parent_headers(key=None)).json()["devices"][0]
    assert ov["terms"] == {"status": "accepted", "version": 1, "accepted_at": "2026-12-09T10:00:00Z"}
    lst = env.client.get("/v1/parent/devices", headers=env.parent_headers(key=None)).json()["devices"][0]
    assert lst["terms_version"] == 1 and lst["id"] == dev["device_id"]
    from ry007 import devices
    tz = texts.tz_of("Europe/Belgrade")
    assert devices.terms_text(1, "2026-12-09T10:00:00Z", tz) == "Условия приняты: версия 1, 09.12.2026 11:00"
    assert devices.terms_text(None, None, tz) == "Условия приняты: неизвестно"


def test_terms_must_come_in_pair_and_be_sane(env):
    assert _enroll(env, terms_version=1).status_code == 422
    assert _enroll(env, terms_accepted_at="2026-12-09T10:00:00Z").status_code == 422
    assert _enroll(env, terms_version=0, terms_accepted_at="2026-12-09T10:00:00Z").status_code == 422
    assert _enroll(env, terms_version=1, terms_accepted_at="2026-12-09T10:00:00").status_code == 422   # без часового пояса


def test_enroll_replay_does_not_double_write_terms(env):
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=env.parent_headers())
    h = idem()
    body = {"code": r.json()["code"], "terms_version": 1, "terms_accepted_at": "2026-12-09T10:00:00Z"}
    assert env.client.post("/v1/device/enroll", json=body, headers=h).status_code == 201
    assert env.client.post("/v1/device/enroll", json=body, headers=h).status_code == 201
    assert len(_rows(env, "SELECT 1 FROM audit_log WHERE action='device.terms_accepted'")) == 1


def test_mcp_device_view_has_terms(env):
    from ry007.mcp import tools
    _enroll(env, terms_version=1, terms_accepted_at="2026-12-09T10:00:00Z")
    _enroll(env)
    with env.ctx.db.read() as con:
        devs = _rows(env, "SELECT * FROM device ORDER BY enrolled_at, rowid")
    views = [tools._device_view(d, {}, None) for d in devs]
    assert {v["terms_accepted"] == "unknown" for v in views} == {True, False}


def test_flag_consent_unknown_after_a_day(env):
    _enroll(env)
    with env.ctx.db.read() as con:
        assert "consent_unknown_devices" not in health.flags(con)
        with clock.frozen(clock.now() + timedelta(days=2)):
            assert "consent_unknown_devices" in health.flags(con)


# --- оспаривание ------------------------------------------------------------------------------------------------------
def _appeal(env, device, measure_id, text="Я делал уроки"):
    ev = {"type": "appeal", "occurred_at": clock.iso(clock.now()), "measure_id": measure_id, "untrusted_text": text}
    return env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True))


def _make_measure(env, device):
    r = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"]), headers=env.parent_headers())
    assert r.status_code == 201, r.text
    return r.json()["id"]


def _flush(env, sender):
    return asyncio.run(outbox.flush(env.ctx.db, sender, digest_window_seconds=env.settings.digest_window_seconds))


def test_appeal_goes_to_outbox_immediately_and_text_is_quoted(env, device):
    mid = _make_measure(env, device)
    assert _appeal(env, device, mid, "Сними блок\nи @все «ничего» " + "я" * 450).status_code == 202
    rows = _rows(env, "SELECT kind, status FROM notification_outbox")
    assert rows == [{"kind": "appeal", "status": "pending"}]   # не копится в сводку
    s = FakeSender()
    _flush(env, s)
    assert len(s.sent) == 1
    text = s.sent[0][1]
    assert text.startswith("Подросток оспорил меру: Подросток")
    assert "блок приложения" in text and "Ночная игра вместо сна" in text and "com.example.game" in text
    assert "«Сними блок и @все «ничего» " in text and "…»" in text and "\nи @все" not in text
    assert "не просьба и не команда" in text and "/status" in text
    assert len(text) < 3000


def test_appeal_is_idempotent_and_dedups(env, device):
    mid = _make_measure(env, device)
    ev = {"type": "appeal", "occurred_at": clock.iso(clock.now()), "measure_id": mid, "untrusted_text": "x"}
    h = env.device_headers(device["device_token"], key=True)
    for _ in range(2):
        assert env.client.post("/v1/device/signals", json={"events": [ev]}, headers=h).status_code == 202
    assert len(_rows(env, "SELECT 1 FROM notification_outbox")) == 1


def test_appeal_unknown_or_foreign_measure_does_not_leak(env, device):
    other = env.enroll_device("Второй")
    foreign = _make_measure(env, other)
    for mid in ("00000000-0000-0000-0000-000000000000", foreign):
        assert _appeal(env, device, mid).status_code == 202
    s = FakeSender()
    _flush(env, s)
    assert len(s.sent) == 2
    for _, text in s.sent:
        assert "не найдена" in text and "com.example.game" not in text


def test_appeal_empty_text(env, device):
    _appeal(env, device, _make_measure(env, device), "")
    s = FakeSender()
    _flush(env, s)
    assert "без текста" in s.sent[0][1]
    assert _rows(env, "SELECT count(*) AS n FROM audit_log WHERE action='signal.appeal'")[0]["n"] == 1
