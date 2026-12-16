"""Серверный монитор VPN: классификация, состояния и сообщения, отсутствие адресов в данных. Сети нет: коннектор и отправитель поддельные."""
from __future__ import annotations

import errno
import logging
import socket
import ssl
from datetime import datetime, timedelta, timezone

import pytest

from ry007 import clock, health, migrations, vpn_probe
from ry007.db import Database

T0 = datetime(2026, 12, 16, 10, 0, tzinfo=timezone.utc)
HOST = "vpn.example.invalid"
CFG = vpn_probe.Config(((HOST, 443, "camouflage.example.invalid"), (HOST, 8444, "camouflage.example.invalid")))
CHAT = 111


class World:
    """Поддельная сеть: код исхода на каждый порт; отправитель собирает сообщения."""

    def __init__(self, tmp_path) -> None:
        self.db = Database(tmp_path / "p.sqlite3")
        with self.db.read() as con:
            migrations.run(con)
        self.codes = {443: "ok", 8444: "ok"}
        self.sent: list[tuple[int, str]] = []
        self.deliver = True

    def connector(self, host, port, sni, timeout):  # noqa: ANN001, ANN201
        code = self.codes[port]
        return code, 12, code not in ("timeout", "refused", "dns", "unreachable")

    def sender(self, chat_id, text):  # noqa: ANN001, ANN201
        if self.deliver:
            self.sent.append((chat_id, text))
        return self.deliver

    def at(self, minutes: int, recipients=(CHAT,)):  # noqa: ANN001, ANN201
        with clock.frozen(T0 + timedelta(minutes=minutes)):
            return vpn_probe.run_once(self.db, CFG, recipients, self.sender, self.connector)

    def down(self, *ports: int, code: str = "timeout") -> None:
        for p in (443, 8444):
            self.codes[p] = code if p in ports else "ok"


@pytest.fixture()
def w(tmp_path):
    return World(tmp_path)


@pytest.mark.parametrize("exc,code", [
    (ssl.SSLCertVerificationError(1, "bad"), "tls_verify"),
    (socket.gaierror(-2, "x"), "dns"),
    (socket.timeout(), "timeout"),
    (TimeoutError(), "timeout"),
    (ConnectionRefusedError(), "refused"),
    (ConnectionResetError(), "reset"),
    (ssl.SSLError("handshake"), "tls"),
    (OSError(errno.ENETUNREACH, "x"), "unreachable"),
    (OSError(errno.EHOSTUNREACH, "x"), "unreachable"),
    (OSError(errno.EIO, "x"), "other"),
    (ValueError("x"), "other"),
])
def test_classify(exc, code) -> None:
    assert vpn_probe.classify(exc) == code


def test_real_connector_refused_is_classified() -> None:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()   # порт закрыт: локальный отказ, внешней сети нет
    code, _ms, tcp_ok = vpn_probe.real_connector("127.0.0.1", port, "camouflage.example.invalid", 1.0)
    assert (code, tcp_ok) == ("refused", False)


def test_config_parsing() -> None:
    assert vpn_probe.Config.from_env({}) is None
    assert vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": f"{HOST}:443"}) is None   # нет SNI
    c = vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": f"{HOST}:443, {HOST}:8444", "RY007_VPN_PROBE_SNI": "a.example.invalid"})
    assert c.targets == ((HOST, 443, "a.example.invalid"), (HOST, 8444, "a.example.invalid"))
    with pytest.raises(ValueError):
        vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": "nohost", "RY007_VPN_PROBE_SNI": "a"})


def test_config_per_target_sni() -> None:
    """У входов Reality разные serverNames: у каждой точки свой SNI, общий — для точек без своего."""
    c = vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": f"{HOST}:443=a.example.invalid,{HOST}:8444=b.example.invalid"})
    assert c.targets == ((HOST, 443, "a.example.invalid"), (HOST, 8444, "b.example.invalid"))
    c = vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": f"{HOST}:443,{HOST}:8444=b.example.invalid",
                                   "RY007_VPN_PROBE_SNI": "a.example.invalid"})
    assert c.targets == ((HOST, 443, "a.example.invalid"), (HOST, 8444, "b.example.invalid"))
    with pytest.raises(ValueError):   # одна точка со своим SNI, у другой нет ни своего, ни общего
        vpn_probe.Config.from_env({"RY007_VPN_PROBE_TARGETS": f"{HOST}:443,{HOST}:8444=b.example.invalid"})


