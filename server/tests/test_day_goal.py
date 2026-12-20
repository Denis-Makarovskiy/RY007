"""ADR-019: цель дня. Проверка пределов, раздела политики `device.day_goal`, суток семьи, идемпотентности, аудита, приёма событий,
выполнения, заявок «Я сделал», MCP (роли и подтверждение), бота, суточного отчёта и флажков здоровья. Все данные выдуманные."""
from __future__ import annotations

import asyncio
import json
import uuid
from datetime import datetime, timedelta

import pytest

from conftest import PARENT_TG, FakeSender, McpClient, idem, make_init_data, tg_update
from ry007 import clock, health, day_goal
from ry007.bot.handler import BotHandler
from ry007.mcp import tokens
from ry007.notify import outbox
from ry007.parent_service import Actor

T = "2026-12-18T10:00:00Z"        # пятница; в Белграде (UTC+1) 11:00, сутки 2026-12-18
DAY = "2026-12-18"
MINIAPP = "https://miniapp.example/app/"
OTHER_TG = 700077


@pytest.fixture(autouse=True)
def frozen_time():
    with clock.frozen(T):
        yield


# --- помощники ----------------------------------------------------------------------------------------------------------
def goal_body(**over) -> dict:
    body = {"title": "Английский",
            "items": [{"kind": "app_minutes", "title": "Duolingo", "package": "com.duolingo", "minutes": 30},
                      {"kind": "manual", "title": "Уроки"}],
            "allowed": ["com.google.android.apps.maps"], "reason": "Договорились на неделю"}
    body.update(over)
    return body


def put_goal(env, device, body=None, *, key=None, expect=200):
    h = env.parent_headers(key=key or "new")
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=body or goal_body(), headers=h)
    assert r.status_code == expect, r.text
    return r.json()


def get_goal(env, device):
    r = env.client.get(f"/v1/parent/devices/{device['device_id']}/day-goal", headers=env.parent_headers(key=None))
    assert r.status_code == 200, r.text
    return r.json()


def mark(env, device, item_id, done=True, *, key="new", expect=200):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/mark", json={"item_id": item_id, "done": done},
                        headers=env.parent_headers(key=key))
    assert r.status_code == expect, r.text
    return r.json()


def policy_goal(env, device) -> dict | None:
    return env.fetch_policy(device["device_token"]).get("device", {}).get("day_goal")


def progress_ev(goal_id, counted=0, *, open_s=None, idle_s=0, day=DAY, activity="checked", unlocks=0, completed=False, at=T, item="i1") -> dict:
    return {"type": "goal_progress", "occurred_at": at, "goal_id": goal_id, "day": day, "activity": activity, "unlocks": unlocks,
            "completed": completed,
            "items": [{"id": item, "counted_s": counted, "open_s": counted + idle_s if open_s is None else open_s, "idle_s": idle_s}]}


def post_events(env, device, events, at=T, expect=202):
    h = env.device_headers(device["device_token"])
    h.update(idem())
    with clock.frozen(at):
        r = env.client.post("/v1/device/signals", json={"events": events}, headers=h)
    assert r.status_code == expect, r.text
    return r


def rows(env, sql, *a):
    with env.ctx.db.read() as con:
        return [dict(r) for r in con.execute(sql, a).fetchall()]


def audit_rows(env, action):
    return rows(env, "SELECT * FROM audit_log WHERE action=? ORDER BY rowid", action)


def flush(env, sender):
    return asyncio.run(outbox.flush(env.ctx.db, sender, miniapp_url=MINIAPP))


def outbox_kinds(env, kind):
    return rows(env, "SELECT * FROM notification_outbox WHERE kind=?", kind)


@pytest.fixture()
def goal(env, device):
    """Действующая цель на устройстве: Duolingo 30 мин (i1) и ручной пункт «Уроки» (i2)."""
    st = put_goal(env, device)
    return st["goal"]["id"]


@pytest.fixture()
def bot(env):
    return BotHandler(env.ctx)


def cb(update_id, user_id, data, message_id=55):
    return {"update_id": update_id, "callback_query": {
        "id": f"cbq{update_id}", "from": {"id": user_id, "is_bot": False, "first_name": "Мама"}, "data": data,
        "message": {"message_id": message_id, "date": 1, "chat": {"id": user_id, "type": "private"}}}}


# --- проверка пределов ------------------------------------------------------------------------------------------------------
def _items(n):
    return [{"kind": "manual", "title": f"Пункт {i}"} for i in range(n)]


def _app(**over):
    base = {"kind": "app_minutes", "title": "Duolingo", "package": "com.duolingo", "minutes": 30}
    base.update(over)
    return base


