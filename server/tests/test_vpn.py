"""Конфигурация VPN (ADR-008): подпись, содержимое, секреты, CLI. Все значения выдуманные (выдуманные частные адреса 10.x)."""
import io
import json
import re
from datetime import timedelta

import pytest

from ry007 import clock, signing, vpn, vpn_admin
from ry007.db import Database

PUB = "A" * 43     # не настоящий ключ: форма base64url
ENDPOINT = {"tag": "ep1", "address": "10.0.113.10", "port": 443, "sni": "example.com", "public_key": PUB,
            "short_id": "0123abcd", "fingerprint": "chrome"}


def admin(env, *argv, stdin: str | None = None, tty_out: bool = False) -> tuple[int, str]:
    db = Database(env.settings.db_path)
    out = io.StringIO()
    if tty_out:
        out.isatty = lambda: True  # type: ignore[method-assign]
    old = __import__("sys").stdin
    __import__("sys").stdin = io.StringIO(stdin or "")
    try:
        code = vpn_admin.run(list(argv), db, out)
    finally:
        __import__("sys").stdin = old
    return code, out.getvalue()


def fetch(env, token: str) -> tuple[dict, dict]:
    r = env.client.get("/v1/device/vpn-config", headers=env.device_headers(token))
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "no-store"
    body = r.json()
    assert signing.verify(env.signer.public_info()["public_key"], body["envelope"], body["signature"], prefix=vpn.CONFIG_PREFIX)
    return body, json.loads(signing.b64u_decode(body["envelope"]))


def test_without_setup_controls_only_unknown_tunnel(env, device):
    body, cfg = fetch(env, device["device_token"])
    assert cfg["tunnel"] is None                      # нет клиента и точек: «неизвестно», а не «всё хорошо»
    assert cfg["split"]["mode"] == "off"
    assert cfg["controls"] == {"block_sites": [], "slowdowns": []}
    assert cfg["device_id"] == device["device_id"] and cfg["content_version"] == body["content_version"]


def test_signature_not_valid_under_policy_prefix(env, device):
    body, _ = fetch(env, device["device_token"])
    assert not signing.verify(env.signer.public_info()["public_key"], body["envelope"], body["signature"])   # другой домен подписи


def test_requires_device_token(env):
    assert env.client.get("/v1/device/vpn-config").status_code == 401
    assert env.client.get("/v1/device/vpn-config", headers=env.device_headers("nope")).status_code == 401


def test_full_flow_tunnel_split_controls(env, device):
    dev = device["device_id"]
    assert admin(env, "endpoint-import", stdin=json.dumps([ENDPOINT]))[0] == 0
    assert admin(env, "routes-import", stdin=json.dumps({"mode": "list", "vpn_suffixes": ["Blocked.example"],
                                                         "vpn_cidrs": ["10.51.100.0/24"], "direct_suffixes": ["bank.example"],
                                                         "dns": ["10.0.2.53"]}))[0] == 0
    assert admin(env, "client-new", "--device", dev)[0] == 0
    h = env.parent_headers
    for spec in (dict(kind="block_site", target_kind="site", target="example.org", params={}),
                 dict(kind="app_slowdown", target_kind="app", target="org.example.chat",
                      params={"mode": "windows", "window_seconds": 30, "period_minutes": 5}),
                 dict(kind="app_slowdown", target_kind="app", target="org.example.video", params={"mode": "bandwidth", "kbps": 256}),
                 dict(kind="block_app", target_kind="app", target="org.example.game", params={})):
        assert env.client.post("/v1/parent/measures", json=env.new_measure(dev, **spec), headers=h()).status_code == 201
    body, cfg = fetch(env, device["device_token"])
    t = cfg["tunnel"]
    assert re.fullmatch(r"[0-9a-f-]{36}", t["client_id"]) and t["flow"] == "xtls-rprx-vision"
    assert t["endpoints"] == [{k: v for k, v in ENDPOINT.items()}]
    assert cfg["dns"] == ["10.0.2.53"]
    assert cfg["split"]["vpn_suffixes"] == ["blocked.example"] and cfg["split"]["routes_version"] == 1
    assert [s["suffix"] for s in cfg["controls"]["block_sites"]] == ["example.org"]
    modes = {s["package"]: s["mode"] for s in cfg["controls"]["slowdowns"]}
    assert modes == {"org.example.chat": "windows", "org.example.video": "bandwidth"}   # block_app в VPN не идёт
    # причины и принципы в конфигурации VPN не передаются
    raw = signing.b64u_decode(body["envelope"]).decode()
    assert "reason" not in raw and "Ночная" not in raw


