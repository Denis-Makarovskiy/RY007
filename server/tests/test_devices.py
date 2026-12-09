import json
from datetime import timedelta

from conftest import idem
from ry007 import clock, health


def _code(env, key=None):
    h = env.parent_headers(key=key) if key else env.parent_headers()
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=h)
    assert r.status_code == 201, r.text
    return r.json()


def test_enroll_ok_and_code_single_use(env):
    code = _code(env)["code"]
    assert len(code.replace("-", "")) == 10
    r = env.client.post("/v1/device/enroll", json={"code": code, "untrusted_label": "Pixel", "agent_version": "0.1"}, headers=idem())
    assert r.status_code == 201
    body = r.json()
    assert body["device_token"].startswith("ry7d_") and body["family_id"] == env.family_id
    # код нельзя использовать второй раз (с другим ключом), в том числе в другом написании
    for variant in (code, code.lower().replace("-", " ")):
        r2 = env.client.post("/v1/device/enroll", json={"code": variant}, headers=idem())
        assert r2.status_code == 400 and r2.json()["error"] == "enroll_code_invalid"


def test_enroll_unknown_code_and_expiry(env):
    assert env.client.post("/v1/device/enroll", json={"code": "ZZZZZ-ZZZZZ"}, headers=idem()).status_code == 400
    code = _code(env)["code"]
    with clock.frozen(clock.now() + timedelta(seconds=env.settings.enroll_code_ttl_seconds + 1)):
        r = env.client.post("/v1/device/enroll", json={"code": code}, headers=idem())
        assert r.status_code == 410 and r.json()["error"] == "enroll_code_expired"
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM device").fetchone()[0] == 0


def test_code_and_token_stored_only_hashed(env):
    code = _code(env)["code"]
    token = env.client.post("/v1/device/enroll", json={"code": code}, headers=idem()).json()["device_token"]
    dump = "\n".join(env.ctx.db.connect().iterdump())
    assert token not in dump
    assert code not in dump and code.replace("-", "") not in dump
    with env.ctx.db.read() as con:
        row = con.execute("SELECT token_hash FROM device").fetchone()
    assert len(row["token_hash"]) == 64 and row["token_hash"] != token
    # и в журнале ключей идемпотентности секретов нет
    assert "ry7d_" not in dump


def test_enroll_replay_same_key_reissues_token_while_fresh(env):
    code = _code(env)["code"]
    k = idem()
    r1 = env.client.post("/v1/device/enroll", json={"code": code}, headers=k)
    r2 = env.client.post("/v1/device/enroll", json={"code": code}, headers=k)
    assert r1.json()["device_id"] == r2.json()["device_id"] and r1.json()["device_token"] != r2.json()["device_token"]
    # старый токен больше не действует, новый действует
    assert env.client.get("/v1/device/policy", headers=env.device_headers(r1.json()["device_token"])).status_code == 401
    assert env.client.get("/v1/device/policy", headers=env.device_headers(r2.json()["device_token"])).status_code == 200
    # после первого обращения повтор enroll отказывает
    r3 = env.client.post("/v1/device/enroll", json={"code": code}, headers=k)
    assert r3.status_code == 409 and r3.json()["error"] == "enroll_replay_refused"
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM device").fetchone()[0] == 1


def test_enroll_same_key_other_body_conflict(env):
    code = _code(env)["code"]
    k = idem()
    assert env.client.post("/v1/device/enroll", json={"code": code, "untrusted_label": "A"}, headers=k).status_code == 201
    assert env.client.post("/v1/device/enroll", json={"code": code, "untrusted_label": "B"}, headers=k).status_code == 409


def test_enroll_code_request_replay_gives_new_code_and_kills_old(env):
    h = env.parent_headers()
    c1 = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=h).json()
    c2 = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=h).json()
    assert c1["code"] != c2["code"]
    assert env.client.post("/v1/device/enroll", json={"code": c1["code"]}, headers=idem()).status_code in (400, 410)
    assert env.client.post("/v1/device/enroll", json={"code": c2["code"]}, headers=idem()).status_code == 201


def test_enroll_code_unknown_teen_404_and_extra_fields_rejected(env):
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": "nope"}, headers=env.parent_headers())
    assert r.status_code == 404
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id, "telegram_id": 1}, headers=env.parent_headers())
    assert r.status_code == 422


def test_enroll_rate_limit(env):
    env.ctx.enroll_limiter.limit = 3
    env.ctx.enroll_limiter.reset()
    codes = [env.client.post("/v1/device/enroll", json={"code": "AAAAA-AAAAA"}, headers=idem()).status_code for _ in range(5)]
    assert codes[:3] == [400, 400, 400] and codes[3:] == [429, 429]


def test_revoke_device(env, device):
    token = device["device_token"]
    assert env.client.get("/v1/device/policy", headers=env.device_headers(token)).status_code == 200
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={"reason": "потерян"}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json()["status"] == "revoked"
    r = env.client.get("/v1/device/policy", headers=env.device_headers(token))
    assert r.status_code == 401 and r.json()["error"] == "device_revoked"
    assert env.client.post("/v1/device/signals", json={"events": []}, headers=env.device_headers(token, key=True)).status_code in (401,)
    again = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={}, headers=env.parent_headers())
    assert again.status_code == 409
    listed = env.client.get("/v1/parent/devices", headers=env.parent_headers(key=None)).json()["devices"]
    assert listed[0]["status"] == "revoked"
    with env.ctx.db.read() as con:
        a = con.execute("SELECT actor_type, reason FROM audit_log WHERE action='device.revoke'").fetchone()
    assert (a["actor_type"], a["reason"]) == ("parent", "потерян")


def test_device_auth_rejects_missing_and_bad_tokens(env, device):
    assert env.client.get("/v1/device/policy").status_code == 401
    assert env.client.get("/v1/device/policy", headers={"Authorization": "Bearer ry7d_nope"}).status_code == 401
    assert env.client.get("/v1/device/policy", headers={"Authorization": "Basic abc"}).status_code == 401
    # токен родителя/пустой: не проходит
    assert env.client.get("/v1/device/policy", headers=env.device_headers("")).status_code == 401


def test_enroll_health_events(env):
    env.client.post("/v1/device/enroll", json={"code": "AAAAA-AAAAA"}, headers=idem())
    env.enroll_device()
    with env.ctx.db.read() as con:
        s = health.summary(con)
    e = s["features"]["enroll"]
    assert e["success"] == 1 and e["failure"] == 1 and e["failure_reasons"] == {"enroll_code_invalid": 1}
    assert s["enroll_funnel"]["codes_issued"] == 1 and s["enroll_funnel"]["codes_used"] == 1
