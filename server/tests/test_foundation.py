import sqlite3
import uuid
from datetime import UTC, datetime

import pytest

from conftest import OTHER_TG, PARENT_TG, idem, make_init_data
from ry007 import audit, clock, idempotency, migrations
from ry007.errors import ApiError


# --- clock ------------------------------------------------------------------------------------------------------------
def test_clock_frozen_and_nested():
    with clock.frozen("2026-12-09T10:00:00Z") as t:
        assert clock.now() == t and clock.iso(clock.now()) == "2026-12-09T10:00:00Z"
        with clock.frozen(datetime(2027, 1, 1, tzinfo=UTC)):
            assert clock.iso(clock.now()) == "2027-01-01T00:00:00Z"
        assert clock.iso(clock.now()) == "2026-12-09T10:00:00Z"
    assert clock.now().year >= 2026
    with pytest.raises(ValueError):
        with clock.frozen(datetime(2027, 1, 1)):
            pass


# --- миграции ---------------------------------------------------------------------------------------------------------
def test_migrations_idempotent_and_checksum(tmp_path):
    d = tmp_path / "m"
    d.mkdir()
    (d / "0001_a.sql").write_text("CREATE TABLE a(x INTEGER);\n")
    con = sqlite3.connect(tmp_path / "x.db")
    assert migrations.run(con, d) == [1]
    assert migrations.run(con, d) == []
    (d / "0001_a.sql").write_text("CREATE TABLE a(x INTEGER, y INTEGER);\n")
    with pytest.raises(RuntimeError):
        migrations.run(con, d)


def test_migrations_failed_one_rolls_back(tmp_path):
    d = tmp_path / "m"
    d.mkdir()
    (d / "0001_a.sql").write_text("CREATE TABLE a(x INTEGER);\nINSERT INTO nope VALUES(1);\n")
    con = sqlite3.connect(tmp_path / "x.db")
    with pytest.raises(sqlite3.Error):
        migrations.run(con, d)
    assert con.execute("SELECT COUNT(*) FROM sqlite_master WHERE name='a'").fetchone()[0] == 0


# --- аудит ------------------------------------------------------------------------------------------------------------
def test_audit_append_only(env):
    with env.ctx.db.transaction() as con:
        aid = audit.write(con, family_id=env.family_id, actor_type="parent", actor_id=env.parent_id, action="x.y",
                          reason="почему", principle_ref="p-1", details={"a": 1})
    with env.ctx.db.read() as con:
        row = con.execute("SELECT * FROM audit_log WHERE id=?", (aid,)).fetchone()
        assert (row["reason"], row["principle_ref"]) == ("почему", "p-1")
        with pytest.raises(sqlite3.IntegrityError):
            con.execute("UPDATE audit_log SET action='z' WHERE id=?", (aid,))
        with pytest.raises(sqlite3.IntegrityError):
            con.execute("DELETE FROM audit_log WHERE id=?", (aid,))
    with pytest.raises(ValueError):
        audit.write(None, family_id=None, actor_type="nobody", actor_id=None, action="x")


# --- идемпотентность --------------------------------------------------------------------------------------------------
def test_idempotency_service_replay_and_conflict(env):
    key = str(uuid.uuid4())
    calls = []
    with env.ctx.db.transaction() as con:
        r1 = idempotency.execute(con, scope="s", key=key, body={"a": 1}, endpoint="POST /x",
                                 handler=lambda: (calls.append(1) or (201, {"v": 1})))
        r2 = idempotency.execute(con, scope="s", key=key, body={"a": 1}, endpoint="POST /x",
                                 handler=lambda: (calls.append(1) or (201, {"v": 2})))
        assert (r1.replayed, r2.replayed, r2.body, r2.status_code) == (False, True, {"v": 1}, 201)
        with pytest.raises(ApiError) as e:
            idempotency.execute(con, scope="s", key=key, body={"a": 2}, endpoint="POST /x", handler=lambda: (201, {}))
        assert e.value.status == 409
        with pytest.raises(ApiError):   # другой эндпоинт с тем же ключом
            idempotency.execute(con, scope="s", key=key, body={"a": 1}, endpoint="POST /y", handler=lambda: (201, {}))
    assert len(calls) == 1


