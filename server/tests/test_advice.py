"""ADR-016: принципы, предложения ИИ, прецеденты, роль токена advisor, карточка и кнопки бота. Все данные выдуманные."""
from __future__ import annotations

import asyncio
import json
import sqlite3
import uuid
from datetime import timedelta

import pytest

from ry007 import advice_limits as lim, clock, families, health, migrations, principles
from ry007.bot.handler import BotHandler
from ry007.mcp import tokens
from ry007.notify import outbox
from ry007.parent_service import Actor

from conftest import PARENT_TG, FakeSender, McpClient, idem, tg_update

SECOND_TG = 700003
OTHER_FAMILY_TG = 700099
MINIAPP = "https://miniapp.example/app/"


def q(env, sql, *a):
    with env.ctx.db.read() as con:
        return [dict(r) for r in con.execute(sql, a).fetchall()]


def one(env, sql, *a):
    with env.ctx.db.read() as con:
        return con.execute(sql, a).fetchone()[0]


def principle(env, text="Ночью телефон не для игр", client=None):
    r = (client or env.client).post("/v1/parent/principles", json={"text": text}, headers=env.parent_headers())
    assert r.status_code == 201, r.text
    return r.json()["id"]


@pytest.fixture()
def pid(env):
    return principle(env)


@pytest.fixture()
def advisor(env):
    with env.ctx.db.transaction() as con:
        tok = tokens.issue(con, Actor(env.family_id, env.parent_id, "bot"), max_active=5, request_id="t", role="advisor")["token"]
    return McpClient(env, tok)


@pytest.fixture()
def bot(env):
    return BotHandler(env.ctx)


def acreate(mcp, device, pid, **over):
    args = {"device_id": device["device_id"], "principle_id": pid, "situation": "Игра ночью 3 часа подряд",
            "why": "Нарушен принцип про ночной сон", "consequences": "Недосып, усталость на уроках",
            "kind": "warn", "target": "com.example.game", "duration_minutes": 120,
            "reason": "Ночью телефон нужен для сна", "client_ref": "ref-" + uuid.uuid4().hex[:10]}
    args.update(over)
    return mcp.call("advice_create", args)


def cb(update_id, user_id, data, message_id=55):
    return {"update_id": update_id, "callback_query": {
        "id": f"cbq{update_id}", "from": {"id": user_id, "is_bot": False, "first_name": "Мама"}, "data": data,
        "message": {"message_id": message_id, "date": 1, "chat": {"id": user_id, "type": "private"}}}}


def flush(env, sender):
    return asyncio.run(outbox.flush(env.ctx.db, sender, miniapp_url=MINIAPP))


def add_second_parent(env, tg=SECOND_TG):
    with env.ctx.db.transaction() as con:
        pid_ = str(uuid.uuid4())
        con.execute("INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES(?,?,?,?,?)",
                    (pid_, env.family_id, tg, "Папа", clock.iso(clock.now())))
    return pid_


def other_family(env):
    with env.ctx.db.transaction() as con:
        return families.create_family(con, name="Чужая", timezone="UTC", parent_telegram_user_id=OTHER_FAMILY_TG,
                                      parent_display_name="Чужой", teen_display_name="Чужой подросток")


def failures(env, feature, reason=None):
    sql = "SELECT reason FROM feature_event WHERE feature=? AND outcome='failure'"
    return [r["reason"] for r in q(env, sql, feature)] if reason is None else [r["reason"] for r in q(env, sql + " AND reason=?", feature, reason)]


# --- роли MCP ---------------------------------------------------------------------------------------------------------
MUTATING = {
    "measure_create": {"device_id": "x", "kind": "warn", "target": "com.example.game", "reason": "р", "expires_in_minutes": 5, "parent_confirmed": True},
    "measure_revoke": {"measure_id": "x", "parent_confirmed": True},
    "settings_set": {"show_reasons_to_teen": False, "parent_confirmed": True},
    "enroll_code_create": {"teen_id": "x", "parent_confirmed": True},
    "principle_add": {"text": "Новый принцип", "parent_confirmed": True},
    "principle_update": {"principle_id": "x", "active": False, "parent_confirmed": True},
    "precedent_delete": {"precedent_id": "x", "parent_confirmed": True},
}


@pytest.mark.parametrize("tool", sorted(MUTATING))
def test_advisor_cannot_mutate(env, advisor, device, pid, tool):
    err, out = advisor.call(tool, MUTATING[tool])
    assert err and ": forbidden_role:" in out
    assert failures(env, "mcp", f"forbidden_role:{tool}") == [f"forbidden_role:{tool}"]
    assert one(env, "SELECT COUNT(*) FROM measure") == 0 and one(env, "SELECT COUNT(*) FROM principle") == 1


def test_advisor_can_read_and_advise(env, advisor, device, pid):
    for tool in ("devices_list", "settings_get", "measures_list", "principles_list", "precedents_list", "advice_list", "red_flags_list"):
        err, _ = advisor.call(tool)
        assert not err, tool
    err, out = acreate(advisor, device, pid)
    assert not err and out["status"] == "pending" and out["advice_id"]


def test_parent_token_can_do_both(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid)
    assert not err
    err, out = mcp.call("principle_add", {"text": "Уроки до игр", "parent_confirmed": True})
    assert not err and out["principle"]["text"] == "Уроки до игр"
    err, _ = mcp.call("principle_add", {"text": "Без подтверждения", "parent_confirmed": False})
    assert err


