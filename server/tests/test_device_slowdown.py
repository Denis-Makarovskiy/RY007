"""ADR-021: device_slowdown — замедление всего интернета телефона с суточным окном. Все данные выдуманные."""
from __future__ import annotations

import json
import sqlite3
import uuid
from datetime import UTC, datetime, timedelta
from zoneinfo import ZoneInfo

import pytest

from conftest import idem
from ry007 import advice, clock, measures, migrations, signing, slowdown, vpn
from ry007.errors import ApiError

NIGHT = {"start": "20:00", "end": "08:00"}
TZ = ZoneInfo("Europe/Belgrade")   # пояс семьи в фикстуре env (имя пояса, не данные семьи)


def params(**over):
    p = {"mode": "bandwidth", "kbps": 256, "daily_window": dict(NIGHT)}
    p.update(over)
    return p


def mk(env, device, *, p=None, minutes=60 * 24 * 3, **over):
    fields = dict(kind="device_slowdown", target_kind="device", target="", params=params() if p is None else p,
                  reason="Ночью интернет медленный: время для сна", expires_at=clock.iso(clock.now() + timedelta(minutes=minutes)))
    fields.update(over)
    body = env.new_measure(device["device_id"], **fields)
    return env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers())


def cfg(env, device) -> dict:
    r = env.client.get("/v1/device/vpn-config", headers=env.device_headers(device["device_token"]))
    assert r.status_code == 200, r.text
    return json.loads(signing.b64u_decode(r.json()["envelope"]))


def local(s: str) -> str:
    """UTC-строка -> «ГГГГ-ММ-ДД ЧЧ:ММ» по часам семьи."""
    return clock.parse_iso(s).astimezone(TZ).strftime("%Y-%m-%d %H:%M")


def pairs(c: dict) -> list[list[str]]:
    return c["controls"]["device_slowdowns"][0]["intervals"]


# --- проверка параметров ----------------------------------------------------------------------------------------------
@pytest.mark.parametrize("p,ok", [
    ({"mode": "bandwidth", "kbps": 256}, True),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00", "end": "08:00"}}, True),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "13:00", "end": "15:30"}}, True),
    ({"mode": "bandwidth", "kbps": 8}, True), ({"mode": "bandwidth", "kbps": 2048}, True),
    ({"mode": "bandwidth", "kbps": 7}, False), ({"mode": "bandwidth", "kbps": 2049}, False),
    ({"mode": "bandwidth", "kbps": True}, False), ({"mode": "bandwidth", "kbps": "256"}, False), ({"mode": "bandwidth"}, False),
    ({"mode": "latency", "delay_ms": 500}, False), ({"mode": "windows", "window_seconds": 30, "period_minutes": 5}, False),
    ({"kbps": 256}, False), ({"mode": "bandwidth", "kbps": 256, "extra": 1}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00", "end": "20:00"}}, False),   # start == end
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "24:00", "end": "08:00"}}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "8:00", "end": "09:00"}}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00"}}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00", "end": "08:00", "tz": "UTC"}}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": "20:00-08:00"}, False),
    ({"mode": "bandwidth", "kbps": 256, "daily_window": {"start": 20, "end": 8}}, False),
])
def test_params_validation(env, device, p, ok):
    r = mk(env, device, p=p)
    assert (r.status_code == 201) == ok, r.text
    if ok:
        m = r.json()
        assert m["kind"] == "device_slowdown" and m["target_kind"] == "device" and m["target"] == ""
        assert m["params"]["kbps"] == p["kbps"]


def test_target_must_be_device_and_empty(env, device):
    assert mk(env, device, target_kind="app", target="com.example.app").status_code == 422
    assert mk(env, device, target="com.example.app").status_code == 422
    assert mk(env, device, reason="").status_code == 422
    assert mk(env, device, minutes=60 * 24 * 31).status_code == 422   # срок не больше measure_max_days, как у других мер


def test_create_audited_with_reason_and_window(env, device):
    m = mk(env, device).json()
    with env.ctx.db.read() as con:
        a = con.execute("SELECT * FROM audit_log WHERE action='measure.create'").fetchone()
    d = json.loads(a["details_json"])
    assert a["object_id"] == m["id"] and a["actor_id"] == env.parent_id and a["reason"] == "Ночью интернет медленный: время для сна"
    assert d["kind"] == "device_slowdown" and d["params"]["daily_window"] == NIGHT


