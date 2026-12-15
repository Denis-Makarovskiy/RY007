"""ADR-012: код доступа к приложению (солёный хеш в подписанной политике), ID защиты от сброса по семье, статус на телефоне,
уведомление о блокировке после неверных вводов. Все данные выдуманные."""
from __future__ import annotations

import asyncio
import json
import sqlite3
import uuid
from pathlib import Path

from conftest import FakeSender, PARENT_TG, idem
from ry007 import access_code, clock, frp, health, signing
from ry007.config import Settings
from ry007.notify import outbox

CODE = "482913"
IDS = ["200000000000000011", "200000000000000012"]


def _set(env, code=CODE, key=None):
    h = env.parent_headers(key=key or "new")
    return env.client.post("/v1/parent/family/access-code", json={"code": code}, headers=h), h["Idempotency-Key"]


def _post_state(env, device, **fields):
    ev = {"type": "device_state", "occurred_at": clock.iso(clock.now()), "battery_percent": 50, "charging": False, "network": "wifi", **fields}
    r = env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202, r.text


def _state(env, device):
    r = env.client.get(f"/v1/parent/devices/{device['device_id']}/state", headers=env.parent_headers(key=None))
    assert r.status_code == 200, r.text
    return r.json()


def test_no_code_no_section(env, device):
    assert "access_code" not in env.fetch_policy(device["device_token"]).get("device", {})


def test_set_code_goes_to_signed_envelope_as_salted_hash(env, device):
    r, _ = _set(env)
    assert r.status_code == 200 and r.json()["set"] is True
    assert CODE not in r.text
    pol = env.fetch_policy(device["device_token"])
    rec = pol["device"]["access_code"]
    assert set(rec) == {"alg", "iter", "salt", "hash"} and rec["alg"] == "pbkdf2-sha256" and rec["iter"] >= 100000
    assert len(signing.b64u_decode(rec["salt"])) == 16
    assert access_code.verify_record(CODE, rec) and not access_code.verify_record("000000", rec)
    assert CODE not in json.dumps(pol)
    # версия политики от кода не зависит
    v1 = pol["version"]
    _set(env, "1234")
    assert env.fetch_policy(device["device_token"])["version"] == v1


def test_code_never_stored_or_audited_in_plain(env, device):
    r, key = _set(env)
    assert r.status_code == 200
    with env.ctx.db.read() as con:
        dump = "\n".join(str(tuple(row)) for t in ("family_access_code", "audit_log", "idempotency_keys", "feature_event")
                         for row in con.execute(f"SELECT * FROM {t}"))
        assert CODE not in dump
        rec = access_code.get(con, env.family_id)
        assert rec["hash"] != CODE and rec["iter"] >= 100000
        a = con.execute("SELECT action, actor_id, details_json FROM audit_log WHERE action='family.access_code_set'").fetchone()
        assert a["actor_id"] == env.parent_id
        # идемпотентный повтор: тот же ответ, второй записи аудита нет
        r2 = env.client.post("/v1/parent/family/access-code", json={"code": CODE}, headers=env.parent_headers(key=key))
        assert r2.status_code == 200 and r2.headers["Idempotent-Replayed"] == "true"
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action LIKE 'family.access_code_%'").fetchone()[0] == 1
    # тот же ключ с другим кодом: конфликт, а не тихий успех
    r3 = env.client.post("/v1/parent/family/access-code", json={"code": "999999"}, headers=env.parent_headers(key=key))
    assert r3.status_code == 409


def test_change_gives_new_salt_and_audits_change(env, device):
    _set(env)
    a = env.fetch_policy(device["device_token"])["device"]["access_code"]
    _set(env)
    b = env.fetch_policy(device["device_token"])["device"]["access_code"]
    assert a["salt"] != b["salt"] and a["hash"] != b["hash"]
    with env.ctx.db.read() as con:
        acts = [r[0] for r in con.execute("SELECT action FROM audit_log WHERE action LIKE 'family.access_code_%' ORDER BY rowid")]
    assert acts == ["family.access_code_set", "family.access_code_changed"]


def test_bad_codes_rejected_without_echo(env):
    for bad in ("123", "123456789", "12ab56", "", " 1234", "١٢٣٤"):
        r, _ = _set(env, bad)
        assert r.status_code == 422, bad
        body = r.json()
        body.pop("request_id", None)   # случайный id запроса может содержать «123»: проверяем только ответ без него
        assert bad.strip() == "" or bad not in str(body)
    with env.ctx.db.read() as con:
        assert access_code.get(con, env.family_id) is None