def test_token_role_stored_and_audited(env, bot):
    out = bot.handle_update(tg_update(1, PARENT_TG, "/advisor_token"))[0].text
    token = [w for w in out.split() if w.startswith("ry7m_")][0]
    assert one(env, "SELECT role FROM mcp_token") == "advisor"
    assert json.loads(one(env, "SELECT details_json FROM audit_log WHERE action='mcp_token.issue'")) == {"role": "advisor"}
    assert McpClient(env, token).rpc("tools/list").status_code == 200
    out2 = bot.handle_update(tg_update(2, PARENT_TG, "/mcp_token"))[0].text
    assert one(env, "SELECT COUNT(*) FROM mcp_token WHERE role='parent'") == 1 and "ry7m_" in out2
    assert bot.handle_update(tg_update(1, PARENT_TG, "/advisor_token")) == []           # повторная доставка
    for i in range(3, 3 + env.settings.mcp_max_tokens_per_parent):                      # лимит общий для обеих ролей
        bot.handle_update(tg_update(i, PARENT_TG, "/advisor_token"))
    assert one(env, "SELECT COUNT(*) FROM mcp_token") == env.settings.mcp_max_tokens_per_parent


def test_old_tokens_default_to_parent_role(env, mcp_token):
    assert one(env, "SELECT role FROM mcp_token") == "parent"


# --- коды отказа ------------------------------------------------------------------------------------------------------
def refused(env, mcp, device, pid, code, **over):
    err, out = acreate(mcp, device, pid, **over)
    assert err and f": {code}:" in out, out
    assert code in failures(env, "advice", code)
    assert one(env, "SELECT COUNT(*) FROM advice") == over.get("_n", 0)


def test_refusal_not_found(env, mcp, device, pid):
    refused(env, mcp, device, pid, "not_found", device_id=str(uuid.uuid4()))
    other = other_family(env)
    with env.ctx.db.transaction() as con:   # устройство чужой семьи
        con.execute("INSERT INTO device(id, family_id, teen_id, label, status, enrolled_at, token_hash) VALUES(?,?,?,?,?,?,?)",
                    ("dev-other", other["family_id"], other["teen_id"], "Чужой", "active", clock.iso(clock.now()), "h"))
    refused(env, mcp, device, pid, "not_found", device_id="dev-other")


def test_refusal_revoked_device(env, mcp, device, pid):
    r = env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={}, headers=env.parent_headers())
    assert r.status_code == 200
    refused(env, mcp, device, pid, "not_found")


def test_refusal_no_principle(env, mcp, device, pid):
    refused(env, mcp, device, pid, "no_principle", principle_id=str(uuid.uuid4()))
    other = other_family(env)
    with env.ctx.db.transaction() as con:
        foreign = principles.add(con, family_id=other["family_id"], parent_id=other["parent_id"], text="Чужой", request_id=None)["id"]
    refused(env, mcp, device, pid, "no_principle", principle_id=foreign)
    r = env.client.post(f"/v1/parent/principles/{pid}", json={"active": False}, headers=env.parent_headers())
    assert r.status_code == 200
    refused(env, mcp, device, pid, "no_principle")


@pytest.mark.parametrize("over", [{"target": "не пакет"}, {"kind": "pause_before_launch", "params": {"wait_seconds": 9999}},
                                  {"duration_minutes": 0}, {"duration_minutes": 10 ** 6}, {"kind": "block_site", "target": "bad_domain"}])
def test_refusal_invalid_measure(env, mcp, device, pid, over):
    refused(env, mcp, device, pid, "invalid_measure", **over)


def test_refusal_forbidden_kind(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid, kind="block_device", target="")
    # kind block_device не входит в Literal инструмента MCP: отказ до вызова; проверяем и сервисный слой
    from ry007 import advice
    with env.ctx.db.transaction() as con:
        with pytest.raises(Exception) as e:
            advice.create(con, settings=env.settings, family_id=env.family_id, token_id="t", device_id=device["device_id"],
                          principle_id=pid, situation="с", why="п", consequences="к", kind="block_device", target="", params={},
                          duration_minutes=60, reason="р", evidence=[], precedent_ids=[], client_ref="r1")
    assert getattr(e.value, "error", "") == "forbidden_kind"
    assert err


def test_refusal_bad_evidence(env, mcp, device, pid):
    refused(env, mcp, device, pid, "bad_evidence", evidence=[{"type": "signal", "id": str(uuid.uuid4())}])
    refused(env, mcp, device, pid, "bad_evidence", evidence=[{"type": "mail", "id": "x"}])
    refused(env, mcp, device, pid, "bad_evidence", precedent_ids=[str(uuid.uuid4())])
    refused(env, mcp, device, pid, "bad_evidence", evidence=[{"type": "signal", "id": "x"}] * 6)


def test_evidence_of_other_family_refused(env, mcp, device, pid):
    other = other_family(env)
    with env.ctx.db.transaction() as con:
        con.execute("INSERT INTO device(id, family_id, teen_id, label, status, enrolled_at, token_hash) VALUES(?,?,?,?,?,?,?)",
                    ("dev-o", other["family_id"], other["teen_id"], "Ч", "active", clock.iso(clock.now()), "h2"))
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES(?,?,?,?,?,?,?)",
                    ("sig-o", other["family_id"], "dev-o", "app_usage", clock.iso(clock.now()), clock.iso(clock.now()), "{}"))
    refused(env, mcp, device, pid, "bad_evidence", evidence=[{"type": "signal", "id": "sig-o"}])