def test_create_is_idempotent(env, device):
    body = env.new_measure(device["device_id"], kind="device_slowdown", target_kind="device", target="", params=params())
    h = env.parent_headers(key=str(uuid.uuid4()))
    a = env.client.post("/v1/parent/measures", json=body, headers=h)
    b = env.client.post("/v1/parent/measures", json=body, headers=h)
    assert a.status_code == 201 and b.status_code == 201 and a.json()["id"] == b.json()["id"]
    with env.ctx.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM measure").fetchone()[0] == 1


# --- расписание: часовой пояс семьи, полночь, переход на летнее время -----------------------------------------------------
def test_midnight_crossing_in_family_tz_and_running_interval_included(env, device):
    with clock.frozen("2026-12-09T20:30:00Z"):   # 21:30 по Белграду (зима, +1)
        mk(env, device)
        c = cfg(env, device)
    item = c["controls"]["device_slowdowns"][0]
    assert item["kbps"] == 256 and item["id"] and item["expires_at"]
    # меру поставили в 21:30: вчерашней ночи нет, сегодняшняя идёт с момента создания (21:30) — а не «с 20:00»
    assert local(pairs(c)[0][0]) == "2026-12-09 21:30" and local(pairs(c)[0][1]) == "2026-12-10 08:00"
    assert local(pairs(c)[1][0]) == "2026-12-10 20:00" and local(pairs(c)[1][1]) == "2026-12-11 08:00"


def test_running_interval_started_before_now_is_not_clipped_by_now(env, device):
    with clock.frozen("2026-12-09T12:00:00Z"):
        mk(env, device)
    with clock.frozen("2026-12-10T05:00:00Z"):   # 06:00 по Белграду: ночь, начатая вчера, ещё идёт
        c = cfg(env, device)
    assert local(pairs(c)[0][0]) == "2026-12-09 20:00" and local(pairs(c)[0][1]) == "2026-12-10 08:00"


def test_window_inside_one_day(env, device):
    with clock.frozen("2026-12-09T08:00:00Z"):
        mk(env, device, p=params(daily_window={"start": "13:00", "end": "15:30"}))
        c = cfg(env, device)
    assert [(local(a), local(b)) for a, b in pairs(c)[:2]] == [("2026-12-09 13:00", "2026-12-09 15:30"),
                                                               ("2026-12-10 13:00", "2026-12-10 15:30")]


def test_dst_end_night_is_13_hours_and_spring_night_is_11(env, device):
    with clock.frozen("2026-10-23T10:00:00Z"):   # конец летнего времени в ЕС: 25.10.2026 в 03:00 -> 02:00
        mk(env, device, p=params())
        c = cfg(env, device)
    night = {local(a): (clock.parse_iso(b) - clock.parse_iso(a)) for a, b in pairs(c)}
    assert night["2026-10-24 20:00"] == timedelta(hours=13)   # переход назад: ночь на час длиннее
    assert night["2026-10-23 20:00"] == timedelta(hours=12)
    assert night["2026-10-25 20:00"] == timedelta(hours=12)
    # каждая ночь по местным часам 20:00-08:00, а в UTC начало смещается на час
    assert pairs(c)[1][0].endswith("T18:00:00Z") and pairs(c)[2][0].endswith("T19:00:00Z")


def test_spring_dst_night_is_11_hours(env, device):
    with clock.frozen("2027-03-26T10:00:00Z"):   # 28.03.2027 в 02:00 -> 03:00
        mk(env, device, p=params())
        c = cfg(env, device)
    night = {local(a): (clock.parse_iso(b) - clock.parse_iso(a)) for a, b in pairs(c)}
    assert night["2027-03-27 20:00"] == timedelta(hours=11)
    assert night["2027-03-28 20:00"] == timedelta(hours=12)


def test_intervals_clipped_by_expiry_and_horizon(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device, minutes=60 * 24 * 3 + 60 * 3)   # срок: 12.12 в 13:00 UTC
        c = cfg(env, device)
    ends = [clock.parse_iso(b) for _, b in pairs(c)]
    assert max(ends) <= clock.parse_iso(c["controls"]["device_slowdowns"][0]["expires_at"])
    assert len(pairs(c)) == 3   # ночи 9->10, 10->11, 11->12; 12.12 в 20:00 уже после срока
    with clock.frozen("2026-12-09T10:00:00Z"):   # горизонт 14 суток: мера на 30 суток отдаёт не больше ~15 отрезков
        mk(env, device, minutes=60 * 24 * 30)
        c2 = cfg(env, device)
    longest = max(c2["controls"]["device_slowdowns"], key=lambda x: len(x["intervals"]))
    assert 14 <= len(longest["intervals"]) <= slowdown.MAX_INTERVALS <= 64
    assert clock.parse_iso(longest["intervals"][-1][0]) < clock.now() + timedelta(days=slowdown.HORIZON_DAYS + 1)


