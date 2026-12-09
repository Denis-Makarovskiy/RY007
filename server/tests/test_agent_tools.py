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
