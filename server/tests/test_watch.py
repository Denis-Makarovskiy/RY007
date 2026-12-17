"""Наблюдатель за тишиной (ADR-018): уведомления «молчит» и «снова на связи», флажки здоровья администратору."""
from __future__ import annotations

import json
import uuid
from datetime import datetime, timedelta, UTC

from ry007 import clock, silence, watch
from ry007.notify import outbox, texts

T0 = datetime(2026, 12, 10, 10, 0, 0, tzinfo=UTC)


def set_seen(env, device_id, when):
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE device SET last_seen_at=? WHERE id=?", (clock.iso(when), device_id))


def add_signal(env, device_id, type_, received, payload, phone=None):
    with env.ctx.db.transaction() as con:
        fam = con.execute("SELECT family_id FROM device WHERE id=?", (device_id,)).fetchone()[0]
        con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) VALUES(?,?,?,?,?,?,?)",
                    (str(uuid.uuid4()), fam, device_id, type_, clock.iso(phone or received), clock.iso(received), json.dumps(payload)))


def scan(env, now, hours=6):
    with clock.frozen(now), env.ctx.db.transaction() as con:
        return watch.scan_silence(con, hours=hours)


def notes(env, kind=None):
    with env.ctx.db.read() as con:
        rows = con.execute("SELECT parent_id, payload_json FROM notification_outbox WHERE kind='tamper' ORDER BY created_at, rowid").fetchall()
    out = [(r["parent_id"], json.loads(r["payload_json"])) for r in rows]
    return [x for x in out if kind is None or x[1]["kind"] == kind]


def add_second_parent(env):
    with env.ctx.db.transaction() as con:
        con.execute("INSERT INTO parent(id, family_id, telegram_user_id, display_name, created_at) VALUES(?,?,?,?,?)",
                    ("p2", env.family_id, 999000111, "Папа", clock.iso(T0)))


def test_no_notice_before_threshold(env, device):
    set_seen(env, device["device_id"], T0)
    assert scan(env, T0 + timedelta(hours=5, minutes=59))["silent"] == 0
    assert notes(env) == []


def test_notice_after_threshold_to_each_parent_no_duplicate(env, device):
    add_second_parent(env)
    set_seen(env, device["device_id"], T0)
    assert scan(env, T0 + timedelta(hours=6))["silent"] == 2
    n = notes(env, "device_silent")
    assert len(n) == 2 and len({p for p, _ in n}) == 2
    assert n[0][1]["since"] == clock.iso(T0) and n[0][1]["device_id"] == device["device_id"]
    assert scan(env, T0 + timedelta(hours=9))["silent"] == 0
    assert len(notes(env)) == 2


def test_disabled_when_zero(env, device):
    set_seen(env, device["device_id"], T0)
    assert scan(env, T0 + timedelta(days=3), hours=0) == {"silent": 0, "back": 0}
    assert notes(env) == []


def test_revoked_and_never_seen_ignored(env, device):
    d2 = env.enroll_device("Второй")
    with env.ctx.db.transaction() as con:
        con.execute("UPDATE device SET last_seen_at=NULL WHERE id=?", (d2["device_id"],))
        con.execute("UPDATE device SET status='revoked', revoked_at=?, last_seen_at=? WHERE id=?",
                    (clock.iso(T0), clock.iso(T0), device["device_id"]))
    assert scan(env, T0 + timedelta(days=2))["silent"] == 0
    assert notes(env) == []


def test_back_notice_after_queue_window_with_reason(env, device):
    did = device["device_id"]
    set_seen(env, did, T0)
    scan(env, T0 + timedelta(hours=7))
    back = T0 + timedelta(hours=8)
    add_signal(env, did, "lifecycle", back, {"kind": "airplane_on"}, phone=T0 + timedelta(minutes=5))
    add_signal(env, did, "device_state", back, {"battery_percent": 80, "charging": False})
    set_seen(env, did, back)
    assert scan(env, back + timedelta(minutes=14))["back"] == 0     # очередь жизненного цикла ещё могла не прийти
    assert scan(env, back + silence.QUEUE_WINDOW)["back"] == 1
    n = notes(env, "device_back")
    assert len(n) == 1 and n[0][1]["reason"] == "airplane" and n[0][1]["minutes"] == 480
    assert scan(env, back + timedelta(hours=1))["back"] == 0        # без дубля


def test_back_notice_unknown_when_only_polls(env, device):
    did = device["device_id"]
    set_seen(env, did, T0)
    scan(env, T0 + timedelta(hours=7))
    back = T0 + timedelta(hours=8)
    set_seen(env, did, back)
    assert scan(env, back + silence.QUEUE_WINDOW)["back"] == 1
    assert notes(env, "device_back")[0][1]["reason"] == "unknown"


def test_no_back_notice_without_silent_notice(env, device):
    did = device["device_id"]
    set_seen(env, did, T0)
    scan(env, T0 + timedelta(hours=2))                              # порога нет — «молчит» не отправляли
    back = T0 + timedelta(hours=3)
    add_signal(env, did, "device_state", back, {"battery_percent": 80})
    set_seen(env, did, back)
    assert scan(env, back + timedelta(hours=1))["back"] == 0
    assert notes(env) == []


def test_rendering_in_family_tz(env, device):
    did = device["device_id"]
    set_seen(env, did, T0)
    scan(env, T0 + timedelta(hours=7))
    back = T0 + timedelta(hours=8)
    add_signal(env, did, "device_state", back, {"battery_percent": 80})
    set_seen(env, did, back)
    scan(env, back + timedelta(minutes=20))
    with env.ctx.db.read() as con:
        rows = con.execute("SELECT * FROM notification_outbox ORDER BY created_at, rowid").fetchall()
        texts_ = {json.loads(r["payload_json"])["kind"]: outbox.render(con, r)[1] for r in rows}
    s, b = texts_["device_silent"], texts_["device_back"]
    assert "«Телефон»" in s and "11:00" in s and "Причина неизвестна" in s and "Мы напишем" in s   # Europe/Belgrade = UTC+1
    assert "«Телефон»" in b and "19:00" in b and "причина неизвестна" in b and "8 ч" in b


def test_device_back_text_reason_map():
    tz = texts.tz_of("UTC")
    for reason, word in texts.SILENCE_REASON_RU.items():
        assert word in texts.device_back("Миша", "Pixel", "2026-12-10T10:00:00Z", "2026-12-10T12:00:00Z", 120, reason, tz)
    assert "«Pixel X»" in texts.device_silent("Миша", "Pixel\nX", "2026-12-10T10:00:00Z", tz)   # метка сведена в одну строку


def test_admin_flags_decision():
    now = datetime(2026, 12, 10, 12, 0, tzinfo=UTC)
    d = watch.admin_flags_decision
    t = d(["a_flag", "b_flag"], None, None, now)
    assert t and "a_flag" in t and "b_flag" in t
    assert d(["a_flag"], frozenset({"a_flag"}), now - timedelta(hours=23), now) is None
    assert d(["a_flag"], frozenset({"a_flag"}), now - timedelta(hours=24), now)                  # напоминание
    new = d(["a_flag", "c_flag"], frozenset({"a_flag"}), now - timedelta(hours=1), now)
    assert new and "c_flag" in new
    cleared = d([], frozenset({"a_flag"}), now - timedelta(hours=1), now)
    assert cleared and "флажков нет" in cleared and "всё хорошо" not in cleared
    assert d([], None, None, now) is None
    assert d([], frozenset(), now, now) is None
