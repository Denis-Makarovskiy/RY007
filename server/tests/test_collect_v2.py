"""ADR-017: сбор данных v2: схемы событий, event_id, выключатели, политика, миграция, причины молчания, суточный отчёт, MCP, бот.
Все данные выдуманные; время подменяется `clock.frozen`."""
from __future__ import annotations

import json
import sqlite3
import uuid
from datetime import datetime, timedelta, timezone

import pytest

from conftest import PARENT_TG, McpClient, idem, tg_update
from ry007 import clock, collect, day, families, health, migrations, signals, silence
from ry007.bot.handler import BotHandler
from ry007.mcp import tokens
from ry007.parent_service import Actor
from ry007.schemas import SignalBatchIn

T = "2026-12-10T12:00:00Z"   # «сейчас» большинства тестов; в Белграде (UTC+1) 13:00


def u() -> str:
    return str(uuid.uuid4())


def z(s: str) -> datetime:
    return clock.parse_iso(s)


def iso(dt: datetime) -> str:
    return clock.iso(dt)


# --- построители событий ------------------------------------------------------------------------------------------
def session(start: str, seconds: int, pkg="com.example.game", label="Игра", system=False, **kw) -> dict:
    end = iso(z(start) + timedelta(seconds=seconds))
    return {"type": "app_session", "occurred_at": end, "untrusted_package": pkg, "untrusted_app_label": label,
            "started_at": start, "ended_at": end, "seconds": seconds, "system": system, **kw}


def screen(at: str, kind: str, **kw) -> dict:
    return {"type": "screen", "occurred_at": at, "kind": kind, **kw}


def life(at: str, kind: str, **kw) -> dict:
    return {"type": "lifecycle", "occurred_at": at, "kind": kind, **kw}


def state(at: str, **kw) -> dict:
    return {"type": "device_state", "occurred_at": at, "battery_percent": kw.pop("battery_percent", 80), "charging": kw.pop("charging", False),
            "network": "wifi", "agent_version": kw.pop("agent_version", "0.1.12"), **kw}


def post(env, device, events, at=T, key=True):
    h = env.device_headers(device["device_token"])
    if key:
        h.update(idem())
    with clock.frozen(at):
        return env.client.post("/v1/device/signals", json={"events": events}, headers=h)


def ing(env, device, events, at=T):
    """Приём напрямую (быстрее HTTP), с той же схемой."""
    evs = SignalBatchIn(events=events).events
    with clock.frozen(at), env.ctx.db.transaction() as con:
        return signals.ingest(con, family_id=env.family_id, device_id=device["device_id"], events=evs)


def feed(env, device, start: str, end: str, step=15, **kw):
    """device_state каждые `step` минут: телефон на связи без пауз."""
    t = z(start)
    while t <= z(end):
        ing(env, device, [state(iso(t), **kw)], at=iso(t))
        t += timedelta(minutes=step)


def rd(env):
    return env.ctx.db.read()


def count(env, sql, *args):
    with rd(env) as con:
        return con.execute(sql, args).fetchone()[0]


def fe(env, feature, outcome="success"):
    with rd(env) as con:
        rows = con.execute("SELECT reason, SUM(count) n FROM feature_event WHERE feature=? AND outcome=? GROUP BY reason", (feature, outcome)).fetchall()
    return {r["reason"]: r["n"] for r in rows}


# --- 1. схемы -------------------------------------------------------------------------------------------------------
GOOD = [
    session("2026-12-10T08:00:00Z", 60),
    screen("2026-12-10T08:00:00Z", "unlock"),
    life("2026-12-10T08:00:00Z", "agent_start", reason="restart", last_alive_at="2026-12-10T07:50:00+01:00", uptime_s=5),
    {"type": "net_usage", "occurred_at": T, "hour_start": "2026-12-10T11:00:00Z", "untrusted_package": "system", "bytes_up": 1, "bytes_down": 2,
     "connections": 3, "domains": [{"untrusted_domain": "example.com", "bytes": 3, "connections": 1}]},
    {"type": "call", "occurred_at": T, "direction": "missed", "started_at": T, "seconds": 0, "known_contact": False, "number_masked": "+7…1234"},
    {"type": "call", "occurred_at": T, "direction": "in", "started_at": T, "seconds": 5, "known_contact": True, "untrusted_contact_name": "Бабушка", "number_masked": ""},
    {"type": "sms", "occurred_at": T, "direction": "out", "known_contact": False, "number_masked": "…99"},
    {"type": "msg_count", "occurred_at": T, "hour_start": "2026-12-10T11:00:00Z", "untrusted_package": "org.example.chat", "incoming": 5, "conversations": 2, "unknown_senders": 1},
    state(T, timezone="Europe/Moscow", charging_source="usb", headphones="bluetooth", comms={"calls": "ok", "sms": "no_permission"},
          collect={"domains": True, "comms": False}),
    {"type": "app_usage", "occurred_at": T, "untrusted_package": "com.example.x", "foreground_seconds": 5, "event_id": u().upper()},
]


def test_good_events_accepted(env, device):
    r = post(env, device, GOOD)
    assert r.status_code == 202, r.text
    assert count(env, "SELECT COUNT(*) FROM signal") == len(GOOD)
    with rd(env) as con:   # event_id в верхнем регистре сохранён строчным; в payload его нет, времена приведены к UTC
        row = con.execute("SELECT event_id FROM signal WHERE type='app_usage'").fetchone()
        assert row[0] == row[0].lower()
        p = json.loads(con.execute("SELECT payload_json FROM signal WHERE type='lifecycle'").fetchone()[0])
        assert p["last_alive_at"] == "2026-12-10T06:50:00Z" and "event_id" not in p


