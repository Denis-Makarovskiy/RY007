"""Генератор тестовых векторов конфигурации VPN для JVM-тестов приложения VPN. Использует настоящий код сервера.

Запуск (из корня репозитория, в venv сервера):  python vpn/tools/gen_vpn_config_vectors.py
Пишет vpn/app/src/test/resources/vpn_config_vectors.json. Ключ подписи тестовый, выводится из строки внизу: в файл попадает
только публичный ключ. Адреса выдуманные (10.x), ключ Reality и UUID выдуманные (не настоящие)."""
from __future__ import annotations

import hashlib
import json
import secrets
import sys
import tempfile
from datetime import timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "server"), str(ROOT / "server" / "tests")]

from cryptography.hazmat.primitives import serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

from conftest import Env, PARENT_TG  # noqa: E402
from ry007 import clock, families, signing, vpn  # noqa: E402
from ry007.app import create_app  # noqa: E402
from ry007.config import Settings  # noqa: E402

NOW = "2026-12-09T10:00:00Z"
OWN_CLIENT_ID = "6f1c2a9e-3b7d-4e58-9a41-0c5d8e7b2f13"   # выдуманный uuid4: свой клиент на точке ep2
OUT = ROOT / "vpn" / "app" / "src" / "test" / "resources" / "vpn_config_vectors.json"


def _pem(label: str) -> bytes:
    sk = Ed25519PrivateKey.from_private_bytes(hashlib.sha256(label.encode()).digest())
    return sk.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())


def main() -> None:
    pem = _pem("ry007 vpn test vectors: signing key")
    other = signing.signer_from_pem(_pem("ry007 vpn test vectors: other key"), "other-key")
    with tempfile.TemporaryDirectory() as tmp, clock.frozen(NOW):
        settings = Settings(env="test", db_path=Path(tmp) / "v.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
                            signing_key_pem=pem.decode(), dev_endpoints=True, enroll_attempts_per_minute=1000)
        app = create_app(settings)
        with TestClient(app) as client:
            ctx = app.state.ctx
            with ctx.db.transaction() as con:
                ids = families.create_family(con, name="Семья Тест", timezone="UTC", parent_telegram_user_id=PARENT_TG,
                                             parent_display_name="Мама", teen_display_name="Подросток")
            env = Env(client, settings, ctx.signer, ids)
            dev = env.enroll_device()
            auth = env.device_headers(dev["device_token"])
            controls_only = client.get("/v1/device/vpn-config", headers=auth).json()

            with ctx.db.transaction() as con:
                vpn.import_endpoints(con, [{"tag": "ep1", "address": "10.0.113.10", "port": 443, "sni": "example.com",
                                            "public_key": "A" * 43, "short_id": "0123abcd", "fingerprint": "chrome"},
                                           {"tag": "ep2", "address": "10.0.113.11", "port": 443, "sni": "example.com",
                                            "public_key": "A" * 43, "short_id": "0123abcd", "fingerprint": "chrome"}])
                vpn.import_routes(con, {"mode": "list", "vpn_suffixes": ["blocked.example"], "vpn_cidrs": ["10.51.100.0/24"],
                                        "direct_suffixes": ["bank.example"], "dns": ["10.0.2.53"]})
                vpn.ensure_client(con, dev["device_id"])
            exp = lambda **kw: clock.iso(clock.now() + timedelta(**kw))  # noqa: E731
            for spec in (dict(kind="block_site", target_kind="site", target="example.org", expires_at=exp(days=2)),
                         dict(kind="app_slowdown", target_kind="app", target="org.example.chat",
                              params={"mode": "windows", "window_seconds": 30, "period_minutes": 5}, expires_at=exp(days=2)),
                         dict(kind="app_slowdown", target_kind="app", target="org.example.video",
                              params={"mode": "bandwidth", "kbps": 256}, expires_at=exp(days=2)),
                         dict(kind="app_slowdown", target_kind="app", target="org.example.news",
                              params={"mode": "latency", "delay_ms": 400}, expires_at=exp(days=2))):
                r = client.post("/v1/parent/measures", json=env.new_measure(dev["device_id"], **spec), headers=env.parent_headers())
                assert r.status_code == 201, r.text
            valid = client.get("/v1/device/vpn-config", headers=auth).json()
            with clock.frozen(clock.now() + timedelta(minutes=1)):
                newer = client.get("/v1/device/vpn-config", headers=auth).json()
            with ctx.db.transaction() as con:   # вторая точка входа с собственным UUID клиента (ADR-020); первая — общий
                vpn.set_endpoint_client(con, dev["device_id"], "ep2", OWN_CLIENT_ID)
            with clock.frozen(clock.now() + timedelta(minutes=2)):
                endpoint_client = client.get("/v1/device/vpn-config", headers=auth).json()
            # ADR-021: замедление всего интернета с суточным окном 20:00-08:00 (пояс семьи в генераторе UTC); остальные случаи
            # (valid и др.) эту меру не содержат и остаются прежней формы.
            with clock.frozen(clock.now() + timedelta(minutes=3)):
                r = client.post("/v1/parent/measures", headers=env.parent_headers(), json=env.new_measure(
                    dev["device_id"], kind="device_slowdown", target_kind="device", target="", expires_at=exp(days=5),
                    params={"mode": "bandwidth", "kbps": 256, "daily_window": {"start": "20:00", "end": "08:00"}}))
                assert r.status_code == 201, r.text
                device_slowdown = client.get("/v1/device/vpn-config", headers=auth).json()
            env_bytes = signing.b64u_decode(valid["envelope"])
            tampered = json.loads(env_bytes)
            tampered["controls"]["block_sites"] = []   # злоумышленник убрал блок сайта
            tampered_bytes = json.dumps(tampered, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
            pub = env.signer.public_info()
            out = {
                "note": "Сгенерировано vpn/tools/gen_vpn_config_vectors.py настоящим кодом сервера. Данные выдуманные.",
                "public_key": pub["public_key"], "key_id": pub["key_id"], "device_id": dev["device_id"],
                "server_time": valid["server_time"], "newer_server_time": newer["server_time"],
                "cases": {
                    "valid": valid,
                    "controls_only": controls_only,
                    "newer": newer,
                    "endpoint_client": endpoint_client,
                    "device_slowdown": device_slowdown,
                    "tampered_envelope": {**valid, "envelope": signing.b64u_encode(tampered_bytes)},
                    "signed_with_policy_prefix": {**valid, "signature": env.signer.sign(env_bytes, signing.POLICY_PREFIX)},
                    "signature_without_prefix": {**valid, "signature": env.signer.sign(env_bytes, b"")},
                    "signed_by_other_key": {**valid, "signature": other.sign(env_bytes, vpn.CONFIG_PREFIX)},
                    "wrong_key_id": {**valid, "key_id": "other-key"},
                },
            }
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    print("записано", OUT)


if __name__ == "__main__":
    main()
