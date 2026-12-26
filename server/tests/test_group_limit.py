"""ADR-023: group_limit — общий дневной лимит на развлечения с подменой на Duolingo. Все данные выдуманные."""
from __future__ import annotations

import json
import sqlite3
import uuid
from datetime import timedelta
from zoneinfo import ZoneInfo

import pytest

from conftest import idem
from ry007 import advice, clock, group_limit, health, measures, migrations, outcomes
from ry007.notify import texts

TZ = ZoneInfo("Europe/Belgrade")   # пояс семьи в фикстуре env (имя пояса, не данные семьи)
NOON = "2026-12-09T11:00:00Z"      # 12:00 по Белграду
DAY = "2026-12-09"


def mk(env, device, *, p=None, minutes=60 * 24 * 20, **over):
    fields = dict(kind="group_limit", target_kind="device", target="", params={"minutes": 30} if p is None else p,
                  reason="Не больше получаса развлечений в день", expires_at=clock.iso(clock.now() + timedelta(minutes=minutes)))
    fields.update(over)
    body = env.new_measure(device["device_id"], **fields)
    return env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers())


def section(env, device) -> dict | None:
    return env.fetch_policy(device["device_token"]).get("device", {}).get("group_limit")


def listed(env) -> list[dict]:
    r = env.client.get("/v1/parent/measures", headers=env.parent_headers())
    assert r.status_code == 200, r.text
    return r.json()["measures"]


def ev(type_: str, **over) -> dict:
    return {"type": type_, "occurred_at": clock.iso(clock.now()), "event_id": str(uuid.uuid4()), **over}


def prog(mid: str, used, *, redirects=0, access="ok", day=DAY, **over) -> dict:
    return ev("group_limit_progress", **{"measure_id": mid, "day": day, "limit_s": 1800, "used_s": used, "access": access,
                                         "redirects": redirects, "apps": [{"untrusted_package": "com.example.game", "seconds": 60}], **over})


def redirect(mid: str, outcome="opened", day=DAY, **over) -> dict:
    return ev("group_limit_redirect", **{"measure_id": mid, "day": day, "used_s": 1800, "untrusted_package": "com.example.game",
                                         "outcome": outcome, **over})


def send(env, device, *events):
    return env.client.post("/v1/device/signals", json={"events": list(events)},
                           headers=env.device_headers(device["device_token"], key=True))


def flags(env) -> list[str]:
    with env.ctx.db.read() as con:
        return health.flags(con)


def reasons(env) -> set[tuple[str, str]]:
    with env.ctx.db.read() as con:
        return {(r["outcome"], r["reason"]) for r in con.execute("SELECT outcome, reason FROM feature_event WHERE feature='group_limit'")}


# --- параметры ----------------------------------------------------------------------------------------------------------
def test_defaults_are_filled_and_stored(env, device):
    r = mk(env, device)
    assert r.status_code == 201, r.text
    p = r.json()["params"]
    assert p == {"minutes": 30, "redirect_package": "com.duolingo", "auto_categories": ["game", "video"],
                 "packages": list(group_limit.DEFAULT_PACKAGES), "exclude": []}


def test_default_group_contents():
    pk = set(group_limit.DEFAULT_PACKAGES)
    assert len(pk) == len(group_limit.DEFAULT_PACKAGES) <= group_limit.PACKAGES_MAX
    assert {"com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "org.telegram.messenger", "com.facebook.katana",
            "com.facebook.lite", "com.instagram.android", "com.google.android.youtube"} <= pk
    assert not pk & {"com.whatsapp", "com.facebook.orca", "com.android.chrome", "com.android.vending", "com.duolingo",
                     "ru.yandex.telemost"}