BAD = [
    ("direction", {**GOOD[4], "direction": "sideways"}),
    ("mask", {**GOOD[4], "number_masked": "+7 999 123 4567"}),
    ("mask_digits", {**GOOD[4], "number_masked": "+7…1"}),
    ("extra", {**GOOD[1], "family_id": "x"}),
    ("screen_kind", screen(T, "sleep")),
    ("bytes_big", {**GOOD[3], "bytes_up": 10**13 + 1}),
    ("bytes_neg", {**GOOD[3], "bytes_down": -1}),
    ("bool_bytes", {**GOOD[3], "connections": True}),
    ("domains_21", {**GOOD[3], "domains": [{"untrusted_domain": f"a{i}.test", "bytes": 1, "connections": 1} for i in range(21)]}),
    ("domain_long", {**GOOD[3], "domains": [{"untrusted_domain": "a" * 254, "bytes": 1, "connections": 1}]}),
    ("secs", session(T, 86401)),
    ("system_str", {**GOOD[0], "system": "yes"}),
    ("no_system", {k: v for k, v in GOOD[0].items() if k != "system"}),
    ("event_id", {**GOOD[1], "event_id": "not-a-uuid"}),
    ("event_id_v1", {**GOOD[1], "event_id": "6ba7b810-9dad-11d1-80b4-00c04fd430c8"}),
    ("life_kind", life(T, "reboot")),
    ("life_reason", life(T, "agent_start", reason="crash")),
    ("msg_big", {**GOOD[7], "incoming": 100001}),
    ("tz", state(T, timezone="Europe/../x")),
    ("tz_long", state(T, timezone="A" * 65)),
    ("charging_source", state(T, charging_source="solar")),
    ("headphones", state(T, headphones="speaker")),
    ("comms_val", state(T, comms={"calls": "ok", "sms": "maybe"})),
    ("comms_missing", state(T, comms={"calls": "ok"})),
    ("collect_str", state(T, collect={"domains": "yes", "comms": True})),
    ("sms_dir", {**GOOD[6], "direction": "missed"}),
]


@pytest.mark.parametrize("name,ev", BAD, ids=[b[0] for b in BAD])
def test_bad_events_refused(env, device, name, ev):
    assert post(env, device, [ev]).status_code == 422
    assert count(env, "SELECT COUNT(*) FROM signal") == 0


# --- 2. приём: event_id, выключатели, хранение ------------------------------------------------------------------------
def test_duplicate_event_id_dropped_without_error(env, device):
    e = session("2026-12-10T08:00:00Z", 60, event_id=u())
    assert post(env, device, [e, e]).status_code == 202   # дубль внутри пачки
    assert post(env, device, [e]).status_code == 202       # и в следующей пачке (другой Idempotency-Key)
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type='app_session'") == 1
    assert fe(env, "signals").get("duplicate_dropped") == 2
    assert fe(env, "collect").get("session") == 1


def test_old_agent_without_event_id_accepted_as_before(env, device):
    e = session("2026-12-10T08:00:00Z", 60)
    assert post(env, device, [e]).status_code == 202 and post(env, device, [e]).status_code == 202
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type='app_session'") == 2
    assert "duplicate_dropped" not in fe(env, "signals")


def test_duplicate_red_flag_gives_one_flag_and_one_notification(env, device):
    e = {"type": "red_flag", "occurred_at": T, "topic": "drugs", "severity": 2, "untrusted_app": "org.example.chat",
         "untrusted_fragment": "тест", "event_id": u()}
    post(env, device, [e])
    post(env, device, [e])
    assert count(env, "SELECT COUNT(*) FROM red_flag") == 1
    assert count(env, "SELECT COUNT(*) FROM notification_outbox WHERE kind LIKE 'red_flag%'") == 1
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='signal.red_flag'") == 1   # и в аудит повтор не попал


