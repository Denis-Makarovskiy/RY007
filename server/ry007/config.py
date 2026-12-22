"""Настройки из переменных окружения. Секреты в коде и в git не хранятся."""
from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _int(name: str, default: int) -> int:
    raw = os.getenv(name, "").strip()
    return int(raw) if raw else default


@dataclass(frozen=True)
class Settings:
    env: str = "dev"
    db_path: Path = Path("data/ry007.sqlite3")
    telegram_bot_token: str = field(default="", repr=False)
    signing_key_file: str = ""
    signing_key_pem: str = field(default="", repr=False)
    signing_key_id: str = ""
    # Ключ-преемник подписи (ADR-009): PEM-файл, публичная часть объявляется телефонам в подписанной политике. Пусто — нет.
    signing_key_next_file: str = ""
    signing_key_next_id: str = ""
    # Адреса сервера для телефонов (ADR-009): https-адреса через запятую, первый основной. Идут в подписанную политику. Пусто — нет.
    server_urls: str = ""
    # ID выделенных Google-аккаунтов для защиты от сброса (ADR-010): числа через запятую. Личные данные: только окружение, repr скрыт.
    frp_account_ids: str = field(default="", repr=False)
    # Вход Google для защиты от сброса (ADR-014): клиент OAuth «Веб-приложение» в Google Cloud. Секрет только в окружении, repr скрыт.
    # Оба пусты — кнопки «Привязать аккаунт» нет, остаётся ввод ID вручную. Адрес возврата: <RY007_PUBLIC_URL>/v1/public/frp/google/callback.
    google_oauth_client_id: str = ""
    google_oauth_client_secret: str = field(default="", repr=False)
    dev_endpoints: bool = False
    # RY007-ASSUMPTION: максимальный срок меры по умолчанию 30 дней (ТЗ: «максимум настраиваемый»).
    measure_max_days: int = 30
    # RY007-ASSUMPTION: код привязки живёт 60 минут: между QR и вводом кода телефон сбрасывается и ставит агента.
    enroll_code_ttl_seconds: int = 3600
    # RY007-ASSUMPTION: initData принимается на каждом запросе (без сессий), не старше 24 часов.
    init_data_max_age_seconds: int = 86400
    # RY007-ASSUMPTION: данные старше 30 минут считаются устаревшими, состояние — «unknown».
    unknown_after_seconds: int = 1800
    max_body_bytes: int = 1_000_000
    enroll_attempts_per_minute: int = 10
    # Ссылка на Mini App для кнопки бота. Нет — кнопки нет.
    miniapp_url: str = ""
    # Адрес сервера для QR установки (https://host). Пусто — берётся из miniapp_url без /app/.
    public_url: str = ""
    # agent_signature_checksum из release-info.txt (SHA-256 сертификата агента, base64url). Пусто — бот QR не выдаёт.
    agent_signature_checksum: str = ""
    # RY007-ASSUMPTION: часовой пояс новой семьи по умолчанию UTC (бот его не спрашивает; родитель сменит в Mini App).
    default_timezone: str = "UTC"
    # Если список не пуст, /start доступен только этим Telegram ID (закрытый пилот). Пусто — открыто всем.
    bot_allowed_telegram_ids: tuple[int, ...] = ()
    # RY007-ASSUMPTION: несрочные красные флажки копим 30 минут и отдаём одной сводкой.
    digest_window_seconds: int = 1800
    # RY007-ASSUMPTION: не больше 5 действующих MCP-токенов на родителя.
    mcp_max_tokens_per_parent: int = 5
    # Допустимые значения Host для /mcp (через запятую). Пусто — проверка Host выключена: защищает Bearer-токен.
    mcp_allowed_hosts: tuple[str, ...] = ()
    mcp_failed_auth_per_minute: int = 30
    # RY007-ASSUMPTION: не больше 120 пакетов событий интерфейса Mini App (до 20 событий в каждом) в минуту на родителя.
    ui_events_per_minute: int = 120
    # Каталог со статикой Mini App. Пусто — `miniapp/` в корне репозитория.
    miniapp_dir: str = ""
    # Ожидаемые APK (S3-RELEASE, ADR-008): версия, https-адрес и SHA-256 файла. Только из окружения сервера, в git их нет.
    # Попадают в подписанную конфигурацию `GET /v1/device/vpn-config`; пусто или неполно — предложения нет.
    vpn_apk_version_code: str = ""
    vpn_apk_version_name: str = ""
    vpn_apk_url: str = ""
    vpn_apk_sha256: str = ""
    agent_apk_version_code: str = ""
    agent_apk_version_name: str = ""
    agent_apk_url: str = ""
    agent_apk_sha256: str = ""
    # ADR-013: красные флажки. Пакеты мессенджеров (через запятую; пусто - список по умолчанию из redflags.DEFAULT_PACKAGES) и
    # телефон доверия для экрана поддержки при суициде/самоповреждении. Номера по умолчанию нет (RY007-ASSUMPTION): задаётся окружением.
    red_flags_packages: str = ""
    helpline_label: str = ""
    helpline_phone: str = ""

    # Уведомление родителям «телефон молчит» (ADR-018, К4): через сколько часов тишины писать. 0 — выключено.
    # RY007-ASSUMPTION: 6 часов; меньше — ночью, когда телефон выключен или на зарядке без сети, родители получали бы шум каждую ночь.
    silence_notify_hours: int = 6
    # Утренний итог по мерам родителям (ADR-022): 1 — присылать (по умолчанию), 0 — выключено.
    measures_report: bool = True
    # Telegram ID администратора для флажков здоровья (ADR-018). Личные данные: только окружение, repr скрыт. Пусто — выключено.
    admin_telegram_id: int | None = field(default=None, repr=False)

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            env=os.getenv("RY007_ENV", "dev"),
            db_path=Path(os.getenv("RY007_DB_PATH", "data/ry007.sqlite3")),
            telegram_bot_token=(os.getenv("RY007_BOT_TOKEN") or os.getenv("TELEGRAM_BOT_TOKEN", "")).strip(),
            signing_key_file=os.getenv("RY007_SIGNING_KEY_FILE", "").strip(),
            signing_key_pem=os.getenv("RY007_SIGNING_KEY_PEM", ""),
            signing_key_id=os.getenv("RY007_SIGNING_KEY_ID", "").strip(),
            signing_key_next_file=os.getenv("RY007_SIGNING_KEY_NEXT_FILE", "").strip(),
            signing_key_next_id=os.getenv("RY007_SIGNING_KEY_NEXT_ID", "").strip(),
            server_urls=os.getenv("RY007_SERVER_URLS", "").strip(),
            frp_account_ids=os.getenv("RY007_FRP_ACCOUNT_IDS", "").strip(),
            google_oauth_client_id=os.getenv("RY007_GOOGLE_OAUTH_CLIENT_ID", "").strip(),
            google_oauth_client_secret=os.getenv("RY007_GOOGLE_OAUTH_CLIENT_SECRET", "").strip(),
            dev_endpoints=os.getenv("RY007_DEV_ENDPOINTS", "0").strip() in ("1", "true", "yes"),
            measure_max_days=_int("RY007_MEASURE_MAX_DAYS", 30),
            enroll_code_ttl_seconds=_int("RY007_ENROLL_CODE_TTL_SECONDS", 3600),
            init_data_max_age_seconds=_int("RY007_INIT_DATA_MAX_AGE_SECONDS", 86400),
            unknown_after_seconds=_int("RY007_UNKNOWN_AFTER_SECONDS", 1800),
            miniapp_url=os.getenv("RY007_MINIAPP_URL", "").strip(),
            public_url=os.getenv("RY007_PUBLIC_URL", "").strip(),
            agent_signature_checksum=os.getenv("RY007_AGENT_SIGNATURE_CHECKSUM", "").strip(),
            default_timezone=os.getenv("RY007_DEFAULT_TIMEZONE", "UTC").strip() or "UTC",
            bot_allowed_telegram_ids=tuple(int(x) for x in os.getenv("RY007_BOT_ALLOWED_TELEGRAM_IDS", "").replace(" ", "").split(",") if x),
            digest_window_seconds=_int("RY007_DIGEST_WINDOW_SECONDS", 1800),
            mcp_max_tokens_per_parent=_int("RY007_MCP_MAX_TOKENS_PER_PARENT", 5),
            ui_events_per_minute=_int("RY007_UI_EVENTS_PER_MINUTE", 120),
            miniapp_dir=os.getenv("RY007_MINIAPP_DIR", "").strip(),
            vpn_apk_version_code=os.getenv("RY007_VPN_APK_VERSION_CODE", "").strip(),
            vpn_apk_version_name=os.getenv("RY007_VPN_APK_VERSION_NAME", "").strip(),
            vpn_apk_url=os.getenv("RY007_VPN_APK_URL", "").strip(),
            vpn_apk_sha256=os.getenv("RY007_VPN_APK_SHA256", "").strip(),
            agent_apk_version_code=os.getenv("RY007_AGENT_APK_VERSION_CODE", "").strip(),
            agent_apk_version_name=os.getenv("RY007_AGENT_APK_VERSION_NAME", "").strip(),
            agent_apk_url=os.getenv("RY007_AGENT_APK_URL", "").strip(),
            agent_apk_sha256=os.getenv("RY007_AGENT_APK_SHA256", "").strip(),
            red_flags_packages=os.getenv("RY007_RED_FLAGS_PACKAGES", "").strip(),
            helpline_label=os.getenv("RY007_HELPLINE_LABEL", "").strip(),
            helpline_phone=os.getenv("RY007_HELPLINE_PHONE", "").strip(),
            silence_notify_hours=_int("RY007_SILENCE_NOTIFY_HOURS", 6),
            measures_report=_int("RY007_MEASURES_REPORT", 1) != 0,
            admin_telegram_id=int(os.getenv("RY007_ADMIN_TELEGRAM_ID", "").strip()) if os.getenv("RY007_ADMIN_TELEGRAM_ID", "").strip() else None,
            mcp_allowed_hosts=tuple(x for x in os.getenv("RY007_MCP_ALLOWED_HOSTS", "").replace(" ", "").split(",") if x),
        )
