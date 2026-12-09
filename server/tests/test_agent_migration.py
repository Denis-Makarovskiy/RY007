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