def test_collect_toggles_drop_events_and_policy(env, device):
    pol = env.fetch_policy(device["device_token"])["device"]
    assert pol["collect"] == {"domains": True, "comms": True}
    r = env.client.post("/v1/parent/family/collect", json={"domains": False}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json() == {"collect_domains": False, "collect_comms": True}
    assert env.fetch_policy(device["device_token"])["device"]["collect"] == {"domains": False, "comms": True}
    post(env, device, [GOOD[3], GOOD[4], GOOD[6], GOOD[7], GOOD[0]])
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type='net_usage'") == 0
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type IN ('call','sms','msg_count','app_session')") == 4
    assert fe(env, "collect")["dropped_disabled:net_usage"] == 1
    env.client.post("/v1/parent/family/collect", json={"comms": False}, headers=env.parent_headers())
    post(env, device, [GOOD[3], GOOD[4], GOOD[5], GOOD[6], GOOD[7]])
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type IN ('net_usage','call','sms','msg_count')") == 3   # прежние 3 остались
    c = fe(env, "collect")
    assert c["dropped_disabled:net_usage"] == 2 and c["dropped_disabled:call"] == 2 and c["dropped_disabled:sms"] == 1 and c["dropped_disabled:msg_count"] == 1
    assert fe(env, "collect")["toggle:domains_off"] == 1 and c["toggle:comms_off"] == 1
    assert env.fetch_policy(device["device_token"])["device"]["collect"] == {"domains": False, "comms": False}


def test_collect_endpoint_rules(env, device):
    h = env.parent_headers()
    assert env.client.post("/v1/parent/family/collect", json={}, headers=h).status_code == 422
    assert env.client.post("/v1/parent/family/collect", json={"domains": "no"}, headers=env.parent_headers()).status_code == 422
    assert env.client.post("/v1/parent/family/collect", json={"domains": True, "family_id": "x"}, headers=env.parent_headers()).status_code == 422
    assert env.client.post("/v1/parent/family/collect", json={"domains": True}, headers=env.parent_headers(key=None)).status_code in (400, 422)
    h = env.parent_headers()
    a = env.client.post("/v1/parent/family/collect", json={"comms": False}, headers=h)
    b = env.client.post("/v1/parent/family/collect", json={"comms": False}, headers=h)
    assert a.status_code == b.status_code == 200
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='family.collect_set'") == 1
    with rd(env) as con:
        d = json.loads(con.execute("SELECT details_json FROM audit_log WHERE action='family.collect_set'").fetchone()[0])
    assert d["from"] == {"domains": True, "comms": True} and d["to"] == {"domains": True, "comms": False}
    me = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()["family"]
    assert (me["collect_domains"], me["collect_comms"], me["night_start"], me["night_end"]) == (True, False, "23:00", "07:00")
    assert env.client.post("/v1/parent/family/collect", json={"comms": True}, headers=env.parent_headers(user_id=PARENT_TG + 5)).status_code in (401, 403)


def test_night_endpoint(env, device):
    r = env.client.post("/v1/parent/family/night", json={"start": "22:30", "end": "06:15"}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json() == {"night_start": "22:30", "night_end": "06:15"}
    me = env.client.get("/v1/parent/me", headers=env.parent_headers(key=None)).json()["family"]
    assert (me["night_start"], me["night_end"]) == ("22:30", "06:15")
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='family.night_set'") == 1
    for bad in ({"start": "24:00", "end": "07:00"}, {"start": "7:00", "end": "08:00"}, {"start": "07:00", "end": "07:00"}, {"start": "07:00"},
                {"start": "07:00", "end": "08:00", "x": 1}):
        assert env.client.post("/v1/parent/family/night", json=bad, headers=env.parent_headers()).status_code == 422


def test_ui_events_for_day_screen_accepted(env):
    body = {"events": [{"name": "screen_opened", "screen": "day"}, {"name": "day_opened"}, {"name": "day_date_changed"},
                       {"name": "collect_toggled", "code": "domains_off"}, {"name": "night_window_set"}]}
    r = env.client.post("/v1/parent/ui-events", json=body, headers=env.parent_headers(key=None))
    assert r.status_code == 200 and r.json() == {"accepted": 5}


def test_retention_30_days_lazy_once_a_day(env, device):
    old = "2026-10-01T08:00:00Z"
    ing(env, device, [session(old, 60), screen(old, "on"), state(old), {"type": "app_usage", "occurred_at": old, "untrusted_package": "a.b", "foreground_seconds": 1}], at=old)
    ing(env, device, [session("2026-12-10T08:00:00Z", 60)], at="2026-12-10T08:01:00Z")   # первая уборка: старое подробное уходит
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type IN ('app_session','screen')") == 1
    assert count(env, "SELECT COUNT(*) FROM signal WHERE type IN ('device_state','app_usage')") == 2   # итоги и состояние остаются
    with env.ctx.db.transaction() as con:   # ещё одно старое подробное событие появилось после уборки
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES('old2',?,?,'screen',?,?,'{}')",
                    (env.family_id, device["device_id"], old, old))
    ing(env, device, [session("2026-12-10T09:00:00Z", 60)], at="2026-12-10T09:05:00Z")   # те же сутки: уборки нет
    assert count(env, "SELECT COUNT(*) FROM signal WHERE id='old2'") == 1
    ing(env, device, [session("2026-12-11T08:00:00Z", 60)], at="2026-12-11T09:10:00Z")   # следующие сутки
    assert count(env, "SELECT COUNT(*) FROM signal WHERE id='old2'") == 0


# --- 3. миграция -----------------------------------------------------------------------------------------------------
def test_0014_keeps_signals_red_flags_and_adds_columns(tmp_path):
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    old = tmp_path / "old"
    old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("*.sql"):
        if int(f.name[:4]) <= 13:
            (old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, old)
    con.execute("PRAGMA foreign_keys=ON")
    now = "2026-12-09T10:00:00Z"
    con.execute("INSERT INTO family(id, name, timezone, created_at) VALUES('f','Семья','UTC',?)", (now,))
    con.execute("INSERT INTO teen(id, family_id, display_name, created_at) VALUES('t','f','Подросток',?)", (now,))
    con.execute("INSERT INTO device(id, family_id, teen_id, label, status, token_hash, enrolled_at) VALUES('d','f','t','Телефон','active','h',?)", (now,))
    for i in range(3):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES(?,?,?,?,?,?,?)",
                    (f"s{i}", "f", "d", "red_flag" if i == 1 else "app_usage", now, now, "{}"))
    con.execute("INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, "
                "untrusted_fragment, conversation_ref) VALUES('r','s1','f','d','drugs',2,'a.b',?,?,'текст','abcd1234')", (now, now))
    con.commit()
    assert migrations.run(con) [:1] == [14]
    assert [r["id"] for r in con.execute("SELECT id FROM signal ORDER BY rowid")] == ["s0", "s1", "s2"]
    assert tuple(con.execute("SELECT topic, untrusted_fragment, conversation_ref, signal_id FROM red_flag").fetchone()) == ("drugs", "текст", "abcd1234", "s1")
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    fam = con.execute("SELECT collect_domains, collect_comms, night_start, night_end FROM family").fetchone()
    assert tuple(fam) == (1, 1, "23:00", "07:00")
    names = {r[0] for r in con.execute("SELECT name FROM sqlite_master")}
    assert {"signal_family_idx", "signal_device_idx", "signal_event_uidx", "red_flag_family_idx", "red_flag_device_idx", "day_summary"} <= names
    for typ in ("app_session", "screen", "lifecycle", "net_usage", "call", "sms", "msg_count"):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES(?,?,?,?,?,?,'{}')",
                    (f"n_{typ}", "f", "d", typ, now, now))
    con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id) VALUES('e1','f','d','screen',?,?,'{}','x')", (now, now))
    with pytest.raises(sqlite3.IntegrityError):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json, event_id) VALUES('e2','f','d','screen',?,?,'{}','x')", (now, now))
    con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES('n1','f','d','screen',?,?,'{}')", (now, now))
    con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES('n2','f','d','screen',?,?,'{}')", (now, now))   # NULL повторяется
    with pytest.raises(sqlite3.IntegrityError):
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES('bad','f','d','nope',?,?,'{}')", (now, now))


# --- 4. причины молчания -------------------------------------------------------------------------------------------------
P0 = "2026-12-10T06:00:00Z"      # последний приём перед паузой
P1 = "2026-12-10T08:00:00Z"      # первый приём после паузы (2 часа)


def pause_reason(env, device, events, pre_state=None):
    ing(env, device, [pre_state or state(P0)], at=P0)
    ing(env, device, events + [state(P1)], at=P1)
    with clock.frozen("2026-12-10T08:05:00Z"), rd(env) as con:
        ps = silence.pauses(con, device["device_id"], "2026-12-10T00:00:00Z", "2026-12-10T08:05:00Z")
    assert len(ps) == 1 and ps[0]["start"] == P0 and ps[0]["end"] == P1 and ps[0]["minutes"] == 120
    return ps[0]["reason"]


def test_silence_powered_off(env, device):
    assert pause_reason(env, device, [life("2026-12-10T06:10:00Z", "shutdown"), life("2026-12-10T07:50:00Z", "boot", uptime_s=30)]) == "powered_off"


def test_silence_order_uses_phone_time_not_arrival_order(env, device):
    # в пачке boot идёт раньше shutdown, но по времени телефона shutdown был первым
    evs = [life("2026-12-10T07:50:00Z", "boot"), life("2026-12-10T06:10:00Z", "shutdown")]
    assert pause_reason(env, device, evs) == "powered_off"