def test_probe_uses_each_target_sni() -> None:
    seen = []
    cfg = vpn_probe.Config(((HOST, 443, "a.example.invalid"), (HOST, 8444, "b.example.invalid")))
    vpn_probe.probe_all(cfg, lambda h, p, sni, t: (seen.append(sni), ("ok", 1, True))[1])
    assert seen == ["a.example.invalid", "b.example.invalid"]


def test_cert_mismatch_still_counts_as_path_up() -> None:
    """Клиенты Reality сертификат не проверяют; имя сайта за входом может не совпадать — путь при этом есть."""
    assert vpn_probe.Result("ep1", "tls_verify", 10, True).up


def test_not_configured_exits_quietly(monkeypatch, caplog) -> None:
    monkeypatch.delenv("RY007_VPN_PROBE_TARGETS", raising=False)
    monkeypatch.delenv("RY007_VPN_PROBE_SNI", raising=False)
    with caplog.at_level(logging.INFO):
        assert vpn_probe.main([]) == 0
    assert "не настроено" in caplog.text


def test_main_runs_with_fakes(monkeypatch, tmp_path) -> None:
    monkeypatch.setenv("RY007_VPN_PROBE_TARGETS", f"{HOST}:443")
    monkeypatch.setenv("RY007_VPN_PROBE_SNI", "camouflage.example.invalid")
    monkeypatch.setenv("RY007_DB_PATH", str(tmp_path / "m.sqlite3"))
    assert vpn_probe.main([], connector=lambda *a: ("ok", 5, True), sender=lambda c, t: True) == 0
    with Database(tmp_path / "m.sqlite3").read() as con:
        assert con.execute("SELECT reason FROM feature_event WHERE feature='vpn_server'").fetchone()[0] == "ep1:ok"


def test_all_ok_no_messages(w) -> None:
    for m in (0, 2, 4):
        w.at(m)
    assert w.sent == []
    with w.db.read() as con:
        assert con.execute("SELECT first_fail_at FROM vpn_probe_state WHERE label='_all'").fetchone()[0] is None


def test_down_under_10_min_no_alert_then_recovery_silent(w) -> None:
    w.down(443, 8444)
    w.at(0)
    w.at(8)
    assert w.sent == []
    w.down()
    w.at(9)
    assert w.sent == []   # оповещения не было, значит и «снова доступен» не нужно
    with w.db.read() as con:
        assert con.execute("SELECT first_fail_at FROM vpn_probe_state WHERE label='_all'").fetchone()[0] is None


def test_down_10_min_one_alert_no_repeat_then_recovery(w) -> None:
    w.down(443, 8444)
    w.at(0)
    w.at(10)
    assert len(w.sent) == 1
    chat, text = w.sent[0]
    assert chat == CHAT and "недоступен" in text and "с 10:00 UTC" in text and "(10 мин)" in text
    assert "ep1 timeout, ep2 timeout" in text and "без туннеля" in text
    w.at(12)
    w.at(40)
    assert len(w.sent) == 1   # без повторов
    w.down()
    w.at(45)
    assert len(w.sent) == 2 and "снова доступен" in w.sent[1][1] and "45 мин" in w.sent[1][1]
    w.at(47)
    assert len(w.sent) == 2
    w.down(443, 8444)         # новый сбой после восстановления оповещает заново
    w.at(50)
    w.at(60)
    assert len(w.sent) == 3


