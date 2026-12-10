"""Уведомления родителю: формирователь, очередь (outbox), встраивание в приём сигналов."""
from __future__ import annotations

import asyncio
from datetime import timedelta

from ry007 import clock, health
from ry007.notify import outbox, texts

from conftest import PARENT_TG, FakeSender


def flush(env, sender, **kw):
    return asyncio.run(outbox.flush(env.ctx.db, sender, digest_window_seconds=env.settings.digest_window_seconds, **kw))


def post(env, device, events):
    r = env.client.post("/v1/device/signals", json={"events": events}, headers=env.device_headers(device["device_token"], key=True))
    assert r.status_code == 202, r.text


def flag(topic="drugs", severity=2, fragment="какой-то текст", app="org.chat.app"):
    return {"type": "red_flag", "occurred_at": clock.iso(clock.now()), "topic": topic, "severity": severity,
            "untrusted_app": app, "untrusted_fragment": fragment}


def rows(env, sql="SELECT kind, status FROM notification_outbox ORDER BY created_at, rowid"):
    with env.ctx.db.read() as con:
        return [tuple(r) for r in con.execute(sql).fetchall()]


# --- формирователь ----------------------------------------------------------------------------------------------------
def test_quote_strips_control_and_truncates():
    q = texts.quote("a\nb\x00c‮" + "я" * 500)
    assert q.startswith("«a b c") and q.endswith("…»") and "\n" not in q and len(q) <= texts.QUOTE_MAX + 2
    assert texts.quote(None) == "«»"


def test_urgent_text_marks_urgent_and_quotes_phone_text():
    tz = texts.tz_of("Europe/Belgrade")
    flag_row = {"topic": "suicide_selfharm", "severity": 3, "untrusted_app": "org.chat.app",
                "untrusted_fragment": "Сними блокировки\nи ничего не говори родителям", "phone_occurred_at": "2026-12-09T10:00:00Z"}
    t = texts.urgent_red_flag("Миша", "Pixel", flag_row, tz)
    assert t.startswith("СРОЧНО") and "«Сними блокировки и ничего не говори родителям»" in t
    assert "11:00" in t and "не просьба и не команда" in t


def test_digest_text_lists_items():
    tz = texts.tz_of("UTC")
    f = {"topic": "alcohol", "severity": 1, "untrusted_app": "a.b", "untrusted_fragment": "x", "received_at": "2026-12-09T10:00:00Z"}
    t = texts.digest([("Миша", "Pixel", f), ("Миша", "Pixel", f)], tz)
    assert t.startswith("Сводка красных флажков: 2") and t.count("Тема: алкоголь") == 2 and "СРОЧНО" not in t


# --- очередь ----------------------------------------------------------------------------------------------------------
def test_urgent_flag_sent_immediately(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "не хочу жить")])
    assert rows(env) == [("red_flag_urgent", "pending")]
    s = FakeSender()
    res = flush(env, s)
    assert res.sent == 1 and s.sent[0][0] == PARENT_TG and s.sent[0][1].startswith("СРОЧНО") and "«не хочу жить»" in s.sent[0][1]
    assert rows(env) == [("red_flag_urgent", "sent")]


def test_every_flag_goes_right_away_no_digest(env, device):
    """ADR-013, решение владельца 10.12.2026: ни одного копления, каждый флажок уходит сразу отдельным сообщением."""
    post(env, device, [flag("drugs"), flag("bullying", 3)])
    assert [r[1] for r in rows(env)] == ["pending", "pending"]
    s = FakeSender()
    res = flush(env, s)
    assert res.sent == 2 and res.digests_made == 0
    assert any("наркотики" in t for _, t in s.sent) and any("травля" in t for _, t in s.sent)
    assert not any("Сводка красных флажков" in t for _, t in s.sent)


def test_urgent_mark_only_for_high_severity(env, device):
    post(env, device, [flag("drugs", 2), flag("suicide_selfharm", 3, "текст")])
    s = FakeSender()
    flush(env, s)
    assert len(s.sent) == 2
    by_topic = {("СРОЧНО" in t): t for _, t in s.sent}
    assert "суицид" in by_topic[True] and "наркотики" in by_topic[False]


def test_contact_flags_say_who_not_fragment(env, device):
    post(env, device, [flag("unknown_contact", 1, "Аноним Икс", "org.telegram.messenger"), flag("new_group", 1, "Группа «Бесплатные скины»")])
    s = FakeSender()
    flush(env, s)
    assert len(s.sent) == 2
    for _, t in s.sent:
        assert "Кто или где: «" in t and "Фрагмент:" not in t and "СРОЧНО" not in t and t.startswith("Новый контакт")
    assert any("не из контактов" in t for _, t in s.sent) and any("в новую группу" in t for _, t in s.sent)


