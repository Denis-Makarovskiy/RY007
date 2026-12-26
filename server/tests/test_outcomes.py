"""Итог по мерам (ADR-022). Все данные выдуманные."""
from __future__ import annotations

import asyncio
import json
import uuid
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo

import pytest
from conftest import OTHER_TG, PARENT_TG, FakeSender, McpClient, tg_update

from ry007 import clock, measures, outcomes, parent_service, watch
from ry007.bot.handler import BotHandler
from ry007.config import Settings
from ry007.mcp import tokens
from ry007.notify import outbox, texts

TZ = ZoneInfo("Europe/Belgrade")
D = date(2026, 12, 10)
GAME = "com.example.game"
AGENT = "org.ry007.agent"


def at(day: int, hh: int, mm: int = 0, ss: int = 0, month: int = 12) -> datetime:
    return datetime(2026, month, day, hh, mm, ss, tzinfo=TZ)


NOW = at(10, 10)


def signal(env, did, type_, phone, payload, received=None):
    with env.ctx.db.transaction() as con:
        fam = con.execute("SELECT family_id FROM device WHERE id=?", (did,)).fetchone()[0]
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES(?,?,?,?,?,?,?)",
                    (str(uuid.uuid4()), fam, did, type_, clock.iso(phone), clock.iso(received or phone), json.dumps(payload)))


def session(env, did, pkg, start, secs, label=""):
    signal(env, did, "app_session", start + timedelta(seconds=secs),
           {"untrusted_package": pkg, "untrusted_app_label": label, "started_at": clock.iso(start), "seconds": secs,
            "system": pkg == AGENT})


def net(env, did, hour, down, up=0, pkg=GAME):
    signal(env, did, "net_usage", hour + timedelta(hours=1),
           {"hour_start": clock.iso(hour), "untrusted_package": pkg, "bytes_down": down, "bytes_up": up, "connections": 1})


def agent_event(env, did, name, when):
    signal(env, did, "agent_event", when, {"name": name, "count": 1})


def measure(env, did, kind="pause_before_launch", params=None, created=None, expires=None, target=GAME) -> str:
    created = created or at(9, 8)
    if params is None:
        params = {"wait_seconds": 40} if kind == "pause_before_launch" else {}
    with clock.frozen(created), env.ctx.db.transaction() as con:
        return measures.create(con, family_id=env.family_id, device_id=did,
                               target_kind="device" if kind == "device_slowdown" else "app",
                               target="" if kind == "device_slowdown" else target, kind=kind, params=params, reason="Ночная игра",
                               expires_at=expires or at(20, 8), created_by="parent", created_by_id=env.parent_id, max_days=30)["id"]


def revoke(env, mid, when):
    with clock.frozen(when), env.ctx.db.transaction() as con:
        measures.revoke(con, family_id=env.family_id, measure_id=mid, actor_type="parent", actor_id=env.parent_id)


def rep(env, did, now=NOW, day=None):
    with clock.frozen(now), env.ctx.db.read() as con:
        return outcomes.report(con, env.family_id, did, day)


def seen(env, did, when):
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE device SET last_seen_at=? WHERE id=?", (clock.iso(when) if when else None, did))


def paused_launch(env, did, start, wait=40, secs=600):
    session(env, did, AGENT, start - timedelta(seconds=wait + 3), wait + 2)
    session(env, did, GAME, start, secs, "Игра")


# --- паузы ------------------------------------------------------------------------------------------------------------
def test_pause_classification_with_grace(env, device):
    did = device["device_id"]
    measure(env, did)
    paused_launch(env, did, at(9, 15), secs=100)
    session(env, did, GAME, at(9, 15, 2, 0), 60)          # вернулся через 20 с
    session(env, did, GAME, at(9, 18), 60)                # без паузы
    m = rep(env, did)["measures"][0]
    assert (m["launches"], m["paused"], m["returned"], m["not_confirmed"]) == (3, 1, 1, 1)
    assert m["verdict"] == "partial" and m["wait_seconds"] == [40]


def test_pause_works_and_flash_before_pause_screen_is_not_a_launch(env, device):
    did = device["device_id"]
    measure(env, did, params={"wait_seconds": 10})
    session(env, did, GAME, at(9, 15, 0, 0), 1)           # мелькнуло
    session(env, did, AGENT, at(9, 15, 0, 1), 12)
    session(env, did, GAME, at(9, 15, 0, 14), 300)
    m = rep(env, did)["measures"][0]
    assert (m["launches"], m["paused"], m["verdict"]) == (1, 1, "works")