@pytest.mark.parametrize("p,ok", [
    ({"minutes": 1}, True), ({"minutes": 600}, True), ({"minutes": 0}, False), ({"minutes": 601}, False), ({}, False),
    ({"minutes": True}, False), ({"minutes": "30"}, False), ({"minutes": 30, "extra": 1}, False),
    ({"minutes": 30, "auto_categories": []}, True), ({"minutes": 30, "auto_categories": ["game"]}, True),
    ({"minutes": 30, "auto_categories": ["social"]}, False), ({"minutes": 30, "auto_categories": "game"}, False),
    ({"minutes": 30, "packages": ["com.example.a"] * 100}, True),                               # повторы убираются
    ({"minutes": 30, "packages": [f"com.example.a{i}" for i in range(60)]}, True),
    ({"minutes": 30, "packages": [f"com.example.a{i}" for i in range(61)]}, False),
    ({"minutes": 30, "exclude": [f"com.example.a{i}" for i in range(30)]}, True),
    ({"minutes": 30, "exclude": [f"com.example.a{i}" for i in range(31)]}, False),
    ({"minutes": 30, "packages": [f"com.{'a' * 200}{i}" for i in range(60)]}, True),            # длинные списки проходят
    ({"minutes": 30, "packages": ["без точки"]}, False), ({"minutes": 30, "packages": ["com.example.a\n"]}, False),
    ({"minutes": 30, "packages": "com.example.a"}, False), ({"minutes": 30, "exclude": [1]}, False),
    ({"minutes": 30, "redirect_package": "bad"}, False), ({"minutes": 30, "redirect_package": None}, False),
    ({"minutes": 30, "redirect_package": "org.telegram.messenger"}, False),                     # есть в списке по умолчанию
    ({"minutes": 30, "redirect_package": "com.example.learn", "packages": ["com.example.learn"]}, False),
    ({"minutes": 30, "redirect_package": "com.example.learn"}, True),
])
def test_params_validation(env, device, p, ok):
    r = mk(env, device, p=p)
    assert (r.status_code == 201) == ok, r.text
    if ok:
        got = r.json()["params"]
        assert len(got["packages"]) == len(set(got["packages"]))


def test_other_kinds_keep_short_params_limit(env, device):
    assert mk(env, device, kind="block_device", p={"x": "a" * 1100}).status_code == 422


def test_target_must_be_device_and_empty(env, device):
    assert mk(env, device, target_kind="app", target="com.example.app").status_code == 422
    assert mk(env, device, target="com.example.app").status_code == 422
    assert mk(env, device, minutes=60 * 24 * 31).status_code == 422


def test_only_one_active_per_device(env, device):
    with clock.frozen(NOON):
        first = mk(env, device, minutes=60).json()
        r = mk(env, device, p={"minutes": 60})
        assert r.status_code == 409 and r.json()["error"] == "conflict", r.text
        assert mk(env, env.enroll_device("Второй")).status_code == 201        # другое устройство — можно
    with clock.frozen("2026-12-09T12:30:00Z"):                               # первая истекла
        second = mk(env, device)
        assert second.status_code == 201, second.text
        sid = second.json()["id"]
        assert env.client.post(f"/v1/parent/measures/{sid}/revoke", json={}, headers=env.parent_headers()).status_code == 200
        assert mk(env, device).status_code == 201                            # снята — можно снова
    assert first["id"] != sid


def test_idempotent_and_audited(env, device):
    body = env.new_measure(device["device_id"], kind="group_limit", target_kind="device", target="", params={"minutes": 30})
    h = env.parent_headers(key=str(uuid.uuid4()))
    a = env.client.post("/v1/parent/measures", json=body, headers=h)
    b = env.client.post("/v1/parent/measures", json=body, headers=h)
    assert a.status_code == 201 and b.status_code == 201 and a.json()["id"] == b.json()["id"]
    with env.ctx.db.read() as con:
        rows = con.execute("SELECT * FROM audit_log WHERE action='measure.create'").fetchall()
    assert len(rows) == 1 and rows[0]["actor_id"] == env.parent_id
    assert json.loads(rows[0]["details_json"])["params"]["minutes"] == 30


# --- раздел политики ----------------------------------------------------------------------------------------------------
def test_section_content_and_absence_from_measures_version_and_vpn(env, device):
    with clock.frozen(NOON):
        before = env.fetch_policy(device["device_token"])
        assert "group_limit" not in before.get("device", {})
        m = mk(env, device).json()
        pol = env.fetch_policy(device["device_token"])
        assert pol["measures"] == [] and pol["version"] == before["version"]
        s = pol["device"]["group_limit"]
        assert set(s) == {"id", "rev", "minutes", "redirect_package", "auto_categories", "packages", "exclude", "expires_at",
                          "reason", "days"}
        assert s["id"] == m["id"] and s["minutes"] == 30 and s["expires_at"] == m["expires_at"] and len(s["rev"]) == 16
        assert s["reason"] == "Не больше получаса развлечений в день"
        assert len(s["days"]) == 14
        assert s["days"][0] == {"day": DAY, "start": "2026-12-08T23:00:00Z", "end": "2026-12-09T23:00:00Z"}   # день создания целиком
        assert s["days"][13]["day"] == "2026-12-22"
        r = env.client.get("/v1/device/vpn-config", headers=env.device_headers(device["device_token"]))
        assert r.status_code == 200
        from ry007 import signing
        assert "group_limit" not in signing.b64u_decode(r.json()["envelope"]).decode()