def test_requires_key_and_parent(env):
    r = env.client.post("/v1/parent/family/access-code", json={"code": CODE}, headers=env.parent_headers(key=None))
    assert r.status_code == 400
    r = env.client.post("/v1/parent/family/access-code", json={"code": CODE})
    assert r.status_code in (401, 403)
    r = env.client.post("/v1/parent/family/access-code", json={"code": CODE, "family_id": "x"}, headers=env.parent_headers())
    assert r.status_code == 422   # лишние поля запрещены


def test_remove_code(env, device):
    _set(env)
    h = env.parent_headers()
    r = env.client.post("/v1/parent/family/access-code/remove", headers=h)
    assert r.status_code == 200 and r.json()["set"] is False
    assert "access_code" not in env.fetch_policy(device["device_token"]).get("device", {})
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.access_code_removed'").fetchone()[0] == 1
    # повтор тем же ключом не пишет аудит второй раз
    env.client.post("/v1/parent/family/access-code/remove", headers=h)
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM audit_log WHERE action='family.access_code_removed'").fetchone()[0] == 1


def test_other_family_parent_cannot_touch_code(env, device):
    # чужой Telegram-аккаунт не привязан к семье: 403, код не меняется
    r = env.client.post("/v1/parent/family/access-code", json={"code": CODE}, headers=env.parent_headers(user_id=PARENT_TG + 99))
    assert r.status_code == 403
    with env.ctx.db.read() as con:
        assert access_code.get(con, env.family_id) is None


def test_protection_view_shows_only_whether_set_and_masked_ids(env):
    r = env.client.get("/v1/parent/family/protection", headers=env.parent_headers(key=None)).json()
    assert r["access_code"]["set"] is False and r["frp"]["count"] == 0
    _set(env)
    env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": IDS}, headers=env.parent_headers())
    r = env.client.get("/v1/parent/family/protection", headers=env.parent_headers(key=None))
    body = r.json()
    assert body["access_code"]["set"] is True and "hash" not in r.text and "salt" not in r.text
    assert body["frp"]["accounts"] == ["…0011", "…0012"]
    assert IDS[0] not in r.text


# --- FRP по семье -----------------------------------------------------------------------------------------------------
def test_family_frp_ids_in_envelope_merged_with_env(env, device, tmp_path):
    r = env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": IDS + [IDS[0]]}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json() == {"count": 2}
    assert env.fetch_policy(device["device_token"])["device"]["frp_accounts"] == IDS
    # окружение сервера добавляется после семейных, без повторов, не больше 5
    s = Settings(frp_account_ids=f"{IDS[1]},300000000000000001,300000000000000002,300000000000000003,300000000000000004")
    assert frp.merged(s, IDS) == IDS + ["300000000000000001", "300000000000000002", "300000000000000003"]
    assert frp.merged(Settings(frp_account_ids="not-id"), IDS) == IDS   # негодное окружение игнорируем
    assert frp.section(Settings(), []) is None


def test_family_frp_validation_and_clear(env, device):
    for bad in (["abc123"], ["1234"], ["owner-account-name"], [str(10000 + i) for i in range(6)], []):
        r = env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": bad}, headers=env.parent_headers())
        assert r.status_code == 422, bad
        assert "owner-account-name" not in r.text
    env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": IDS}, headers=env.parent_headers())
    r = env.client.post("/v1/parent/family/frp-accounts/clear", headers=env.parent_headers())
    assert r.status_code == 200
    assert "access_code" not in env.fetch_policy(device["device_token"]).get("device", {})
    with env.ctx.db.read() as con:
        audit_rows = "\n".join(str(tuple(x)) for x in con.execute("SELECT * FROM audit_log"))
        keys = "\n".join(str(tuple(x)) for x in con.execute("SELECT * FROM idempotency_keys"))
        fe = "\n".join(str(tuple(x)) for x in con.execute("SELECT * FROM feature_event"))
    for i in IDS:
        assert i not in audit_rows and i not in keys and i not in fe
    assert "family.frp_accounts_set" in audit_rows and "family.frp_accounts_cleared" in audit_rows


def test_frp_and_code_share_device_section(env, device):
    _set(env)
    env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": IDS}, headers=env.parent_headers())
    dv = env.fetch_policy(device["device_token"])["device"]
    assert set(dv) == {"access_code", "collect", "frp_accounts", "location", "red_flags"}


