"""Mini App: раздача статики и заголовки безопасности, эндпоинты для экранов, события интерфейса."""
from __future__ import annotations

import pytest

from conftest import OTHER_TG, idem
from ry007 import clock, families, health

T0 = "2026-12-09T10:00:00Z"


def _get(env, path, **kw):
    return env.client.get(path, headers=env.parent_headers(key=None, **kw))


# --- раздача /app/ ----------------------------------------------------------------------------------------------------
def test_app_served_with_security_headers(env):
    r = env.client.get("/app/")
    assert r.status_code == 200 and "text/html" in r.headers["content-type"]
    csp = r.headers["content-security-policy"]
    assert csp == ("default-src 'self'; script-src 'self' https://telegram.org; connect-src 'self'; img-src 'self' data:; "
                   "style-src 'self'; frame-ancestors https://web.telegram.org https://*.telegram.org")
    assert r.headers["x-content-type-options"] == "nosniff"
    assert r.headers["referrer-policy"] == "no-referrer"
    assert "unsafe-inline" not in csp
    assert "<script" in r.text and 'src="js/main.js"' in r.text


def test_app_redirect_and_assets(env):
    r = env.client.get("/app", follow_redirects=False)
    assert r.status_code == 308 and r.headers["location"] == "/app/"
    js = env.client.get("/app/js/main.js")
    assert js.status_code == 200 and "javascript" in js.headers["content-type"]
    assert js.headers["x-content-type-options"] == "nosniff"
    css = env.client.get("/app/css/app.css")
    assert css.status_code == 200 and "text/css" in css.headers["content-type"]


@pytest.mark.parametrize("path", ["tests/run.js", "README.md", "../server/README.md", "%2e%2e/server/README.md",
                                  "js/../../server/README.md", "js", "nope.html", "js/missing.js", "..%2fREADME.md"])
def test_app_does_not_leak(env, path):
    r = env.client.get(f"/app/{path}")
    assert r.status_code == 404
    assert "ry007" not in r.text.lower() or r.status_code == 404


def test_mock_served_only_outside_prod(env, tmp_path):
    assert env.client.get("/app/mock/devices.json").status_code == 200
    from fastapi.testclient import TestClient
    import dataclasses
    from ry007.app import create_app
    prod = dataclasses.replace(env.settings, env="prod", db_path=tmp_path / "p.sqlite3", dev_endpoints=False)
    with TestClient(create_app(prod)) as c:
        assert c.get("/app/mock/devices.json").status_code == 404
        assert c.get("/app/").status_code == 200


# --- главный экран: устройства с состоянием ---------------------------------------------------------------------------
def test_devices_overview_requires_auth(env):
    assert env.client.get("/v1/parent/devices/overview").status_code == 401
    assert env.client.get("/v1/parent/devices/overview", headers=env.parent_headers(OTHER_TG, key=None)).status_code == 403


def test_devices_overview_unknown_is_not_ok(env, device):
    d = _get(env, "/v1/parent/devices/overview").json()["devices"]
    assert len(d) == 1
    assert d[0]["device_id"] == device["device_id"] and d[0]["teen_name"] == "Подросток" and d[0]["label"] == "Телефон"
    assert d[0]["status"] == "unknown" and d[0]["reason"] == "never_contacted" and d[0]["last_contact_at"] is None
    assert d[0]["active_measures"] == 0


def test_devices_overview_ok_stale_revoked_and_measures(env, device):
    # устройство обратилось к серверу -> ok
    env.fetch_policy(device["device_token"])
    r = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"]), headers=env.parent_headers())
    assert r.status_code == 201
    d = _get(env, "/v1/parent/devices/overview").json()["devices"][0]
    assert d["status"] == "ok" and d["reason"] is None and d["active_measures"] == 1 and d["last_contact_at"]
    with _later(env):
        d = _get(env, "/v1/parent/devices/overview").json()["devices"][0]
        assert d["status"] == "unknown" and d["reason"] == "stale" and d["last_contact_age_seconds"] > env.settings.unknown_after_seconds
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={"reason": "потерян"}, headers=env.parent_headers())
    assert r.status_code == 200
    d = _get(env, "/v1/parent/devices/overview").json()["devices"][0]
    assert d["status"] == "revoked"


