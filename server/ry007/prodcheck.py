"""`python -m ry007.prodcheck [--env-file /etc/ry007/ry007.env]` — проверки ПЕРЕД перезапуском на сервере, без сети и без записи в рабочую базу.

Проверяет: файл окружения (права, разбор), `RY007_ENV=prod`, настройки загружаются, dev-эндпоинты выключены и в prod запрещены кодом,
миграции применяются на КОПИИ базы (копия через backup API, рабочая база не меняется), ключ подписи на месте, читается и закрыт для
остальных пользователей, формат токена бота. Секреты (токен, ключ) не печатаются. Код выхода не 0 при любой ошибке
(`--strict`: и при предупреждениях). Проверка «неизвестно»: чего не удалось проверить, печатается как предупреждение, а не как «ок»."""
from __future__ import annotations

import argparse
import dataclasses
import os
import pwd
import re
import sqlite3
import stat
import sys
import tempfile
from pathlib import Path

_TOKEN = re.compile(r"^[0-9]{8,10}:[A-Za-z0-9_-]{35}$")
_PLACEHOLDER = ("fake", "replace", "changeme", "example")
# переменные, которые читает Settings; перед проверкой чистим их из окружения, чтобы смотреть только на файл
_OWN_VARS = re.compile(r"^(RY007_|TELEGRAM_BOT_TOKEN$)")


class Report:
    def __init__(self) -> None:
        self.errors: list[str] = []
        self.warnings: list[str] = []

    def ok(self, text: str) -> None:
        print(f"  ок: {text}")

    def error(self, text: str) -> None:
        self.errors.append(text)
        print(f"  ОШИБКА: {text}")

    def warn(self, text: str) -> None:
        self.warnings.append(text)
        print(f"  ВНИМАНИЕ: {text}")


def parse_env_file(path: Path) -> dict[str, str]:
    """Формат EnvironmentFile systemd: KEY=VALUE, комментарии `#`, значения можно брать в кавычки. Файл не исполняется."""
    result: dict[str, str] = {}
    for n, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise ValueError(f"строка {n}: нет «=»")
        key, _, value = line.partition("=")
        key = key.strip()
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
            raise ValueError(f"строка {n}: неверное имя переменной")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        result[key] = value
    return result


def _check_env_file(r: Report, path: Path) -> dict[str, str] | None:
    if not path.is_file():
        r.error(f"нет файла окружения {path}")
        return None
    mode = stat.S_IMODE(path.stat().st_mode)
    if mode & 0o007:
        r.error(f"файл окружения доступен всем (права {mode:04o}); нужно 0600 или 0640 root:ry007")
    else:
        r.ok(f"права файла окружения {mode:04o}")
    try:
        return parse_env_file(path)
    except (OSError, ValueError, UnicodeDecodeError) as exc:
        r.error(f"файл окружения не читается: {exc}")
        return None


def _check_signing_key(r: Report, settings, expected_owner: str) -> None:  # noqa: ANN001
    if settings.signing_key_pem.strip():
        r.error("ключ подписи задан PEM-текстом в переменной окружения (RY007_SIGNING_KEY_PEM); в prod нужен файл RY007_SIGNING_KEY_FILE с правами 0600")
        return
    if not settings.signing_key_file:
        r.error("не задан RY007_SIGNING_KEY_FILE: без ключа телефоны не получат политику (503)")
        return
    path = Path(settings.signing_key_file)
    if not path.is_file():
        r.error(f"нет файла ключа подписи {path}")
        return
    st = path.stat()
    mode = stat.S_IMODE(st.st_mode)
    if mode & 0o077:
        r.error(f"ключ подписи доступен другим пользователям (права {mode:04o}); нужно 0600")
    else:
        r.ok(f"права ключа подписи {mode:04o}")
    try:
        owner = pwd.getpwuid(st.st_uid).pw_name
    except KeyError:
        owner = f"uid {st.st_uid}"
    if expected_owner and owner != expected_owner:
        r.error(f"владелец ключа подписи {owner}, ожидается {expected_owner} (chown {expected_owner}: файл)")
    elif expected_owner:
        r.ok(f"владелец ключа подписи {owner}")
    parent_mode = stat.S_IMODE(path.parent.stat().st_mode)
    if parent_mode & 0o007:
        r.error(f"каталог ключа {path.parent} доступен всем (права {parent_mode:04o}); нужно 0700 или 0750")
    from . import signing
    try:
        signer = signing.signer_from_pem(path.read_bytes(), settings.signing_key_id)
        r.ok(f"ключ подписи разобран (key_id {signer.key_id})")
    except PermissionError:
        r.warn("не могу прочитать ключ от имени текущего пользователя: запустите проверку от root или от ry007 (разбор ключа не проверен)")
    except Exception as exc:  # noqa: BLE001  - сообщение без содержимого ключа
        r.error(f"ключ подписи не разобран ({type(exc).__name__})")


