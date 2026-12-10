"""prodcheck: проверки перед перезапуском на сервере (S2-DEPLOY-PREP). Все значения выдуманные, токен собран в коде."""
from __future__ import annotations

import getpass
import hashlib
import os
import sqlite3
from pathlib import Path

import pytest

from ry007 import prodcheck, signing

OWNER = getpass.getuser()
GOOD_TOKEN = "1234567890" + ":" + "A" * 35


@pytest.fixture()
def env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    for name in list(os.environ):
        if name.startswith("RY007_") or name == "TELEGRAM_BOT_TOKEN":
            monkeypatch.delenv(name, raising=False)
    keys = tmp_path / "keys"
    keys.mkdir(mode=0o700)
    key = keys / "policy.pem"
    key.write_bytes(signing.generate_private_pem())
    key.chmod(0o600)
    values = {
        "RY007_ENV": "prod",
        "RY007_DB_PATH": str(tmp_path / "ry007.sqlite3"),
        "RY007_BOT_TOKEN": GOOD_TOKEN,
        "RY007_MINIAPP_URL": "https://ry007.test.invalid/app/",
        "RY007_SIGNING_KEY_FILE": str(key),
        "RY007_BOT_ALLOWED_TELEGRAM_IDS": "1",
        "RY007_MCP_ALLOWED_HOSTS": "ry007.test.invalid",
        "RY007_DEV_ENDPOINTS": "0",
    }
    path = tmp_path / "ry007.env"

    def write(**changes: str | None) -> Path:
        merged = {**values, **changes}
        path.write_text("# тестовый файл\n" + "\n".join(f"{k}={v}" for k, v in merged.items() if v is not None) + "\n")
        path.chmod(0o600)
        return path

    write()
    return write, key, tmp_path


def _run(path: Path, strict: bool = False) -> int:
    return prodcheck.run(path, strict, OWNER)


def test_clean_config_passes(env, capsys) -> None:
    write, _key, _ = env
    assert _run(write()) == 0
    out = capsys.readouterr().out
    assert "prodcheck: чисто" in out
    assert GOOD_TOKEN not in out  # токен не печатается


def test_existing_db_is_not_modified_and_migrations_checked_on_copy(env) -> None:
    write, _key, tmp = env
    db = tmp / "ry007.sqlite3"
    con = sqlite3.connect(db)
    con.execute("CREATE TABLE marker(x)")
    con.commit()
    con.close()
    before = hashlib.sha256(db.read_bytes()).hexdigest()
    assert _run(write()) == 0
    assert hashlib.sha256(db.read_bytes()).hexdigest() == before
    con = sqlite3.connect(db)
    assert con.execute("SELECT name FROM sqlite_master WHERE name='schema_migrations'").fetchone() is None  # миграции на рабочую не применены
    con.close()


def test_changed_applied_migration_is_error(env, capsys) -> None:
    write, _key, tmp = env
    from ry007 import migrations
    con = sqlite3.connect(tmp / "ry007.sqlite3")
    migrations.run(con)
    con.execute("UPDATE schema_migrations SET checksum='bad' WHERE version=1")
    con.commit()
    con.close()
    assert _run(write()) == 1
    assert "миграции не применяются" in capsys.readouterr().out


@pytest.mark.parametrize("changes, text", [
    ({"RY007_ENV": "dev"}, "нужно prod"),
    ({"RY007_DEV_ENDPOINTS": "1"}, "dev-эндпоинты"),
    ({"RY007_BOT_TOKEN": "12345:short"}, "не похож на токен"),
    ({"RY007_BOT_TOKEN": "000000:fake-token-replace-outside-git"}, "не похож"),
    ({"RY007_BOT_TOKEN": None}, "не задан RY007_BOT_TOKEN"),
    ({"RY007_MINIAPP_URL": "http://ry007.test.invalid/app/"}, "https"),
    ({"RY007_SIGNING_KEY_FILE": None}, "RY007_SIGNING_KEY_FILE"),
])
def test_config_errors(env, capsys, changes, text) -> None:
    write, *_ = env
    assert _run(write(**changes)) == 1
    assert text in capsys.readouterr().out


def test_signing_key_missing_file(env, capsys) -> None:
    write, key, _ = env
    key.unlink()
    assert _run(write()) == 1
    assert "нет файла ключа" in capsys.readouterr().out


def test_signing_key_group_readable_is_error(env, capsys) -> None:
    write, key, _ = env
    key.chmod(0o640)
    assert _run(write()) == 1
    assert "доступен другим" in capsys.readouterr().out


def test_signing_key_wrong_owner_is_error(env, capsys) -> None:
    write, _key, _ = env
    assert prodcheck.run(write(), False, "no-such-user-ry007") == 1
    assert "владелец ключа" in capsys.readouterr().out


def test_signing_key_garbage_is_error(env, capsys) -> None:
    write, key, _ = env
    key.write_text("not a key")
    key.chmod(0o600)
    assert _run(write()) == 1
    assert "не разобран" in capsys.readouterr().out


def test_pem_in_env_is_error_and_not_printed(env, capsys) -> None:
    write, *_ = env
    assert _run(write(RY007_SIGNING_KEY_PEM="MARKER-PEM-TEXT")) == 1
    out = capsys.readouterr().out
    assert "PEM-текстом" in out and "MARKER-PEM-TEXT" not in out


def test_env_file_world_readable_is_error(env, capsys) -> None:
    write, *_ = env
    path = write()
    path.chmod(0o644)
    assert _run(path) == 1
    assert "доступен всем" in capsys.readouterr().out