def test_idempotency_http_replay_and_conflict(env):
    body = env.new_measure(env.enroll_device()["device_id"])
    h = env.parent_headers()
    r1 = env.client.post("/v1/parent/measures", json=body, headers=h)
    r2 = env.client.post("/v1/parent/measures", json=body, headers=h)
    assert r1.status_code == r2.status_code == 201 and r1.json() == r2.json()
    assert r2.headers["Idempotent-Replayed"] == "true"
    assert len(env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"]) == 1
    body2 = {**body, "reason": "Другая причина"}
    r3 = env.client.post("/v1/parent/measures", json=body2, headers=h)
    assert r3.status_code == 409 and r3.json()["error"] == "idempotency_key_reused"


def test_idempotency_key_required_and_must_be_uuid(env):
    dev = env.enroll_device()
    body = env.new_measure(dev["device_id"])
    no_key = env.parent_headers(key=None)
    assert env.client.post("/v1/parent/measures", json=body, headers=no_key).status_code == 400
    bad = env.parent_headers(key="not-a-uuid")
    assert env.client.post("/v1/parent/measures", json=body, headers=bad).status_code == 422
    # для устройства тоже
    r = env.client.post("/v1/device/signals", json={"events": []}, headers=env.device_headers(dev["device_token"]))
    assert r.status_code in (400, 422)


def test_failed_request_does_not_burn_key(env):
    dev = env.enroll_device()
    h = env.parent_headers()
    bad = env.new_measure(dev["device_id"], reason="  ")
    assert env.client.post("/v1/parent/measures", json=bad, headers=h).status_code == 422
    good = env.new_measure(dev["device_id"])
    assert env.client.post("/v1/parent/measures", json=good, headers=h).status_code == 201


def test_dev_endpoint_creates_family_idempotently(env):
    k = idem()
    body = {"name": "Другая", "timezone": "UTC", "parent_telegram_user_id": 700555}
    r1 = env.client.post("/dev/families", json=body, headers=k)
    r2 = env.client.post("/dev/families", json=body, headers=k)
    assert r1.status_code == 201 and r1.json() == r2.json()
    assert env.client.post("/dev/families", json={**body, "timezone": "Mars/Base"}, headers=idem()).status_code == 422
    assert env.client.post("/dev/families", json=body, headers=idem()).status_code == 409   # аккаунт уже занят


def test_dev_endpoints_off_by_default_and_refused_in_prod(tmp_path):
    from fastapi.testclient import TestClient
    from ry007.app import create_app
    from ry007.config import Settings
    app = create_app(Settings(env="test", db_path=tmp_path / "a.db"))
    assert TestClient(app).post("/dev/families", json={}, headers=idem()).status_code == 404
    with pytest.raises(RuntimeError):
        create_app(Settings(env="prod", db_path=tmp_path / "b.db", dev_endpoints=True))


# --- авторизация родителя ---------------------------------------------------------------------------------------------
def test_parent_auth_ok_and_forged_rejected(env):
    r = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None))
    assert r.status_code == 200 and r.json()["family"]["id"] == env.family_id
    assert env.client.get("/v1/parent/me").status_code == 401
    forged = {"X-Telegram-Init-Data": make_init_data(env.settings.telegram_bot_token, PARENT_TG, tamper=True)}
    assert env.client.get("/v1/parent/me", headers=forged).json()["error"] == "init_data_invalid"
    wrong_token = {"X-Telegram-Init-Data": make_init_data("7654321:" + "a" * 34, PARENT_TG)}
    assert env.client.get("/v1/parent/me", headers=wrong_token).status_code == 401
    for junk in ("", "hash=1", "a=b&a=c", "%D0%BA=1", "x" * 5000):
        assert env.client.get("/v1/parent/me", headers={"X-Telegram-Init-Data": junk}).status_code == 401
    # не-ASCII в hash не даёт 500
    good = make_init_data(env.settings.telegram_bot_token, PARENT_TG).replace("hash=", "hash=%D1%8F")
    assert env.client.get("/v1/parent/me", headers={"X-Telegram-Init-Data": good}).status_code == 401


def test_parent_auth_unknown_account_and_expiry(env):
    assert env.client.get("/v1/parent/me", headers=env.parent_headers(OTHER_TG, key=None)).status_code == 403
    old = int(clock.now().timestamp()) - env.settings.init_data_max_age_seconds - 5
    r = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None, auth_date=old))
    assert r.status_code == 401 and r.json()["error"] == "init_data_expired"
    future = int(clock.now().timestamp()) + 3600
    assert env.client.get("/v1/parent/me", headers=env.parent_headers(key=None, auth_date=future)).status_code == 401
    # время решает серверные часы: при замороженном «завтра» вчерашний initData устарел
    h = env.parent_headers(key=None)
    from datetime import timedelta
    with clock.frozen(clock.now() + timedelta(days=2)):
        assert env.client.get("/v1/parent/me", headers=h).json()["error"] == "init_data_expired"


def test_telegram_id_in_body_not_trusted(env):
    dev = env.enroll_device()
    # чужой аккаунт (не привязан) с телом, где указан id настоящего родителя
    body = {**env.new_measure(dev["device_id"]), "telegram_id": PARENT_TG, "created_by": "ai", "family_id": env.family_id}
    h = env.parent_headers(OTHER_TG)
    assert env.client.post("/v1/parent/measures", json=body, headers=h).status_code == 403
    # настоящий родитель: лишние поля отвергаются, а не принимаются
    r = env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers())
    assert r.status_code == 422
    assert "telegram_id" not in r.text or "problems" in r.text


def test_parent_cannot_touch_other_family(env):
    other = env.client.post("/dev/families", json={"name": "Чужая", "parent_telegram_user_id": OTHER_TG}, headers=idem()).json()
    other_h = env.parent_headers(OTHER_TG)
    r = env.client.post("/v1/parent/devices/enroll-codes", json={"teen_id": env.teen_id}, headers=other_h)
    assert r.status_code == 404
    dev = env.enroll_device()
    body = env.new_measure(dev["device_id"])
    assert env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers(OTHER_TG)).status_code == 404
    assert other["family_id"] != env.family_id
    assert env.client.get(f"/v1/parent/devices/{dev['device_id']}/state", headers=env.parent_headers(OTHER_TG, key=None)).status_code == 404
