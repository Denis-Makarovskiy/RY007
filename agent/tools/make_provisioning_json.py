#!/usr/bin/env python3
"""Собирает JSON для QR установки агента как владельца устройства (Android Enterprise, QR на заводской настройке).

Боевой способ (S3-RELEASE): APK лежит в GitHub Release, QR проверяет не файл, а подпись агента. Данные берутся из
`release-info.txt`, который кладёт в релиз конвейер (docs/release.md):
  python agent/tools/make_provisioning_json.py --release-info release-info.txt --server-url https://HOST \
      --key-sha256 <64 hex отпечатка публичного ключа подписи сервера> > qr.json
Или по частям: --apk-url https://.../ry007-agent-X.apk --cert-sha256 <64 hex сертификата подписи агента> (или готовое
--signature-checksum). Подпись в QR удобна тем, что новая сборка с тем же ключом не требует нового QR.

Отпечаток ключа сервера обязателен: боевая сборка агента без него откажет в привязке. Для отладочной сборки: --debug-build-no-key.
Дальше любым генератором QR превратите qr.json в картинку; на новом телефоне на первом экране 6 раз коснитесь экрана.

Проверка скачанного файла в QR задаётся ровно одним из двух способов:
  PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM: SHA-256 сертификата подписи агента, url-safe base64 без заполнения (43 знака);
  PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM: SHA-256 самого файла в том же виде (--apk-file или --checksum; для отладочных сборок)."""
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


def hex_to_b64url(hex64: str) -> str:
    """SHA-256 в hex (64 знака) -> url-safe base64 без заполнения (43 знака), как требует Android для QR."""
    if not re.fullmatch(r"[0-9a-fA-F]{64}", hex64 or ""):
        raise SystemExit("отпечаток сертификата: 64 шестнадцатеричных знака (SHA-256)")
    return base64.urlsafe_b64encode(bytes.fromhex(hex64)).rstrip(b"=").decode()


def read_release_info(path: str) -> dict[str, str]:
    """`release-info.txt` из релиза: строки `ключ=значение`, комментарии `#`. Ничего не исполняется."""
    out: dict[str, str] = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, _, v = line.partition("=")
                out[k.strip()] = v.strip()
    return out


def build(apk_url: str, checksum: str | None, server_url: str, key_sha256: str | None, location_minutes: int | None,
          dev_allow_debugging: bool, wifi_ssid: str | None, wifi_password: str | None, allow_no_key: bool = False,
          signature_checksum: str | None = None) -> dict:
    if not apk_url.startswith("https://"):
        raise SystemExit("--apk-url должен быть https://")
    if not server_url.startswith("https://"):
        raise SystemExit("--server-url должен быть https://")
    if bool(checksum) == bool(signature_checksum):
        raise SystemExit("нужна ровно одна проверка APK: контрольная сумма файла (--apk-file/--checksum) "
                         "или подписи агента (--cert-sha256/--signature-checksum/--release-info)")
    for value in (checksum, signature_checksum):
        if value and not re.fullmatch(r"[A-Za-z0-9_-]{43}", value):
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
        EXTRA + "PROVISIONING_SKIP_ENCRYPTION": False,
        EXTRA + "PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": True,
        EXTRA + "PROVISIONING_ADMIN_EXTRAS_BUNDLE": extras,
    }
    out[EXTRA + ("PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM" if signature_checksum else "PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM")] = \
        signature_checksum or checksum
    if wifi_ssid:
        out[EXTRA + "PROVISIONING_WIFI_SSID"] = wifi_ssid
        if wifi_password:
            out[EXTRA + "PROVISIONING_WIFI_PASSWORD"] = wifi_password
            out[EXTRA + "PROVISIONING_WIFI_SECURITY_TYPE"] = "WPA"
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--release-info", help="release-info.txt из релиза: адрес APK и сертификат подписи агента берутся оттуда")
    ap.add_argument("--apk-url", help="https-адрес APK агента (нужен, если нет --release-info)")
    ap.add_argument("--cert-sha256", help="SHA-256 сертификата подписи агента, 64 hex (проверка подписи в QR)")
    ap.add_argument("--signature-checksum", help="то же, уже в url-safe base64 без заполнения (43 знака)")
    ap.add_argument("--apk-file", help="локальный APK: контрольная сумма файла считается сама (вместо проверки подписи)")
    ap.add_argument("--checksum", help="готовая контрольная сумма файла (base64url SHA-256)")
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
    info = read_release_info(a.release_info) if a.release_info else {}
    apk_url = a.apk_url or info.get("agent_apk_url")
    if not apk_url:
        raise SystemExit("нужен --apk-url или --release-info с agent_apk_url (релиз по тегу v*)")
    explicit = [x for x in (a.apk_file, a.checksum, a.cert_sha256, a.signature_checksum) if x]
    if len(explicit) > 1:
        raise SystemExit("укажите одну проверку APK: --apk-file, --checksum, --cert-sha256 или --signature-checksum")
    checksum = a.checksum or (b64url_sha256(a.apk_file) if a.apk_file else None)
    sig = a.signature_checksum or (hex_to_b64url(a.cert_sha256) if a.cert_sha256 else None)
    if not explicit and info.get("agent_cert_sha256"):
        sig = hex_to_b64url(info["agent_cert_sha256"])
    json.dump(build(apk_url, checksum, a.server_url, a.key_sha256, a.location_minutes or None, a.dev_allow_debugging,
                    a.wifi_ssid, a.wifi_password, a.debug_build_no_key, sig), sys.stdout, ensure_ascii=False, indent=2)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main()