BAD = [
    ("нет пунктов", {"items": []}),
    ("11 пунктов", {"items": _items(11)}),
    ("минут 0", {"items": [_app(minutes=0)]}),
    ("минут 601", {"items": [_app(minutes=601)]}),
    ("минуты строкой", {"items": [_app(minutes="30")]}),
    ("минуты bool", {"items": [_app(minutes=True)]}),
    ("плохой пакет", {"items": [_app(package="не пакет")]}),
    ("пакет без точки", {"items": [_app(package="duolingo")]}),
    ("ручной пункт с пакетом", {"items": [{"kind": "manual", "title": "Уроки", "package": "com.duolingo"}]}),
    ("неизвестный вид", {"items": [{"kind": "other", "title": "x"}]}),
    ("повтор приложения", {"items": [_app(), _app(title="Ещё раз")]}),
    ("повтор id", {"items": [{"kind": "manual", "title": "a", "id": "x"}, {"kind": "manual", "title": "b", "id": "x"}]}),
    ("плохой id", {"items": [{"kind": "manual", "title": "a", "id": "Большой Id"}]}),
    ("пустое название пункта", {"items": [{"kind": "manual", "title": "  "}]}),
    ("название пункта 61", {"items": [{"kind": "manual", "title": "я" * 61}]}),
    ("название цели 81", {"title": "я" * 81}),
    ("дни недели 0", {"weekdays": [0]}),
    ("дни недели 8", {"weekdays": [8]}),
    ("дни недели пусто", {"weekdays": []}),
    ("дни недели повтор", {"weekdays": [1, 1]}),
    ("разрешённых 31", {"allowed": [f"com.example.app{chr(97 + i % 26)}{chr(97 + i // 26)}" for i in range(31)]}),
    ("разрешённый не пакет", {"allowed": ["bad package"]}),
    ("grace 0", {"grace_minutes": 0}),
    ("grace 31", {"grace_minutes": 31}),
    ("grace строкой", {"grace_minutes": "5"}),
    ("start 3", {"puzzle": {"start": 3}}),
    ("start 37", {"puzzle": {"start": 37, "max": 100}}),
    ("step 0", {"puzzle": {"step": 0}}),
    ("step 21", {"puzzle": {"step": 21}}),
    ("ratio 1.0", {"puzzle": {"progression": "geometric", "ratio": 1.0}}),
    ("ratio 3.1", {"puzzle": {"progression": "geometric", "ratio": 3.1}}),
    ("ratio bool", {"puzzle": {"ratio": True}}),
    ("max 3", {"puzzle": {"max": 3}}),
    ("max 101", {"puzzle": {"max": 101}}),
    ("max меньше start", {"puzzle": {"start": 20, "max": 10}}),
    ("прогрессия", {"puzzle": {"progression": "fibonacci"}}),
    ("лишнее поле пазла", {"puzzle": {"colour": "red"}}),
    ("лишнее поле тела", {"family_id": "x"}),
]


@pytest.mark.parametrize("why,over", BAD, ids=[b[0] for b in BAD])
def test_goal_limits_rejected(env, device, why, over):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(**over), headers=env.parent_headers())
    assert r.status_code == 422, (why, r.text)
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal")[0]["n"] == 0
    assert audit_rows(env, "day_goal.set") == []


def test_goal_limits_boundaries_accepted(env, device):
    body = goal_body(items=[_app(minutes=1)] + [{"kind": "manual", "title": f"п{i}"} for i in range(9)], weekdays=[1, 7], grace_minutes=30,
                     puzzle={"progression": "geometric", "start": 36, "step": 20, "ratio": 3.0, "max": 100},
                     allowed=[f"com.example.app{chr(97 + i % 26)}{chr(97 + i // 26)}" for i in range(30)])
    st = put_goal(env, device, body)
    assert len(st["goal"]["items"]) == 10 and st["goal"]["puzzle"]["ratio"] == 3.0
    put_goal(env, device, goal_body(items=[_app(minutes=600)], puzzle={"start": 4, "max": 4, "ratio": 1.1, "step": 1}))


def test_item_ids_assigned_and_kept(env, device):
    st = put_goal(env, device, goal_body(items=[{"kind": "manual", "title": "a", "id": "i1"}, _app(), {"kind": "manual", "title": "c"}]))
    assert [i["id"] for i in st["goal"]["items"]] == ["i1", "i2", "i3"]


def test_foreign_and_revoked_device(env, device):
    r = env.client.post("/v1/parent/devices/nope/day-goal", json=goal_body(), headers=env.parent_headers())
    assert r.status_code == 404
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={"reason": "тест"}, headers=env.parent_headers())
    assert r.status_code == 200
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(), headers=env.parent_headers())
    assert r.status_code == 409


# --- раздел политики ---------------------------------------------------------------------------------------------------------
def test_policy_section_shape(env, device, goal):
    sec = policy_goal(env, device)
    assert sec is not None
    rev = sec.pop("rev")
    assert len(rev) == 16 and all(c in "0123456789abcdef" for c in rev)
    assert sec == {
        "id": goal, "day": DAY, "day_start": "2026-12-17T23:00:00Z", "day_end": "2026-12-18T23:00:00Z", "title": "Английский",
        "grace_minutes": 5,
        "items": [{"id": "i1", "kind": "app_minutes", "title": "Duolingo", "package": "com.duolingo", "minutes": 30},
                  {"id": "i2", "kind": "manual", "title": "Уроки", "done": False}],
        "allowed": ["com.google.android.apps.maps"],
        "puzzle": {"progression": "arithmetic", "start": 4, "step": 2, "ratio": 1.5, "max": 64}, "server_done": False}


def test_policy_without_goal_has_no_section(env, device):
    assert policy_goal(env, device) is None


def test_policy_version_ignores_goal(env, device):
    v0 = env.fetch_policy(device["device_token"])["version"]
    put_goal(env, device)
    assert env.fetch_policy(device["device_token"])["version"] == v0


def test_rev_changes_with_content_and_marks(env, device, goal):
    a = policy_goal(env, device)["rev"]
    assert policy_goal(env, device)["rev"] == a
    mark(env, device, "i2")
    b = policy_goal(env, device)["rev"]
    assert b != a
    put_goal(env, device, goal_body(title="Английский язык"))
    assert policy_goal(env, device)["rev"] != b