# --- статус на телефоне -----------------------------------------------------------------------------------------------
def test_phone_status_unknown_pending_applied_removed(env, device):
    assert _state(env, device)["phone"]["access_code"]["status"] == "unknown"   # данных нет
    _set(env)
    _post_state(env, device)   # старый агент: поля нет
    assert _state(env, device)["phone"]["access_code"]["status"] == "unknown"
    _post_state(env, device, access_code="none")
    assert _state(env, device)["phone"]["access_code"]["status"] == "pending"
    with env.ctx.db.read() as con:
        ref = access_code.ref_of(access_code.get(con, env.family_id)["salt"])
    _post_state(env, device, access_code="set", access_code_ref="zzzzzzzz")   # старый код
    assert _state(env, device)["phone"]["access_code"]["status"] == "pending"
    _post_state(env, device, access_code="set", access_code_ref=ref)
    st = _state(env, device)["phone"]["access_code"]
    assert st["status"] == "applied" and "hash" not in json.dumps(st)
    env.client.post("/v1/parent/family/access-code/remove", headers=env.parent_headers())
    assert _state(env, device)["phone"]["access_code"]["status"] == "pending_removal"
    _post_state(env, device, access_code="none")
    assert _state(env, device)["phone"]["access_code"]["status"] == "none"
    _post_state(env, device, frp="on")
    assert _state(env, device)["phone"]["frp"] == "on"


def test_flag_when_code_not_applied_for_a_day(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        _set(env)
        _post_state(env, device, access_code="none")
        with env.ctx.db.read() as con:
            assert "access_code_not_applied" not in health.flags(con)
        with clock.frozen("2026-12-10T11:00:00Z"):
            _post_state(env, device, access_code="none")
            with env.ctx.db.read() as con:
                assert "access_code_not_applied" in health.flags(con)


# --- события ----------------------------------------------------------------------------------------------------------
def _agent(device_env, device, name, count=1, reason=None):
    ev = {"type": "agent_event", "occurred_at": clock.iso(clock.now()), "name": name, "count": count}
    if reason:
        ev["reason"] = reason
    r = device_env.client.post("/v1/device/signals", json={"events": [ev]}, headers=device_env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202, r.text


def test_lockout_notifies_parent_and_counts_use(env, device):
    _agent(env, device, "access_code_ok")
    _agent(env, device, "access_code_lockout", count=5)
    sender = FakeSender()
    asyncio.run(outbox.flush(env.ctx.db, sender))
    assert len(sender.sent) == 1
    chat, text = sender.sent[0]
    assert chat == PARENT_TG and "5 раз ввели неверный код к RY007" in text and "Подросток" in text
    with env.ctx.db.read() as con:
        f = health.summary(con)["features"]["access_code"]
    assert f["success_reasons"]["unlock_ok"] == 1 and f["success_reasons"]["lockout"] == 5


def test_bad_params_is_failure_and_old_event_names_unchanged(env, device):
    _agent(env, device, "access_code_bad_params")
    _agent(env, device, "access_code_applied")
    with env.ctx.db.read() as con:
        s = health.summary(con)["features"]
    assert s["access_code"]["failure_reasons"] == {"bad_params": 1}
    assert s["agent"]["success_reasons"]["access_code_applied"] == 1


def test_bad_state_values_rejected(env, device):
    ev = {"type": "device_state", "occurred_at": clock.iso(clock.now()), "battery_percent": 5, "charging": False, "network": "wifi",
          "access_code": "yes"}
    r = env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 422
    ev = {**ev, "access_code": "set", "access_code_ref": "bad ref!"}
    assert env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True)).status_code == 422


def test_frp_flag_also_for_family_ids_without_env(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        env.client.post("/v1/parent/family/frp-accounts", json={"account_ids": IDS}, headers=env.parent_headers())
        _post_state(env, device, frp="failed")
        with clock.frozen("2026-12-09T11:10:00Z"):
            _post_state(env, device, frp="failed")
            with env.ctx.db.read() as con:
                assert "frp_not_active" in health.flags(con)   # окружение не задано, но ID есть у семьи
            env.client.post("/v1/parent/family/frp-accounts/clear", headers=env.parent_headers())
            with env.ctx.db.read() as con:
                assert "frp_not_active" not in health.flags(con)