def test_pause_short_screen_not_counted_and_not_tested(env, device):
    did = device["device_id"]
    measure(env, did)
    signal(env, did, "screen", at(9, 12), {"kind": "on"})
    assert rep(env, did)["measures"][0]["verdict"] == "not_tested"
    session(env, did, AGENT, at(9, 14, 59, 40), 18)
    session(env, did, GAME, at(9, 15), 100)
    assert rep(env, did)["measures"][0]["verdict"] == "not_confirmed"


def test_renewed_measure_is_one_item_and_wait_of_the_moment(env, device):
    did = device["device_id"]
    first = measure(env, did, params={"wait_seconds": 10})
    revoke(env, first, at(9, 16))
    measure(env, did, params={"wait_seconds": 60}, created=at(9, 16))
    paused_launch(env, did, at(9, 15), wait=10)
    paused_launch(env, did, at(9, 17), wait=10)           # под новой мерой 10 с уже мало
    items = rep(env, did)["measures"]
    assert len(items) == 1 and len(items[0]["measure_ids"]) == 2
    assert items[0]["wait_seconds"] == [10, 60] and (items[0]["paused"], items[0]["not_confirmed"]) == (1, 1)


def test_revoked_mid_period(env, device):
    did = device["device_id"]
    mid = measure(env, did)
    paused_launch(env, did, at(9, 15))
    revoke(env, mid, at(9, 18))
    session(env, did, GAME, at(9, 20), 100)               # после снятия паузы не ждём
    m = rep(env, did)["measures"][0]
    assert (m["launches"], m["verdict"]) == (1, "works")


def test_no_data_is_unknown_and_text_does_not_claim(env, device):
    did = device["device_id"]
    measure(env, did)
    measure(env, did, "block_app", target="com.example.other")
    r = rep(env, did)
    by = {m["kind"]: m for m in r["measures"]}
    assert [m["verdict"] for m in r["measures"]] == ["unknown", "unknown"]
    assert by["pause_before_launch"]["launches"] is None and r["usage"]["screen"]["seconds"] is None
    assert r["coverage"]["status"] == "unknown"
    text = texts.measures_report_text(r, "Подросток", "Телефон")
    assert "еизвестно" in text and "сработало" not in text.lower() and "срабатывала" not in text


# --- замедление -------------------------------------------------------------------------------------------------------
def slow(env, did, **kw):
    return measure(env, did, "device_slowdown",
                   {"mode": "bandwidth", "kbps": 128, "daily_window": {"start": "23:30", "end": "07:00"}}, **kw)


LIMIT_BYTES = 128 * 1000 * 3600 // 8