def test_weekday_off_section_absent(env, device, goal):
    put_goal(env, device, goal_body(weekdays=[1, 2]))   # пятница не в списке
    assert policy_goal(env, device) is None
    st = get_goal(env, device)
    assert st["goal"] is not None and st["today"]["applies"] is False and st["progress"] is None
    put_goal(env, device, goal_body(weekdays=[5]))
    assert policy_goal(env, device)["day"] == DAY
    with clock.frozen("2026-12-19T10:00:00Z"):   # суббота
        assert policy_goal(env, device) is None


def test_day_boundaries_in_family_timezone(env, device, goal):
    # Белград UTC+1: полночь семьи 23:00 UTC
    with clock.frozen("2026-12-17T22:59:59Z"):
        s = policy_goal(env, device)
        assert s["day"] == "2026-12-17" and s["day_end"] == "2026-12-17T23:00:00Z"
    with clock.frozen("2026-12-17T23:00:00Z"):
        s = policy_goal(env, device)
        assert s["day"] == "2026-12-18" and s["day_start"] == "2026-12-17T23:00:00Z" and s["day_end"] == "2026-12-18T23:00:00Z"
    with clock.frozen("2026-12-18T22:59:59Z"):
        assert policy_goal(env, device)["day"] == "2026-12-18"
    with clock.frozen("2026-12-18T23:00:00Z"):
        assert policy_goal(env, device)["day"] == "2026-12-19"


def test_weekday_follows_local_midnight(env, device, goal):
    put_goal(env, device, goal_body(weekdays=[6]))   # суббота
    with clock.frozen("2026-12-18T22:30:00Z"):   # в Белграде ещё пятница
        assert policy_goal(env, device) is None
    with clock.frozen("2026-12-18T23:30:00Z"):   # уже суббота
        assert policy_goal(env, device)["day"] == "2026-12-19"


def test_progress_resets_on_new_day(env, device, goal):
    post_events(env, device, [progress_ev(goal, 1800)])
    assert policy_goal(env, device)["server_done"] is False   # ручной пункт не отмечен
    mark(env, device, "i2")
    assert policy_goal(env, device)["server_done"] is True
    with clock.frozen("2026-12-18T23:30:00Z"):
        s = policy_goal(env, device)
        assert s["day"] == "2026-12-19" and s["server_done"] is False and s["items"][1]["done"] is False


def test_clear_removes_section(env, device, goal):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/clear", json={"reason": "Закончили"}, headers=env.parent_headers())
    assert r.status_code == 200
    assert policy_goal(env, device) is None
    assert get_goal(env, device)["goal"] is None
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/clear", json={}, headers=env.parent_headers())
    assert r.status_code == 404
    put_goal(env, device)   # после снятия можно поставить заново: новая цель
    assert policy_goal(env, device)["id"] != goal


def test_set_updates_in_place_keeps_id_and_marks(env, device, goal):
    mark(env, device, "i2")
    put_goal(env, device, goal_body(title="Английский и уроки"))
    assert policy_goal(env, device)["id"] == goal
    assert policy_goal(env, device)["items"][1]["done"] is True
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal")[0]["n"] == 1


# --- идемпотентность и аудит -------------------------------------------------------------------------------------------------
def test_set_idempotent_and_audited(env, device):
    key = str(uuid.uuid4())
    a = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(), headers=env.parent_headers(key=key))
    b = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(), headers=env.parent_headers(key=key))
    assert a.status_code == b.status_code == 200 and a.json() == b.json()
    assert b.headers.get("Idempotent-Replayed") == "true"
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal")[0]["n"] == 1
    au = audit_rows(env, "day_goal.set")
    assert len(au) == 1
    assert au[0]["actor_type"] == "parent" and au[0]["actor_id"] == env.parent_id and au[0]["reason"] == "Договорились на неделю"
    assert json.loads(au[0]["details_json"])["items"][0]["package"] == "com.duolingo"
    c = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(title="Другое"), headers=env.parent_headers(key=key))
    assert c.status_code == 409 and c.json()["error"] == "idempotency_key_reused"


def test_set_requires_idempotency_key(env, device):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(), headers=env.parent_headers(key=None))
    assert r.status_code == 400


def test_mark_clear_audited_with_default_reason(env, device, goal):
    key = str(uuid.uuid4())
    mark(env, device, "i2", key=key)
    mark(env, device, "i2", key=key)   # повтор: тот же ответ, одна запись
    au = audit_rows(env, "day_goal.mark")
    assert len(au) == 1 and au[0]["reason"] and json.loads(au[0]["details_json"]) == {
        "device_id": device["device_id"], "item_id": "i2", "day": DAY, "done": True}
    env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/clear", json={}, headers=env.parent_headers())
    assert len(audit_rows(env, "day_goal.clear")) == 1


def test_failed_set_writes_nothing(env, device):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal", json=goal_body(items=_items(11)), headers=env.parent_headers())
    assert r.status_code == 422
    assert audit_rows(env, "day_goal.set") == []


def test_mark_rules(env, device, goal):
    mark(env, device, "i1", expect=422)       # app_minutes отметить нельзя
    mark(env, device, "zz", expect=404)
    mark(env, device, "i2")
    st = get_goal(env, device)
    assert st["progress"]["items"][1]["done"] is True
    mark(env, device, "i2", done=False)
    assert get_goal(env, device)["progress"]["items"][1]["done"] is False
    put_goal(env, device, goal_body(weekdays=[1]))
    mark(env, device, "i2", expect=409)       # сегодня не её день


