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


def test_trust_vectors_for_agent():
    """ADR-009: вектор с разделом доверия подписан действующим ключом, вектор «от преемника» — ключом-преемником."""
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    cases = v["cases"]
    wt, bs = cases["with_trust"], cases["signed_by_successor"]
    assert wt["key_id"] == v["key_id"] and signing.verify(v["public_key"], wt["envelope"], wt["signature"])
    trust = json.loads(signing.b64u_decode(wt["envelope"]))["trust"]
    assert trust["next_key"] == {"key_id": v["successor_key_id"], "public_key": v["successor_public_key"]}
    assert trust["server_urls"] == ["https://a.test.invalid", "https://b.test.invalid:8443"]
    assert bs["key_id"] == v["successor_key_id"]
    assert signing.verify(v["successor_public_key"], bs["envelope"], bs["signature"])
    assert not signing.verify(v["public_key"], bs["envelope"], bs["signature"])


def test_access_code_vectors_for_agent():
    """ADR-012: векторы с кодом доступа подписаны действующим ключом; хеш настоящего кода сервера сходится, негодный раздел подписан валидно."""
    from ry007 import access_code
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    cases = v["cases"]
    for name in ("with_access_code", "with_access_code_and_frp", "bad_access_code_params"):
        assert signing.verify(v["public_key"], cases[name]["envelope"], cases[name]["signature"]), name
    rec = json.loads(signing.b64u_decode(cases["with_access_code"]["envelope"]))["device"]["access_code"]
    assert access_code.verify_record(v["access_code_plain"], rec) and not access_code.verify_record("000000", rec)
    both = json.loads(signing.b64u_decode(cases["with_access_code_and_frp"]["envelope"]))["device"]
    assert set(both) == {"access_code", "collect", "frp_accounts", "location", "red_flags"}
    assert json.loads(signing.b64u_decode(cases["bad_access_code_params"]["envelope"]))["device"]["access_code"]["iter"] == 10
    assert set(json.loads(signing.b64u_decode(cases["valid"]["envelope"]))["device"]) == {"collect", "location", "red_flags"}   # ADR-013, ADR-015, ADR-017


def test_red_flags_vectors_for_agent():
    """ADR-013: векторы раздела device.red_flags подписаны; в «valid» он включён и без телефона доверия, в «red_flags_off» выключен."""
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    cases = v["cases"]
    for name in ("with_red_flags", "red_flags_off"):
        assert signing.verify(v["public_key"], cases[name]["envelope"], cases[name]["signature"]), name
    on = json.loads(signing.b64u_decode(cases["with_red_flags"]["envelope"]))["device"]["red_flags"]
    assert on["enabled"] is True and on["packages"] == ["org.example.chat", "com.example.messenger"]
    assert on["helpline"] == {"label": "Тестовая линия доверия", "phone": "000-00-00"}
    plain = json.loads(signing.b64u_decode(cases["valid"]["envelope"]))["device"]["red_flags"]
    assert plain["enabled"] is True and "helpline" not in plain and "com.whatsapp" in plain["packages"]
    assert json.loads(signing.b64u_decode(cases["red_flags_off"]["envelope"]))["device"]["red_flags"]["enabled"] is False


def test_collect_vectors_for_agent():
    """ADR-017: раздел device.collect: в «valid» оба включены, в «collect_off» оба выключены, негодный подписан валидно (агент считает «выключено»)."""
    v = json.loads(VECTORS.read_text(encoding="utf-8"))
    cases = v["cases"]
    for name in ("valid", "collect_off", "bad_collect_section"):
        assert signing.verify(v["public_key"], cases[name]["envelope"], cases[name]["signature"]), name
    dev = lambda n: json.loads(signing.b64u_decode(cases[n]["envelope"]))["device"]  # noqa: E731
    assert dev("valid")["collect"] == {"comms": True, "domains": True}
    assert dev("collect_off")["collect"] == {"comms": False, "domains": False}
    assert dev("bad_collect_section")["collect"] == {"comms": 1, "domains": "yes"}
