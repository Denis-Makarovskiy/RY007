"""ADR-015: геолокация на сервере: период семьи, раздел политики, последняя точка и её свежесть, флажок, MCP, аудит."""
from __future__ import annotations

from datetime import timedelta

import pytest

from conftest import idem
from ry007 import clock, health, location

T0 = "2026-12-09T10:00:00Z"


def _post(env, device, events):
    h = env.device_headers(device["device_token"])
    h["Idempotency-Key"] = idem()["Idempotency-Key"]
    return env.client.post("/v1/device/signals", json={"events": events}, headers=h)


def _point(lat=10.5, lon=20.25, acc=12.0):
    return {"type": "location", "occurred_at": clock.iso(clock.now()), "lat": lat, "lon": lon, "accuracy_m": acc}


def _loc(env, device):
    r = env.client.get(f"/v1/parent/devices/{device['device_id']}/state", headers=env.parent_headers(key=None))
    assert r.status_code == 200, r.text
    return r.json()["phone"]["location"]


def _set(env, minutes, key="new"):
    return env.client.post("/v1/parent/family/location", json={"interval_min": minutes}, headers=env.parent_headers(key=key))


def test_default_interval_in_policy_and_overview(env, device):
    assert env.fetch_policy(device["device_token"])["device"]["location"] == {"interval_min": 30}
    me = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()
    assert me["family"]["location_interval_min"] == 30


@pytest.mark.parametrize("v", [0, 5, 15, 1440])
def test_set_valid_interval_goes_to_policy_and_audit(env, device, v):
    r = _set(env, v)
    assert r.status_code == 200 and r.json() == {"location_interval_min": v}
    assert env.fetch_policy(device["device_token"])["device"]["location"] == {"interval_min": v}
    with _con(env) as con:
        row = con.execute("SELECT details_json FROM audit_log WHERE action='family.location_interval_set'").fetchone()
    assert row is not None


def _con(env):
    return env.client.app.state.ctx.db.read()


@pytest.mark.parametrize("v", [-1, 1, 4, 1441, "30", None, True])
def test_invalid_interval_refused(env, device, v):
    r = env.client.post("/v1/parent/family/location", json={"interval_min": v}, headers=env.parent_headers())
    assert r.status_code == 422
    assert env.fetch_policy(device["device_token"])["device"]["location"] == {"interval_min": 30}


def test_extra_fields_and_missing_key_refused(env, device):
    h = env.parent_headers()
    assert env.client.post("/v1/parent/family/location", json={"interval_min": 30, "family_id": "x"}, headers=h).status_code == 422
    assert env.client.post("/v1/parent/family/location", json={"interval_min": 30}, headers=env.parent_headers(key=None)).status_code in (400, 422)


def test_idempotent_replay(env, device):
    h = env.parent_headers()
    a = env.client.post("/v1/parent/family/location", json={"interval_min": 60}, headers=h)
    b = env.client.post("/v1/parent/family/location", json={"interval_min": 60}, headers=h)
    assert a.status_code == b.status_code == 200
    with _con(env) as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.location_interval_set'").fetchone()[0] == 1


def test_no_point_is_unknown_not_ok(env, device):
    st = _loc(env, device)
    assert st["status"] == "unknown" and st["last"] is None and st["reason"] == "no_point"


def test_off_status(env, device):
    _set(env, 0)
    assert _loc(env, device)["status"] == "off"


def test_fresh_point_ok_then_stale_after_three_intervals(env, device):
    with clock.frozen(T0):
        assert _post(env, device, [_point()]).status_code == 202
        st = _loc(env, device)
        assert st["status"] == "ok" and st["last"]["lat"] == 10.5 and st["last"]["lon"] == 20.25
        assert st["last"]["accuracy_m"] == 12.0 and st["last"]["age_seconds"] == 0
    with clock.frozen(clock.iso(clock.parse_iso(T0) + timedelta(minutes=89))):
        assert _loc(env, device)["status"] == "ok"
    with clock.frozen(clock.iso(clock.parse_iso(T0) + timedelta(minutes=91))):
        st = _loc(env, device)
        assert st["status"] == "stale" and st["last"]["age_seconds"] == 91 * 60


def test_phone_time_is_not_trusted_for_age(env, device):
    with clock.frozen(T0):
        ev = _point()
        ev["occurred_at"] = "2020-01-01T00:00:00Z"
        assert _post(env, device, [ev]).status_code == 202
        assert _loc(env, device)["status"] == "ok"