def test_slowdown_verdicts(env, device):
    did = device["device_id"]
    slow(env, did)
    assert rep(env, did)["measures"][0]["verdict"] == "unknown"
    net(env, did, at(9, 23), LIMIT_BYTES * 10)            # час 23:00 лежит в окне только наполовину
    net(env, did, at(9, 20), LIMIT_BYTES * 3)             # вне окна
    assert rep(env, did)["measures"][0]["verdict"] == "unknown"
    net(env, did, at(10, 2), LIMIT_BYTES // 2)
    net(env, did, at(10, 2), LIMIT_BYTES // 4, pkg="system")
    m = rep(env, did)["measures"][0]
    assert m["verdict"] == "consistent" and m["peak"]["down_kbps"] == 96 and m["hours_checked"] == 1
    assert m["outside_peak"]["down_kbps"] == 384
    agent_event(env, did, "vpn_device_shaped", at(10, 3))
    assert rep(env, did)["measures"][0]["verdict"] == "confirmed"
    net(env, did, at(10, 4), 0, LIMIT_BYTES * 2)
    m = rep(env, did)["measures"][0]
    assert m["verdict"] == "exceeded" and m["peak"]["up_kbps"] == 256 and m["limit_kbps"] == 128
    text = texts.measures_report_text(rep(env, did), "Подросток", "Телефон")
    assert "Не держалось" in text and "04:00" in text


def test_dst_night(env, device):
    did = device["device_id"]
    slow(env, did, created=at(24, 8, month=10), expires=at(28, 8, month=10))
    r = rep(env, did, now=at(25, 10, month=10))           # 25.10 часы переводят назад
    a, b = clock.parse_iso(r["period_start"]), clock.parse_iso(r["period_end"])
    assert b - a == timedelta(hours=25)
    (s, e), = r["measures"][0]["active"]
    assert clock.parse_iso(e) - clock.parse_iso(s) == timedelta(hours=8, minutes=30)


# --- что изменилось ---------------------------------------------------------------------------------------------------
def test_baseline_median_enough_and_new_apps(env, device):
    did = device["device_id"]
    session(env, did, GAME, at(1, 20), 60)                # сбор начался посреди этих суток: они неполные, в «до» не входят
    for day, minutes in ((2, 60), (3, 120), (4, 90)):
        session(env, did, GAME, at(day, 15), minutes * 60)
        session(env, did, GAME, at(day, 23, 30), 600)
    measure(env, did, created=at(5, 12))
    session(env, did, GAME, at(5, 15), 9999)              # сутки начала мер не входят в «до»
    paused_launch(env, did, at(9, 15), secs=1200)
    session(env, did, "com.example.new", at(9, 17), 400, "Новое")
    u = rep(env, did)["usage"]
    assert u["baseline"]["n"] == 3 and u["baseline"]["enough"] is True
    assert u["targets"][0]["seconds"] == 1200
    assert u["targets"][0]["baseline"] == {"median": 6000, "min": 4200, "max": 7800}
    assert u["night"]["seconds"] == 0 and u["night"]["baseline"]["median"] == 600
    assert [a["untrusted_package"] for a in u["new_without_measures"]] == ["com.example.new"]
    early = rep(env, did, day="2026-12-07")
    assert early["usage"]["baseline"]["enough"] is False
    session(env, did, GAME, at(6, 15), 60)
    assert "Рано судить" in texts.measures_report_text(rep(env, did, day="2026-12-07"), "Подросток", "Телефон")


def test_app_slowdown(env, device):
    did = device["device_id"]
    measure(env, did, "app_slowdown", {"mode": "bandwidth", "kbps": 64})
    signal(env, did, "screen", at(9, 12), {"kind": "on"})
    assert rep(env, did)["measures"][0]["verdict"] == "not_tested"
    session(env, did, GAME, at(9, 15), 100)
    assert rep(env, did)["measures"][0]["verdict"] == "unknown"
    agent_event(env, did, "vpn_shaped", at(9, 15, 10))
    assert rep(env, did)["measures"][0]["verdict"] == "confirmed"
    measure(env, did, "app_slowdown", {"mode": "bandwidth", "kbps": 64}, target="com.example.other")
    assert rep(env, did)["measures"][0]["verdict"] == "unknown"


# --- доступ -----------------------------------------------------------------------------------------------------------
def test_http_dates_and_foreign_family(env, device):
    did = device["device_id"]
    url = f"/v1/parent/devices/{did}/measures-report"
    with clock.frozen(NOW):
        h = lambda **kw: env.parent_headers(key=None, **kw)  # noqa: E731
        assert env.client.get(url, headers=h()).json()["date"] == "2026-12-10"
        assert env.client.get(url, params={"date": "2026-12-11"}, headers=h()).status_code == 422
        assert env.client.get(url, params={"date": "2026-11-09"}, headers=h()).status_code == 422
        assert env.client.get("/v1/parent/devices/nope/measures-report", headers=h()).status_code == 404
    with clock.frozen(at(10, 8, 59)):
        assert env.client.get(url, headers=env.parent_headers(key=None)).json()["date"] == "2026-12-09"
    with env.ctx.db.transaction() as con:
        from ry007 import families
        families.create_family(con, name="Другая", timezone="UTC", parent_telegram_user_id=OTHER_TG,
                               parent_display_name="Папа", teen_display_name="Ребёнок")
    with clock.frozen(NOW):
        assert env.client.get(url, headers=env.parent_headers(user_id=OTHER_TG, key=None)).status_code == 404


def test_advisor_reads_and_bot_command(env, device):
    did = device["device_id"]
    measure(env, did)
    paused_launch(env, did, at(9, 15))
    actor = parent_service.Actor(env.family_id, env.parent_id, "bot")
    with env.ctx.db.transaction() as con:
        token = tokens.issue(con, actor, max_active=5, request_id="t", role="advisor")["token"]
    bot = BotHandler(env.ctx)
    with clock.frozen(NOW):
        err, out = McpClient(env, token).call("measures_report", {"device_id": did})
        assert not err and out["measures"][0]["verdict"] == "works"
        text = bot.handle_update(tg_update(901, PARENT_TG, "/effect"))[0].text
        assert "паузы срабатывали" in text and "«Игра»" in text and 10 <= len(text.splitlines()) <= 18
        assert "к 09:00 09.12" in bot.handle_update(tg_update(902, PARENT_TG, "/effect вчера"))[0].text
        assert "/effect" in bot.handle_update(tg_update(903, PARENT_TG, "/help"))[0].text


# --- утреннее сообщение -----------------------------------------------------------------------------------------------
def scan(env, now, **kw):
    with clock.frozen(now), env.ctx.db.transaction() as con:
        return watch.scan_measures_report(con, **kw)


def queued(env):
    with env.ctx.db.read() as con:
        return [json.loads(r["payload_json"]) for r in con.execute(
            "SELECT payload_json FROM notification_outbox WHERE dedup_key LIKE 'measures_report:%'")]


def test_scan_waits_for_contact_dedups_and_sends(env, device):
    did = device["device_id"]
    measure(env, did)
    seen(env, did, at(10, 8))
    assert scan(env, at(10, 8, 59)) == 0
    assert scan(env, at(10, 9, 30)) == 0                  # телефон после 09:00 ещё не выходил на связь
    seen(env, did, at(10, 9, 40))
    assert scan(env, at(10, 9, 45)) == 1
    assert scan(env, at(10, 10)) == 0
    assert queued(env)[0]["date"] == "2026-12-10"
    sender = FakeSender()
    with clock.frozen(at(10, 10)):
        asyncio.run(outbox.flush(env.ctx.db, sender))
    assert sender.sent[0][1].startswith("Итог по мерам") and "обойти" not in sender.sent[0][1]


def test_scan_sends_at_noon_and_skips_after_21(env, device):
    did = device["device_id"]
    measure(env, did)
    seen(env, did, None)
    assert scan(env, at(10, 11, 59)) == 0
    assert scan(env, at(10, 21)) == 0
    assert scan(env, at(10, 12)) == 1
    with clock.frozen(at(10, 12)), env.ctx.db.read() as con:
        row = con.execute("SELECT * FROM notification_outbox WHERE dedup_key LIKE 'measures_report:%'").fetchone()
        assert "еизвестно" in outbox.render(con, row)[1]


def test_scan_off_without_measures_and_render_failure(env, device, monkeypatch):
    did = device["device_id"]
    seen(env, did, at(10, 9, 30))
    assert scan(env, at(10, 10)) == 0
    measure(env, did)
    assert scan(env, at(10, 10), enabled=False) == 0
    assert scan(env, at(10, 10)) == 1
    monkeypatch.setattr(outcomes, "report", lambda *a, **k: 1 / 0)
    sender = FakeSender()
    with clock.frozen(at(10, 10)):
        asyncio.run(outbox.flush(env.ctx.db, sender))
    assert "неизвестно" in sender.sent[0][1]


@pytest.mark.parametrize("raw, value", [("", True), ("1", True), ("0", False)])
def test_env_switch(monkeypatch, raw, value):
    monkeypatch.setenv("RY007_MEASURES_REPORT", raw)
    assert Settings.from_env().measures_report is value


def test_device_slowdown_late_confirmation_counts_only_within_lag(env):
    """Счётчик замедления приходит с опозданием: до 2 часов после конца отрезка засчитываем, позже — нет."""
    did = env.enroll_device()["device_id"]
    measure(env, did, "device_slowdown", {"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00", "end": "05:00"}})
    net(env, did, at(10, 2), 1000)
    agent_event(env, did, "vpn_device_shaped", at(10, 7, 30))
    assert rep(env, did)["measures"][0]["verdict"] == "consistent"
    agent_event(env, did, "vpn_device_shaped", at(10, 6, 30))
    assert rep(env, did)["measures"][0]["verdict"] == "confirmed"
