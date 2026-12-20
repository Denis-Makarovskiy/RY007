"""Тестовые векторы для JVM-тестов приложения VPN (vpn/app/src/test/resources/vpn_config_vectors.json) сверяются
с настоящей проверкой подписи сервера: файл не должен разойтись с `signing.verify`."""
import json
from pathlib import Path

from ry007 import signing, vpn

VECTORS = Path(__file__).resolve().parents[2] / "vpn" / "app" / "src" / "test" / "resources" / "vpn_config_vectors.json"


def test_vpn_vectors_match_server_verification():
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    pub, cases = v["public_key"], v["cases"]
    for name in ("valid", "controls_only", "newer", "endpoint_client"):
        assert signing.verify(pub, cases[name]["envelope"], cases[name]["signature"], prefix=vpn.CONFIG_PREFIX), name
    for name in ("tampered_envelope", "signed_with_policy_prefix", "signature_without_prefix", "signed_by_other_key"):
        assert not signing.verify(pub, cases[name]["envelope"], cases[name]["signature"], prefix=vpn.CONFIG_PREFIX), name
    env = json.loads(signing.b64u_decode(cases["valid"]["envelope"]))
    assert env["device_id"] == v["device_id"] and env["server_time"] == v["server_time"]
    assert env["tunnel"] is not None and json.loads(signing.b64u_decode(cases["controls_only"]["envelope"]))["tunnel"] is None
