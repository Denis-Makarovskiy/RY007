"""Генератор тестовых векторов политики для JVM-тестов агента. Использует настоящий код сервера (политика, подпись).

Запуск (из корня репозитория, в venv сервера):  python agent/tools/gen_policy_vectors.py
Пишет agent/app/src/test/resources/policy_vectors.json. Ключ подписи тестовый и выводится из строки внизу: в файл
попадает только публичный ключ, приватного в репозитории нет. Меры и идентификаторы выдуманные."""
from __future__ import annotations

import dataclasses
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
from ry007 import clock, families, signing  # noqa: E402
from ry007.app import create_app  # noqa: E402
from ry007.config import Settings  # noqa: E402

NOW = "2026-12-09T10:00:00Z"
ACCESS_CODE = "482913"   # выдуманный код для тестов агента


def _pem(label: str) -> bytes:
    sk = Ed25519PrivateKey.from_private_bytes(hashlib.sha256(label.encode()).digest())
    return sk.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())


def main() -> None:
    pem = _pem("ry007 agent test vectors: signing key")
    next_pem = _pem("ry007 agent test vectors: successor key")
    next_id = "ry007-next-test"
    urls = "https://a.test.invalid,https://B.test.invalid:8443/,https://a.test.invalid"
    other = signing.signer_from_pem(_pem("ry007 agent test vectors: other key"), "other-key")
    with tempfile.TemporaryDirectory() as tmp, clock.frozen(NOW):
        settings = Settings(env="test", db_path=Path(tmp) / "v.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
                            signing_key_pem=pem.decode(), dev_endpoints=True, enroll_attempts_per_minute=1000)
        app = create_app(settings)
        with TestClient(app) as client:
            with app.state.ctx.db.transaction() as con:
                ids = families.create_family(con, name="Семья Тест", timezone="UTC", parent_telegram_user_id=PARENT_TG,
                                             parent_display_name="Мама", teen_display_name="Подросток")
            env = Env(client, settings, app.state.ctx.signer, ids)
            dev = env.enroll_device()
            exp = lambda **kw: clock.iso(clock.now() + timedelta(**kw))  # noqa: E731
            specs = [
                dict(kind="block_app", target_kind="app", target="com.example.game", expires_at=exp(hours=3), reason="Игра ночью"),
                dict(kind="pause_before_launch", target_kind="app", target="com.example.social", params={"wait_seconds": 15},
                     expires_at=exp(days=1), reason="Соцсеть вместо уроков"),
                dict(kind="warn", target_kind="app", target="com.example.video", expires_at=exp(hours=6), reason="Долгие видео"),
                dict(kind="block_device", target_kind="device", target="", expires_at=exp(hours=1), reason="Ночь, телефон спит"),
                dict(kind="block_site", target_kind="site", target="example.com", expires_at=exp(days=2), reason="Сайт"),
                dict(kind="app_slowdown", target_kind="app", target="com.example.chat",
                     params={"mode": "windows", "window_seconds": 30, "period_minutes": 5}, expires_at=exp(days=2), reason="Чат"),
            ]
            for spec in specs:
                r = client.post("/v1/parent/measures", json=env.new_measure(dev["device_id"], **spec), headers=env.parent_headers())
                assert r.status_code == 201, r.text
            auth = env.device_headers(dev["device_token"])
            valid = client.get("/v1/device/policy", headers=auth).json()
            client.post("/v1/parent/family/settings", json={"show_reasons_to_teen": False},
                        headers=env.parent_headers()).raise_for_status()
            no_reasons = client.get("/v1/device/policy", headers=auth).json()
            # ADR-009: политика с разделом доверия (адреса и ключ-преемник), подписана действующим ключом
            tmp_next = Path(tmp) / "next.pem"
            tmp_next.write_bytes(next_pem)
            trust_settings = dataclasses.replace(settings, server_urls=urls, signing_key_next_file=str(tmp_next),
                                                 signing_key_next_id=next_id)
            with TestClient(create_app(trust_settings)) as c2:
                with_trust = c2.get("/v1/device/policy", headers=auth).json()
            # ADR-010: политика с разделом device.frp_accounts (выдуманные числовые ID), подписана действующим ключом
            frp_settings = dataclasses.replace(settings, frp_account_ids="100000000000000002, 100000000000000001")
            with TestClient(create_app(frp_settings)) as c4:
                with_frp = c4.get("/v1/device/policy", headers=auth).json()
            # политика, подписанная самим преемником (после того как оператор поменял файлы местами), тот же телефон
            succ_settings = dataclasses.replace(settings, signing_key_pem=next_pem.decode(), signing_key_id=next_id)
            with TestClient(create_app(succ_settings)) as c3:
                by_successor = c3.get("/v1/device/policy", headers=auth).json()
            # ADR-012: политика с кодом доступа к приложению (выдуманный код 482913), без ID и с ID защиты от сброса; а также подписанная
            # политика с негодным разделом (число итераций ниже допустимого): агент должен его отвергнуть, а не «снять код»
            r = client.post("/v1/parent/family/access-code", json={"code": ACCESS_CODE}, headers=env.parent_headers())
            assert r.status_code == 200, r.text
            with_access = client.get("/v1/device/policy", headers=auth).json()
            with TestClient(create_app(frp_settings)) as c5:
                with_access_frp = c5.get("/v1/device/policy", headers=auth).json()
            bad = json.loads(signing.b64u_decode(with_access["envelope"]))
            bad["device"]["access_code"]["iter"] = 10
            bad_env = json.dumps(bad, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
            bad_access = {**with_access, "envelope": signing.b64u_encode(bad_env), "signature": env.signer.sign(bad_env)}
            # ADR-013: раздел device.red_flags с телефоном доверия и своим списком мессенджеров (выдуманные), затем выключенный семьёй
            rf_settings = dataclasses.replace(settings, helpline_phone="000-00-00", helpline_label="Тестовая линия доверия",
                                              red_flags_packages="org.example.chat,com.example.messenger")
            with TestClient(create_app(rf_settings)) as c6:
                with_red_flags = c6.get("/v1/device/policy", headers=auth).json()
            r = client.post("/v1/parent/family/red-flags", json={"enabled": False}, headers=env.parent_headers())
            assert r.status_code == 200, r.text
            red_flags_off = client.get("/v1/device/policy", headers=auth).json()
            # ADR-015: период геолокации: 60 минут, затем выключено (0)
            r = client.post("/v1/parent/family/location", json={"interval_min": 60}, headers=env.parent_headers())
            assert r.status_code == 200, r.text
            with_location = client.get("/v1/device/policy", headers=auth).json()
            r = client.post("/v1/parent/family/location", json={"interval_min": 0}, headers=env.parent_headers())
            assert r.status_code == 200, r.text
            location_off = client.get("/v1/device/policy", headers=auth).json()
            bad_loc = json.loads(signing.b64u_decode(with_location["envelope"]))
            bad_loc["device"]["location"]["interval_min"] = 3   # подписано валидно, но число вне 0 | 5..1440: агент оставляет прежнее
            bad_loc_env = json.dumps(bad_loc, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
            bad_location = {**with_location, "envelope": signing.b64u_encode(bad_loc_env), "signature": env.signer.sign(bad_loc_env)}
            # ADR-017: выключатели сбора данных: оба выключены; негодный раздел (не булевы значения), подписанный валидно: агент считает «выключено»
            r = client.post("/v1/parent/family/collect", json={"domains": False, "comms": False}, headers=env.parent_headers())
            assert r.status_code == 200, r.text
            collect_off = client.get("/v1/device/policy", headers=auth).json()
            bad_col = json.loads(signing.b64u_decode(collect_off["envelope"]))
            bad_col["device"]["collect"] = {"domains": "yes", "comms": 1}
            bad_col_env = json.dumps(bad_col, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
            bad_collect = {**collect_off, "envelope": signing.b64u_encode(bad_col_env), "signature": env.signer.sign(bad_col_env)}
            assert with_trust["key_id"] == valid["key_id"] and by_successor["key_id"] == next_id
            pub = env.signer.public_info()
            env_bytes = signing.b64u_decode(valid["envelope"])
            tampered = json.loads(env_bytes)
            tampered["measures"] = [m for m in tampered["measures"] if m["kind"] != "block_device"]   # злоумышленник убрал блок
            tampered_env = json.dumps(tampered, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()
            out = {
                "note": "Сгенерировано agent/tools/gen_policy_vectors.py настоящим кодом сервера. Данные выдуманные.",
                "public_key": pub["public_key"], "key_id": pub["key_id"], "server_time": valid["server_time"],
                "other_public_key": other.public_info()["public_key"],
                "access_code_plain": ACCESS_CODE,
                "successor_key_id": next_id,
                "successor_public_key": signing.signer_from_pem(next_pem, next_id).public_info()["public_key"],
                "cases": {
                    "valid": valid,
                    "with_trust": with_trust,
                    "with_frp": with_frp,
                    "with_access_code": with_access,
                    "with_access_code_and_frp": with_access_frp,
                    "bad_access_code_params": bad_access,
                    "with_red_flags": with_red_flags,
                    "red_flags_off": red_flags_off,
                    "with_location": with_location,
                    "location_off": location_off,
                    "bad_location_interval": bad_location,
                    "collect_off": collect_off,
                    "bad_collect_section": bad_collect,
                    "signed_by_successor": by_successor,
                    "no_reasons": no_reasons,
                    "tampered_envelope": {**valid, "envelope": signing.b64u_encode(tampered_env)},
                    "signature_without_prefix": {**valid, "signature": signing.b64u_encode(env.signer.sk.sign(env_bytes))},
                    "signed_by_other_key": {**valid, "signature": other.sign(env_bytes)},
                    "other_domain_prefix": {**valid, "signature": signing.b64u_encode(env.signer.sk.sign(b"ry007/command/v1\n" + env_bytes))},
                },
            }
    assert signing.verify(out["public_key"], valid["envelope"], valid["signature"])
    assert not signing.verify(out["public_key"], out["cases"]["tampered_envelope"]["envelope"], valid["signature"])
    target = ROOT / "agent" / "app" / "src" / "test" / "resources" / "policy_vectors.json"
    target.write_text(json.dumps(out, ensure_ascii=False, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    print("written", target)


if __name__ == "__main__":
    main()
