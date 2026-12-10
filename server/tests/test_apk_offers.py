"""Ожидаемые APK в подписанной конфигурации VPN (S3-RELEASE). Все значения выдуманные."""
import dataclasses
import json

from ry007 import apk, signing, vpn
from ry007.config import Settings

SHA = "ab" * 32
VPN = dict(vpn_apk_version_code="7", vpn_apk_version_name="0.2.1", vpn_apk_url="https://example.invalid/dl/ry007-vpn.apk",
           vpn_apk_sha256=SHA.upper())
AGENT = dict(agent_apk_version_code="9", agent_apk_url="https://example.invalid/dl/ry007-agent.apk", agent_apk_sha256=SHA)


def set_offers(env, monkeypatch, **kw):
    ctx = env.client.app.state.ctx
    monkeypatch.setattr(ctx, "settings", dataclasses.replace(ctx.settings, **kw))


def fetch(env, token):
    r = env.client.get("/v1/device/vpn-config", headers=env.device_headers(token))
    assert r.status_code == 200, r.text
    body = r.json()
    assert signing.verify(env.signer.public_info()["public_key"], body["envelope"], body["signature"], prefix=vpn.CONFIG_PREFIX)
    return body, json.loads(signing.b64u_decode(body["envelope"]))


def test_no_settings_no_apk_key(env, device):
    _, cfg = fetch(env, device["device_token"])
    assert "apk" not in cfg                      # нет предложения: ключа нет, а не «пусто = всё хорошо»


def test_offers_signed_in_envelope_and_not_in_content_version(env, device, monkeypatch):
    before, _ = fetch(env, device["device_token"])
    set_offers(env, monkeypatch, **VPN, **AGENT)
    body, cfg = fetch(env, device["device_token"])
    assert cfg["apk"] == {"vpn": {"version_code": 7, "version_name": "0.2.1", "url": VPN["vpn_apk_url"], "sha256": SHA},
                          "agent": {"version_code": 9, "url": AGENT["agent_apk_url"], "sha256": SHA}}
    assert body["content_version"] == before["content_version"]     # смена APK не меняет версию конфигурации


def test_only_vpn_offer(env, device, monkeypatch):
    set_offers(env, monkeypatch, **VPN)
    _, cfg = fetch(env, device["device_token"])
    assert list(cfg["apk"]) == ["vpn"]


def test_incomplete_or_invalid_offer_is_dropped(env, device, monkeypatch):
    for bad in ({**VPN, "vpn_apk_sha256": "zz"}, {**VPN, "vpn_apk_url": "http://example.invalid/a.apk"},
                {**VPN, "vpn_apk_url": ""}, {**VPN, "vpn_apk_version_code": "0"}, {**VPN, "vpn_apk_version_code": "x"},
                {**VPN, "vpn_apk_version_name": "a b"}):
        set_offers(env, monkeypatch, **bad)
        _, cfg = fetch(env, device["device_token"])
        assert "apk" not in cfg, bad
        assert apk.vpn_offer(dataclasses.replace(Settings(), **bad))[1]


def test_settings_from_env(monkeypatch):
    monkeypatch.setenv("RY007_VPN_APK_VERSION_CODE", " 3 ")
    monkeypatch.setenv("RY007_VPN_APK_URL", "https://example.invalid/x.apk")
    monkeypatch.setenv("RY007_VPN_APK_SHA256", SHA)
    monkeypatch.setenv("RY007_AGENT_APK_VERSION_CODE", "4")
    s = Settings.from_env()
    assert apk.vpn_offer(s) == ({"version_code": 3, "url": "https://example.invalid/x.apk", "sha256": SHA}, None)
    assert apk.agent_offer(s)[0] is None and apk.agent_offer(s)[1]      # неполно: причина названа
    assert set(apk.section(s)) == {"vpn"}
