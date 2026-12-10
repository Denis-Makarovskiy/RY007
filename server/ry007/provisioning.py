"""QR установки агента (Android Enterprise, QR на заводской настройке) прямо из бота.

Данные только из настроек сервера: ссылка на APK агента (`RY007_AGENT_APK_URL`), проверка подписи агента
(`RY007_AGENT_SIGNATURE_CHECKSUM` из `release-info.txt`), адрес сервера (`RY007_PUBLIC_URL`, иначе из `RY007_MINIAPP_URL`)
и отпечаток ключа подписи политики (считается из ключа сервера). Секретов в QR нет. Чего-то не хватает — QR не выдаём
и называем причину (неизвестное не выдаём за готовое). Формат совпадает с `agent/tools/make_provisioning_json.py`."""
from __future__ import annotations

import hashlib
import io
import json
import re
from typing import Any

from .config import Settings

ADMIN = "org.ry007.agent/org.ry007.agent.dpc.AgentAdminReceiver"
EXTRA = "android.app.extra."
_B64_43 = re.compile(r"^[A-Za-z0-9_-]{43}$")
_HEX64 = re.compile(r"^[0-9a-f]{64}$")


def server_url(s: Settings) -> str:
    url = (s.public_url or "").strip().rstrip("/")
    if not url and s.miniapp_url:
        url = re.sub(r"/app/?$", "", s.miniapp_url.strip().rstrip("/"))
    return url


def key_sha256(public_raw: bytes | None) -> str | None:
    return hashlib.sha256(public_raw).hexdigest() if public_raw else None


def build(s: Settings, key_sha: str | None) -> tuple[dict[str, Any] | None, str | None]:
    """(json для QR, None) или (None, причина-код). Причины: no_apk_url, no_signature, no_server_url, no_key."""
    apk_url = (s.agent_apk_url or "").strip()
    sig = (s.agent_signature_checksum or "").strip()
    url = server_url(s)
    if not apk_url.startswith("https://"):
        return None, "no_apk_url"
    if not _B64_43.match(sig):
        return None, "no_signature"
    if not url.startswith("https://"):
        return None, "no_server_url"
    if not key_sha or not _HEX64.match(key_sha):
        return None, "no_key"
    return {
        EXTRA + "PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": ADMIN,
        EXTRA + "PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": apk_url,
        EXTRA + "PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": sig,
        EXTRA + "PROVISIONING_SKIP_ENCRYPTION": False,
        EXTRA + "PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": True,
        EXTRA + "PROVISIONING_ADMIN_EXTRAS_BUNDLE": {
            "org.ry007.agent.SERVER_URL": url,
            "org.ry007.agent.PUBLIC_KEY_SHA256": key_sha,
        },
    }, None


def qr_png(data: dict[str, Any]) -> bytes:
    import segno

    buf = io.BytesIO()
    segno.make(json.dumps(data, separators=(",", ":"), ensure_ascii=False), error="m").save(buf, kind="png", scale=8, border=4)
    return buf.getvalue()


def install_qr(s: Settings, public_raw: bytes | None) -> tuple[bytes | None, str | None]:
    """PNG с QR установки или (None, причина-код). Общая для бота и Mini App. Причины: из `build` и `qr_render_failed`."""
    data, reason = build(s, key_sha256(public_raw))
    if data is None:
        return None, reason
    try:
        return qr_png(data), None
    except Exception:  # noqa: BLE001 — без картинки не молчим, а говорим «не готов»
        return None, "qr_render_failed"