def test_missing_env_file(tmp_path: Path, capsys) -> None:
    assert _run(tmp_path / "nope.env") == 1


def test_warnings_only_fail_in_strict(env, capsys) -> None:
    write, *_ = env
    path = write(RY007_BOT_ALLOWED_TELEGRAM_IDS=None, RY007_MCP_ALLOWED_HOSTS=None)
    assert _run(path) == 0
    assert _run(path, strict=True) == 1


def test_env_of_calling_process_does_not_leak_into_check(env, monkeypatch) -> None:
    write, *_ = env
    monkeypatch.setenv("RY007_DEV_ENDPOINTS", "1")  # окружение вызывающего; файл говорит 0
    assert _run(write()) == 0


def test_env_file_parse_quotes_and_errors(tmp_path: Path) -> None:
    f = tmp_path / "e"
    f.write_text('A="x y"\n# c\nB=\'z\'\nC=1\n')
    assert prodcheck.parse_env_file(f) == {"A": "x y", "B": "z", "C": "1"}
    f.write_text("broken line\n")
    with pytest.raises(ValueError):
        prodcheck.parse_env_file(f)


def test_apk_offer_settings_checked(env, capsys) -> None:
    write, _key, _ = env
    sha = "cd" * 32
    assert _run(write(RY007_VPN_APK_VERSION_CODE="5", RY007_VPN_APK_URL="https://example.invalid/v.apk", RY007_VPN_APK_SHA256=sha)) == 0
    out = capsys.readouterr().out
    assert sha not in out and "example.invalid/v.apk" not in out        # значения не печатаются
    assert _run(write(RY007_VPN_APK_VERSION_CODE="5", RY007_VPN_APK_URL="http://example.invalid/v.apk", RY007_VPN_APK_SHA256=sha)) != 0
    assert _run(write(RY007_AGENT_APK_VERSION_CODE="5")) != 0            # неполный набор


# --- ADR-009: адреса сервера и ключ-преемник ---------------------------------------------------------------------------
@pytest.mark.parametrize("changes, text", [
    ({"RY007_SERVER_URLS": "http://ry007.test.invalid"}, "RY007_SERVER_URLS"),
    ({"RY007_SERVER_URLS": "https://ry007.test.invalid/api"}, "RY007_SERVER_URLS"),
])
def test_server_urls_errors(env, capsys, changes, text) -> None:
    write, *_ = env
    assert _run(write(**changes)) == 1
    out = capsys.readouterr().out
    assert text in out and "http://ry007" not in out   # значение не печатается


def test_server_urls_and_next_key_ok(env, capsys) -> None:
    write, key, tmp = env
    nxt = tmp / "keys" / "next.pem"
    nxt.write_bytes(signing.generate_private_pem())
    nxt.chmod(0o600)
    assert _run(write(RY007_SERVER_URLS="https://ry007.test.invalid,https://b.test.invalid", RY007_SIGNING_KEY_NEXT_FILE=str(nxt))) == 0
    out = capsys.readouterr().out
    assert "ключ-преемник разобран" in out and "https://b.test" not in out


def test_next_key_same_as_current_is_error(env, capsys) -> None:
    write, key, tmp = env
    same = tmp / "keys" / "same.pem"
    same.write_bytes(key.read_bytes())
    same.chmod(0o600)
    assert _run(write(RY007_SIGNING_KEY_NEXT_FILE=str(same))) == 1
    assert "совпадает с текущим" in capsys.readouterr().out


def test_next_key_missing_or_broken_is_error(env, capsys) -> None:
    write, _key, tmp = env
    assert _run(write(RY007_SIGNING_KEY_NEXT_FILE=str(tmp / "keys" / "none.pem"))) == 1
    bad = tmp / "keys" / "bad.pem"
    bad.write_text("не ключ")
    bad.chmod(0o600)
    assert _run(write(RY007_SIGNING_KEY_NEXT_FILE=str(bad))) == 1
    assert "не разобран" in capsys.readouterr().out


def test_red_flags_helpline_and_packages_checked(env, capsys) -> None:
    write, _key, _ = env
    assert _run(write()) == 0
    out = capsys.readouterr().out
    assert "RY007_HELPLINE_PHONE не задан" in out and "112" in out          # предупреждение, но не ошибка
    assert _run(write(RY007_HELPLINE_PHONE="+000 11-22-33")) == 0
    out = capsys.readouterr().out
    assert "RY007_HELPLINE_PHONE задан" in out and "11-22-33" not in out
    assert _run(write(RY007_HELPLINE_PHONE="<script>")) == 1
    assert "RY007_HELPLINE_PHONE: допустимы" in capsys.readouterr().out
    assert _run(write(RY007_HELPLINE_PHONE="000", RY007_RED_FLAGS_PACKAGES="org.example.chat,bad pkg!")) == 0
    assert "1 из 2 имён негодны" in capsys.readouterr().out


def test_frp_ids_checked_and_not_printed(env, capsys) -> None:
    write, _key, _ = env
    assert _run(write(RY007_FRP_ACCOUNT_IDS="100000000000000001,100000000000000002")) == 0
    out = capsys.readouterr().out
    assert "2 аккаунт(ов)" in out and "100000000000000001" not in out
    assert _run(write(RY007_FRP_ACCOUNT_IDS="not-a-number-id")) == 1
    out = capsys.readouterr().out
    assert "RY007_FRP_ACCOUNT_IDS" in out and "not-a-number-id" not in out
