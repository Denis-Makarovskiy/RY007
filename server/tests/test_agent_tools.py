"""Генератор JSON для QR установки агента (agent/tools/make_provisioning_json.py): формат и защита от небезопасных значений."""
import importlib.util
from pathlib import Path

import pytest

_PATH = Path(__file__).resolve().parents[2] / "agent" / "tools" / "make_provisioning_json.py"
_spec = importlib.util.spec_from_file_location("make_provisioning_json", _PATH)
tool = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(tool)

SUM = "A" * 43


def test_builds_qr_json_with_extras():
    out = tool.build("https://example.org/a.apk", SUM, "https://example.org", "AB" * 32, 60, False, None, None)
    assert out["android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"] == "org.ry007.agent/org.ry007.agent.dpc.AgentAdminReceiver"
    extras = out["android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"]
    assert extras["org.ry007.agent.SERVER_URL"] == "https://example.org"
    assert extras["org.ry007.agent.PUBLIC_KEY_SHA256"] == "ab" * 32
    assert extras["org.ry007.agent.LOCATION_INTERVAL_MINUTES"] == "60"
    assert "org.ry007.agent.DEV_ALLOW_DEBUGGING" not in extras   # боевой QR без флага разработки


@pytest.mark.parametrize("kw", [{"apk_url": "http://example.org/a.apk"}, {"server_url": "http://example.org"},
                                {"checksum": "short"}, {"key_sha256": "zz"}])
def test_rejects_unsafe_values(kw):
    args = dict(apk_url="https://example.org/a.apk", checksum=SUM, server_url="https://example.org", key_sha256=None,
                location_minutes=None, dev_allow_debugging=False, wifi_ssid=None, wifi_password=None)
    args.update(kw)
    with pytest.raises(SystemExit):
        tool.build(**args)


def _args(**kw):
    args = dict(apk_url="https://example.org/a.apk", checksum=SUM, server_url="https://example.org", key_sha256="cd" * 32,
                location_minutes=None, dev_allow_debugging=False, wifi_ssid=None, wifi_password=None)
    args.update(kw)
    return args


def test_key_fingerprint_is_mandatory_for_release_qr():
    with pytest.raises(SystemExit) as e:
        tool.build(**_args(key_sha256=None))
    assert "--key-sha256" in str(e.value)
    with pytest.raises(SystemExit):
        tool.build(**_args(key_sha256=""))


def test_debug_build_may_skip_fingerprint_explicitly():
    out = tool.build(**_args(key_sha256=None), allow_no_key=True)
    extras = out["android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"]
    assert "org.ry007.agent.PUBLIC_KEY_SHA256" not in extras


def test_cli_requires_key_unless_debug_flag(tmp_path, capsys, monkeypatch):
    base = ["x", "--apk-url", "https://example.org/a.apk", "--checksum", SUM, "--server-url", "https://example.org"]
    monkeypatch.setattr("sys.argv", base)
    with pytest.raises(SystemExit):
        tool.main()
    monkeypatch.setattr("sys.argv", base + ["--debug-build-no-key"])
    tool.main()
    assert "PUBLIC_KEY_SHA256" not in capsys.readouterr().out
    monkeypatch.setattr("sys.argv", base + ["--key-sha256", "ab" * 32])
    tool.main()
    assert "ab" * 32 in capsys.readouterr().out


# --- S3-RELEASE: проверка подписи агента в QR, release-info ------------------------------------------------------------
CERT_HEX = "3ee344ee855e578d2a46777a08655053a42752863dc03f3b33cafadf00dde9e1"     # выдуманный отпечаток (тестовое хранилище)
CERT_B64 = "PuNE7oVeV40qRnd6CGVQU6QnUoY9wD87M8r63wDd6eE"


def test_signature_checksum_replaces_package_checksum():
    out = tool.build(**_args(checksum=None), signature_checksum=CERT_B64)
    assert out["android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM"] == CERT_B64
    assert "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM" not in out
    out = tool.build(**_args())
    assert out["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"] == SUM
    assert "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM" not in out


def test_exactly_one_apk_check():
    with pytest.raises(SystemExit):
        tool.build(**_args(checksum=None))                                      # ни одной
    with pytest.raises(SystemExit):
        tool.build(**_args(), signature_checksum=CERT_B64)                       # обе
    with pytest.raises(SystemExit):
        tool.build(**_args(checksum=None), signature_checksum="short")


def test_hex_to_b64url():
    assert tool.hex_to_b64url(CERT_HEX) == CERT_B64
    assert tool.hex_to_b64url(CERT_HEX.upper()) == CERT_B64
    assert len(CERT_B64) == 43
    for bad in ("", "zz", "ab" * 31):
        with pytest.raises(SystemExit):
            tool.hex_to_b64url(bad)


def test_cli_with_release_info(tmp_path, capsys, monkeypatch):
    info = tmp_path / "release-info.txt"
    info.write_text(f"# комментарий\nversion_name=0.1.0\nagent_apk_url=https://example.org/dl/ry007-agent-0.1.0.apk\n"
                    f"agent_cert_sha256={CERT_HEX}\nvpn_cert_sha256={'ee' * 32}\n", encoding="utf-8")
    monkeypatch.setattr("sys.argv", ["x", "--release-info", str(info), "--server-url", "https://example.org", "--key-sha256", "ab" * 32])
    tool.main()
    import json
    out = json.loads(capsys.readouterr().out)
    assert out["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION"] == "https://example.org/dl/ry007-agent-0.1.0.apk"
    assert out["android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM"] == CERT_B64
    assert out["android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"]["org.ry007.agent.PUBLIC_KEY_SHA256"] == "ab" * 32


def test_cli_release_info_without_url_and_conflicting_flags(tmp_path, monkeypatch):
    info = tmp_path / "ri.txt"
    info.write_text(f"agent_cert_sha256={CERT_HEX}\n", encoding="utf-8")        # запуск не по тегу: ссылки нет
    base = ["x", "--server-url", "https://example.org", "--key-sha256", "ab" * 32]
    monkeypatch.setattr("sys.argv", base + ["--release-info", str(info)])
    with pytest.raises(SystemExit):
        tool.main()
    monkeypatch.setattr("sys.argv", base + ["--apk-url", "https://example.org/a.apk", "--cert-sha256", CERT_HEX, "--checksum", SUM])
    with pytest.raises(SystemExit):
        tool.main()


def test_release_script_b64url_matches_tool():
    import subprocess
    script = Path(__file__).resolve().parents[2] / "scripts" / "release_ci.sh"
    out = subprocess.run(["bash", str(script), "b64url", CERT_HEX], capture_output=True, text=True, check=True).stdout.strip()
    assert out == tool.hex_to_b64url(CERT_HEX)