def test_content_version_changes_only_with_content(env, device):
    dev = device["device_id"]
    _, a = fetch(env, device["device_token"])
    with clock.frozen(clock.now() + timedelta(seconds=30)):
        _, b = fetch(env, device["device_token"])
    assert a["content_version"] == b["content_version"]
    assert env.client.post("/v1/parent/measures", headers=env.parent_headers(), json=env.new_measure(
        dev, kind="block_site", target_kind="site", target="example.net", params={})).status_code == 201
    _, c = fetch(env, device["device_token"])
    assert c["content_version"] != a["content_version"]


def test_expired_measure_not_in_config(env, device):
    dev = device["device_id"]
    r = env.client.post("/v1/parent/measures", headers=env.parent_headers(), json=env.new_measure(
        dev, kind="block_site", target_kind="site", target="example.net", params={}))
    assert r.status_code == 201
    with clock.frozen(clock.now() + timedelta(days=2)):
        _, cfg = fetch(env, device["device_token"])
    assert cfg["controls"]["block_sites"] == []


def test_client_is_per_device_idempotent_with_prefix(env, device):
    dev = device["device_id"]
    code, out = admin(env, "client-new", "--device", dev)
    assert code == 0 and "создан" in out
    uuid1 = vpn.export_clients(env.ctx.db.connect())[0]
    assert uuid1[0].startswith("ry007-") and uuid1[0] == vpn.client_label(dev)
    assert "уже есть" in admin(env, "client-new", "--device", dev)[1]
    assert vpn.export_clients(env.ctx.db.connect())[0] == uuid1               # UUID не меняется
    assert admin(env, "client-revoke", "--device", dev)[0] == 0
    assert vpn.export_clients(env.ctx.db.connect()) == []
    admin(env, "client-new", "--device", dev)
    assert vpn.export_clients(env.ctx.db.connect())[0][1] != uuid1[1]         # после отзыва — новый UUID


def test_unknown_device_rejected(env):
    assert admin(env, "client-new", "--device", "no-such-device")[0] == 1


def test_secrets_never_printed_or_audited(env, device):
    dev = device["device_id"]
    _, out1 = admin(env, "endpoint-import", stdin=json.dumps([ENDPOINT]))
    _, out2 = admin(env, "client-new", "--device", dev)
    code, exported = admin(env, "export-clients")
    assert code == 0
    label, user = exported.split()
    for out in (out1, out2):
        assert user not in out and PUB not in out and "10.0.113.10" not in out
    with env.ctx.db.read() as con:
        audit_text = json.dumps([dict(r) for r in con.execute("SELECT action, details_json FROM audit_log WHERE action LIKE 'vpn.%'")])
    assert user not in audit_text and PUB not in audit_text and "10.0.113.10" not in audit_text
    assert "vpn.clients_exported" in audit_text


def test_export_refuses_terminal(env, device):
    admin(env, "client-new", "--device", device["device_id"])
    with pytest.raises(SystemExit):
        admin(env, "export-clients", tty_out=True)


@pytest.mark.parametrize("bad", [
    [], [{**ENDPOINT, "port": 0}], [{**ENDPOINT, "public_key": "short"}], [{**ENDPOINT, "tag": "BAD TAG"}],
    [{**ENDPOINT, "extra": 1}], [{**ENDPOINT, "fingerprint": "nope"}], [{**ENDPOINT, "address": "a b"}], [ENDPOINT, ENDPOINT]])
def test_endpoint_import_validation(env, bad):
    assert admin(env, "endpoint-import", stdin=json.dumps(bad))[0] == 1


@pytest.mark.parametrize("bad", [{"mode": "x"}, {"vpn_suffixes": ["com"]}, {"vpn_cidrs": ["nope"]}, {"unknown": 1},
                                 {"direct_suffixes": ["10.0.113.7"]}, {"dns": ["not-an-ip"]}])