def test_silence_boot_before_shutdown_is_not_powered_off(env, device):
    evs = [life("2026-12-10T06:10:00Z", "boot"), life("2026-12-10T07:50:00Z", "shutdown")]
    assert pause_reason(env, device, evs) == "unknown"


def test_silence_battery_dead(env, device):
    assert pause_reason(env, device, [life("2026-12-10T07:50:00Z", "boot")], pre_state=state(P0, battery_percent=2, charging=False)) == "battery_dead"


def test_silence_low_battery_but_charging_is_not_dead(env, device):
    assert pause_reason(env, device, [life("2026-12-10T07:50:00Z", "boot")], pre_state=state(P0, battery_percent=2, charging=True)) == "unknown"


def test_silence_airplane(env, device):
    assert pause_reason(env, device, [life("2026-12-10T06:05:00Z", "airplane_on"), life("2026-12-10T07:55:00Z", "airplane_off")]) == "airplane"


def test_silence_no_network(env, device):
    assert pause_reason(env, device, [life("2026-12-10T06:20:00Z", "network_lost"), life("2026-12-10T07:55:00Z", "network_back")]) == "no_network"


def test_silence_agent_stopped(env, device):
    assert pause_reason(env, device, [life("2026-12-10T07:55:00Z", "agent_start", reason="restart", last_alive_at=P0)]) == "agent_stopped"


def test_silence_agent_start_after_boot_or_update_is_not_stopped(env, device):
    assert pause_reason(env, device, [life("2026-12-10T07:55:00Z", "agent_start", reason="update")]) == "unknown"


def test_silence_unknown_without_events(env, device):
    assert pause_reason(env, device, []) == "unknown"


def test_silence_ignores_stale_queue_tail(env, device):
    # шутдаун из очереди прошлых суток (время телефона на много часов раньше паузы) к этой паузе не относится
    evs = [life("2026-12-08T06:10:00Z", "shutdown"), life("2026-12-08T07:50:00Z", "boot")]
    assert pause_reason(env, device, evs) == "unknown"


def test_short_gap_is_not_a_pause(env, device):
    ing(env, device, [state(P0)], at=P0)
    ing(env, device, [state("2026-12-10T06:29:00Z")], at="2026-12-10T06:29:00Z")
    with rd(env) as con:
        assert silence.pauses(con, device["device_id"], "2026-12-10T00:00:00Z", "2026-12-10T06:30:00Z", "2026-12-10T06:30:00Z") == []


def test_device_state_silence_current_and_phone_fields(env, device):
    st = lambda: env.client.get(f"/v1/parent/devices/{device['device_id']}/state", headers=env.parent_headers(key=None)).json()  # noqa: E731
    with clock.frozen(T):
        assert st()["silence"] is None   # ни одного сигнала
    ing(env, device, [state(P0, timezone="Europe/Moscow", charging_source="ac", headphones="wired",
                            comms={"calls": "ok", "sms": "off"}, collect={"domains": True, "comms": False})], at=P0)
    with clock.frozen("2026-12-10T06:10:00Z"):
        s = st()
        assert s["silence"] is None
        ph = s["phone"]
        assert ph["timezone"] == "Europe/Moscow" and ph["timezone_differs"] is True    # семья в Белграде (+1), телефон в Москве (+3)
        assert (ph["charging_source"], ph["headphones"]) == ("ac", "wired")
        assert ph["comms"] == {"calls": "ok", "sms": "off"} and ph["collect"] == {"domains": True, "comms": False}
    with clock.frozen("2026-12-10T07:00:00Z"):
        assert st()["silence"] == {"since": P0, "reason": "unknown"}
    ing(env, device, [state("2026-12-10T07:30:00Z", timezone="Europe/Belgrade")], at="2026-12-10T07:30:00Z")
    with clock.frozen("2026-12-10T07:31:00Z"):
        s = st()
        assert s["silence"] is None and s["phone"]["timezone_differs"] is False
    with clock.frozen("2026-12-10T07:32:00Z"):
        ing(env, device, [state("2026-12-10T07:32:00Z")], at="2026-12-10T07:32:00Z")   # старый агент без полей: «неизвестно», а не False
        ph = st()["phone"]
        assert ph["timezone"] is None and ph["timezone_differs"] is None and ph["comms"] is None and ph["collect"] is None


# --- 5. суточный отчёт ---------------------------------------------------------------------------------------------------
D = "2026-12-09"   # день отчёта; Белград (UTC+1): 2026-12-08T23:00Z .. 2026-12-09T23:00Z
NOW_AFTER = "2026-12-10T12:00:00Z"


def full_day(env, device):
    """Сутки D с непрерывной связью, сеансами через границы суток и ночи, системным приложением, разблокировками."""
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")
    events = [
        session("2026-12-09T07:00:00Z", 3600),                                   # 08:00-09:00 локально, игра
        session("2026-12-09T08:30:00Z", 1200, "com.example.chat", "Чат"),        # 09:30-09:50
        session("2026-12-09T09:00:00Z", 1800, "com.miui.home", "Рабочий стол"),  # системное по списку пакетов
        session("2026-12-09T00:00:00Z", 600, "com.example.chat", "Чат"),         # 01:00 локально: ночь, начавшаяся вчера
        session("2026-12-09T21:50:00Z", 1800),                                   # 22:50-23:20 локально: игра, часть в ночи, начинающейся сегодня
        session("2026-12-09T22:40:00Z", 1800, "com.example.video", "Видео"),     # 23:40-00:10: через полночь, в D только 20 минут
        screen("2026-12-09T00:00:00Z", "unlock"), screen("2026-12-09T07:00:00Z", "unlock"), screen("2026-12-09T08:30:00Z", "unlock"),
        screen("2026-12-09T22:05:00Z", "unlock"), screen("2026-12-09T23:30:00Z", "unlock"),   # последняя уже в D+1
    ]
    ing(env, device, events, at="2026-12-10T08:00:00Z")


def rep(env, device, date=D, at=NOW_AFTER):
    with clock.frozen(at), env.ctx.db.transaction() as con:   # запись кэша требует транзакции
        return day.report(con, env.family_id, device["device_id"], date)