def _later(env):
    from datetime import timedelta
    return clock.frozen(clock.now() + timedelta(seconds=env.settings.unknown_after_seconds + 60))


def test_devices_overview_other_family_isolated(env, device):
    with env.ctx.db.transaction() as con:
        families.create_family(con, name="Другая", timezone="UTC", parent_telegram_user_id=OTHER_TG,
                               parent_display_name="Папа", teen_display_name="Другой")
    mine = _get(env, "/v1/parent/devices/overview").json()["devices"]
    theirs = _get(env, "/v1/parent/devices/overview", user_id=OTHER_TG).json()["devices"]
    assert len(mine) == 1 and theirs == []
    # чужое устройство не открывается и через состояние
    assert _get(env, f"/v1/parent/devices/{device['device_id']}/state", user_id=OTHER_TG).status_code == 404


def test_measure_create_replay_same_key_one_measure(env, device):
    h = env.parent_headers()
    body = env.new_measure(device["device_id"], kind="app_slowdown", params={"mode": "windows", "window_seconds": 30, "period_minutes": 5})
    r1 = env.client.post("/v1/parent/measures", json=body, headers=h)
    r2 = env.client.post("/v1/parent/measures", json=body, headers=h)
    assert r1.status_code == 201 and r2.status_code == 201 and r2.headers.get("Idempotent-Replayed") == "true"
    assert r1.json()["id"] == r2.json()["id"]
    assert len(_get(env, "/v1/parent/measures").json()["measures"]) == 1


# --- события интерфейса -----------------------------------------------------------------------------------------------
def _ui(env, events, **kw):
    return env.client.post("/v1/parent/ui-events", json={"events": events}, headers=env.parent_headers(key=None, **kw))


def test_ui_events_recorded_in_health(env):
    r = _ui(env, [{"name": "screen_opened", "screen": "home"}, {"name": "screen_opened", "screen": "new_measure"},
                  {"name": "measure_created"}, {"name": "form_abandoned", "screen": "confirm"},
                  {"name": "error", "screen": "new_measure", "code": "validation_error"}])
    assert r.status_code == 200 and r.json() == {"accepted": 5}
    with env.ctx.db.read() as con:
        m = health.summary(con)["miniapp"]
        f = health.summary(con)["features"]["miniapp"]
        assert con.execute("SELECT COUNT(*) FROM feature_event WHERE feature='miniapp' AND family_id=?", (env.family_id,)).fetchone()[0] == 5
    assert m["screens_opened"] == {"home": 1, "new_measure": 1} and m["measures_created"] == 1
    assert m["forms_abandoned"] == {"confirm": 1} and m["errors"] == {"validation_error": 1} and m["measure_forms_opened"] == 1
    assert f["success"] == 4 and f["failure"] == 1


def test_ui_events_auth_and_strictness(env):
    assert env.client.post("/v1/parent/ui-events", json={"events": [{"name": "measure_created"}]}).status_code == 401
    bad = [
        [{"name": "measure_created", "reason": "Ночная игра"}],           # лишнее поле (персональный текст)
        [{"name": "measure_created", "family_id": "x"}],
        [{"name": "unknown_event"}],
        [{"name": "screen_opened", "screen": "secret"}],
        [{"name": "error", "code": "Плохой код с пробелами"}],
        [{"name": "error", "code": "x" * 41}],
        [],
        [{"name": "measure_created"}] * 21,
    ]
    for events in bad:
        assert _ui(env, events).status_code == 422, events
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM feature_event WHERE feature='miniapp'").fetchone()[0] == 0


def test_ui_events_rate_limit(env):
    for _ in range(env.settings.ui_events_per_minute):
        assert _ui(env, [{"name": "measure_created"}]).status_code == 200
    r = _ui(env, [{"name": "measure_created"}])
    assert r.status_code == 429 and r.json()["error"] == "rate_limited"


def test_miniapp_error_flag(env):
    _ui(env, [{"name": "error", "code": "network"}] * 11)
    with env.ctx.db.read() as con:
        assert "miniapp_error_rate_high" in health.flags(con)