def test_rev_stable_within_day_and_changes_at_family_midnight(env, device):
    with clock.frozen(NOON):
        mk(env, device)
        a = section(env, device)
    with clock.frozen("2026-12-09T22:59:00Z"):
        assert section(env, device)["rev"] == a["rev"]
    with clock.frozen("2026-12-09T23:01:00Z"):
        b = section(env, device)
    assert b["rev"] != a["rev"] and b["days"][0]["day"] == "2026-12-10"


def test_days_stop_at_expiry(env, device):
    with clock.frozen(NOON):
        mk(env, device, expires_at="2026-12-10T23:00:00Z")   # ровно начало суток 11.12: они не входят
        assert [d["day"] for d in section(env, device)["days"]] == [DAY, "2026-12-10"]
    with clock.frozen("2026-12-10T23:00:00Z"):
        assert section(env, device) is None


@pytest.mark.parametrize("now,day,hours", [("2026-10-24T10:00:00Z", "2026-10-25", 25), ("2027-03-27T10:00:00Z", "2027-03-28", 23)])
def test_dst_day_length(env, device, now, day, hours):
    with clock.frozen(now):
        mk(env, device)
        days = section(env, device)["days"]
    span = {d["day"]: clock.parse_iso(d["end"]) - clock.parse_iso(d["start"]) for d in days}
    assert span[day] == timedelta(hours=hours)
    assert all(a["end"] == b["start"] for a, b in zip(days, days[1:]))


def test_reason_hidden_when_family_hides_reasons(env, device):
    mk(env, device)
    assert env.client.post("/v1/parent/family/settings", json={"show_reasons_to_teen": False},
                           headers=env.parent_headers()).status_code == 200
    s = section(env, device)
    assert s is not None and "reason" not in s


# --- события и прогресс ---------------------------------------------------------------------------------------------------
def test_progress_unknown_then_reported_then_unknown_without_access(env, device):
    with clock.frozen(NOON):
        mid = mk(env, device).json()["id"]
        assert listed(env)[0]["progress"] == {"day": DAY, "data": "unknown", "used_minutes": None, "limit_minutes": 30,
                                              "exhausted": None, "redirects": None, "last_outcome": None}
        r = send(env, device, prog(mid, 720), prog(mid, 1810, redirects=2), prog(mid, 600, redirects=1),
                 prog(mid, 5000, day="2026-12-08"), redirect(mid, "store"), redirect(mid, "opened"))
        assert r.status_code == 202, r.text
        assert listed(env)[0]["progress"] == {"day": DAY, "data": "reported", "used_minutes": 30, "limit_minutes": 30,
                                              "exhausted": True, "redirects": 2, "last_outcome": "opened"}
        send(env, device, prog(mid, None, access="no_usage_access", redirects=2))
        p = listed(env)[0]["progress"]
        assert p["data"] == "unknown" and p["used_minutes"] is None and p["exhausted"] is None
    with clock.frozen("2026-12-10T11:00:00Z"):   # новые сутки: снова неизвестно
        assert listed(env)[0]["progress"]["data"] == "unknown"
    assert {("success", "progress"), ("failure", "no_usage_access"), ("success", "redirect:opened"),
            ("failure", "redirect:store")} <= reasons(env)


def test_events_are_strict_and_bounded(env, device):
    mid = str(uuid.uuid4())
    app = {"untrusted_package": "com.example.a", "seconds": 1}
    bad = [prog(mid, -1), prog(mid, 90000), prog(mid, 1, access="yes"), prog(mid, 1, apps=[app] * 11), prog("x", 1),
           prog(mid, 1, extra=1), prog(mid, 1, apps=[{"package": "com.example.a", "seconds": 1}]),
           redirect(mid, "closed"), redirect(mid, used_s=None), redirect(mid, untrusted_package="a" * 256),
           ev("agent_event", name="group_limit_nope")]
    for e in bad:
        assert send(env, device, e).status_code == 422, e


def test_foreign_measure_and_install_events(env, device):
    r = send(env, device, prog(str(uuid.uuid4()), 1), ev("agent_event", name="group_limit_install", reason="installed"),
             ev("agent_event", name="group_limit_install", reason="no_button"))
    assert r.status_code == 202, r.text
    assert {("failure", "group_limit_progress_ignored:measure_mismatch"), ("success", "install:installed"),
            ("failure", "install:no_button")} <= reasons(env)


def test_flag_redirect_failed(env, device):
    with clock.frozen(NOON):
        mid = mk(env, device).json()["id"]
        send(env, device, redirect(mid, "opened"))
        assert "group_limit_redirect_failed" not in flags(env)
        send(env, device, redirect(mid, "failed"))
        assert "group_limit_redirect_failed" in flags(env)
    with clock.frozen("2026-12-10T12:00:00Z"):
        assert "group_limit_redirect_failed" not in flags(env)


