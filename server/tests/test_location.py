"""Геолокация по политике: семья выбирает интервал (0/15/30/60 минут), он идёт в подписанную политику device.location_interval_min."""
from __future__ import annotations


def test_default_off_in_policy(env, device) -> None:
    assert env.fetch_policy(device["device_token"])["device"]["location_interval_min"] == 0
    me = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()
    assert me["family"]["location_interval_min"] == 0


def test_set_interval_goes_to_policy_and_audit(env, device) -> None:
    r = env.client.post("/v1/parent/family/location", json={"interval_min": 15}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json() == {"location_interval_min": 15}
    assert env.fetch_policy(device["device_token"])["device"]["location_interval_min"] == 15
    assert env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()["family"]["location_interval_min"] == 15
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.location_interval_set'").fetchone()[0] == 1
    env.client.post("/v1/parent/family/location", json={"interval_min": 0}, headers=env.parent_headers())
    assert env.fetch_policy(device["device_token"])["device"]["location_interval_min"] == 0


def test_bad_interval_rejected(env) -> None:
    for bad in (5, -1, 1440, "15", None):
        r = env.client.post("/v1/parent/family/location", json={"interval_min": bad}, headers=env.parent_headers())
        assert r.status_code == 422, bad
