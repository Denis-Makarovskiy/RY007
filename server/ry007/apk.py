"""Ожидаемые APK приложения VPN и агента (S3-RELEASE, ADR-008): версия, https-адрес и SHA-256 файла из окружения сервера.

Сервер файлов не хранит и не раздаёт: адрес указывает на выложенный релиз (публичный репозиторий). Телефон сам скачивает файл,
сверяет SHA-256 и сертификат подписи (закреплён в сборке агента) и только потом ставит. Здесь только разбор и проверка формы:
неполное или неверное предложение не отдаётся (лучше «предложения нет», чем заведомо негодное), а `prodcheck` называет причину."""
from __future__ import annotations

import re
from typing import Any

from .config import Settings

_NAME = re.compile(r"^[A-Za-z0-9._+-]{1,32}$")
_SHA = re.compile(r"^[0-9a-f]{64}$")
_URL = re.compile(r"^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~%/+-]*)?$")
MAX_VERSION_CODE = 2_100_000_000


def parse(code: str, name: str, url: str, sha256: str) -> tuple[dict[str, Any] | None, str | None]:
    """(предложение, ошибка). Всё пусто — (None, None): предложения нет. Часть пуста или неверна — (None, причина)."""
    if not any((code, name, url, sha256)):
        return None, None
    if not (code and url and sha256):
        return None, "нужны версия (…_VERSION_CODE), адрес (…_URL) и SHA-256 (…_SHA256) вместе"
    if not code.isdigit() or not 1 <= int(code) <= MAX_VERSION_CODE:
        return None, "…_VERSION_CODE: целое число от 1"
    if not _URL.match(url) or len(url) > 300:
        return None, "…_URL: нужен адрес https:// без параметров и пробелов"
    if not _SHA.match(sha256.lower()):
        return None, "…_SHA256: 64 шестнадцатеричных знака"
    if name and not _NAME.match(name):
        return None, "…_VERSION_NAME: до 32 знаков [A-Za-z0-9._+-]"
    out: dict[str, Any] = {"version_code": int(code), "url": url, "sha256": sha256.lower()}
    if name:
        out["version_name"] = name
    return out, None


def vpn_offer(s: Settings) -> tuple[dict[str, Any] | None, str | None]:
    return parse(s.vpn_apk_version_code, s.vpn_apk_version_name, s.vpn_apk_url, s.vpn_apk_sha256)


def agent_offer(s: Settings) -> tuple[dict[str, Any] | None, str | None]:
    return parse(s.agent_apk_version_code, s.agent_apk_version_name, s.agent_apk_url, s.agent_apk_sha256)


def section(s: Settings) -> dict[str, Any] | None:
    """Раздел `apk` подписанной конфигурации: {"vpn": {...}, "agent": {...}} или None, если предложений нет."""
    out = {k: v for k, v in (("vpn", vpn_offer(s)[0]), ("agent", agent_offer(s)[0])) if v is not None}
    return out or None
