import json
from datetime import timedelta

from conftest import idem
from ry007 import clock, signing


def _m(env, device, **kw):
    r = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"], **kw), headers=env.parent_headers())
    assert r.status_code == 201, r.text
    return r.json()


def _pk(env):
    r = env.client.get("/v1/public-key")
    assert r.status_code == 200
    return r.json()


def test_public_key_endpoint_matches_signer(env):
    info = _pk(env)
    assert info["algorithm"] == "Ed25519" and info["key_id"] == env.signer.key_id
    assert signing.b64u_decode(info["public_key"]) == env.signer.public_raw and "BEGIN PUBLIC KEY" in info["public_key_pem"]
    assert "PRIVATE" not in json.dumps(info)


def test_policy_signed_and_verifiable(env, device):
    m = _m(env, device)
    r = env.client.get("/v1/device/policy", headers=env.device_headers(device["device_token"]))
    body = r.json()
    pk = _pk(env)["public_key"]
    assert signing.verify(pk, body["envelope"], body["signature"])
    pol = json.loads(signing.b64u_decode(body["envelope"]))
    assert pol["device_id"] == device["device_id"] and pol["version"] == body["version"]
    assert [x["id"] for x in pol["measures"]] == [m["id"]]
    assert pol["server_time"] == body["server_time"] and pol["show_reasons"] is True
    assert pol["measures"][0]["reason"] == "Ночная игра вместо сна"
    assert "principle_ref" not in pol["measures"][0]


def test_policy_signature_breaks_on_tamper(env, device):
    _m(env, device)
    body = env.client.get("/v1/device/policy", headers=env.device_headers(device["device_token"])).json()
    pk = _pk(env)["public_key"]
    pol = json.loads(signing.b64u_decode(body["envelope"]))
    pol["measures"] = []   # злоумышленник снимает меры
    forged = signing.b64u_encode(json.dumps(pol, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode())
    assert not signing.verify(pk, forged, body["signature"])
    sig = bytearray(signing.b64u_decode(body["signature"]))
    sig[0] ^= 1
    assert not signing.verify(pk, body["envelope"], signing.b64u_encode(bytes(sig)))
    other = signing.signer_from_pem(signing.generate_private_pem())
    assert not signing.verify(signing.b64u_encode(other.public_raw), body["envelope"], body["signature"])
    assert not signing.verify(pk, body["envelope"], body["signature"], prefix=b"ry007/command/v1\n")  # домен подписи
    assert not signing.verify("!!!", body["envelope"], body["signature"])


def test_policy_version_changes_with_measures_and_expiry(env, device):
    t = device["device_token"]
    v0 = env.fetch_policy(t)["version"]
    m = _m(env, device, expires_at=clock.iso(clock.now() + timedelta(hours=1)))
    v1 = env.fetch_policy(t)["version"]
    assert v1 != v0 and env.fetch_policy(t)["version"] == v1
    with clock.frozen(clock.now() + timedelta(hours=2)):
        assert env.fetch_policy(t)["version"] == v0
    env.client.post(f"/v1/parent/measures/{m['id']}/revoke", json={}, headers=env.parent_headers())
    assert env.fetch_policy(t)["measures"] == []


def test_policy_only_own_device_measures(env, device):
    second = env.enroll_device("Второй")
    _m(env, device)
    assert env.fetch_policy(second["device_token"])["measures"] == []
    assert len(env.fetch_policy(device["device_token"])["measures"]) == 1


def test_show_reasons_false_removes_reason(env, device):
    _m(env, device)
    assert env.fetch_policy(device["device_token"])["measures"][0]["reason"]
    r = env.client.post("/v1/parent/family/settings", json={"show_reasons_to_teen": False}, headers=env.parent_headers())
    assert r.status_code == 200
    pol = env.fetch_policy(device["device_token"])
    assert pol["show_reasons"] is False and "reason" not in pol["measures"][0]
    assert "Ночная" not in json.dumps(pol, ensure_ascii=False)
    # родитель причину по-прежнему видит
    assert env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"][0]["reason"]
    assert env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()["family"]["show_reasons_to_teen"] is False
    env.client.post("/v1/parent/family/settings", json={"show_reasons_to_teen": True}, headers=env.parent_headers())
    assert "reason" in env.fetch_policy(device["device_token"])["measures"][0]
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.show_reasons_set'").fetchone()[0] == 2


def test_show_reasons_default_true(env):
    assert env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()["family"]["show_reasons_to_teen"] is True


def test_policy_without_signing_key_is_503(tmp_path):
    from fastapi.testclient import TestClient
    from ry007 import families
    from ry007.app import create_app
    from ry007.config import Settings
    app = create_app(Settings(env="test", db_path=tmp_path / "n.db", telegram_bot_token="1234567:" + "a" * 34))
    with TestClient(app) as c:
        assert c.get("/v1/public-key").status_code == 503


def test_signing_key_from_file(tmp_path):
    from ry007.config import Settings
    path = tmp_path / "k.pem"
    path.write_bytes(signing.generate_private_pem())
    s = signing.load_signer(Settings(signing_key_file=str(path)))
    assert s is not None and s.key_id.startswith("ry007-")
    assert signing.load_signer(Settings()) is None


def test_policy_updates_last_contact_and_health(env, device):
    env.fetch_policy(device["device_token"])
    with env.ctx.db.read() as con:
        assert con.execute("SELECT last_seen_at FROM device").fetchone()[0] is not None
    from ry007 import health
    with env.ctx.db.read() as con:
        assert health.summary(con)["features"]["policy"]["success"] == 1
    env.client.get("/v1/device/policy", headers={"Authorization": "Bearer ry7d_bad"})
    with env.ctx.db.read() as con:
        assert health.summary(con)["features"]["policy"]["failure_reasons"] == {"invalid_token": 1}
