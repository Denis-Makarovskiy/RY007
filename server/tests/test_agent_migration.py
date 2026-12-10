"""Миграция 0006 пересоздаёт signal и red_flag: данные и ссылки между ними должны сохраниться."""
import sqlite3
from pathlib import Path

from ry007 import migrations


def test_0006_keeps_data_and_foreign_keys(tmp_path):
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    only_old = tmp_path / "old"
    only_old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("000[1-5]_*.sql"):
        (only_old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, only_old)
    cols = [r[1] for r in con.execute("PRAGMA table_info(family)")]
    assert "id" in cols
    migrations.run(con)   # применит 0006
    fks = con.execute("PRAGMA foreign_key_list(red_flag)").fetchall()
    assert {r["table"] for r in fks if r["from"] == "signal_id"} == {"signal"}
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
    assert con.execute("SELECT name FROM sqlite_master WHERE name='signal_family_idx'").fetchone() is not None
    sql = con.execute("SELECT sql FROM sqlite_master WHERE name='signal'").fetchone()[0]
    assert "agent_event" in sql and "appeal" in sql


def test_0010_keeps_old_red_flags_and_adds_topics(tmp_path):
    """ADR-013: миграция 0010 пересоздаёт red_flag: прежние строки живы, новые темы допустимы, у семей флажки включены."""
    con = sqlite3.connect(":memory:")
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys=ON")
    old = tmp_path / "old"
    old.mkdir()
    for f in migrations.MIGRATIONS_DIR.glob("*.sql"):
        if int(f.name[:4]) <= 9:
            (old / f.name).write_bytes(f.read_bytes())
    migrations.run(con, old)
    con.execute("INSERT INTO family(id, name, timezone, created_at) VALUES('f','Семья','UTC','2026-12-09T10:00:00Z')")
    con.execute("INSERT INTO teen(id, family_id, display_name, created_at) VALUES('t','f','Подросток','2026-12-09T10:00:00Z')")
    con.execute("INSERT INTO device(id, family_id, teen_id, label, status, token_hash, enrolled_at) VALUES('d','f','t','Телефон','active','h','2026-12-09T10:00:00Z')")
    con.execute("INSERT INTO signal(id, family_id, device_id, type, phone_occurred_at, received_at, payload_json) "
                "VALUES('s','f','d','red_flag','2026-12-09T10:00:00Z','2026-12-09T10:00:00Z','{}')")
    con.execute("INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, "
                "untrusted_fragment) VALUES('r','s','f','d','drugs',2,'a.b','2026-12-09T10:00:00Z','2026-12-09T10:00:00Z','текст')")
    migrations.run(con)
    row = con.execute("SELECT topic, untrusted_fragment, conversation_ref FROM red_flag WHERE id='r'").fetchone()
    assert tuple(row) == ("drugs", "текст", None)
    assert con.execute("SELECT red_flags_enabled FROM family WHERE id='f'").fetchone()[0] == 1
    for topic in ("blackmail", "money_request", "unknown_contact", "new_group"):
        con.execute("INSERT INTO red_flag(id, signal_id, family_id, device_id, topic, severity, untrusted_app, phone_occurred_at, received_at, "
                    "untrusted_fragment) VALUES(?, 's','f','d',?,1,'a.b','2026-12-09T10:00:00Z','2026-12-09T10:00:00Z','x')", ("r_" + topic, topic))
    assert con.execute("PRAGMA foreign_key_check").fetchall() == []