def test_routes_import_validation(env, bad):
    assert admin(env, "routes-import", stdin=json.dumps(bad))[0] == 1


def test_routes_version_grows(env):
    admin(env, "routes-import", stdin=json.dumps({"vpn_suffixes": ["a.example"]}))
    code, out = admin(env, "routes-import", stdin=json.dumps({"vpn_suffixes": ["a.example", "b.example"]}))
    assert code == 0 and "2" in out


def test_health_records_vpn_config(env, device):
    fetch(env, device["device_token"])
    from ry007 import health
    with env.ctx.db.read() as con:
        s = health.summary(con)["features"]["vpn_config"]
    assert s["success"] == 1 and s["success_reasons"] == {"controls_only": 1}


def test_stdin_tty_refused(env, monkeypatch):
    monkeypatch.setattr("sys.stdin", type("T", (), {"isatty": lambda self: True, "read": lambda self: "[]"})())
    with pytest.raises(SystemExit):
        vpn_admin._stdin_json()


# ---- адаптер вывода client-params другого продукта (все значения выдуманные) ----

PIPI = {"v": 1, "endpoints": [{"id": "kz-1", "address": "10.0.113.10", "port": 443, "sni": "example.com", "public_key": PUB,
                               "short_id": "0123abcd", "fingerprint": "chrome", "transport": "vless-reality-vision"},
                              {"id": "kz-2", "address": "10.0.113.10", "port": 8444, "sni": "example.com", "public_key": PUB,
                               "short_id": "4567ef01", "fingerprint": "chrome", "transport": "vision"}]}


def test_endpoint_import_from_pipidaster(env, device):
    code, out = admin(env, "endpoint-import", "--from-pipidaster", stdin=json.dumps(PIPI))
    assert code == 0 and "точек входа: 2" in out
    admin(env, "client-new", "--device", device["device_id"])
    _, cfg = fetch(env, device["device_token"])
    assert [e["tag"] for e in cfg["tunnel"]["endpoints"]] == ["kz-1", "kz-2"]
    assert [e["port"] for e in cfg["tunnel"]["endpoints"]] == [443, 8444]
    # без флага формат другого продукта по-прежнему отвергается
    assert admin(env, "endpoint-import", stdin=json.dumps(PIPI))[0] == 1


def _p(**over):
    e = {**PIPI["endpoints"][0], **over}
    return {"v": 1, "endpoints": [e]}


@pytest.mark.parametrize("bad", [
    _p(transport="grpc"), _p(transport="ws"), {**PIPI, "v": 2}, {"endpoints": PIPI["endpoints"]}, {**PIPI, "extra": 1},
    _p(extra="x"), _p(id="BAD ID"), _p(port=0), PIPI["endpoints"], {"v": 1, "endpoints": []},
    {"v": 1, "endpoints": [{k: v for k, v in PIPI["endpoints"][0].items() if k != "id"}]}])
def test_endpoint_import_from_pipidaster_rejects(env, bad):
    assert admin(env, "endpoint-import", "--from-pipidaster", stdin=json.dumps(bad))[0] == 1


def test_endpoint_import_from_pipidaster_without_transport_ok(env):
    e = {k: v for k, v in PIPI["endpoints"][0].items() if k != "transport"}
    assert admin(env, "endpoint-import", "--from-pipidaster", stdin=json.dumps({"v": 1, "endpoints": [e]}))[0] == 0


def test_status_does_not_run_migrations(tmp_path):
    db = Database(tmp_path / "empty.db")
    out = io.StringIO()
    assert vpn_admin.run(["status"], db, out) == 1 and "неизвестно" in out.getvalue()
    with db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM sqlite_master WHERE type='table'").fetchone()[0] == 0


def test_status_counts_after_setup(env, device):
    admin(env, "endpoint-import", stdin=json.dumps([ENDPOINT]))
    admin(env, "client-new", "--device", device["device_id"])
    code, out = admin(env, "status")
    assert code == 0 and json.loads(out) == {"endpoints": 1, "clients": 1, "routes_version": 0}