def test_failed_delivery_is_retried(w) -> None:
    w.down(443, 8444)
    w.deliver = False
    w.at(0)
    w.at(10)
    assert w.sent == []
    w.deliver = True
    w.at(12)
    assert len(w.sent) == 1 and "(12 мин)" in w.sent[0][1]
    w.at(14)
    assert len(w.sent) == 1


def test_every_recipient_gets_message(w) -> None:
    w.down(443, 8444)
    w.at(0)
    w.at(10, recipients=(1, 2))
    assert sorted(c for c, _ in w.sent) == [1, 2]


def test_partial_failure_30_min(w) -> None:
    w.down(8444)
    w.at(0)
    w.at(29)
    assert w.sent == []
    w.at(30)
    assert len(w.sent) == 1 and "ep2" in w.sent[0][1] and "30 мин" in w.sent[0][1]
    w.at(60)
    assert len(w.sent) == 1   # одно сообщение
    w.down()
    w.at(62)
    assert len(w.sent) == 1   # восстановление частичного сбоя молча
    w.down(8444)
    w.at(64)
    w.at(95)
    assert len(w.sent) == 2   # новый сбой — новое сообщение


def test_no_host_in_db_or_logs(w, caplog) -> None:
    w.down(443, 8444)
    with caplog.at_level(logging.DEBUG):
        w.at(0)
        w.at(10)
    with w.db.read() as con:
        dump = repr([tuple(r) for r in con.execute("SELECT reason FROM feature_event")]) + \
               repr([tuple(r) for r in con.execute("SELECT * FROM vpn_probe_state")])
    assert HOST not in dump and "example.invalid" not in dump and "443" not in dump and "8444" not in dump
    assert HOST not in caplog.text and "camouflage" not in caplog.text
    assert "ep1:timeout" in dump


def test_retention_30_days(w) -> None:
    w.at(0)
    with w.db.transaction() as con:
        con.execute("UPDATE feature_event SET created_at=?", (clock.iso(T0 - timedelta(days=1)),))
    with clock.frozen(T0 + timedelta(days=31)):
        vpn_probe.run_once(w.db, CFG, (CHAT,), w.sender, w.connector)
    with w.db.read() as con:
        assert con.execute("SELECT COUNT(*) FROM feature_event WHERE created_at<?", (clock.iso(T0),)).fetchone()[0] == 0


def test_removed_endpoint_state_dropped(w) -> None:
    w.down(8444)
    w.at(0)
    one = vpn_probe.Config(((HOST, 443, "camouflage.example.invalid"),))
    with clock.frozen(T0 + timedelta(minutes=2)):
        vpn_probe.run_once(w.db, one, (CHAT,), w.sender, w.connector)
    with w.db.read() as con:
        assert {r[0] for r in con.execute("SELECT label FROM vpn_probe_state")} == {"_all", "ep1"}


def test_health_summary_and_flags(w) -> None:
    with w.db.read() as con, clock.frozen(T0):
        assert health.vpn_server_summary(con)["known"] is False
        assert "vpn_server_down_long" not in health.flags(con)
    w.down(443, 8444)
    w.at(0)
    w.at(2)
    with w.db.read() as con, clock.frozen(T0 + timedelta(minutes=2)):
        s = health.summary(con)["vpn_server"]
        assert s["known"] and s["failing_endpoints"] == ["ep1:timeout", "ep2:timeout"] and s["failures_24h"] == 4
        assert "vpn_server_down_long" not in health.flags(con)
    w.at(10)
    with w.db.read() as con, clock.frozen(T0 + timedelta(minutes=10)):
        assert "vpn_server_down_long" in health.flags(con)
    with w.db.read() as con, clock.frozen(T0 + timedelta(minutes=40)):   # монитор замолчал: «неизвестно»
        assert health.vpn_server_summary(con)["known"] is False
        assert "vpn_probe_stale" in health.flags(con)
    w.down()
    w.at(50)
    with w.db.read() as con, clock.frozen(T0 + timedelta(minutes=50)):
        s = health.vpn_server_summary(con)
        assert s["last_ok_at"] == clock.iso(T0 + timedelta(minutes=50)) and s["down_since"] is None