def _check_apk_offers(r: Report, settings) -> None:  # noqa: ANN001
    from . import apk
    for label, fn in (("APK приложения VPN (RY007_VPN_APK_*)", apk.vpn_offer), ("APK агента (RY007_AGENT_APK_*)", apk.agent_offer)):
        offer, err = fn(settings)
        if err:
            r.error(f"{label}: {err}")
        elif offer is None:
            r.ok(f"{label}: не задан (предложения об установке и обновлении телефонам не отдаются)")
        else:
            r.ok(f"{label}: версия {offer['version_code']}, адрес и SHA-256 заданы (значения не печатаются)")


def _check_frp(r: Report, settings) -> None:  # noqa: ANN001
    """ADR-010: ID аккаунтов защиты от сброса. Значения не печатаются, только количество."""
    from . import frp
    ids, err = frp.parse(settings.frp_account_ids)
    if err:
        r.error(err)
    elif ids:
        r.ok(f"RY007_FRP_ACCOUNT_IDS: {len(ids)} аккаунт(ов), формат верный (значения не печатаются)")
    else:
        r.ok("RY007_FRP_ACCOUNT_IDS не задан: общего списка защиты от сброса нет (семья задаёт свой в Mini App)")
    # ADR-014: вход Google. Значения не печатаются.
    from . import frp_google, provisioning
    cid, sec = bool(settings.google_oauth_client_id), bool(settings.google_oauth_client_secret)
    if cid != sec:
        r.error("RY007_GOOGLE_OAUTH_CLIENT_ID и RY007_GOOGLE_OAUTH_CLIENT_SECRET задаются только вместе")
    elif cid and not frp_google.enabled(settings):
        r.error("вход Google задан, но нет https-адреса сервера (RY007_PUBLIC_URL или RY007_MINIAPP_URL)")
    elif cid:
        r.ok(f"вход Google для защиты от сброса включён; адрес возврата в Google Cloud: {provisioning.server_url(settings)}{frp_google.CALLBACK_PATH}")
    else:
        r.ok("вход Google не настроен: в Mini App только ввод ID вручную")


def _check_red_flags(r: Report, settings) -> None:  # noqa: ANN001
    """ADR-013: красные флажки. Телефон доверия для экрана поддержки (суицид, самоповреждение) и список мессенджеров."""
    import re
    phone = (settings.helpline_phone or "").strip()
    if not phone:
        r.warn("RY007_HELPLINE_PHONE не задан: экран поддержки подростку покажет только экстренную службу 112, без телефона доверия. "
               "Номер для страны семьи задаёт владелец (ADR-013, RY007-ASSUMPTION)")
    elif not re.match(r"^[0-9+() -]{2,20}$", phone):
        r.error("RY007_HELPLINE_PHONE: допустимы цифры, +, пробел, дефис, скобки, 2-20 знаков")
    else:
        r.ok("RY007_HELPLINE_PHONE задан: показывается на экране поддержки (номер не печатается)")
    raw = [p.strip() for p in (settings.red_flags_packages or "").split(",") if p.strip()]
    if raw:
        from . import redflags
        good = [p for p in raw if p in redflags.effective_packages(settings)]
        if len(good) != len(raw):
            r.warn(f"RY007_RED_FLAGS_PACKAGES: {len(raw) - len(good)} из {len(raw)} имён негодны и будут пропущены (нужны пакеты Android вида org.name.app)")
        else:
            r.ok(f"RY007_RED_FLAGS_PACKAGES: {len(raw)} пакет(ов) вместо списка по умолчанию")
    else:
        r.ok("RY007_RED_FLAGS_PACKAGES не задан: список мессенджеров по умолчанию")


