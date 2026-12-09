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