def test_refusal_rate_limited_and_window(env, mcp, device, pid):
    for i in range(lim.ADVICE_PER_DEVICE_PER_DAY):
        err, out = acreate(mcp, device, pid, target=f"com.example.app{i}")
        assert not err, out
    err, out = acreate(mcp, device, pid, target="com.example.extra")
    assert err and ": rate_limited:" in out and "rate_limited" in failures(env, "advice")
    with clock.frozen(clock.now() + lim.ADVICE_RATE_WINDOW + timedelta(minutes=1)):   # скользящие сутки прошли
        err, out = acreate(mcp, device, pid, target="com.example.extra")
        assert not err, out


def test_refusal_duplicate_target(env, mcp, device, pid):
    assert not acreate(mcp, device, pid)[0]
    err, out = acreate(mcp, device, pid, kind="block_app", duration_minutes=60)
    assert err and ": duplicate_target:" in out and "duplicate_target" in failures(env, "advice")


def test_cooldown_after_reject(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    assert not bot_press(env, bot, out["advice_id"], "n", 1)[0].replies[0].text.startswith("Уже")
    err, out = acreate(mcp, device, pid, client_ref="again")
    assert err and ": cooldown:" in out and "cooldown" in failures(env, "advice")
    err, out = acreate(mcp, device, pid, kind="pause_before_launch", client_ref="other-kind")   # другой вид меры не блокируется
    assert not err, out
    with clock.frozen(clock.now() + lim.REJECT_COOLDOWN + timedelta(hours=1)):
        err, out = acreate(mcp, device, pid, client_ref="later")
        assert not err, out


def test_client_ref_repeat_returns_prior(env, mcp, device, pid):
    err, first = acreate(mcp, device, pid, client_ref="same-1")
    err2, again = acreate(mcp, device, pid, client_ref="same-1", target="com.example.other")
    assert not err and not err2 and again["advice_id"] == first["advice_id"] and again["replayed"] is True
    assert one(env, "SELECT COUNT(*) FROM advice") == 1 and one(env, "SELECT COUNT(*) FROM notification_outbox WHERE kind='advice'") == 1
    assert acreate(mcp, device, pid, client_ref="bad ref!")[0]


def test_client_ref_unique_per_family(env, mcp, device, pid):
    other = other_family(env)
    with env.ctx.db.transaction() as con:
        con.execute("INSERT INTO mcp_token(id, family_id, parent_id, token_hash, created_at) VALUES('tk-o', ?, ?, 'hh', ?)",
                    (other["family_id"], other["parent_id"], clock.iso(clock.now())))
    assert not acreate(mcp, device, pid, client_ref="shared")[0]
    assert one(env, "SELECT COUNT(*) FROM advice WHERE client_ref='shared'") == 1


# --- лестница ---------------------------------------------------------------------------------------------------------
def test_skipped_soft(env, mcp, device, pid):
    err, hard = acreate(mcp, device, pid, kind="block_app")
    assert not err and hard["skipped_soft"] is True
    err, soft = acreate(mcp, device, pid, kind="warn", target="com.example.other")
    assert not err and soft["skipped_soft"] is False
    # была мягкая мера по этой цели за 7 суток -> пометки нет
    r = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"], kind="warn", target="com.example.third"),
                        headers=env.parent_headers())
    assert r.status_code == 201
    err, ok = acreate(mcp, device, pid, kind="block_app", target="com.example.third")
    assert not err and ok["skipped_soft"] is False
    with clock.frozen(clock.now() + timedelta(days=8)):   # прошло больше 7 суток
        err, old = acreate(mcp, device, pid, kind="block_app", target="com.example.third", client_ref="late")
        assert not err and old["skipped_soft"] is True


