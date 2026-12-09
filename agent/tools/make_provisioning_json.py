#!/usr/bin/env python3
"""Собирает JSON для QR установки агента как владельца устройства (Android Enterprise, QR на заводской настройке).

Пример (все значения ваши, в репозитории их нет):
  python agent/tools/make_provisioning_json.py --apk-url https://HOST/ry007-agent.apk --apk-file ./app-release.apk \
      --server-url https://HOST --key-sha256 <64 hex отпечатка публичного ключа подписи> > qr.json
Отпечаток обязателен: боевая сборка агента без него откажет в привязке. Для отладочной сборки: --debug-build-no-key.
Дальше любым генератором QR превратите qr.json в картинку; на новом телефоне на первом экране 6 раз коснитесь экрана.

Контрольная сумма APK — SHA-256 файла в base64url без заполнения (PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM)."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import re
import sys

ADMIN = "org.ry007.agent/org.ry007.agent.dpc.AgentAdminReceiver"
EXTRA = "android.app.extra."


def b64url_sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return base64.urlsafe_b64encode(h.digest()).rstrip(b"=").decode()


def build(apk_url: str, checksum: str, server_url: str, key_sha256: str | None, location_minutes: int | None,
          dev_allow_debugging: bool, wifi_ssid: str | None, wifi_password: str | None, allow_no_key: bool = False) -> dict:
    if not apk_url.startswith("https://"):
        raise SystemExit("--apk-url должен быть https://")
    if not server_url.startswith("https://"):
        raise SystemExit("--server-url должен быть https://")
    if not re.fullmatch(r"[A-Za-z0-9_-]{43}", checksum):
        raise SystemExit("контрольная сумма: SHA-256 в base64url без заполнения (43 знака)")
    if key_sha256 and not re.fullmatch(r"[0-9a-fA-F]{64}", key_sha256):
        raise SystemExit("--key-sha256: 64 шестнадцатеричных знака")
    if not key_sha256 and not allow_no_key:
        # Боевая сборка агента без отпечатка в QR откажется привязываться (ADR-006); не выдаём заведомо негодный QR.
        raise SystemExit("--key-sha256 обязателен для боевого QR (отпечаток ключа подписи сервера). "
                         "Только для отладочной сборки: --debug-build-no-key")
    extras = {"org.ry007.agent.SERVER_URL": server_url}
    if key_sha256:
        extras["org.ry007.agent.PUBLIC_KEY_SHA256"] = key_sha256.lower()
    if location_minutes:
        extras["org.ry007.agent.LOCATION_INTERVAL_MINUTES"] = str(location_minutes)
    if dev_allow_debugging:
        extras["org.ry007.agent.DEV_ALLOW_DEBUGGING"] = "1"   # только для разработки; боевой QR без него
    out = {
        EXTRA + "PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": ADMIN,
        EXTRA + "PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": apk_url,
        EXTRA + "PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM": checksum,
        EXTRA + "PROVISIONING_SKIP_ENCRYPTION": False,
        EXTRA + "PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": True,
        EXTRA + "PROVISIONING_ADMIN_EXTRAS_BUNDLE": extras,
    }
    if wifi_ssid:
        out[EXTRA + "PROVISIONING_WIFI_SSID"] = wifi_ssid
        if wifi_password:
            out[EXTRA + "PROVISIONING_WIFI_PASSWORD"] = wifi_password
            out[EXTRA + "PROVISIONING_WIFI_SECURITY_TYPE"] = "WPA"
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--apk-url", required=True)
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--apk-file", help="локальный APK: контрольная сумма считается сама")
    g.add_argument("--checksum", help="готовая контрольная сумма (base64url SHA-256)")
    ap.add_argument("--server-url", required=True)
    ap.add_argument("--key-sha256", help="отпечаток публичного ключа подписи политики (SHA-256 от 32 байт ключа, hex); "
                    "обязателен, кроме --debug-build-no-key")
    ap.add_argument("--debug-build-no-key", action="store_true",
                    help="только для ОТЛАДОЧНОЙ сборки агента: разрешить QR без отпечатка (боевая сборка такой QR отвергнет)")
    ap.add_argument("--location-minutes", type=int, default=0)
    ap.add_argument("--dev-allow-debugging", action="store_true")
    ap.add_argument("--wifi-ssid")
    ap.add_argument("--wifi-password")
    a = ap.parse_args()
    checksum = a.checksum or b64url_sha256(a.apk_file)
    json.dump(build(a.apk_url, checksum, a.server_url, a.key_sha256, a.location_minutes or None, a.dev_allow_debugging,
                    a.wifi_ssid, a.wifi_password, a.debug_build_no_key), sys.stdout, ensure_ascii=False, indent=2)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main()
