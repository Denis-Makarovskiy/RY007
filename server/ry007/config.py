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
    dev_endpoints: bool = False
    # RY007-ASSUMPTION: максимальный срок меры по умолчанию 30 дней (ТЗ: «максимум настраиваемый»).
    measure_max_days: int = 30
    # RY007-ASSUMPTION: код привязки живёт 15 минут.
    enroll_code_ttl_seconds: int = 900
    # RY007-ASSUMPTION: initData принимается на каждом запросе (без сессий), не старше 24 часов.
    init_data_max_age_seconds: int = 86400
    # RY007-ASSUMPTION: данные старше 30 минут считаются устаревшими, состояние — «unknown».
    unknown_after_seconds: int = 1800
    max_body_bytes: int = 1_000_000
    enroll_attempts_per_minute: int = 10

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            env=os.getenv("RY007_ENV", "dev"),
            db_path=Path(os.getenv("RY007_DB_PATH", "data/ry007.sqlite3")),
            telegram_bot_token=os.getenv("TELEGRAM_BOT_TOKEN", "").strip(),
            signing_key_file=os.getenv("RY007_SIGNING_KEY_FILE", "").strip(),
            signing_key_pem=os.getenv("RY007_SIGNING_KEY_PEM", ""),
            signing_key_id=os.getenv("RY007_SIGNING_KEY_ID", "").strip(),
            dev_endpoints=os.getenv("RY007_DEV_ENDPOINTS", "0").strip() in ("1", "true", "yes"),
            measure_max_days=_int("RY007_MEASURE_MAX_DAYS", 30),
            enroll_code_ttl_seconds=_int("RY007_ENROLL_CODE_TTL_SECONDS", 900),
            init_data_max_age_seconds=_int("RY007_INIT_DATA_MAX_AGE_SECONDS", 86400),
            unknown_after_seconds=_int("RY007_UNKNOWN_AFTER_SECONDS", 1800),
        )