def test_other_family_cannot_touch(env, device, goal):
    from ry007 import families
    with env.ctx.db.transaction() as con:
        families.create_family(con, name="Чужая", timezone="UTC", parent_telegram_user_id=OTHER_TG, parent_display_name="Чужой",
                               teen_display_name="Ч")
    h = env.parent_headers(user_id=OTHER_TG)
    assert env.client.get(f"/v1/parent/devices/{device['device_id']}/day-goal", headers=h).status_code == 404
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/mark", json={"item_id": "i2"}, headers=env.parent_headers(user_id=OTHER_TG))
    assert r.status_code == 404


# --- приём событий -----------------------------------------------------------------------------------------------------------
def test_progress_status_unknown_then_reported(env, device, goal):
    st = get_goal(env, device)
    assert st["progress"]["data"] == "unknown" and st["progress"]["activity"] == "unknown"
    app = st["progress"]["items"][0]
    assert app["counted_s"] is None and app["done"] is False      # «неизвестно», а не 0
    post_events(env, device, [progress_ev(goal, 22 * 60, open_s=31 * 60, idle_s=9 * 60, unlocks=2)])
    st = get_goal(env, device)
    app = st["progress"]["items"][0]
    assert (app["counted_minutes"], app["minutes"], app["idle_minutes"], app["done"]) == (22, 30, 9, False)
    assert st["progress"]["unlocks"] == 2 and st["progress"]["data"] == "reported" and st["progress"]["completed"] is False


def test_progress_takes_max_and_threshold_exact(env, device, goal):
    post_events(env, device, [progress_ev(goal, 1799)])
    assert get_goal(env, device)["progress"]["items"][0]["done"] is False
    post_events(env, device, [progress_ev(goal, 1800)])
    assert get_goal(env, device)["progress"]["items"][0]["done"] is True
    post_events(env, device, [progress_ev(goal, 600)])   # телефон потерял состояние: меньше уже засчитанного не становится
    assert get_goal(env, device)["progress"]["items"][0]["counted_s"] == 1800


def test_progress_other_goal_or_day_not_counted(env, device, goal):
    post_events(env, device, [progress_ev(str(uuid.uuid4()), 3600), progress_ev(goal, 3600, day="2026-12-17")])
    assert get_goal(env, device)["progress"]["data"] == "unknown"
    fails = rows(env, "SELECT reason FROM feature_event WHERE feature='day_goal' AND outcome='failure'")
    assert {"reason": "goal_progress_ignored:goal_mismatch"} in fails


def test_event_schemas_strict(env, device, goal):
    base = progress_ev(goal, 10)
    for bad in ({**base, "extra": 1}, {**base, "activity": "great"}, {**base, "unlocks": -1}, {**base, "day": "18.12.2026"},
                {**base, "goal_id": "x"}, {**base, "items": [{"id": "i1", "counted_s": 86401, "open_s": 0, "idle_s": 0}]},
                {**base, "items": [{"id": "I 1", "counted_s": 1, "open_s": 1, "idle_s": 0}]},
                {**base, "items": [{"id": "i1", "counted_s": 1, "open_s": 1, "idle_s": 0, "extra": 1}]},
                {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 0, "kind": "puzzle", "pieces": 4, "solve_s": 3, "package": "com.x.y"},
                {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 2, "kind": "magic", "pieces": 4, "solve_s": 3, "package": "com.x.y"},
                {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 2, "kind": "puzzle", "pieces": 401, "solve_s": 3, "package": "com.x.y"},
                {"type": "goal_gate", "occurred_at": T, "goal_id": goal, "day": DAY, "outcome": "other", "package": "com.x.y"},
                {"type": "goal_gate", "occurred_at": T, "goal_id": goal, "day": DAY, "outcome": "left"},
                {"type": "goal_claim", "occurred_at": T, "goal_id": goal, "day": DAY},
                {"type": "goal_completed", "occurred_at": T, "goal_id": goal, "day": DAY}):
        post_events(env, device, [bad], expect=422)
    assert rows(env, "SELECT COUNT(*) AS n FROM signal WHERE type LIKE 'goal_%'")[0]["n"] == 0


def test_unlock_and_gate_stored_with_untrusted_package(env, device, goal):
    post_events(env, device, [
        {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 2, "kind": "puzzle", "pieces": 6, "solve_s": 41,
         "package": "com.example.game"},
        {"type": "goal_gate", "occurred_at": T, "goal_id": goal, "day": DAY, "outcome": "left", "untrusted_package": "com.example.chat"}])
    sig = rows(env, "SELECT type, payload_json FROM signal WHERE type IN ('goal_unlock','goal_gate') ORDER BY rowid")
    p0, p1 = json.loads(sig[0]["payload_json"]), json.loads(sig[1]["payload_json"])
    assert p0["untrusted_package"] == "com.example.game" and "package" not in p0 and p0["pieces"] == 6
    assert p1["untrusted_package"] == "com.example.chat"
    r = env.client.get("/v1/parent/signals?type=goal_unlock", headers=env.parent_headers(key=None))
    assert "untrusted_package" in r.json()["signals"][0]["payload"]


