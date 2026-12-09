"""Тестовые векторы для JVM-тестов агента (agent/app/src/test/resources/policy_vectors.json) сверяются с настоящей
проверкой подписи сервера: файл не должен разойтись с `signing.verify`."""
import json
from pathlib import Path

from ry007 import signing

VECTORS = Path(__file__).resolve().parents[2] / "agent" / "app" / "src" / "test" / "resources" / "policy_vectors.json"


def test_agent_policy_vectors_match_server_verification():
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    pub = v["public_key"]
    cases = v["cases"]
    ok = cases["valid"]
    assert signing.verify(pub, ok["envelope"], ok["signature"])
    assert signing.verify(pub, cases["no_reasons"]["envelope"], cases["no_reasons"]["signature"])
    for name in ("tampered_envelope", "signature_without_prefix", "signed_by_other_key", "other_domain_prefix"):
        assert not signing.verify(pub, cases[name]["envelope"], cases[name]["signature"]), name
    # без префикса домена подпись не годится даже для «правильных» байтов
    assert signing.verify(pub, ok["envelope"], cases["signature_without_prefix"]["signature"], prefix=b"") is True
    envelope = json.loads(signing.b64u_decode(ok["envelope"]))
    assert envelope["server_time"] == v["server_time"]
    assert {m["kind"] for m in envelope["measures"]} == {"block_app", "pause_before_launch", "warn", "block_device",
                                                         "block_site", "app_slowdown"}