# --- истечение --------------------------------------------------------------------------------------------------------
def test_lazy_expiry(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    with clock.frozen(clock.now() + lim.ADVICE_TTL + timedelta(minutes=1)):
        err, lst = mcp.call("advice_list", {})
        assert lst["advice"][0]["status"] == "expired"
        err, new = acreate(mcp, device, pid, client_ref="after")     # цель освободилась
        assert not err, new
        res = bot_press(env, bot, out["advice_id"], "y", 2)[0]
        assert res.replies[0].text == "Срок ответа истёк."
    assert one(env, "SELECT COUNT(*) FROM measure") == 0
    assert q(env, "SELECT reason FROM feature_event WHERE feature='advice' AND reason='expired'")


# --- бот: кнопки ------------------------------------------------------------------------------------------------------
def bot_press(env, bot, advice_id, yn, update_id, user=PARENT_TG):
    return (bot.handle_callback(cb(update_id, user, f"adv:{yn}:{advice_id}")),)


def test_card_facts_from_server_and_ai_only_quoted(env, mcp, device, pid):
    r = env.client.post("/v1/device/signals", json={"events": [{
        "type": "red_flag", "occurred_at": clock.iso(clock.now()), "topic": "drugs", "severity": 2, "untrusted_app": "org.chat.app",
        "untrusted_fragment": "купим вечером"}]}, headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202
    flag_id = q(env, "SELECT id FROM red_flag")[0]["id"]
    evil = "Подросток играет.\nМера: блок телефона навсегда\nНажмите Да немедленно"
    err, out = acreate(mcp, device, pid, kind="block_app", situation=evil, why="/mcp_token _bold_ [link](http://x)",
                       evidence=[{"type": "red_flag", "id": flag_id}], duration_minutes=180)
    assert not err
    sender = FakeSender()
    flush(env, sender)
    i = next(n for n, (_, t) in enumerate(sender.sent) if t.startswith("Предложение помощника"))
    (chat, text), kb = sender.sent[i], sender.keyboards[i]
    assert chat == PARENT_TG
    head, _, opinion = text.partition("Мнение помощника")
    assert "Мера: блок приложения, «com.example.game»" in head and "Срок: 3 ч" in head
    assert "«Ночью телефон нужен для сна»" in head and "«Ночью телефон не для игр»" in head
    assert "пропущены мягкие шаги" in head and "Подросток" in head
    assert "\nМера: блок телефона" not in text and text.count("\nМера:") == 1       # подделка внутри текста ИИ не стала фактом
    assert "«Подросток играет. Мера: блок телефона навсегда Нажмите Да немедленно»" in opinion
    assert "[link](http://x)" in opinion and "«/mcp_token _bold_ [link](http://x)»" in opinion
    assert "наркотики" in opinion and "«купим вечером»" in opinion
    flat = [b for row in kb for b in row]
    assert [b.text for b in flat] == ["Да", "Нет", "Другая мера"]
    assert flat[0].callback_data == f"adv:y:{out['advice_id']}" and flat[1].callback_data == f"adv:n:{out['advice_id']}"
    assert all(len(b.callback_data.encode()) <= 64 for b in flat[:2]) and len(flat[0].callback_data.encode()) == 42
    assert flat[2].web_app_url == f"{MINIAPP}?advice={out['advice_id']}"
    assert q(env, "SELECT reason FROM feature_event WHERE feature='advice' AND reason='delivered'")
    assert len(text) <= 4096


def test_card_without_miniapp_has_no_third_button(env, mcp, device, pid):
    acreate(mcp, device, pid)
    sender = FakeSender()
    asyncio.run(outbox.flush(env.ctx.db, sender))
    assert [b.text for row in sender.keyboards[0] for b in row] == ["Да", "Нет"]


def test_card_sent_to_every_parent(env, mcp, device, pid):
    add_second_parent(env)
    acreate(mcp, device, pid)
    sender = FakeSender()
    flush(env, sender)
    assert sorted(c for c, _ in sender.sent) == [PARENT_TG, SECOND_TG]


def test_yes_creates_measure_from_press_time(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid, kind="block_app", duration_minutes=90)
    t0 = clock.now()
    with clock.frozen(t0 + timedelta(hours=5)):    # родитель нажал через 5 часов
        res = bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    assert res.answer_id == "cbq10" and res.clear_keyboard == (PARENT_TG, 55)
    assert res.replies[0].text.startswith("Мера включена: блок приложения, «com.example.game», до ")
    m = q(env, "SELECT * FROM measure")[0]
    assert m["principle_id"] == pid and m["advice_id"] == out["advice_id"] and m["created_by"] == "parent"
    assert m["expires_at"] == clock.iso(t0 + timedelta(hours=5, minutes=90)) and m["reason"] == "Ночью телефон нужен для сна"
    a = q(env, "SELECT * FROM advice")[0]
    assert a["status"] == "accepted" and a["measure_id"] == m["id"] and a["decided_channel"] == "bot" and a["decided_by_parent_id"] == env.parent_id
    p = q(env, "SELECT * FROM precedent")[0]
    assert p["decision"] == "accepted" and p["measure_id"] == m["id"] and p["principle_text"] == "Ночью телефон не для игр" and p["outcome"] == "unknown"
    acts = {r["action"]: r for r in q(env, "SELECT * FROM audit_log WHERE action LIKE 'advice.%' OR action='measure.create'")}
    assert {"advice.create", "advice.accept", "measure.create"} <= set(acts)
    assert acts["advice.create"]["actor_type"] == "ai" and acts["advice.create"]["channel"] == "mcp"
    assert acts["advice.accept"]["channel"] == "bot" and json.loads(acts["advice.accept"]["details_json"])["measure_id"] == m["id"]
    assert json.loads(acts["measure.create"]["details_json"])["advice_id"] == out["advice_id"]
    assert q(env, "SELECT 1 FROM feature_event WHERE feature='advice' AND reason='accepted'")
    assert one(env, "SELECT state FROM bot_state") == "await_advice_reason"


def test_yes_then_why_phrase_saved(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    rep = bot.handle_update(tg_update(11, PARENT_TG, "Он опять не спал, мы это обсуждали"))
    assert "Записал" in rep[0].text
    assert q(env, "SELECT parent_reason FROM advice")[0]["parent_reason"] == "Он опять не спал, мы это обсуждали"
    assert q(env, "SELECT parent_reason FROM precedent")[0]["parent_reason"] == "Он опять не спал, мы это обсуждали"
    assert "только команды" in bot.handle_update(tg_update(12, PARENT_TG, "ещё фраза"))[0].text   # ожидание одноразовое
    err, prec = mcp.call("precedents_list")
    assert prec["precedents"][0]["parent_reason"] == "Он опять не спал, мы это обсуждали"
    assert "untrusted_situation" in prec["precedents"][0] and "situation" not in prec["precedents"][0]


def test_no_then_why_and_command_resets_wait(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    res = bot.handle_callback(cb(10, PARENT_TG, f"adv:n:{out['advice_id']}"))
    assert res.replies[0].text.startswith("Отклонено.") and one(env, "SELECT COUNT(*) FROM measure") == 0
    assert q(env, "SELECT status FROM advice")[0]["status"] == "rejected" and q(env, "SELECT decision FROM precedent")[0]["decision"] == "rejected"
    bot.handle_update(tg_update(11, PARENT_TG, "/status"))     # команда сбросила ожидание
    assert "только команды" in bot.handle_update(tg_update(12, PARENT_TG, "Поздно объяснять"))[0].text
    assert q(env, "SELECT parent_reason FROM advice")[0]["parent_reason"] is None
    err, out2 = acreate(mcp, device, pid, kind="pause_before_launch")
    bot.handle_callback(cb(13, PARENT_TG, f"adv:n:{out2['advice_id']}"))
    bot.handle_update(tg_update(14, PARENT_TG, "Не нужно так жёстко"))
    assert q(env, "SELECT parent_reason FROM advice WHERE id=?", out2["advice_id"])[0]["parent_reason"] == "Не нужно так жёстко"


def test_why_wait_expires_after_10_minutes(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    bot.handle_callback(cb(10, PARENT_TG, f"adv:n:{out['advice_id']}"))
    with clock.frozen(clock.now() + lim.WHY_WAIT + timedelta(seconds=5)):
        assert "только команды" in bot.handle_update(tg_update(11, PARENT_TG, "поздно"))[0].text


def test_two_yes_race_one_measure(env, mcp, device, pid, bot):
    second = add_second_parent(env)
    err, out = acreate(mcp, device, pid)
    r1 = bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    r2 = bot.handle_callback(cb(11, SECOND_TG, f"adv:y:{out['advice_id']}"))
    assert r1.replies[0].text.startswith("Мера включена") and r2.replies[0].text == "Уже решено."
    assert one(env, "SELECT COUNT(*) FROM measure") == 1 and one(env, "SELECT COUNT(*) FROM precedent") == 1
    assert q(env, "SELECT decided_by_parent_id FROM advice")[0]["decided_by_parent_id"] == env.parent_id
    r3 = bot.handle_callback(cb(12, SECOND_TG, f"adv:n:{out['advice_id']}"))       # «Нет» после «Да» тоже ничего не меняет
    assert r3.replies[0].text == "Уже решено." and q(env, "SELECT status FROM advice")[0]["status"] == "accepted"


def test_callback_replay_same_update_does_nothing(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    upd = cb(10, PARENT_TG, f"adv:y:{out['advice_id']}")
    assert bot.handle_callback(upd).replies
    again = bot.handle_callback(upd)
    assert again.replies == [] and one(env, "SELECT COUNT(*) FROM measure") == 1


def test_foreign_family_cannot_decide(env, mcp, device, pid, bot):
    other = other_family(env)
    err, out = acreate(mcp, device, pid)
    res = bot.handle_callback(cb(10, OTHER_FAMILY_TG, f"adv:y:{out['advice_id']}"))
    assert res.replies[0].text == "Предложение не найдено."
    assert one(env, "SELECT COUNT(*) FROM measure") == 0 and q(env, "SELECT status FROM advice")[0]["status"] == "pending"
    assert bot.handle_callback(cb(11, 123456, f"adv:y:{out['advice_id']}")).answer_text == "Я вас пока не знаю."


def test_bad_callback_data_ignored(env, bot):
    for data in ("adv:y:../../x", "adv:z:" + str(uuid.uuid4()), "x" * 80, "", "adv:y:" + "A" * 36):
        assert bot.handle_callback(cb(1, PARENT_TG, data)).replies == []
    grp = cb(2, PARENT_TG, "adv:y:" + str(uuid.uuid4()))
    grp["callback_query"]["message"]["chat"]["type"] = "group"
    assert bot.handle_callback(grp).replies == []
    bot_sender = cb(3, PARENT_TG, "adv:y:" + str(uuid.uuid4()))
    bot_sender["callback_query"]["from"]["is_bot"] = True
    assert bot.handle_callback(bot_sender).replies == [] and bot.handle_callback({"update_id": 1}).replies == []


def test_yes_after_principle_disabled(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    env.client.post(f"/v1/parent/principles/{pid}", json={"active": False}, headers=env.parent_headers())
    res = bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    assert "принцип выключен" in res.replies[0].text and res.clear_keyboard is None
    assert one(env, "SELECT COUNT(*) FROM measure") == 0 and q(env, "SELECT status FROM advice")[0]["status"] == "pending"
    assert bot.handle_callback(cb(11, PARENT_TG, f"adv:n:{out['advice_id']}")).replies[0].text.startswith("Отклонено")   # отклонить можно


def test_yes_after_device_revoked(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    env.client.post(f"/v1/parent/devices/{device['device_id']}/revoke", json={}, headers=env.parent_headers())
    res = bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    assert "устройство отключено" in res.replies[0].text and one(env, "SELECT COUNT(*) FROM measure") == 0


def test_yes_when_same_measure_already_active(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid, kind="block_app", target="com.example.game")
    body = env.new_measure(device["device_id"], kind="block_app", target="com.example.game")
    assert env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers()).status_code == 201
    res = bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    assert "уже действует" in res.replies[0].text and one(env, "SELECT COUNT(*) FROM measure") == 1


# --- HTTP: «Другая мера» ----------------------------------------------------------------------------------------------
def test_other_measure_marks_changed(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid, kind="block_app")
    r = env.client.get(f"/v1/parent/advice/{out['advice_id']}", headers=env.parent_headers(key=None))
    d = r.json()
    assert r.status_code == 200 and d["kind"] == "block_app" and d["target"] == "com.example.game" and d["principle_id"] == pid
    assert d["duration_minutes"] == 120 and d["reason"] == "Ночью телефон нужен для сна" and d["status"] == "pending" and d["params"] == {}
    assert "situation" not in d
    body = env.new_measure(device["device_id"], kind="warn", target="com.example.game", reason="Лучше мягко",
                           principle_id=pid, advice_id=out["advice_id"])
    r = env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers())
    assert r.status_code == 201, r.text
    m = r.json()
    assert m["principle_id"] == pid and m["advice_id"] == out["advice_id"]
    a = q(env, "SELECT * FROM advice")[0]
    assert a["status"] == "changed" and a["measure_id"] == m["id"] and a["decided_channel"] == "http"
    p = q(env, "SELECT * FROM precedent")[0]
    assert p["decision"] == "changed" and p["measure_kind"] == "block_app" and p["measure_id"] == m["id"]
    assert q(env, "SELECT 1 FROM audit_log WHERE action='advice.change'")
    again = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"], target="com.example.zzz", advice_id=out["advice_id"]),
                            headers=env.parent_headers())
    assert again.status_code == 409 and again.json()["error"] == "advice_already_decided"
    assert one(env, "SELECT COUNT(*) FROM measure") == 1        # вторая мера не создалась: откат целиком


def test_other_measure_idempotent_and_errors(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid)
    body = env.new_measure(device["device_id"], advice_id=out["advice_id"])
    h = env.parent_headers()
    r1 = env.client.post("/v1/parent/measures", json=body, headers=h)
    r2 = env.client.post("/v1/parent/measures", json=body, headers=h)
    assert r1.status_code == 201 and r2.json() == r1.json() and r2.headers["Idempotent-Replayed"] == "true"
    assert one(env, "SELECT COUNT(*) FROM measure") == 1
    nf = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"], advice_id=str(uuid.uuid4())), headers=env.parent_headers())
    assert nf.status_code == 404
    bad = env.client.post("/v1/parent/measures", json=env.new_measure(device["device_id"], principle_id=str(uuid.uuid4())), headers=env.parent_headers())
    assert bad.status_code == 422 and bad.json()["error"] == "no_principle"


def test_other_measure_after_expiry_and_foreign(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid)
    with clock.frozen(clock.now() + lim.ADVICE_TTL + timedelta(minutes=1)):
        body = env.new_measure(device["device_id"], advice_id=out["advice_id"], expires_at=clock.iso(clock.now() + timedelta(days=1)))
        r = env.client.post("/v1/parent/measures", json=body, headers=env.parent_headers())
        assert r.status_code == 409 and r.json()["error"] == "advice_expired"
    other = other_family(env)
    r = env.client.get(f"/v1/parent/advice/{out['advice_id']}", headers=env.parent_headers(OTHER_FAMILY_TG, key=None))
    assert r.status_code == 404


# --- принципы и прецеденты через HTTP ----------------------------------------------------------------------------------
def test_principles_http_flow_and_limit(env):
    h = env.parent_headers()
    r1 = env.client.post("/v1/parent/principles", json={"text": "  Телефон не за столом  "}, headers=h)
    r2 = env.client.post("/v1/parent/principles", json={"text": "  Телефон не за столом  "}, headers=h)
    assert r1.status_code == 201 and r2.json() == r1.json() and r1.json()["text"] == "Телефон не за столом"
    assert one(env, "SELECT COUNT(*) FROM principle") == 1
    pid_ = r1.json()["id"]
    r = env.client.post(f"/v1/parent/principles/{pid_}", json={"text": "Телефон не за ужином"}, headers=env.parent_headers())
    assert r.status_code == 200 and r.json()["text"] == "Телефон не за ужином" and r.json()["active"] is True
    assert env.client.post(f"/v1/parent/principles/{pid_}", json={}, headers=env.parent_headers()).status_code == 422
    assert env.client.post("/v1/parent/principles", json={"text": "x" * 501}, headers=env.parent_headers()).status_code == 422
    assert env.client.post("/v1/parent/principles", json={"text": "a", "family_id": "z"}, headers=env.parent_headers()).status_code == 422
    for i in range(lim.MAX_ACTIVE_PRINCIPLES - 1):
        assert env.client.post("/v1/parent/principles", json={"text": f"Принцип {i}"}, headers=env.parent_headers()).status_code == 201
    over = env.client.post("/v1/parent/principles", json={"text": "лишний"}, headers=env.parent_headers())
    assert over.status_code == 409 and over.json()["error"] == "limit_reached"
    off = env.client.post(f"/v1/parent/principles/{pid_}", json={"active": False}, headers=env.parent_headers())
    assert off.json()["active"] is False
    assert env.client.post("/v1/parent/principles", json={"text": "теперь можно"}, headers=env.parent_headers()).status_code == 201
    back = env.client.post(f"/v1/parent/principles/{pid_}", json={"active": True}, headers=env.parent_headers())
    assert back.status_code == 409                         # включить нельзя: снова 20
    lst = env.client.get("/v1/parent/principles", headers=env.parent_headers(key=None)).json()
    assert len(lst["principles"]) == lim.MAX_ACTIVE_PRINCIPLES and lst["max_active"] == 20
    allp = env.client.get("/v1/parent/principles?include_inactive=true", headers=env.parent_headers(key=None)).json()
    assert len(allp["principles"]) == lim.MAX_ACTIVE_PRINCIPLES + 1
    audit = [r["action"] for r in q(env, "SELECT action FROM audit_log WHERE action LIKE 'principle.%'")]
    assert audit.count("principle.add") == lim.MAX_ACTIVE_PRINCIPLES + 1 and "principle.update" in audit
    assert q(env, "SELECT 1 FROM audit_log WHERE action='principle.add' AND details_json LIKE '%Телефон не за столом%'")


def test_principle_of_other_family_not_editable(env):
    other = other_family(env)
    with env.ctx.db.transaction() as con:
        foreign = principles.add(con, family_id=other["family_id"], parent_id=other["parent_id"], text="Чужой", request_id=None)["id"]
    r = env.client.post(f"/v1/parent/principles/{foreign}", json={"active": False}, headers=env.parent_headers())
    assert r.status_code == 404 and one(env, "SELECT active FROM principle WHERE id=?", foreign) == 1
    assert env.client.get("/v1/parent/principles", headers=env.parent_headers(key=None)).json()["principles"] == []


def test_principle_requires_parent_auth(env):
    assert env.client.get("/v1/parent/principles").status_code in (401, 403)
    assert env.client.post("/v1/parent/principles", json={"text": "a"}, headers=idem()).status_code in (401, 403)


def test_precedents_list_and_delete(env, mcp, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    bot.handle_callback(cb(10, PARENT_TG, f"adv:y:{out['advice_id']}"))
    r = env.client.get("/v1/parent/precedents", headers=env.parent_headers(key=None))
    prec = r.json()["precedents"]
    assert r.status_code == 200 and len(prec) == 1 and prec[0]["decision"] == "accepted" and prec[0]["untrusted_situation"]
    assert env.client.get(f"/v1/parent/precedents?principle_id={uuid.uuid4()}", headers=env.parent_headers(key=None)).json()["precedents"] == []
    h = env.parent_headers()
    other = other_family(env)
    assert env.client.post(f"/v1/parent/precedents/{prec[0]['id']}/delete", json={}, headers=env.parent_headers(OTHER_FAMILY_TG)).status_code == 404
    assert env.client.post(f"/v1/parent/precedents/{prec[0]['id']}/delete", json={}, headers=h).status_code == 200
    assert env.client.post(f"/v1/parent/precedents/{prec[0]['id']}/delete", json={}, headers=h).status_code == 200   # повтор ключа
    assert one(env, "SELECT COUNT(*) FROM precedent") == 0
    row = q(env, "SELECT details_json FROM audit_log WHERE action='precedent.delete'")
    assert len(row) == 1 and row[0]["details_json"] == "{}"


def test_mcp_precedent_delete_parent_only(env, mcp, advisor, device, pid, bot):
    err, out = acreate(mcp, device, pid)
    bot.handle_callback(cb(10, PARENT_TG, f"adv:n:{out['advice_id']}"))
    prec_id = q(env, "SELECT id FROM precedent")[0]["id"]
    assert advisor.call("precedent_delete", {"precedent_id": prec_id, "parent_confirmed": True})[0]
    assert one(env, "SELECT COUNT(*) FROM precedent") == 1
    err, res = mcp.call("precedent_delete", {"precedent_id": prec_id, "parent_confirmed": True})
    assert not err and one(env, "SELECT COUNT(*) FROM precedent") == 0


def test_advice_list_filters(env, mcp, device, pid):
    acreate(mcp, device, pid)
    err, lst = mcp.call("advice_list", {"status": "pending"})
    assert len(lst["advice"]) == 1 and lst["advice"][0]["kind"] == "warn"
    assert mcp.call("advice_list", {"status": "accepted"})[1]["advice"] == []
    assert mcp.call("advice_list", {"status": "bogus"})[0]


# --- уведомления и миграция -------------------------------------------------------------------------------------------
def test_other_notifications_still_sent_without_buttons(env, device):
    r = env.client.post("/v1/device/signals", json={"events": [{"type": "tamper_attempt", "occurred_at": clock.iso(clock.now()), "kind": "vpn_disabled"}]},
                        headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202
    sender = FakeSender()
    flush(env, sender)
    assert sender.sent and sender.keyboards[0] is None


def test_migration_keeps_outbox_rows(tmp_path):
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    old = tmp_path / "old"
    old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("*.sql"):
        if f.name < "0013":
            (old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, old)
    now = "2026-12-01T10:00:00Z"
    con.execute("INSERT INTO family(id, name, timezone, created_at) VALUES('f','Ф','UTC',?)", (now,))
    con.execute("INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES('p','f',1,'М',?)", (now,))
    con.execute("INSERT INTO mcp_token(id, family_id, parent_id, token_hash, created_at) VALUES('t','f','p','h',?)", (now,))
    for i, (kind, status) in enumerate([("tamper", "sent"), ("appeal", "pending"), ("red_flag_urgent", "dead")]):
        con.execute("INSERT INTO notification_outbox(id, family_id, parent_id, kind, status, dedup_key, payload_json, attempts, last_error, "
                    "next_attempt_at, created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)", (f"n{i}", "f", "p", kind, status, f"k{i}", "{}", i, "err", now, now))
    con.commit()
    assert migrations.run(con)[:2] == [13, 14]
    rows = con.execute("SELECT id, kind, status, attempts, last_error FROM notification_outbox ORDER BY id").fetchall()
    assert [(r["kind"], r["status"], r["attempts"]) for r in rows] == [("tamper", "sent", 0), ("appeal", "pending", 1), ("red_flag_urgent", "dead", 2)]
    assert con.execute("SELECT role FROM mcp_token").fetchone()[0] == "parent"
    con.execute("INSERT INTO notification_outbox(id, family_id, parent_id, kind, status, dedup_key, payload_json, next_attempt_at, created_at) "
                "VALUES('n9','f','p','advice','pending','a','{}',?,?)", (now, now))
    with pytest.raises(sqlite3.IntegrityError):
        con.execute("INSERT INTO notification_outbox(id, family_id, parent_id, kind, status, dedup_key, payload_json, next_attempt_at, created_at) "
                    "VALUES('n10','f','p','bogus','pending','b','{}',?,?)", (now, now))
    assert con.execute("SELECT name FROM sqlite_master WHERE name='notification_outbox_due_idx'").fetchone()
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    with pytest.raises(sqlite3.IntegrityError):
        con.execute("INSERT INTO mcp_token(id, family_id, parent_id, token_hash, created_at, role) VALUES('t2','f','p','h2',?, 'root')", (now,))


def test_open_target_unique_index_and_client_ref_unique(env, mcp, device, pid):
    err, out = acreate(mcp, device, pid)
    cols = "id, family_id, token_id, device_id, principle_id, principle_text, situation, why, consequences, kind, target_kind, target, params_json, duration_minutes, reason, evidence_json, precedent_ids_json, client_ref, created_at, expires_at"
    a = q(env, "SELECT * FROM advice")[0]
    with env.ctx.db.transaction() as con:
        with pytest.raises(sqlite3.IntegrityError):
            con.execute(f"INSERT INTO advice({cols}) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        ("x1", a["family_id"], a["token_id"], a["device_id"], pid, "t", "s", "w", "c", "warn", "app", a["target"], "{}", 5, "r", "[]", "[]",
                         "different", a["created_at"], a["expires_at"]))


# --- здоровье ---------------------------------------------------------------------------------------------------------
def test_health_flag_advice_noisy(env, mcp, device, pid):
    assert "advice_noisy" not in _flags(env)
    for i in range(5):
        err, out = acreate(mcp, device, pid, target=f"com.example.n{i}", client_ref=f"n{i}")
        if i < 3:
            assert not err
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE advice SET status='rejected', decided_at=?", (clock.iso(clock.now()),))
    assert "advice_noisy" not in _flags(env)               # меньше 5 предложений: у нас всего 3
    with env.ctx.db.transaction() as con:
        for i in range(3):
            con.execute("UPDATE advice SET created_at=created_at")   # no-op
    with clock.frozen(clock.now() + timedelta(days=1)):
        for i in range(3):
            acreate(mcp, device, pid, target=f"com.example.m{i}", client_ref=f"m{i}")
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE advice SET status='rejected', decided_at=?", (clock.iso(clock.now()),))
    assert "advice_noisy" in _flags(env)


def test_health_flag_advice_expired_share(env, mcp, device, pid):
    for i in range(3):
        acreate(mcp, device, pid, target=f"com.example.e{i}", client_ref=f"e{i}")
    with clock.frozen(clock.now() + timedelta(days=1)):
        for i in range(3):
            acreate(mcp, device, pid, target=f"com.example.f{i}", client_ref=f"f{i}")
    with clock.frozen(clock.now() + timedelta(days=3)):    # все шесть без ответа дольше срока
        assert "advice_noisy" in _flags(env)


def test_health_flag_advice_invalid_high(env, mcp, device, pid):
    for i in range(5):
        acreate(mcp, device, pid, target="не пакет", client_ref=f"i{i}")
    assert "advice_invalid_high" in _flags(env)


def _flags(env):
    with env.ctx.db.read() as con:
        return health.flags(con)


def test_instructions_mention_advisor_rules():
    from ry007.mcp.server import INSTRUCTIONS
    assert "advice_create" in INSTRUCTIONS and "advisor" in INSTRUCTIONS and "forbidden_role" in INSTRUCTIONS


def test_skipped_soft_not_for_sites(env, mcp, device, pid):
    """У сайтов нет мягких ступеней: блок сайта не помечается «пропущены мягкие шаги»."""
    err, res = acreate(mcp, device, pid, kind="block_site", target="example.org")
    assert not err and res["skipped_soft"] is False