def test_event_id_dedup_for_goal_events(env, device, goal):
    ev = {**progress_ev(goal, 60), "event_id": str(uuid.uuid4())}
    post_events(env, device, [ev])
    post_events(env, device, [ev])
    assert rows(env, "SELECT COUNT(*) AS n FROM signal WHERE type='goal_progress'")[0]["n"] == 1


# --- выполнение ----------------------------------------------------------------------------------------------------------------
def test_completion_notifies_once_per_day(env, device, goal):
    post_events(env, device, [progress_ev(goal, 1800)])
    assert outbox_kinds(env, "goal_done") == []        # ручной пункт ещё не отмечен
    mark(env, device, "i2")
    assert len(outbox_kinds(env, "goal_done")) == 1
    post_events(env, device, [progress_ev(goal, 2400, completed=True)])
    mark(env, device, "i2", done=False)
    mark(env, device, "i2")
    assert len(outbox_kinds(env, "goal_done")) == 1    # один раз за сутки
    s = FakeSender()
    assert flush(env, s).sent == 1
    assert "Цель дня выполнена" in s.sent[0][1] and "Английский" in s.sent[0][1]
    with clock.frozen("2026-12-19T09:00:00Z"):         # следующие сутки: новое уведомление при новом выполнении
        post_events(env, device, [progress_ev(goal, 1800, day="2026-12-19")], at="2026-12-19T09:00:00Z")
        r = env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/mark", json={"item_id": "i2"},
                            headers=env.parent_headers(key="new"))
        assert r.status_code == 200
    assert len(outbox_kinds(env, "goal_done")) == 2


def test_goal_with_only_app_item_completes_by_progress(env, device):
    gid = put_goal(env, device, goal_body(items=[_app()]))["goal"]["id"]
    post_events(env, device, [progress_ev(gid, 1800)])
    assert policy_goal(env, device)["server_done"] is True
    assert len(outbox_kinds(env, "goal_done")) == 1


def test_phone_completed_claim_not_trusted(env, device, goal):
    """Телефон говорит «выполнено», а сервер по своим данным не согласен: решает сервер, уведомления нет."""
    post_events(env, device, [progress_ev(goal, 100, completed=True),
                              {"type": "goal_completed", "occurred_at": T, "goal_id": goal, "day": DAY, "at_server": T}])
    assert policy_goal(env, device)["server_done"] is False
    assert outbox_kinds(env, "goal_done") == []
    fails = [r["reason"] for r in rows(env, "SELECT reason FROM feature_event WHERE feature='day_goal' AND outcome='failure'")]
    assert "completed_unconfirmed" in fails


def test_goal_edit_can_complete(env, device, goal):
    post_events(env, device, [progress_ev(goal, 1800)])
    put_goal(env, device, goal_body(items=[_app()]))     # убрали ручной пункт: цель выполнена
    assert policy_goal(env, device)["server_done"] is True and len(outbox_kinds(env, "goal_done")) == 1


# --- заявки «Я сделал» -------------------------------------------------------------------------------------------------------
def claim_ev(goal_id, item="i2", day=DAY):
    return {"type": "goal_claim", "occurred_at": T, "goal_id": goal_id, "day": day, "item_id": item}


def test_claim_creates_pending_and_notifies_with_buttons(env, device, goal):
    post_events(env, device, [claim_ev(goal)])
    cl = rows(env, "SELECT * FROM day_goal_claim")
    assert len(cl) == 1 and cl[0]["status"] == "pending" and cl[0]["item_id"] == "i2" and cl[0]["day"] == DAY
    s = FakeSender()
    flush(env, s)
    assert len(s.sent) == 1 and "Я сделал" in s.sent[0][1] and "Уроки" in s.sent[0][1]
    flat = [b for row in s.keyboards[0] for b in row]
    assert [b.callback_data for b in flat] == [f"gc:y:{cl[0]['id']}", f"gc:n:{cl[0]['id']}"]
    assert get_goal(env, device)["pending_claims"][0]["item_id"] == "i2"
    post_events(env, device, [claim_ev(goal)])           # повтор, пока заявка открыта: второй заявки нет
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal_claim")[0]["n"] == 1
    assert len(outbox_kinds(env, "goal_claim")) == 1


@pytest.mark.parametrize("ev_over", [{"item": "i1"}, {"item": "nope"}, {"day": "2026-12-17"}], ids=["не ручной", "нет пункта", "не тот день"])
def test_claim_ignored(env, device, goal, ev_over):
    post_events(env, device, [claim_ev(goal, **ev_over)])
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal_claim")[0]["n"] == 0
    assert outbox_kinds(env, "goal_claim") == []


def test_claim_other_goal_ignored(env, device, goal):
    post_events(env, device, [claim_ev(str(uuid.uuid4()))])
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal_claim")[0]["n"] == 0


def test_claim_for_done_item_ignored_and_rate_limited(env, device, goal):
    mark(env, device, "i2")
    post_events(env, device, [claim_ev(goal)])
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal_claim")[0]["n"] == 0
    mark(env, device, "i2", done=False)
    for i in range(day_goal.CLAIMS_PER_ITEM_PER_DAY + 2):
        post_events(env, device, [claim_ev(goal)])
        with env.ctx.db.transaction() as con:
            con.execute("UPDATE day_goal_claim SET status='rejected' WHERE status='pending'")
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal_claim")[0]["n"] == day_goal.CLAIMS_PER_ITEM_PER_DAY