def test_without_window_one_interval_from_creation_to_expiry(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        m = mk(env, device, p={"mode": "bandwidth", "kbps": 128}, minutes=600).json()
        c = cfg(env, device)
    assert pairs(c) == [["2026-12-09T10:00:00Z", m["expires_at"]]]
    with clock.frozen("2026-12-09T12:00:00Z"):   # значение не зависит от «сейчас» -> стабильная конфигурация
        assert pairs(cfg(env, device)) == pairs(c)


def test_config_stable_between_family_midnights_and_changes_after(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device, minutes=60 * 24 * 30)
        v1 = env.client.get("/v1/device/vpn-config", headers=env.device_headers(device["device_token"])).json()["content_version"]
    for t in ("2026-12-09T12:00:00Z", "2026-12-09T19:00:00Z", "2026-12-09T22:59:00Z"):   # весь день по Белграду (до 23:00Z), в т.ч. идущее окно
        with clock.frozen(t):
            v = env.client.get("/v1/device/vpn-config", headers=env.device_headers(device["device_token"])).json()["content_version"]
        assert v == v1, t
    with clock.frozen("2026-12-09T23:01:00Z"):   # полночь по часам семьи: горизонт и список отрезков сдвинулись
        v2 = env.client.get("/v1/device/vpn-config", headers=env.device_headers(device["device_token"])).json()["content_version"]
    assert v2 != v1


def test_revoked_or_expired_measure_leaves_config(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        m = mk(env, device, p={"mode": "bandwidth", "kbps": 256}, minutes=60).json()
        assert "device_slowdowns" in cfg(env, device)["controls"]
    with clock.frozen("2026-12-09T11:01:00Z"):
        assert "device_slowdowns" not in cfg(env, device)["controls"]
    with clock.frozen("2026-12-09T12:00:00Z"):
        m2 = mk(env, device, p={"mode": "bandwidth", "kbps": 256}).json()
        r = env.client.post(f"/v1/parent/measures/{m2['id']}/revoke", json={"reason": "хватит"}, headers=env.parent_headers())
        assert r.status_code == 200, r.text
        assert "device_slowdowns" not in cfg(env, device)["controls"]
    assert m["id"] != m2["id"]


def test_old_configs_keep_shape_without_device_slowdowns(env, device):
    c = cfg(env, device)
    assert c["controls"] == {"block_sites": [], "slowdowns": []}   # ключ появляется только вместе с мерой


def test_timezone_follows_family_setting(env, device):
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE family SET timezone='Pacific/Auckland' WHERE id=?", (env.family_id,))
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device)
        c = cfg(env, device)
    tz = ZoneInfo("Pacific/Auckland")
    assert any(clock.parse_iso(a).astimezone(tz).strftime("%H:%M") == "20:00" for a, _ in pairs(c))


# --- агент не затронут -------------------------------------------------------------------------------------------------
def test_agent_policy_does_not_contain_device_slowdown(env, device):
    before = env.fetch_policy(device["device_token"])
    assert before["measures"] == []
    mk(env, device)
    after = env.fetch_policy(device["device_token"])
    assert after["measures"] == [] and after["version"] == before["version"]   # старый агент и его версия политики те же
    other = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"]), headers=env.parent_headers())
    assert other.status_code == 201
    pol = env.fetch_policy(device["device_token"])
    assert [m["kind"] for m in pol["measures"]] == ["block_app"]


# --- обратная связь: расписание и «применено» -------------------------------------------------------------------------
def test_listing_shows_active_now_and_applied_unknown(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device)
        lst = env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"]
    s = lst[0]["schedule"]
    assert s["active_now"] is False and s["applied"] is None and s["next_change_at"] == "2026-12-09T19:00:00Z"
    with clock.frozen("2026-12-09T21:00:00Z"):   # 22:00 по Белграду: окно идёт, телефон ничего не сообщал
        s = env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"][0]["schedule"]
    assert s["active_now"] is True and s["applied"] == "unknown" and s["next_change_at"] == "2026-12-10T07:00:00Z"


def _agent_event(env, device, name):
    ev = {"type": "agent_event", "occurred_at": clock.iso(clock.now()), "name": name, "count": 12}
    r = env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202, r.text


def test_applied_true_after_phone_reports_shaping_in_current_window(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device)
    with clock.frozen("2026-12-09T18:30:00Z"):   # событие до начала окна (до 20:00 по Белграду): не считается
        _agent_event(env, device, "vpn_device_shaped")
    with clock.frozen("2026-12-09T19:30:00Z"):
        s = env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"][0]["schedule"]
        assert s["active_now"] is True and s["applied"] == "unknown"
        _agent_event(env, device, "vpn_device_shaped")
        s = env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"][0]["schedule"]
        assert s["applied"] is True
    with env.ctx.db.read() as con:   # счётчик учтён в здоровье агента как успех
        from ry007 import health
        assert health.summary(con)["features"]["agent"]["success_reasons"]["vpn_device_shaped"] == 24


def test_applied_false_when_fresh_state_says_vpn_app_missing(env, device):
    with clock.frozen("2026-12-09T10:00:00Z"):
        mk(env, device)
    with clock.frozen("2026-12-09T19:30:00Z"):
        ev = {"type": "device_state", "occurred_at": clock.iso(clock.now()), "battery_percent": 80, "charging": False,
              "network": "wifi", "vpn": {"route": "none", "app_installed": False, "state": "unknown"}}
        r = env.client.post("/v1/device/signals", json={"events": [ev]}, headers=env.device_headers(device["device_token"], key=True))
        assert r.status_code == 202, r.text
        s = env.client.get("/v1/parent/measures", headers=env.parent_headers(key=None)).json()["measures"][0]["schedule"]
    assert s["applied"] is False


# --- ИИ-помощник не предлагает ----------------------------------------------------------------------------------------
def test_ai_cannot_propose_device_slowdown(env, device):
    r = env.client.post("/v1/parent/principles", json={"text": "Ночью телефон для сна"}, headers=env.parent_headers())
    pid = r.json()["id"]
    with env.ctx.db.transaction() as con:
        with pytest.raises(ApiError) as e:
            advice.create(con, settings=env.settings, family_id=env.family_id, token_id="t", device_id=device["device_id"],
                          principle_id=pid, situation="с", why="п", consequences="к", kind="device_slowdown", target="",
                          params={"mode": "bandwidth", "kbps": 256}, duration_minutes=60, reason="р", evidence=[],
                          precedent_ids=[], client_ref="r1")
    assert e.value.error == "forbidden_kind"
    assert "device_slowdown" in measures.KINDS and "device_slowdown" in advice.lim.FORBIDDEN_KINDS


# --- MCP --------------------------------------------------------------------------------------------------------------
def test_mcp_measure_create_device_slowdown(env, mcp, device):
    args = {"device_id": device["device_id"], "kind": "device_slowdown", "target": "", "params": params(),
            "reason": "Ночью телефон спит: интернет медленный", "expires_in_minutes": 60 * 24 * 7, "parent_confirmed": True}
    err, out = mcp.call("measure_create", args)
    assert not err, out
    assert out["measure"]["kind"] == "device_slowdown" and out["measure"]["params"]["daily_window"] == NIGHT
    assert out["measure"]["schedule"]["applied"] in (None, "unknown")
    _, lst = mcp.call("measures_list", {"device_id": device["device_id"]})
    assert lst["measures"][0]["schedule"]["active_now"] in (True, False)
    err2, text = mcp.call("measure_create", {**args, "params": {"mode": "bandwidth", "kbps": 1}})
    assert err2 and "kbps" in text
    err3, _ = mcp.call("measure_create", {**args, "parent_confirmed": False})
    assert err3
    tools = {t["name"]: t for t in mcp.rpc("tools/list").json()["result"]["tools"]}
    assert "device_slowdown" in tools["measure_create"]["description"] and "daily_window" in tools["measure_create"]["description"]
    assert "device_slowdown" in json.dumps(tools["measure_create"]["inputSchema"])
    assert "device_slowdown" not in json.dumps(tools["advice_create"]["inputSchema"])   # ИИ: только родитель


def test_notify_texts_describe_device_slowdown():
    from ry007.notify import texts
    words = texts.measure_words("device_slowdown", "device", "", {"mode": "bandwidth", "kbps": 256, "daily_window": NIGHT})
    assert "замедление интернета" in words and "256" in words and "20:00" in words and "08:00" in words


# --- миграция 0018: CHECK(kind) расширен, данные и внешние ключи целы ----------------------------------------------------
def test_migration_0018_keeps_measures_and_foreign_keys(tmp_path):
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    old = tmp_path / "old"
    old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("*.sql"):
        if f.name < "0018":
            (old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, old)
    now = "2026-12-01T10:00:00Z"
    ins = [
        "INSERT INTO family(id, name, timezone, created_at) VALUES('f','Ф','UTC','%s')",
        "INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES('p','f',1,'М','%s')",
        "INSERT INTO teen(id, family_id, display_name, created_at) VALUES('t','f','П','%s')",
        "INSERT INTO device(id, family_id, teen_id, label, status, enrolled_at) VALUES('d','f','t','Тел','active','%s')",
        "INSERT INTO mcp_token(id, family_id, parent_id, token_hash, created_at) VALUES('k','f','p','h','%s')",
        "INSERT INTO principle(id, family_id, text, created_by_parent_id, created_at) VALUES('pr','f','правило','p','%s')",
        "INSERT INTO advice(id, family_id, token_id, device_id, principle_id, principle_text, situation, why, consequences, kind, "
        "target_kind, target, params_json, duration_minutes, reason, evidence_json, precedent_ids_json, client_ref, created_at, "
        "expires_at) VALUES('a','f','k','d','pr','п','с','п','к','block_app','app','com.example.x','{}',60,'р','[]','[]','r','%s','%s')",
    ]
    for sql in ins:
        con.execute(sql.replace("'%s')", f"'{now}')") if sql.count("%s") == 1 else sql % (now, now))
    con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                "expires_at, status, principle_id, advice_id) VALUES('m1','f','d','app','com.example.x','block_app','{}','р','parent',?,?, "
                "'active','pr','a')", (now, "2027-01-01T00:00:00Z"))
    con.execute("UPDATE advice SET measure_id='m1' WHERE id='a'")
    con.execute("INSERT INTO precedent(id, family_id, advice_id, measure_id, device_id, principle_id, principle_text, situation, decision, "
                "measure_kind, target_kind, target, created_at) VALUES('pc','f','a','m1','d','pr','п','с','changed','block_app','app','x',?)", (now,))
    con.commit()
    with pytest.raises(sqlite3.IntegrityError):   # до миграции новый вид меры не проходит
        con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                    "expires_at, status) VALUES('x','f','d','device','','device_slowdown','{}','р','parent',?,?,'active')", (now, now))
    assert migrations.run(con) == [18, 19]
    assert con.execute("SELECT id, kind, advice_id, principle_id FROM measure").fetchall()[0]["advice_id"] == "a"
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    assert con.execute("SELECT measure_id FROM advice").fetchone()[0] == "m1"
    assert {r["table"] for r in con.execute("PRAGMA foreign_key_list(advice)")} >= {"measure"}
    assert {r["table"] for r in con.execute("PRAGMA foreign_key_list(precedent)")} >= {"measure"}
    idx = {r["name"] for r in con.execute("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='measure'")}
    assert {"measure_device_idx", "measure_family_idx"} <= idx
    con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                "expires_at, status) VALUES('m2','f','d','device','','device_slowdown','{}','р','parent',?,?,'active')", (now, now))
    with pytest.raises(sqlite3.IntegrityError):   # прочие CHECK на месте
        con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                    "expires_at, status) VALUES('m3','f','d','device','','bogus','{}','р','parent',?,?,'active')", (now, now))
    assert con.execute("SELECT name FROM sqlite_master WHERE name='measure_new'").fetchone() is None


def test_intervals_function_is_pure_and_dst_correct():
    tz = ZoneInfo("Europe/Podgorica")
    now = datetime(2026, 10, 24, 12, 0, tzinfo=UTC)
    out = slowdown.intervals(created_at="2026-10-01T00:00:00Z", expires_at="2026-11-30T00:00:00Z", window=NIGHT, tz=tz, now=now)
    by_start = {a.astimezone(tz).strftime("%m-%d"): b - a for a, b in out}
    assert by_start["10-24"] == timedelta(hours=13) and by_start["10-23"] == timedelta(hours=12)
    assert slowdown.intervals(created_at="2026-10-01T00:00:00Z", expires_at="2026-11-30T00:00:00Z", window=NIGHT, tz=tz, now=now) == out