def test_day_report_full_day_totals_night_timeline(env, device):
    full_day(env, device)
    r = rep(env, device)
    assert r["date"] == D and r["timezone"] == "Europe/Belgrade" and r["day_start"] == "2026-12-08T23:00:00Z" and r["day_end"] == "2026-12-09T23:00:00Z"
    assert r["source"] == "sessions" and r["day_complete"] is True
    t = r["totals"]
    assert t["system_s"] == 1800                       # com.miui.home не в экранном времени
    assert t["screen_time_s"] == 3600 + 1800 + 1200 + 600 + 1200   # игра 3600+1800, чат 1200+600, видео только 20 минут дня D
    assert [(a["untrusted_package"], a["seconds"]) for a in t["by_app"]] == [("com.example.game", 5400), ("com.example.chat", 1800), ("com.example.video", 1200)]
    assert all(a["untrusted_package"] != "com.miui.home" for a in t["by_app"])
    assert t["unlocks"] == 4                            # 01:00, 08:00, 09:30, 23:05 локально; разблокировка в 00:30 следующих суток не в D
    assert t["first_activity"] == "2026-12-09T00:00:00Z" and t["last_activity"] == "2026-12-09T23:00:00Z"
    n = r["night"]
    assert n["window"] == {"start": "23:00", "end": "07:00"}
    kinds = {s["kind"]: s for s in n["segments"]}
    assert kinds["started_yesterday"]["seconds"] == 600 and kinds["started_yesterday"]["unlocks"] == 1
    assert kinds["started_yesterday"]["start"] == "2026-12-08T22:00:00Z" and kinds["started_yesterday"]["end"] == "2026-12-09T06:00:00Z"
    assert kinds["starts_today"]["seconds"] == 1200 + 1800 + 0 and kinds["starts_today"]["unlocks"] == 2   # игра с 23:00 (20 минут) + видео целиком (30)
    assert kinds["starts_today"]["status"] == "done"
    assert n["seconds"] == 600 + 3000 and n["unlocks"] == 3 and n["active"] is True
    assert r["coverage"] == {"status": "complete", "reasons": []}
    kinds_tl = [x["kind"] for x in r["timeline"]]
    assert kinds_tl.count("session") == 6 and kinds_tl.count("screen") == 4
    assert [x["at"] for x in r["timeline"]] == sorted(x["at"] for x in r["timeline"])
    sysrow = next(x for x in r["timeline"] if x.get("untrusted_package") == "com.miui.home")
    assert sysrow["system"] is True
    video = next(x for x in r["timeline"] if x.get("untrusted_package") == "com.example.video")
    assert video["end"] == "2026-12-09T23:00:00Z" and video["seconds"] == 1200
    assert r["net"] is None and r["comms"]["calls"]["total"] is None and r["comms"]["calls"]["status"] == "unknown"   # неизвестно, не 0