def test_claim_accept_via_bot_button(env, device, goal, bot):
    post_events(env, device, [progress_ev(goal, 1800), claim_ev(goal)])
    cid = rows(env, "SELECT id FROM day_goal_claim")[0]["id"]
    out = bot.handle_callback(cb(10, PARENT_TG, f"gc:y:{cid}"))
    assert out.clear_keyboard == (PARENT_TG, 55)
    assert "Засчитано" in out.replies[0].text and "Цель дня выполнена" in out.replies[0].text
    assert rows(env, "SELECT status, decided_channel FROM day_goal_claim")[0] == {"status": "accepted", "decided_channel": "bot"}
    assert policy_goal(env, device)["items"][1]["done"] is True and policy_goal(env, device)["server_done"] is True
    au = audit_rows(env, "day_goal.claim_decide")
    assert len(au) == 1 and json.loads(au[0]["details_json"])["accepted"] is True and au[0]["actor_id"] == env.parent_id
    assert len(outbox_kinds(env, "goal_done")) == 1
    again = bot.handle_callback(cb(11, PARENT_TG, f"gc:y:{cid}"))
    assert "Уже решено" in again.replies[0].text
    redelivered = bot.handle_callback(cb(10, PARENT_TG, f"gc:y:{cid}"))      # тот же update_id
    assert redelivered.replies == []
    assert len(audit_rows(env, "day_goal.claim_decide")) == 1


def test_claim_reject_via_http_then_claim_again(env, device, goal):
    post_events(env, device, [claim_ev(goal)])
    cid = rows(env, "SELECT id FROM day_goal_claim")[0]["id"]
    key = str(uuid.uuid4())
    r = env.client.post(f"/v1/parent/day-goal/claims/{cid}/decide", json={"accept": False}, headers=env.parent_headers(key=key))
    assert r.status_code == 200 and r.json()["result"] == "rejected"
    r2 = env.client.post(f"/v1/parent/day-goal/claims/{cid}/decide", json={"accept": False}, headers=env.parent_headers(key=key))
    assert r2.json() == r.json() and len(audit_rows(env, "day_goal.claim_decide")) == 1
    assert policy_goal(env, device)["items"][1]["done"] is False
    post_events(env, device, [claim_ev(goal)])        # после отказа можно попросить ещё раз
    assert len(rows(env, "SELECT * FROM day_goal_claim WHERE status='pending'")) == 1
    r3 = env.client.post("/v1/parent/day-goal/claims/nope/decide", json={"accept": True}, headers=env.parent_headers())
    assert r3.status_code == 404


def test_claim_expires_next_day(env, device, goal, bot):
    post_events(env, device, [claim_ev(goal)])
    cid = rows(env, "SELECT id FROM day_goal_claim")[0]["id"]
    with clock.frozen("2026-12-19T09:00:00Z"):
        out = bot.handle_callback(cb(20, PARENT_TG, f"gc:y:{cid}"))
    assert "Срок вышел" in out.replies[0].text
    assert rows(env, "SELECT status FROM day_goal_claim")[0]["status"] == "expired"
    assert policy_goal(env, device)["items"][1]["done"] is False


def test_claim_callback_other_family_not_found(env, device, goal, bot):
    from ry007 import families
    with env.ctx.db.transaction() as con:
        families.create_family(con, name="Чужая", timezone="UTC", parent_telegram_user_id=OTHER_TG, parent_display_name="Чужой", teen_display_name="Ч")
    post_events(env, device, [claim_ev(goal)])
    cid = rows(env, "SELECT id FROM day_goal_claim")[0]["id"]
    out = bot.handle_callback(cb(30, OTHER_TG, f"gc:y:{cid}"))
    assert "не найдена" in out.replies[0].text
    assert rows(env, "SELECT status FROM day_goal_claim")[0]["status"] == "pending"


def test_parent_mark_closes_pending_claim(env, device, goal):
    post_events(env, device, [claim_ev(goal)])
    mark(env, device, "i2")
    assert rows(env, "SELECT status FROM day_goal_claim")[0]["status"] == "accepted"
    s = FakeSender()
    flush(env, s)
    assert s.keyboards[0] in (None, []) or not s.keyboards[0]      # к отправке заявка уже решена: кнопок нет


def test_clear_expires_pending_claims(env, device, goal):
    post_events(env, device, [claim_ev(goal)])
    env.client.post(f"/v1/parent/devices/{device['device_id']}/day-goal/clear", json={}, headers=env.parent_headers())
    assert rows(env, "SELECT status FROM day_goal_claim")[0]["status"] == "expired"


# --- MCP ---------------------------------------------------------------------------------------------------------------------------
@pytest.fixture()
def advisor(env):
    with env.ctx.db.transaction() as con:
        tok = tokens.issue(con, Actor(env.family_id, env.parent_id, "bot"), max_active=5, request_id="t", role="advisor")["token"]
    return McpClient(env, tok)


MCP_SET = {"title": "Английский", "items": [{"kind": "app_minutes", "title": "Duolingo", "package": "com.duolingo", "minutes": 30}],
           "reason": "Просьба родителя"}


def test_mcp_set_requires_confirmation(env, device, mcp):
    err, text = mcp.call("day_goal_set", {"device_id": device["device_id"], **MCP_SET, "parent_confirmed": False})
    assert err and "confirmation_required" in text
    assert rows(env, "SELECT COUNT(*) AS n FROM day_goal")[0]["n"] == 0
    err, text = mcp.call("day_goal_set", {"device_id": device["device_id"], **MCP_SET})   # без параметра вовсе
    assert err


