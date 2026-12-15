"""ADR-013 (изменение 14.12.2026): напоминание родителю, что на телефоне не выданы доступы красным флажкам."""
from __future__ import annotations

import asyncio
from datetime import timedelta

from conftest import FakeSender, idem
from ry007 import clock, redflags
from ry007.notify import outbox, texts


def _state(env, device, **rf):
    block = {"enabled": True, "notification_access": True, "accessibility": True, "contacts": True, "dict_version": 1,
             "last_text_at": clock.iso(clock.now())}
    block.update(rf)
    ev = {"type": "device_state", "occurred_at": clock.iso(clock.now()), "battery_percent": 50, "charging": False, "network": "wifi",
          "red_flags": block}
    h = env.device_headers(device["device_token"])
    h["Idempotency-Key"] = idem()["Idempotency-Key"]
    r = env.client.post("/v1/device/signals", json={"events": [ev]}, headers=h)
    assert r.status_code == 202, r.text


def _reminders(env):
    with env.ctx.db.read() as con:
        return con.execute("SELECT payload_json FROM notification_outbox WHERE dedup_key LIKE 'red_flags_setup:%'").fetchall()


def _events(env, reason):
    with env.ctx.db.read() as con:
        return con.execute("SELECT COUNT(*) FROM feature_event WHERE feature='red_flags' AND reason LIKE ?", (reason,)).fetchone()[0]


def _flush(env):
    s = FakeSender()
    asyncio.run(outbox.flush(env.ctx.db, s, digest_window_seconds=env.settings.digest_window_seconds))
    return s


def test_no_reminder_in_first_hour_then_one_after(env, device):
    t0 = clock.now()
    _state(env, device, notification_access=False)
    with clock.frozen(t0 + timedelta(minutes=50)):
        _state(env, device, notification_access=False)
    assert _reminders(env) == []
    with clock.frozen(t0 + timedelta(minutes=61)):
        _state(env, device, notification_access=False)
    assert len(_reminders(env)) == 1
    with clock.frozen(t0 + timedelta(hours=2)):
        s = _flush(env)
    assert len(s.sent) == 1 and "Разрешить ограниченные настройки" in s.sent[0][1] and "удалённо нельзя" in s.sent[0][1]
    assert _events(env, "setup_reminder:notification_access") == 1


def test_no_repeat_for_three_days_then_repeat(env, device):
    t0 = clock.now()
    _state(env, device, notification_access=False)
    for minutes in (61, 600, 2 * 24 * 60 + 600):
        with clock.frozen(t0 + timedelta(minutes=minutes)):
            _state(env, device, notification_access=False)
    assert len(_reminders(env)) == 1
    with clock.frozen(t0 + timedelta(days=3, minutes=62)):
        _state(env, device, notification_access=False)
    assert len(_reminders(env)) == 2


def test_no_reminder_when_family_turned_flags_off(env, device):
    r = env.client.post("/v1/parent/family/red-flags", json={"enabled": False}, headers=env.parent_headers())
    assert r.status_code == 200
    t0 = clock.now()
    _state(env, device, notification_access=False)
    with clock.frozen(t0 + timedelta(hours=2)):
        _state(env, device, notification_access=False)
    assert _reminders(env) == []


def test_no_reminder_when_phone_has_not_enabled_block(env, device):
    t0 = clock.now()
    _state(env, device, enabled=False, notification_access=False)
    with clock.frozen(t0 + timedelta(hours=2)):
        _state(env, device, enabled=False, notification_access=False)
    assert _reminders(env) == []


def test_three_different_texts(env, device):
    t0 = clock.now()
    sent = {}
    for key, rf in (("n", {"notification_access": False}), ("a", {"accessibility": False}),
                    ("b", {"notification_access": False, "accessibility": False})):
        with clock.frozen(t0 + timedelta(hours=2 * len(sent))):
            _state(env, device, **{"notification_access": True, "accessibility": True})   # здоровое состояние обрывает серию
        with clock.frozen(t0 + timedelta(hours=2 * len(sent) + 1)):
            _state(env, device, **rf)
        with clock.frozen(t0 + timedelta(hours=2 * len(sent) + 2, minutes=5)):
            _state(env, device, **rf)
        sent[key] = len(_reminders(env))
    assert sent == {"n": 1, "a": 2, "b": 3}
    with clock.frozen(t0 + timedelta(hours=10)):
        texts_ = [t for _, t in _flush(env).sent]
    assert len(texts_) == 3
    assert any("Выключен доступ к уведомлениям, служба" in t and "могут пройти мимо" in t for t in texts_)
    assert any("Выключена служба специальных возможностей RY007; доступ" in t for t in texts_)
    assert any("красные флажки сейчас не работают" in t for t in texts_)


def test_a11y_notifications_text_and_payload_read_carefully(env, device):
    t = texts.red_flags_setup("Миша", "Pixel", "notification_access", True)
    assert "покрытие почти полное" in t and "могут пройти мимо" not in t
    assert "могут пройти мимо" in texts.red_flags_setup("Миша", "Pixel", "notification_access", None)
    # необязательное поле: через remind_setup читаем осторожно (не bool - как «нет»)
    t0 = clock.now()
    _state(env, device, notification_access=False)
    with clock.frozen(t0 + timedelta(hours=2)):
        with env.ctx.db.transaction() as con:
            fam = con.execute("SELECT family_id FROM device WHERE id=?", (device["device_id"],)).fetchone()[0]
            redflags.remind_setup(con, family_id=fam, device_id=device["device_id"],
                                  block={"enabled": True, "notification_access": False, "accessibility": True, "a11y_notifications": "да"})
    assert '"a11y_notifications": null' in _reminders(env)[0]["payload_json"]


def test_fixed_after_reminder_no_repeats_and_event(env, device):
    t0 = clock.now()
    _state(env, device, accessibility=False)
    with clock.frozen(t0 + timedelta(hours=2)):
        _state(env, device, accessibility=False)
    assert len(_reminders(env)) == 1
    with clock.frozen(t0 + timedelta(hours=3)):
        _state(env, device)
    with clock.frozen(t0 + timedelta(days=5)):
        _state(env, device)
    assert len(_reminders(env)) == 1
    assert _events(env, "setup_fixed_after_reminder") == 1


def test_all_on_never_reminds(env, device):
    t0 = clock.now()
    _state(env, device)
    with clock.frozen(t0 + timedelta(days=2)):
        _state(env, device)
    assert _reminders(env) == [] and _events(env, "setup_fixed_after_reminder") == 0