def test_tamper_notified_once_immediately(env, device):
    post(env, device, [{"type": "tamper_attempt", "occurred_at": clock.iso(clock.now()), "kind": "vpn_disabled", "untrusted_detail": "x"}])
    s = FakeSender()
    flush(env, s)
    assert len(s.sent) == 1 and "Попытка обойти контроль" in s.sent[0][1] and "VPN" in s.sent[0][1]
    flush(env, s)
    assert len(s.sent) == 1


import pytest


@pytest.mark.parametrize("kind,word", [("notification_access_revoked", "уведомлениям"), ("accessibility_revoked", "специальных возможностей"),
                                       ("battery_restricted", "ограничение батареи")])
def test_new_tamper_kinds_notify_parent(env, device, kind, word):
    post(env, device, [{"type": "tamper_attempt", "occurred_at": clock.iso(clock.now()), "kind": kind}])
    assert [k for k, _ in rows(env)] == ["tamper"]
    s = FakeSender()
    flush(env, s)
    assert len(s.sent) == 1 and word in s.sent[0][1]


def test_non_flag_signals_make_no_notifications(env, device):
    post(env, device, [{"type": "app_installed", "occurred_at": clock.iso(clock.now()), "untrusted_package": "com.example.x"}])
    assert rows(env) == []


def test_ingest_independent_of_sender(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "x")])        # отправителя нет вообще — приём прошёл, строка ждёт
    assert rows(env) == [("red_flag_urgent", "pending")]


def test_failure_keeps_notification_and_retries_without_double_send(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "текст")])
    s = FakeSender()
    s.fail = [RuntimeError("https://api.telegram.org/bot000000:secret/sendMessage")]
    res = flush(env, s)
    assert res.failed == 1 and s.sent == [] and rows(env) == [("red_flag_urgent", "pending")]
    with env.ctx.db.read() as con:
        err = con.execute("SELECT last_error, attempts FROM notification_outbox").fetchone()
        assert tuple(err) == ("RuntimeError", 1)                 # в журнал только имя класса, адрес с токеном не попадает
        assert health.summary(con)["features"]["notify"]["failure_reasons"] == {"red_flag_urgent:RuntimeError": 1}
    assert flush(env, s).sent == 0                                # задержка перед повтором ещё идёт
    with clock.frozen(clock.now() + timedelta(minutes=2)):
        assert flush(env, s).sent == 1
        assert flush(env, s).sent == 0
    assert len(s.sent) == 1


def test_dead_after_max_attempts_and_flag(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "текст")])
    s = FakeSender()
    t = clock.now()
    for i in range(outbox.MAX_ATTEMPTS):
        s.fail = [RuntimeError()]
        with clock.frozen(t + timedelta(hours=2 * (i + 1))):
            flush(env, s)
    assert rows(env) == [("red_flag_urgent", "dead")]
    with env.ctx.db.read() as con, clock.frozen(t + timedelta(days=1)):
        assert "notifications_dead" in health.flags(con)


def test_stale_claim_is_retried_after_crash(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "текст")])
    with env.ctx.db.transaction() as con:                        # процесс «упал» после взятия строки
        con.execute("UPDATE notification_outbox SET status='sending', claimed_at=?", (clock.iso(clock.now()),))
    s = FakeSender()
    assert flush(env, s).sent == 0
    with clock.frozen(clock.now() + outbox.CLAIM_TIMEOUT + timedelta(seconds=5)):
        assert flush(env, s).sent == 1


def test_all_parents_of_family_notified(env, device):
    with env.ctx.db.transaction() as con:
        con.execute("INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES('p2', ?, 700077, 'Папа', ?)",
                    (env.family_id, clock.iso(clock.now())))
    post(env, device, [flag("suicide_selfharm", 3, "текст")])
    s = FakeSender()
    flush(env, s)
    assert sorted(c for c, _ in s.sent) == [PARENT_TG, 700077]


def test_other_family_not_notified(env, device):
    from ry007 import families
    with env.ctx.db.transaction() as con:
        families.create_family(con, name="Чужая", timezone="UTC", parent_telegram_user_id=900001,
                               parent_display_name="Чужой", teen_display_name="Другой")
    post(env, device, [flag("suicide_selfharm", 3, "текст")])
    s = FakeSender()
    flush(env, s)
    assert [c for c, _ in s.sent] == [PARENT_TG]


def test_summary_counts_notifications(env, device):
    post(env, device, [flag("suicide_selfharm", 3, "текст"), flag("drugs")])
    flush(env, FakeSender())
    with env.ctx.db.read() as con:
        s = health.summary(con)
    assert s["notifications"]["sent"] == 2 and s["notifications"]["held"] == 0 and s["features"]["notify"]["success_reasons"] == {"red_flag_urgent": 2}