def test_mcp_set_get_mark_clear_flow(env, device, mcp):
    d = device["device_id"]
    err, out = mcp.call("day_goal_set", {"device_id": d, **MCP_SET, "items": MCP_SET["items"] + [{"kind": "manual", "title": "Уроки"}],
                                         "parent_confirmed": True})
    assert not err, out
    assert out["goal"]["title"] == "Английский" and len(out["goal"]["items"]) == 2
    au = audit_rows(env, "day_goal.set")
    assert len(au) == 1 and au[0]["reason"] == "Просьба родителя"
    assert json.loads(au[0]["details_json"])["change"] == "created"
    assert au[0]["channel"] == "mcp"
    err, out = mcp.call("day_goal_get", {"device_id": d})
    assert not err and out["progress"]["data"] == "unknown" and "note" in out
    err, out = mcp.call("day_goal_mark", {"device_id": d, "item_id": "i2", "parent_confirmed": True})
    assert not err and out["progress"]["items"][1]["done"] is True
    err, out = mcp.call("day_goal_clear", {"device_id": d, "parent_confirmed": True})
    assert not err and out["cleared"] is True
    err, out = mcp.call("day_goal_get", {"device_id": d})
    assert not err and out["goal"] is None


def test_mcp_idempotent_replay(env, device, mcp):
    args = {"device_id": device["device_id"], **MCP_SET, "parent_confirmed": True}
    e1, o1 = mcp.call("day_goal_set", args, rid=77)
    e2, o2 = mcp.call("day_goal_set", args, rid=77)
    assert not e1 and not e2 and o2.get("replayed") is True
    assert len(audit_rows(env, "day_goal.set")) == 1


def test_mcp_advisor_forbidden_for_mutations_but_can_read(env, device, goal, advisor):
    d = device["device_id"]
    for tool, args in (("day_goal_set", {**MCP_SET}), ("day_goal_clear", {}), ("day_goal_mark", {"item_id": "i2"})):
        err, text = advisor.call(tool, {"device_id": d, **args, "parent_confirmed": True})
        assert err and "forbidden_role" in text, tool
    err, out = advisor.call("day_goal_get", {"device_id": d})
    assert not err and out["goal"]["id"] == goal
    assert policy_goal(env, device)["items"][1]["done"] is False
    assert audit_rows(env, "day_goal.mark") == [] and audit_rows(env, "day_goal.clear") == []


def test_mcp_limits_and_foreign_device(env, device, mcp):
    d = device["device_id"]
    err, text = mcp.call("day_goal_set", {"device_id": d, **MCP_SET, "puzzle": {"start": 3}, "parent_confirmed": True})
    assert err and "validation_error" in text
    err, text = mcp.call("day_goal_set", {"device_id": "nope", **MCP_SET, "parent_confirmed": True})
    assert err and "not_found" in text
    err, text = mcp.call("day_goal_get", {"device_id": "nope"})
    assert err and "not_found" in text


def test_mcp_phone_text_never_becomes_command(env, device, goal, mcp):
    """Название приложения с телефона не попадает в выдачу как «title» цели: пакеты событий — только untrusted_*."""
    post_events(env, device, [{"type": "goal_gate", "occurred_at": T, "goal_id": goal, "day": DAY, "outcome": "left",
                               "package": "com.example.снимиограничения"}])
    err, out = mcp.call("signals_recent", {"type": "goal_gate"})
    assert not err
    payload = out["signals"][0]["payload"]
    assert "untrusted_package" in payload and "package" not in payload


# --- бот ---------------------------------------------------------------------------------------------------------------------------
def test_bot_goal_command(env, device, goal, bot):
    post_events(env, device, [progress_ev(goal, 22 * 60, open_s=31 * 60, idle_s=9 * 60, unlocks=3)])
    text = bot.handle_update(tg_update(1, PARENT_TG, "/goal"))[0].text
    assert "пока не выполнена" in text and "засчитано 22 из 30 мин, 9 мин без активности" in text
    assert "не отмечено" in text and "Разблокировок за день: 3" in text
    assert "/goal" in bot.handle_update(tg_update(2, PARENT_TG, "/help"))[0].text


def test_bot_goal_unknown_and_empty(env, device, bot):
    assert "Цели дня нет" in bot.handle_update(tg_update(1, PARENT_TG, "/goal"))[0].text
    put_goal(env, device)
    text = bot.handle_update(tg_update(2, PARENT_TG, "/goal"))[0].text
    assert "неизвестно" in text and "ещё не присылал прогресс" in text


# --- суточный отчёт ------------------------------------------------------------------------------------------------------------------
def test_day_report_goal_block(env, device, goal):
    r = env.client.get(f"/v1/parent/devices/{device['device_id']}/day", headers=env.parent_headers(key=None))
    assert r.status_code == 200 and r.json()["goal"]["data"] == "unknown" and r.json()["goal"]["completed"] is False
    post_events(env, device, [progress_ev(goal, 22 * 60, open_s=31 * 60, idle_s=9 * 60),
                              {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 1, "kind": "reminder", "pieces": 0,
                               "solve_s": 2, "package": "com.example.game"},
                              {"type": "goal_unlock", "occurred_at": T, "goal_id": goal, "day": DAY, "n": 2, "kind": "puzzle", "pieces": 6,
                               "solve_s": 40, "package": "com.example.game"},
                              {"type": "goal_gate", "occurred_at": T, "goal_id": goal, "day": DAY, "outcome": "left", "package": "com.example.game"}])
    g = env.client.get(f"/v1/parent/devices/{device['device_id']}/day", headers=env.parent_headers(key=None)).json()["goal"]
    assert g["data"] == "reported" and g["items"][0]["counted_s"] == 1320 and g["items"][0]["idle_s"] == 540
    assert g["unlocks"] == {"reminder": 1, "puzzle": 1, "max_pieces": 6} and g["gates"]["left"] == 1
    assert "package" not in json.dumps(g)       # пакеты с телефона в отчёт не идут