def _check_trust(r: Report, settings) -> None:  # noqa: ANN001
    """ADR-009: адреса сервера и ключ-преемник. Значения не печатаются."""
    from . import signing, trust
    urls, err = trust.parse_urls(settings.server_urls)
    if err:
        r.error(err)
    elif urls:
        r.ok(f"RY007_SERVER_URLS: {len(urls)} адрес(ов), только https; первый считается основным (значения не печатаются)")
    else:
        r.ok("RY007_SERVER_URLS не задан: телефонам адреса не объявляются (смена адреса по сети невозможна)")
    if not settings.signing_key_next_file:
        r.ok("ключ-преемник (RY007_SIGNING_KEY_NEXT_FILE) не задан: смена ключа по сети не готовится")
        return
    path = Path(settings.signing_key_next_file)
    if not path.is_file():
        r.error("RY007_SIGNING_KEY_NEXT_FILE: файла нет")
        return
    mode = stat.S_IMODE(path.stat().st_mode)
    if mode & 0o077:
        r.error(f"ключ-преемник доступен другим пользователям (права {mode:04o}); нужно 0600")
    try:
        nxt = signing.signer_from_pem(path.read_bytes(), settings.signing_key_next_id)
    except PermissionError:
        r.warn("не могу прочитать ключ-преемник от имени текущего пользователя: запустите проверку от root или от ry007")
        return
    except Exception as exc:  # noqa: BLE001  - сообщение без содержимого ключа
        r.error(f"ключ-преемник не разобран ({type(exc).__name__})")
        return
    if not trust.KEY_ID.match(nxt.key_id):
        r.error("RY007_SIGNING_KEY_NEXT_ID: допустимы буквы, цифры и . _ : - (до 64 знаков)")
    cur = None
    if settings.signing_key_file and Path(settings.signing_key_file).is_file():
        try:
            cur = signing.signer_from_pem(Path(settings.signing_key_file).read_bytes(), settings.signing_key_id)
        except Exception:  # noqa: BLE001  - текущий ключ проверяет _check_signing_key
            cur = None
    if cur is None:
        r.warn("текущий ключ не прочитан: совпадение с ключом-преемником не проверено")
    elif cur.public_raw == nxt.public_raw:
        r.error("ключ-преемник совпадает с текущим ключом подписи: нужен другой ключ")
    elif cur.key_id == nxt.key_id:
        r.error("у ключа-преемника тот же key_id, что у текущего: телефоны не отличат их (задайте RY007_SIGNING_KEY_NEXT_ID)")
    else:
        r.ok(f"ключ-преемник разобран (key_id {nxt.key_id}), отличается от текущего")


def _check_bot_token(r: Report, token: str) -> None:
    if not token:
        r.error("не задан RY007_BOT_TOKEN (бот не запустится)")
    elif not _TOKEN.match(token):
        r.error("RY007_BOT_TOKEN не похож на токен Telegram (ожидается «цифры:35 знаков»)")
    elif any(p in token.lower() for p in _PLACEHOLDER):
        r.error("RY007_BOT_TOKEN похож на заглушку из шаблона")
    else:
        r.ok("формат токена бота верный (значение не печатается)")