def test_flag_stale(env, device):
    with clock.frozen("2026-12-09T08:00:00Z"):
        mid = mk(env, device).json()["id"]
    with clock.frozen(NOON):   # 3 часа без прогресса, телефон на связи
        env.fetch_policy(device["device_token"])
        assert "group_limit_stale" in flags(env)
        send(env, device, prog(mid, 10))
        assert "group_limit_stale" not in flags(env)
    with clock.frozen("2026-12-09T14:30:00Z"):
        env.fetch_policy(device["device_token"])
        assert "group_limit_stale" in flags(env)
    with clock.frozen("2026-12-09T23:30:00Z"):   # ночь: не флажим
        env.fetch_policy(device["device_token"])
        assert "group_limit_stale" not in flags(env)


def test_measures_report(env, device):
    with clock.frozen("2026-12-09T06:00:00Z"):
        mid = mk(env, device).json()["id"]
    with clock.frozen(NOON):
        send(env, device, prog(mid, 1850, redirects=3), redirect(mid))
    with clock.frozen("2026-12-10T12:00:00Z"):
        with env.ctx.db.read() as con:
            rep = outcomes.report(con, env.family_id, device["device_id"])
    item = rep["measures"][0]
    assert item["verdict"] == "confirmed" and item["used_minutes"] == 30 and item["redirects"] == 3 and item["day"] == DAY
    text = texts.measures_report_text(rep, "Подросток", "Телефон")
    assert "потрачено 30 из 30 мин, подмен 3" in text


# --- ИИ, MCP, тексты ------------------------------------------------------------------------------------------------------
def test_ai_cannot_propose(env, device):
    assert "group_limit" in measures.KINDS and "group_limit" in advice.lim.FORBIDDEN_KINDS


def test_mcp_create_and_list(env, mcp, device):
    err, res = mcp.call("measure_create", {"device_id": device["device_id"], "kind": "group_limit", "reason": "Лимит на день",
                                           "expires_in_minutes": 1440, "parent_confirmed": True, "params": {"minutes": 30}})
    assert not err, res
    assert res["measure"]["target_kind"] == "device"
    err, res = mcp.call("measures_list", {})
    assert not err and res["measures"][0]["progress"]["data"] == "unknown"


def test_texts():
    words = texts.measure_words("group_limit", "device", "", {"minutes": 30, "redirect_package": "com.duolingo",
                                                              "auto_categories": ["game", "video"], "packages": ["com.example.a"]})
    assert words.startswith("общий лимит на развлечения (30 мин в сутки") and "Duolingo" in words and "игры и видео" in words


# --- миграция 0019 ----------------------------------------------------------------------------------------------------------
def test_migration_0019_keeps_rows(tmp_path):
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    old = tmp_path / "old"
    old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("*.sql"):
        if f.name < "0019":
            (old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, old)
    now = "2026-12-01T10:00:00Z"
    con.execute("INSERT INTO family(id, name, timezone, created_at) VALUES('f','Ф','UTC',?)", (now,))
    con.execute("INSERT INTO teen(id, family_id, display_name, created_at) VALUES('t','f','П',?)", (now,))
    con.execute("INSERT INTO device(id, family_id, teen_id, label, status, enrolled_at) VALUES('d','f','t','Тел','active',?)", (now,))
    con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                "expires_at, status) VALUES('m','f','d','app','com.example.x','block_app','{}','р','parent',?,?,'active')", (now, now))
    con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id) "
                "VALUES('s','f','d','red_flag',?,?,'{}','e')", (now, now))
    con.execute("INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, "
                "received_at, untrusted_fragment) VALUES('r','s','f','d','other',1,'x',?,?,'y')", (now, now))
    con.commit()
    tables = ("measure", "signal", "red_flag")
    snap = {t: [dict(r) for r in con.execute(f"SELECT * FROM {t}")] for t in tables}
    schema = "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name IN ('measure','signal','red_flag') ORDER BY name"
    indexes = [r[0] for r in con.execute(schema)]
    assert migrations.run(con) == [19]
    assert {t: [dict(r) for r in con.execute(f"SELECT * FROM {t}")] for t in tables} == snap
    assert [r[0] for r in con.execute(schema)] == indexes
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    con.execute("INSERT INTO measure(id, family_id, device_id, target_kind, target, kind, params_json, reason, created_by, created_at, "
                "expires_at, status) VALUES('g','f','d','device','','group_limit','{}','р','parent',?,?,'active')", (now, now))
    for t in ("group_limit_progress", "group_limit_redirect"):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) "
                    "VALUES(?,'f','d',?,?,?,'{}')", (t, t, now, now))
    with pytest.raises(sqlite3.IntegrityError):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) "
                    "VALUES('b','f','d','bogus',?,?,'{}')", (now, now))