def test_day_report_goal_none_without_goal(env, device):
    r = env.client.get(f"/v1/parent/devices/{device['device_id']}/day", headers=env.parent_headers(key=None))
    assert r.json()["goal"] is None


# --- петля обратной связи --------------------------------------------------------------------------------------------------------
def test_feature_events_recorded(env, device, goal):
    policy_goal(env, device)
    post_events(env, device, [progress_ev(goal, 10)])
    ok = {r["reason"] for r in rows(env, "SELECT reason FROM feature_event WHERE feature='day_goal' AND outcome='success'")}
    assert {"set", "policy_section", "progress"} <= ok


def test_agent_goal_gate_failed_event(env, device):
    post_events(env, device, [{"type": "agent_event", "occurred_at": T, "name": "goal_gate_failed", "reason": "activity_not_started"}])
    fails = [r["reason"] for r in rows(env, "SELECT reason FROM feature_event WHERE feature='day_goal' AND outcome='failure'")]
    assert "gate_failed:activity_not_started" in fails


def _touch_device(env, device, at):
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE device SET last_seen_at=? WHERE id=?", (at, device["device_id"]))


def test_flag_progress_stale(env, device, goal):
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE day_goal SET updated_at='2026-12-17T09:00:00Z'")
    late = "2026-12-18T13:30:00Z"          # 14:30 в Белграде, цель с утра, телефон на связи, прогресса нет
    with clock.frozen(late):
        _touch_device(env, device, "2026-12-18T13:20:00Z")
        with env.ctx.db.read() as con:
            assert "day_goal_progress_stale" in health.flags(con)
    post_events(env, device, [progress_ev(goal, 60, at="2026-12-18T12:00:00Z")], at="2026-12-18T12:00:00Z")
    with clock.frozen("2026-12-18T13:30:00Z"):
        with env.ctx.db.read() as con:
            assert "day_goal_progress_stale" not in health.flags(con)
    with clock.frozen("2026-12-18T16:00:00Z"):     # снова 3 часа без прогресса, но телефон молчит: этим занимается silent_devices
        with env.ctx.db.read() as con:
            assert "day_goal_progress_stale" not in health.flags(con)
    with clock.frozen("2026-12-18T02:00:00Z"):     # ночью не флажок
        _touch_device(env, device, "2026-12-18T01:50:00Z")
        with env.ctx.db.read() as con:
            assert "day_goal_progress_stale" not in health.flags(con)


def test_flag_activity_unknown_long(env, device, goal):
    post_events(env, device, [progress_ev(goal, 60, activity="unknown", at="2026-12-17T09:00:00Z", day="2026-12-17")], at="2026-12-17T09:00:00Z")
    with clock.frozen(T):
        with env.ctx.db.read() as con:
            assert "day_goal_activity_unknown" in health.flags(con)
    post_events(env, device, [progress_ev(goal, 120, activity="checked")], at="2026-12-18T09:30:00Z")
    with clock.frozen(T):
        with env.ctx.db.read() as con:
            assert "day_goal_activity_unknown" not in health.flags(con)


def test_no_flags_without_goal(env, device):
    with env.ctx.db.read() as con:
        assert not [f for f in health.flags(con) if f.startswith("day_goal")]


# --- миграция и Mini App ----------------------------------------------------------------------------------------------------------
def test_ui_event_goal_accepted(env):
    r = env.client.post("/v1/parent/ui-events", json={"events": [{"name": "goal_opened", "screen": "goal"},
                                                                  {"name": "goal_saved", "screen": "goal"}]},
                        headers=env.parent_headers(key=None))
    assert r.status_code == 200 and r.json()["accepted"] == 2


def test_migration_keeps_signals_and_red_flags(tmp_path):
    """Миграция 0016 пересоздаёт signal и red_flag: старые строки сохраняются, новые типы принимаются."""
    import sqlite3
    from ry007 import migrations
    con = sqlite3.connect(tmp_path / "m.sqlite3")
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys=ON")
    found = [m for m in migrations.discover() if m[2] <= "0016_day_goal.sql"]   # позднее добавленные миграции не мешают
    assert found[-1][2].startswith("0016_day_goal")
    for v, name, fname, data in found[:-1]:
        for st in migrations._statements(data.decode()):  # noqa: SLF001
            con.execute(st)
    for st in migrations._statements(found[-1][3].decode()):  # noqa: SLF001
        con.execute(st)
    sql = con.execute("SELECT sql FROM sqlite_master WHERE name='signal'").fetchone()[0]
    assert all(t in sql for t in ("goal_progress", "goal_unlock", "goal_gate", "goal_claim", "goal_completed"))
    kinds = con.execute("SELECT sql FROM sqlite_master WHERE name='notification_outbox'").fetchone()[0]
    assert "goal_done" in kinds and "goal_claim" in kinds
    assert con.execute("SELECT name FROM sqlite_master WHERE name IN ('day_goal','day_goal_mark','day_goal_claim')").fetchall().__len__() == 3