def _check_database(r: Report, settings) -> None:  # noqa: ANN001
    from . import migrations
    db = Path(settings.db_path)
    if not db.is_absolute():
        r.warn(f"RY007_DB_PATH относительный ({db}): у службы рабочий каталог другой; задайте абсолютный путь, например /var/lib/ry007/ry007.sqlite3")
    with tempfile.TemporaryDirectory(prefix="ry007-prodcheck-") as tmp:
        copy = Path(tmp) / "copy.sqlite3"
        if db.is_file():
            try:
                src = sqlite3.connect(f"file:{db}?mode=ro", uri=True, timeout=10)
                dst = sqlite3.connect(copy)
                with dst:
                    src.backup(dst)
                src.close(); dst.close()
            except sqlite3.Error as exc:
                r.error(f"не удалось снять копию базы для проверки миграций: {exc}")
                return
            r.ok("копия рабочей базы снята (backup API), рабочая не меняется")
        else:
            r.warn(f"базы {db} ещё нет: миграции проверены на пустой базе (нормально для первой установки)")
        con = sqlite3.connect(copy)
        try:
            before = {row[0] for row in con.execute("SELECT version FROM schema_migrations")} if db.is_file() and _has_table(con) else set()
            applied = migrations.run(con)
            check = con.execute("PRAGMA integrity_check").fetchone()[0]
            fk = con.execute("PRAGMA foreign_key_check").fetchall()
        except Exception as exc:  # noqa: BLE001
            r.error(f"миграции не применяются на копии базы: {exc}")
            return
        finally:
            con.close()
        r.ok(f"миграции применяются на копии (уже стояло {len(before)}, применится сейчас {len(applied)})")
        if check != "ok":
            r.error(f"integrity_check копии: {check}")
        elif fk:
            r.error(f"foreign_key_check копии нашёл {len(fk)} нарушений")
        else:
            r.ok("integrity_check и foreign_key_check копии чисто")
        copy_wal = Path(str(copy) + "-wal")
        if copy_wal.exists():
            copy_wal.unlink()


def _has_table(con: sqlite3.Connection) -> bool:
    return con.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='schema_migrations'").fetchone() is not None


def _check_app(r: Report, settings) -> None:  # noqa: ANN001
    from . import app as app_module
    # 1) код отказывает при prod + dev-эндпоинты
    refused = False
    with tempfile.TemporaryDirectory(prefix="ry007-prodcheck-") as tmp:
        probe = dataclasses.replace(settings, env="prod", dev_endpoints=True, db_path=Path(tmp) / "p.sqlite3")
        try:
            app_module.create_app(probe)
        except RuntimeError:
            refused = True
        if refused:
            r.ok("при RY007_ENV=prod включить dev-эндпоинты нельзя (приложение отказывается стартовать)")
        else:
            r.error("приложение стартует с RY007_ENV=prod и RY007_DEV_ENDPOINTS=1: защита не сработала")
        # 2) настоящие настройки: сборка приложения на временной базе, маршруты
        real = dataclasses.replace(settings, db_path=Path(tmp) / "app.sqlite3")
        try:
            app = app_module.create_app(real)
        except Exception as exc:  # noqa: BLE001
            r.error(f"приложение не собирается с этими настройками: {type(exc).__name__}: {exc}")
            return
    try:
        from fastapi.testclient import TestClient
        client = TestClient(app, raise_server_exceptions=False)
    except Exception as exc:  # noqa: BLE001
        r.warn(f"TestClient недоступен ({type(exc).__name__}): маршруты не проверены (нужен httpx из requirements.txt)")
    else:
        expect_404 = ("/docs", "/openapi.json", "/dev/families", "/app/mock/index.html")
        for path in expect_404:
            code = client.get(path).status_code
            if code == 404:
                r.ok(f"{path}: закрыто (404)")
            else:
                r.error(f"{path} отвечает {code}, ожидается 404 в prod")
        code = client.get("/healthz").status_code
        if code == 200:
            r.ok("/healthz отвечает 200")
        else:
            r.error(f"/healthz отвечает {code}")
        for path in ("/v1/public-key", "/v1/device/policy", "/v1/parent/me", "/app/"):
            code = client.get(path).status_code
            if code == 404:
                r.error(f"{path}: маршрута нет (404)")
        code = client.post("/mcp", json={}).status_code
        if code == 404:
            r.error("/mcp: маршрута нет (404)")
        else:
            r.ok(f"/mcp на месте (без токена отвечает {code})")
    mini = Path(settings.miniapp_dir) if settings.miniapp_dir else Path(__file__).resolve().parents[2] / "miniapp"
    if (mini / "index.html").is_file():
        r.ok(f"каталог Mini App найден ({mini})")
    else:
        r.error(f"нет {mini}/index.html: Mini App не откроется (задайте RY007_MINIAPP_DIR или положите код целиком)")