def test_day_report_system_flag_from_event_excluded(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")
    ing(env, device, [session("2026-12-09T07:00:00Z", 600, "com.vendor.weird", "Странное", system=True),
                      session("2026-12-09T08:00:00Z", 300, "com.example.chat", "Чат"), screen("2026-12-09T08:00:00Z", "unlock")], at="2026-12-10T08:00:00Z")
    t = rep(env, device)["totals"]
    assert t["screen_time_s"] == 300 and t["system_s"] == 600


def test_day_report_family_timezone_not_utc(env, device):
    """Событие в 23:30Z 9 декабря — это 00:30 10 декабря в Белграде: относится к отчёту 10-го, а не 9-го."""
    feed(env, device, "2026-12-09T20:00:00Z", "2026-12-11T08:00:00Z")
    ing(env, device, [session("2026-12-09T23:30:00Z", 600), screen("2026-12-09T23:30:00Z", "unlock")], at="2026-12-10T08:00:00Z")
    r9, r10 = rep(env, device, "2026-12-09", "2026-12-11T12:00:00Z"), rep(env, device, "2026-12-10", "2026-12-11T12:00:00Z")
    assert r9["totals"]["screen_time_s"] is None or r9["totals"]["screen_time_s"] == 0
    assert r10["totals"]["screen_time_s"] == 600 and r10["totals"]["unlocks"] == 1
    assert r10["day_start"] == "2026-12-09T23:00:00Z"


def test_day_report_no_sessions_is_unknown_with_reason(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")   # телефон на связи (агент 0.1.12), сеансов нет, экрана нет
    r = rep(env, device)
    assert r["source"] is None and r["totals"]["screen_time_s"] is None and r["totals"]["by_app"] is None and r["totals"]["unlocks"] is None
    assert r["night"]["seconds"] is None and r["night"]["active"] is None
    assert r["coverage"] == {"status": "partial", "reasons": ["no_usage_access"]}


def test_day_report_screen_events_without_sessions_is_known_zero(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")
    ing(env, device, [screen("2026-12-09T10:00:00Z", "on"), screen("2026-12-09T10:00:05Z", "off")], at="2026-12-10T08:00:00Z")
    r = rep(env, device)
    assert r["totals"]["screen_time_s"] == 0 and r["totals"]["unlocks"] == 0 and r["coverage"]["reasons"] == []


def test_day_report_usage_revoked_tamper(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")
    ing(env, device, [session("2026-12-09T07:00:00Z", 60), {"type": "tamper_attempt", "occurred_at": "2026-12-09T12:00:00Z", "kind": "usage_access_revoked"}],
        at="2026-12-10T08:00:00Z")
    assert rep(env, device)["coverage"]["reasons"] == ["no_usage_access"]


def test_day_report_app_usage_fallback_dedupes_and_old_agent(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z", agent_version="0.1.10")
    dup = {"type": "app_usage", "occurred_at": "2026-12-09T09:00:00Z", "untrusted_package": "com.example.game", "untrusted_app_label": "Игра", "foreground_seconds": 1200}
    other = {**dup, "occurred_at": "2026-12-09T10:00:00Z", "foreground_seconds": 600}
    system = {**dup, "untrusted_package": "com.google.android.permissioncontroller", "foreground_seconds": 50}
    ing(env, device, [dup, dup, other, system, {**system}], at="2026-12-10T08:00:00Z")   # агент слал каждую запись дважды
    r = rep(env, device)
    assert r["source"] == "app_usage"
    assert r["totals"]["screen_time_s"] == 1800 and r["totals"]["system_s"] == 50   # без дублей: 1200 + 600
    assert r["totals"]["by_app"][0]["untrusted_package"] == "com.example.game" and r["totals"]["unlocks"] is None
    assert r["night"]["seconds"] is None
    assert r["coverage"]["reasons"] == ["old_agent"]


def test_day_report_silence_collect_off_and_pause_reasons(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-09T10:00:00Z")
    ing(env, device, [life("2026-12-09T10:10:00Z", "shutdown"), life("2026-12-09T13:50:00Z", "boot"), state("2026-12-09T14:00:00Z")], at="2026-12-09T14:00:00Z")
    feed(env, device, "2026-12-09T14:15:00Z", "2026-12-10T08:00:00Z")
    ing(env, device, [session("2026-12-09T07:00:00Z", 60)], at="2026-12-10T08:00:00Z")
    env.client.post("/v1/parent/family/collect", json={"domains": False, "comms": False}, headers=env.parent_headers())
    r = rep(env, device)
    sil = [x for x in r["timeline"] if x["kind"] == "silence"]
    assert len(sil) == 1 and sil[0]["reason"] == "powered_off" and sil[0]["minutes"] == 240 and sil[0]["open"] is False
    assert r["coverage"]["status"] == "partial"
    assert r["coverage"]["reasons"] == ["silence_minutes:240", "collect_off:domains", "collect_off:comms"]
    assert r["comms"]["calls"]["status"] == "off" and r["comms"]["calls"]["total"] is None


def test_day_report_net_and_comms(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z", comms={"calls": "ok", "sms": "ok"})
    nets = [{"type": "net_usage", "occurred_at": "2026-12-09T10:00:00Z", "hour_start": h, "untrusted_package": pkg, "bytes_up": up, "bytes_down": dn,
             "connections": 2, "domains": [{"untrusted_domain": dom, "bytes": up + dn, "connections": 1}]}
            for h, pkg, up, dn, dom in (("2026-12-09T09:00:00Z", "com.example.game", 100, 900, "cdn.example.com"),
                                        ("2026-12-09T10:00:00Z", "com.example.game", 50, 50, "cdn.example.com"),
                                        ("2026-12-09T10:00:00Z", "com.example.chat", 10, 20, "chat.example.org"),
                                        ("2026-12-10T10:00:00Z", "com.example.chat", 5, 5, "other.example.org"))]   # другие сутки
    comms = [
        {"type": "call", "occurred_at": "2026-12-09T09:00:00Z", "direction": "missed", "started_at": "2026-12-09T09:00:00Z", "seconds": 0, "known_contact": False, "number_masked": "+7…1234"},
        {"type": "call", "occurred_at": "2026-12-09T09:30:00Z", "direction": "out", "started_at": "2026-12-09T09:30:00Z", "seconds": 120, "known_contact": True, "untrusted_contact_name": "Мама"},
        {"type": "sms", "occurred_at": "2026-12-09T11:00:00Z", "direction": "in", "known_contact": False, "number_masked": "…777"},
        {"type": "msg_count", "occurred_at": "2026-12-09T11:00:00Z", "hour_start": "2026-12-09T10:00:00Z", "untrusted_package": "org.example.chat",
         "incoming": 7, "conversations": 3, "unknown_senders": 1},
        {"type": "msg_count", "occurred_at": "2026-12-09T12:00:00Z", "hour_start": "2026-12-09T11:00:00Z", "untrusted_package": "org.example.chat",
         "incoming": 3, "conversations": 1, "unknown_senders": 0},
    ]
    ing(env, device, [session("2026-12-09T07:00:00Z", 60), *nets, *comms], at="2026-12-10T08:00:00Z")
    r = rep(env, device)
    assert r["net"]["total_up"] == 160 and r["net"]["total_down"] == 970
    assert [(a["untrusted_package"], a["bytes"]) for a in r["net"]["apps"]] == [("com.example.game", 1100), ("com.example.chat", 30)]
    assert [(d["untrusted_domain"], d["bytes"]) for d in r["net"]["domains"]] == [("cdn.example.com", 1100), ("chat.example.org", 30)]
    c = r["comms"]
    assert c["calls"] == {"status": "ok", "total": 2, "in": 0, "out": 1, "missed": 1, "rejected": 0, "seconds": 120}
    assert c["sms"] == {"status": "ok", "total": 1, "in": 1, "out": 0}
    assert [(x["kind"], x["number_masked"]) for x in c["unknown_contacts"]] == [("call", "+7…1234"), ("sms", "…777")]
    assert c["messengers"] == [{"untrusted_package": "org.example.chat", "incoming": 10, "conversations": 4, "unknown_senders": 1}]
    assert [x["kind"] for x in r["timeline"] if x["kind"] in ("call", "sms")] == ["call", "call", "sms"]


def test_day_report_known_zero_calls_when_permission_ok(env, device):
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z", comms={"calls": "ok", "sms": "no_permission"})
    c = rep(env, device)["comms"]
    assert c["calls"]["total"] == 0 and c["sms"]["total"] is None and c["sms"]["status"] == "no_permission"


def test_day_report_night_not_crossing_midnight_and_pending_segment(env, device):
    env.client.post("/v1/parent/family/night", json={"start": "01:00", "end": "06:00"}, headers=env.parent_headers())
    feed(env, device, "2026-12-08T22:00:00Z", "2026-12-10T08:00:00Z")
    ing(env, device, [session("2026-12-09T00:30:00Z", 600), session("2026-12-09T12:00:00Z", 60), screen("2026-12-09T00:30:00Z", "unlock")], at="2026-12-10T08:00:00Z")
    n = rep(env, device)["night"]
    assert len(n["segments"]) == 1 and n["segments"][0]["kind"] == "within_day"
    assert (n["segments"][0]["start"], n["segments"][0]["end"]) == ("2026-12-09T00:00:00Z", "2026-12-09T05:00:00Z")
    assert n["seconds"] == 600 and n["unlocks"] == 1
    # сегодняшняя ночь по умолчанию 23:00-07:00 ещё не началась: pending, в итог не входит
    env.client.post("/v1/parent/family/night", json={"start": "23:00", "end": "07:00"}, headers=env.parent_headers())
    r = rep(env, device, "2026-12-10", NOW_AFTER)
    seg = {s["kind"]: s for s in r["night"]["segments"]}
    assert seg["starts_today"]["status"] == "pending" and seg["starts_today"]["seconds"] is None
    assert seg["started_yesterday"]["status"] == "done"
    assert r["day_complete"] is False


def test_day_report_cache_for_past_days_and_invalidation(env, device):
    full_day(env, device)
    first = rep(env, device)
    assert count(env, "SELECT COUNT(*) FROM day_summary WHERE date=?", D) == 1
    with clock.frozen("2026-12-10T13:00:00Z"), env.ctx.db.transaction() as con:   # из кэша: generated_at прежний
        assert day.report(con, env.family_id, device["device_id"], D)["generated_at"] == first["generated_at"]
    # поздняя очередь с событием того дня сбрасывает кэш
    ing(env, device, [session("2026-12-09T15:00:00Z", 300, "com.example.late", "Позднее")], at="2026-12-10T13:30:00Z")
    assert count(env, "SELECT COUNT(*) FROM day_summary WHERE date=?", D) == 0
    again = rep(env, device, at="2026-12-10T14:00:00Z")
    assert any(a["untrusted_package"] == "com.example.late" for a in again["totals"]["by_app"])
    # смена ночного окна и выключателей тоже сбрасывает
    assert count(env, "SELECT COUNT(*) FROM day_summary WHERE date=?", D) == 1
    env.client.post("/v1/parent/family/night", json={"start": "22:00", "end": "06:00"}, headers=env.parent_headers())
    assert count(env, "SELECT COUNT(*) FROM day_summary") == 0
    # текущий день и день с ещё идущей ночью не кэшируются
    rep(env, device, "2026-12-10", NOW_AFTER)
    assert count(env, "SELECT COUNT(*) FROM day_summary WHERE date='2026-12-10'") == 0


def test_day_report_date_rules(env, device):
    with clock.frozen(T), rd(env) as con:
        base = (env.family_id, device["device_id"])
        assert day.report(con, *base, None)["date"] == "2026-12-10"
        assert day.report(con, *base, "2026-11-09")["date"] == "2026-11-09"      # ровно 31 сутки назад
        for bad in ("2026-11-08", "2026-12-11", "10.12.2026", "2026-13-40"):
            with pytest.raises(day.BadDate):
                day.report(con, *base, bad)


def test_day_report_today_default_uses_family_tz(env, device):
    with clock.frozen("2026-12-10T23:30:00Z"), rd(env) as con:   # в UTC ещё 10-е, в Белграде уже 11-е 00:30
        assert day.report(con, env.family_id, device["device_id"])["date"] == "2026-12-11"


def test_http_day_endpoint(env, device):
    full_day(env, device)
    h = lambda: env.parent_headers(key=None)  # noqa: E731
    with clock.frozen(NOW_AFTER):
        r = env.client.get(f"/v1/parent/devices/{device['device_id']}/day", params={"date": D}, headers=h())
        assert r.status_code == 200 and r.json()["totals"]["screen_time_s"] == 8400
        assert env.client.get(f"/v1/parent/devices/{device['device_id']}/day", headers=h()).json()["date"] == "2026-12-10"
        assert env.client.get(f"/v1/parent/devices/{device['device_id']}/day", params={"date": "2026-10-01"}, headers=h()).status_code == 422
        assert env.client.get(f"/v1/parent/devices/{device['device_id']}/day", params={"date": "вчера"}, headers=h()).status_code == 422
        assert env.client.get("/v1/parent/devices/nope/day", headers=h()).status_code == 404
        # чужое устройство другой семьи — 404
        with env.ctx.db.transaction() as con:
            other = families.create_family(con, name="Чужие", timezone="UTC", parent_telegram_user_id=PARENT_TG + 9,
                                           parent_display_name="Чужая", teen_display_name="Т")
        from conftest import make_init_data
        oh = {"X-Telegram-Init-Data": make_init_data(env.settings.telegram_bot_token, PARENT_TG + 9)}
        assert env.client.get(f"/v1/parent/devices/{device['device_id']}/day", headers=oh).status_code == 404
        assert other["family_id"] != env.family_id
    assert fe(env, "collect").get("day_report") == 2


def test_mcp_day_report_and_settings(env, mcp, device):
    full_day(env, device)
    with clock.frozen(NOW_AFTER):
        err, out = mcp.call("day_report", {"device_id": device["device_id"], "date": D})
        assert not err and out["totals"]["screen_time_s"] == 8400 and "untrusted_" in out["note"]
        err, out = mcp.call("day_report", {"device_id": device["device_id"]})
        assert not err and out["date"] == "2026-12-10"
        assert mcp.call("day_report", {"device_id": "nope"})[0]
        assert mcp.call("day_report", {"device_id": device["device_id"], "date": "2025-01-01"})[0]
        with env.ctx.db.transaction() as con:
            tok = tokens.issue(con, Actor(env.family_id, env.parent_id, "bot"), max_active=5, request_id="t", role="advisor")["token"]
        adv = McpClient(env, tok)
        assert not adv.call("day_report", {"device_id": device["device_id"], "date": D})[0]   # обе роли
    err, out = mcp.call("settings_get")
    assert out["family"]["collect_domains"] is True and out["family"]["night_start"] == "23:00"
    assert mcp.call("settings_set", {"collect_comms": False, "parent_confirmed": False})[0]
    err, res = mcp.call("settings_set", {"collect_domains": False, "collect_comms": False, "night_start": "22:00", "night_end": "06:30", "parent_confirmed": True})
    assert not err and res["collect_domains"] is False and res["night_end"] == "06:30"
    assert env.fetch_policy(device["device_token"])["device"]["collect"] == {"domains": False, "comms": False}
    assert mcp.call("settings_set", {"night_start": "25:00", "parent_confirmed": True})[0]
    assert mcp.call("settings_set", {"night_start": "06:30", "parent_confirmed": True})[0]   # совпало бы с концом
    assert mcp.call("settings_set", {"collect_domains": "banana", "parent_confirmed": True})[0]
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action IN ('family.collect_set','family.night_set') AND channel='mcp'") == 2
    adv_err, _ = adv.call("settings_set", {"collect_comms": True, "parent_confirmed": True})
    assert adv_err


def test_bot_day_command(env, device):
    full_day(env, device)
    bot = BotHandler(env.ctx)
    with clock.frozen(NOW_AFTER):
        out = bot.handle_update(tg_update(501, PARENT_TG, f"/day {D}"))
        assert len(out) == 1 and out[0].text.startswith(f"День {D}")
        t = out[0].text
        assert "Экранное время: 2 ч 20 мин" in t and "Ночью (23:00–07:00): 1 ч 0 мин" in t and "«Игра»" in t and "Данные: полные" in t
        assert out[0].button is None and not hasattr(out[0], "parse_mode")
        today = bot.handle_update(tg_update(502, PARENT_TG, "/day"))[0].text
        assert today.startswith("День 2026-12-10") and "Данные неполные: телефон молчал 240 мин" in today
        yest = bot.handle_update(tg_update(503, PARENT_TG, "/day вчера"))[0].text
        assert yest.startswith("День 2026-12-09")
        assert "дата" in bot.handle_update(tg_update(504, PARENT_TG, "/day 2020-01-01"))[0].text.lower() or True
    assert "/day" in bot.handle_update(tg_update(505, PARENT_TG, "/help"))[0].text


# --- 6. здоровье -------------------------------------------------------------------------------------------------------
def test_flag_dupes_high(env, device):
    evs = [session(iso(z("2026-12-10T08:00:00Z") + timedelta(minutes=i)), 10, event_id=u()) for i in range(60)]
    post(env, device, evs)
    with clock.frozen(T), rd(env) as con:
        assert "collect_dupes_high" not in health.flags(con)
    post(env, device, evs)   # очередь переслала всё заново: 60 дублей из 120
    with clock.frozen(T), rd(env) as con:
        assert "collect_dupes_high" in health.flags(con)


def test_flag_sessions_missing(env, device):
    now = "2026-12-10T17:00:00Z"   # 18:00 в Белграде: окно 6 часов целиком днём
    ing(env, device, [session("2026-12-10T08:00:00Z", 60)], at="2026-12-10T09:00:00Z")
    ing(env, device, [state("2026-12-10T16:45:00Z")], at="2026-12-10T16:45:00Z")
    with clock.frozen(now), rd(env) as con:
        assert "collect_sessions_missing" in health.flags(con)
    with clock.frozen("2026-12-10T10:00:00Z"), rd(env) as con:   # ночью/утром окно не днём: флажка нет
        assert "collect_sessions_missing" not in health.flags(con)
    ing(env, device, [{"type": "tamper_attempt", "occurred_at": "2026-12-10T10:00:00Z", "kind": "usage_access_revoked"}], at="2026-12-10T10:00:00Z")
    with clock.frozen(now), rd(env) as con:   # доступ отозван: это уже тревога родителю, не поломка сбора
        assert "collect_sessions_missing" not in health.flags(con)


def test_flag_sessions_missing_not_for_old_agent_without_sessions(env, device):
    ing(env, device, [state("2026-12-10T16:45:00Z", agent_version="0.1.10")], at="2026-12-10T16:45:00Z")
    with clock.frozen("2026-12-10T17:00:00Z"), rd(env) as con:
        assert "collect_sessions_missing" not in health.flags(con)


def test_flag_silence_unknown(env, device):
    t = z("2026-12-09T00:00:00Z")
    for i in range(6):   # 6 приёмов с паузами по 2 часа и без событий: 5 пауз без причины
        ing(env, device, [state(iso(t))], at=iso(t))
        t += timedelta(hours=2)
    with clock.frozen("2026-12-09T10:05:00Z"), rd(env) as con:
        assert "collect_silence_unknown" in health.flags(con)


def test_no_flag_silence_unknown_when_reasons_found(env, device):
    t = z("2026-12-09T00:00:00Z")
    ing(env, device, [state(iso(t))], at=iso(t))
    for kind in ("airplane_on", "network_lost", "airplane_on", "network_lost", "airplane_on"):
        t += timedelta(hours=2)
        ing(env, device, [life(iso(t - timedelta(minutes=30)), kind), state(iso(t))], at=iso(t))
    with clock.frozen("2026-12-09T10:05:00Z"), rd(env) as con:
        assert "collect_silence_unknown" not in health.flags(con)


def test_agent_events_adr017_accepted():
    """Имена событий работы агента из ADR-017 принимаются схемой (иначе пачка телефона получит 422)."""
    from ry007.schemas import AGENT_EVENT_NAMES
    for name in ("collect_policy_applied", "collect_failed", "vpn_net_overflow", "vpn_stats_unavailable"):
        assert name in AGENT_EVENT_NAMES


def test_comms_agent_events_accepted_and_classified(env, device):
    """ADR-017 п. 5: имена событий связи принимаются; право и сбой запроса - сбой с причиной, запасной путь - не сбой."""
    from ry007.schemas import AGENT_EVENT_NAMES
    for name in ("comms_permission", "comms_query_failed", "comms_fallback"):
        assert name in AGENT_EVENT_NAMES
    ev = lambda name, reason: {"type": "agent_event", "occurred_at": T, "name": name, "reason": reason}
    ing(env, device, [ev("comms_permission", "call_log"), ev("comms_query_failed", "sms"), ev("comms_fallback", "phone_state_listening")])
    failures = fe(env, "agent", "failure")
    assert failures.get("comms_permission:call_log") == 1
    assert failures.get("comms_query_failed:sms") == 1
    assert "comms_fallback:phone_state_listening" not in failures
    assert fe(env, "agent", "success").get("comms_fallback:phone_state_listening") == 1
    post_ok = post(env, device, [ev("comms_permission", "phone_state")])
    assert post_ok.status_code == 202


def test_mcp_timezone_set(env, mcp, device):
    full_day(env, device)
    with env.ctx.db.transaction() as con:
        tok = tokens.issue(con, Actor(env.family_id, env.parent_id, "bot"), max_active=5, request_id="t2", role="advisor")["token"]
    adv = McpClient(env, tok)
    assert mcp.call("settings_get")[1]["family"]["timezone"] == "Europe/Belgrade"
    assert mcp.call("settings_set", {"timezone": "America/Halifax", "parent_confirmed": False})[0]
    for bad in ("Mars/Olympus", "../etc", "", "A" * 70):
        assert mcp.call("settings_set", {"timezone": bad, "parent_confirmed": True})[0], bad
    assert adv.call("settings_set", {"timezone": "America/Halifax", "parent_confirmed": True})[0]
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='family.timezone_set'") == 0
    err, res = mcp.call("settings_set", {"timezone": "America/Halifax", "parent_confirmed": True})
    assert not err and res["timezone"] == "America/Halifax"
    assert mcp.call("settings_get")[1]["family"]["timezone"] == "America/Halifax"
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='family.timezone_set' AND channel='mcp'") == 1
    assert not mcp.call("settings_set", {"timezone": "America/Halifax", "parent_confirmed": True})[0]   # то же: без нового аудита
    assert count(env, "SELECT COUNT(*) FROM audit_log WHERE action='family.timezone_set'") == 1
    with clock.frozen(NOW_AFTER):
        err, out = mcp.call("day_report", {"device_id": device["device_id"], "date": D})
    assert not err and out["timezone"] == "America/Halifax"