def test_bad_coordinates_refused(env, device):
    assert _post(env, device, [_point(lat=91)]).status_code == 422


def _state_with(env, device, loc_block):
    ev = {"type": "device_state", "occurred_at": clock.iso(clock.now()), "battery_percent": 50, "charging": False,
          "network": "wifi", "location": loc_block}
    return _post(env, device, [ev])


def test_reason_from_device_state_block(env, device):
    with clock.frozen(T0):
        assert _state_with(env, device, {"interval_min": 30, "permission": False, "services_on": True}).status_code == 202
        assert _loc(env, device)["reason"] == "location_permission_missing"
        assert _state_with(env, device, {"interval_min": 30, "permission": True, "services_on": False}).status_code == 202
        assert _loc(env, device)["reason"] == "location_off"


def test_reason_from_agent_event(env, device):
    with clock.frozen(T0):
        ev = {"type": "agent_event", "occurred_at": T0, "name": "enforcement_degraded", "reason": "location_off"}
        assert _post(env, device, [ev]).status_code == 202
        assert _loc(env, device)["reason"] == "location_off"


def test_new_location_agent_events_accepted(env, device):
    with clock.frozen(T0):
        evs = [{"type": "agent_event", "occurred_at": T0, "name": "location_policy_applied", "reason": "30"},
               {"type": "agent_event", "occurred_at": T0, "name": "location_services_enabled"}]
        assert _post(env, device, evs).status_code == 202
    with _con(env) as con:
        s = health.summary(con)["features"]["agent"]
    assert s["failure"] == 0


def test_flag_location_missing_after_three_intervals_with_reason(env, device):
    start = clock.parse_iso(T0)
    with clock.frozen(clock.iso(start)):
        with env.client.app.state.ctx.db.transaction() as con:
            con.execute("UPDATE device SET enrolled_at=? WHERE id=?", (T0, device["device_id"]))
    with clock.frozen(clock.iso(start + timedelta(minutes=60))):   # привязан недавно (меньше трёх периодов): ждём
        with _con(env) as con:
            assert "location_missing" not in health.flags(con)
    with clock.frozen(clock.iso(start + timedelta(minutes=100))):
        with _con(env) as con:
            assert "location_missing" in health.flags(con)
            fleet = location.fleet(con)
        assert fleet["devices_missing"] == 1 and fleet["missing_reasons"] == {"no_point": 1}
        ev = {"type": "agent_event", "occurred_at": clock.iso(clock.now()), "name": "enforcement_degraded",
              "reason": "location_permission_missing"}
        assert _post(env, device, [ev]).status_code == 202
        with _con(env) as con:
            assert location.fleet(con)["missing_reasons"] == {"location_permission_missing": 1}
        assert _post(env, device, [_point()]).status_code == 202
        with _con(env) as con:
            assert "location_missing" not in health.flags(con)


def test_no_flag_when_off(env, device):
    _set(env, 0)
    with clock.frozen(clock.iso(clock.now() + timedelta(days=3))):
        with _con(env) as con:
            assert "location_missing" not in health.flags(con)


def test_health_summary_counts_points(env, device):
    with clock.frozen(T0):
        _post(env, device, [_point(), _point()])
    with _con(env) as con:
        s = health.summary(con)["location"]
    assert s["success"] >= 2 and s["points_received"] == 2 and s["families_enabled"] == 1


def test_mcp_settings_get_and_set(env, mcp, device):
    err, out = mcp.call("settings_get")
    assert not err and out["family"]["location_interval_min"] == 30
    assert mcp.call("settings_set", {"location_interval_min": 60, "parent_confirmed": False})[0]
    err, res = mcp.call("settings_set", {"location_interval_min": 60, "parent_confirmed": True})
    assert not err and res["location_interval_min"] == 60
    assert env.fetch_policy(device["device_token"])["device"]["location"] == {"interval_min": 60}
    assert mcp.call("settings_set", {"location_interval_min": 3, "parent_confirmed": True})[0]
    assert mcp.call("settings_set", {"parent_confirmed": True})[0]
    with _con(env) as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.location_interval_set' AND channel='mcp'").fetchone()[0] == 1


def test_mcp_device_state_has_location(env, mcp, device):
    err, out = mcp.call("device_state", {"device_id": device["device_id"]})
    assert not err and out["location"]["status"] == "unknown"