def run(env_file: Path | None, strict: bool, expected_owner: str) -> int:
    r = Report()
    print("== файл окружения")
    if env_file is not None:
        values = _check_env_file(r, env_file)
        if values is None:
            return 1
        for name in [n for n in os.environ if _OWN_VARS.match(n)]:
            del os.environ[name]
        os.environ.update(values)
    print("== настройки")
    from .config import Settings
    try:
        settings = Settings.from_env()
    except Exception as exc:  # noqa: BLE001
        r.error(f"настройки не загружаются: {type(exc).__name__}")
        return 1
    r.ok("настройки загружаются")
    if settings.env != "prod":
        r.error(f"RY007_ENV={settings.env!r}, на сервере нужно prod")
    else:
        r.ok("RY007_ENV=prod")
    if settings.dev_endpoints:
        r.error("RY007_DEV_ENDPOINTS=1: dev-эндпоинты на сервере запрещены")
    if not settings.miniapp_url.startswith("https://"):
        r.error("RY007_MINIAPP_URL должен быть https:// (Telegram не откроет Mini App иначе)")
    elif "example" in settings.miniapp_url:
        r.warn("RY007_MINIAPP_URL похож на шаблонный адрес (example): подставьте настоящий поддомен")
    else:
        r.ok("RY007_MINIAPP_URL: https")
    if not settings.bot_allowed_telegram_ids:
        r.warn("RY007_BOT_ALLOWED_TELEGRAM_IDS пуст: /start открыт всем. Для закрытого пилота перечислите Telegram ID семьи")
    if not settings.mcp_allowed_hosts:
        r.warn("RY007_MCP_ALLOWED_HOSTS пуст: проверка Host для /mcp выключена. Укажите поддомен сервиса")
    print("== токен бота")
    _check_bot_token(r, settings.telegram_bot_token)
    _check_apk_offers(r, settings)
    print("== ключ подписи")
    _check_signing_key(r, settings, expected_owner)
    print("== адреса и смена ключа")
    _check_trust(r, settings)
    print("== защита от сброса (FRP)")
    _check_frp(r, settings)
    print("== красные флажки")
    _check_red_flags(r, settings)
    print("== база данных")
    _check_database(r, settings)
    print("== приложение")
    _check_app(r, settings)
    print()
    print(f"итого: ошибок {len(r.errors)}, предупреждений {len(r.warnings)}")
    if r.errors or (strict and r.warnings):
        print("prodcheck: НЕЛЬЗЯ перезапускать, пока не исправлено")
        return 1
    print("prodcheck: чисто")
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="ry007.prodcheck")
    p.add_argument("--env-file", default="/etc/ry007/ry007.env", help="файл окружения службы (по умолчанию /etc/ry007/ry007.env); «-» — взять окружение процесса")
    p.add_argument("--strict", action="store_true", help="предупреждения тоже считать ошибками")
    p.add_argument("--owner", default="ry007", help="ожидаемый владелец ключа подписи (пусто — не проверять)")
    args = p.parse_args(argv)
    return run(None if args.env_file == "-" else Path(args.env_file), args.strict, args.owner)


if __name__ == "__main__":
    sys.exit(main())
