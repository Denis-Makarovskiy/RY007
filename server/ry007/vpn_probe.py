"""Серверный монитор VPN: проба с сервера RY007 до точек входа VPN (ADR-008, раздел 16.12.2026).

Один проход за запуск (`python -m ry007.vpn_probe`; systemd-таймер раз в 2 минуты). На каждую точку: TCP-подключение,
затем TLS-рукопожатие с SNI маскировки Reality. Reality отдаёт чужих клиентов настоящему сайту, поэтому успешное
рукопожатие с этим SNI значит «путь до VPN-сервера работает целиком». Результат пишется в `feature_event`
(`vpn_server`, причина `<ep1>:<код>`), состояние (начало сбоя, оповещено) — в `vpn_probe_state`. Адреса точек нигде,
кроме настройки окружения, не хранятся и не логируются. Время — `clock` (серверное)."""
from __future__ import annotations

import errno
import json
import logging
import os
import socket
import ssl
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Callable

from . import clock, health
from .db import Database

log = logging.getLogger("ry007.vpn_probe")

TIMEOUT_SECONDS = 5.0                       # на подключение и отдельно на рукопожатие
TELEGRAM_TIMEOUT_SECONDS = 10.0
DOWN_ALERT_MINUTES = 10                     # RY007-ASSUMPTION: лежат все точки дольше 10 минут -> сообщение владельцу
PARTIAL_ALERT_MINUTES = 30                  # RY007-ASSUMPTION: одна точка лежит дольше 30 минут при живых остальных -> сообщение
RETENTION_DAYS = 30                         # события vpn_server старше удаляются в том же проходе (общей очистки feature_event нет)
ALL = "_all"
# Путь до сервера работает, если TLS-рукопожатие с SNI точки прошло. Сертификат сайта-маскировки не проверяем: клиенты Reality
# его тоже не проверяют, а имя сайта за входом может не совпадать с serverNames (так было на KZ 16.12). tls_verify остаётся
# в кодах для старых записей, настоящая проба его не выдаёт.
UP_CODES = ("ok", "tls_verify")
CODES = ("ok", "timeout", "refused", "unreachable", "reset", "tls", "tls_verify", "dns", "other")


@dataclass(frozen=True)
class Result:
    label: str
    code: str
    ms: int
    tcp_ok: bool

    @property
    def up(self) -> bool:
        return self.code in UP_CODES


@dataclass(frozen=True)
class Action:
    kind: str          # down | recovery | partial
    label: str         # '_all' или метка точки
    text: str


Connector = Callable[[str, int, str, float], tuple[str, int, bool]]   # (host, port, sni, timeout) -> (код, мс, tcp_ok)
Sender = Callable[[int, str], bool]                                     # (chat_id, text) -> доставлено


@dataclass(frozen=True)
class Config:
    targets: tuple[tuple[str, int, str], ...]   # (host, port, sni)

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "Config | None":
        """None — монитор не настроен (нет точек или SNI ни у одной точки). Неверный формат — ValueError.

        Точка: `host:port` или `host:port=sni` (у входов Reality бывают разные serverNames). Точка без своего SNI берёт
        общий `RY007_VPN_PROBE_SNI`; нет ни того, ни другого — ValueError."""
        e = os.environ if env is None else env
        raw = (e.get("RY007_VPN_PROBE_TARGETS") or "").strip()
        default_sni = (e.get("RY007_VPN_PROBE_SNI") or "").strip()
        if not raw:
            return None
        targets = []
        for part in raw.split(","):
            part = part.strip()
            if not part:
                continue
            addr, _, own_sni = part.partition("=")
            host, sep, port = addr.strip().rpartition(":")
            if not sep or not host or not port.isdigit() or not 0 < int(port) < 65536:
                raise ValueError("RY007_VPN_PROBE_TARGETS: ожидается host:port[=sni] через запятую")
            sni = own_sni.strip() or default_sni
            if not sni:
                if not default_sni and not any("=" in p for p in raw.split(",")):
                    return None   # SNI не задан совсем: монитор не настроен
                raise ValueError("RY007_VPN_PROBE_TARGETS: у точки нет SNI и не задан RY007_VPN_PROBE_SNI")
            targets.append((host, int(port), sni))
        return cls(tuple(targets)) if targets else None


def classify(exc: BaseException) -> str:
    """Исключение сети или TLS -> код исхода."""
    if isinstance(exc, ssl.SSLCertVerificationError):
        return "tls_verify"
    if isinstance(exc, socket.gaierror):
        return "dns"
    if isinstance(exc, (TimeoutError, socket.timeout)):
        return "timeout"
    if isinstance(exc, ConnectionRefusedError):
        return "refused"
    if isinstance(exc, (ConnectionResetError, BrokenPipeError, ConnectionAbortedError)):
        return "reset"
    if isinstance(exc, ssl.SSLError):
        return "tls"
    if isinstance(exc, OSError) and exc.errno in (errno.ENETUNREACH, errno.EHOSTUNREACH, errno.ENETDOWN, errno.EHOSTDOWN):
        return "unreachable"
    return "other"


def real_connector(host: str, port: int, sni: str, timeout: float) -> tuple[str, int, bool]:
    """Настоящая проба: TCP, затем TLS-рукопожатие с SNI точки. Сертификат не проверяем (см. UP_CODES)."""
    started = time.monotonic()
    tcp_ok = False
    try:
        with socket.create_connection((host, port), timeout=timeout) as raw:
            tcp_ok = True
            raw.settimeout(timeout)
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            with ctx.wrap_socket(raw, server_hostname=sni):
                pass
        return "ok", int((time.monotonic() - started) * 1000), True
    except Exception as exc:  # noqa: BLE001 — любой сбой пробы — исход, а не падение монитора
        return classify(exc), int((time.monotonic() - started) * 1000), tcp_ok


def probe_all(cfg: Config, connector: Connector = real_connector, timeout: float = TIMEOUT_SECONDS) -> list[Result]:
    out = []
    for i, (host, port, sni) in enumerate(cfg.targets, 1):
        code, ms, tcp_ok = connector(host, port, sni, timeout)
        out.append(Result(f"ep{i}", code if code in CODES else "other", ms, tcp_ok))
    return out


def _minutes(since: str, now: datetime) -> int:
    return max(0, int((now - clock.parse_iso(since)).total_seconds() // 60))


def _state(con, label: str):  # noqa: ANN001, ANN202
    return con.execute("SELECT * FROM vpn_probe_state WHERE label=?", (label,)).fetchone()


def _save(con, label: str, **fields) -> None:  # noqa: ANN001
    if _state(con, label) is None:
        con.execute("INSERT INTO vpn_probe_state(label) VALUES(?)", (label,))
    sets = ", ".join(f"{k}=?" for k in fields)
    con.execute(f"UPDATE vpn_probe_state SET {sets} WHERE label=?", (*fields.values(), label))   # noqa: S608 — имена полей наши


def record_and_evaluate(con, results: list[Result], now: datetime) -> list[Action]:  # noqa: ANN001
    """Одна транзакция: события в `feature_event`, обновление состояния, список сообщений, которые пора отправить.
    Флаги «оповещено» здесь не ставятся: их ставит `mark_delivered` после отправки (не дошло — повторим в следующем проходе)."""
    now_s = clock.iso(now)
    for r in results:
        health.record(con, "vpn_server", "success" if r.up and r.code == "ok" else "failure", reason=f"{r.label}:{r.code}")
    con.execute("DELETE FROM feature_event WHERE feature='vpn_server' AND created_at<?",
                (clock.iso(now - timedelta(days=RETENTION_DAYS)),))
    labels = {r.label for r in results}
    for row in con.execute("SELECT label FROM vpn_probe_state WHERE label<>?", (ALL,)).fetchall():
        if row["label"] not in labels:
            con.execute("DELETE FROM vpn_probe_state WHERE label=?", (row["label"],))   # точку убрали из настройки
    actions: list[Action] = []
    all_down = bool(results) and not any(r.up for r in results)

    for r in results:
        st = _state(con, r.label)
        if r.up:
            _save(con, r.label, first_fail_at=None, last_ok_at=now_s, last_code=None, alerted=0)
            continue
        first = st["first_fail_at"] if st is not None and st["first_fail_at"] else now_s
        _save(con, r.label, first_fail_at=first, last_code=r.code)
        alerted = bool(st["alerted"]) if st is not None else False
        mins = _minutes(first, now)
        if not all_down and not alerted and mins >= PARTIAL_ALERT_MINUTES:
            actions.append(Action("partial", r.label, f"VPN-сервер: точка входа {r.label} недоступна с сервера RY007 уже {mins} мин "
                                                      f"({r.code}), остальные отвечают."))

    st = _state(con, ALL)
    first = st["first_fail_at"] if st is not None else None
    alerted = bool(st["alerted"]) if st is not None else False
    if all_down:
        first = first or now_s
        _save(con, ALL, first_fail_at=first, last_run_at=now_s)
        mins = _minutes(first, now)
        if not alerted and mins >= DOWN_ALERT_MINUTES:
            why = ", ".join(f"{r.label} {r.code}" for r in results)
            actions.append(Action("down", ALL, f"VPN-сервер недоступен с сервера RY007 с {clock.parse_iso(first):%H:%M} UTC "
                                               f"({mins} мин): {why}. Телефон в это время работает без туннеля."))
    else:
        _save(con, ALL, last_ok_at=now_s, last_run_at=now_s, **({} if alerted else {"first_fail_at": None}))
        if alerted and first:
            actions.append(Action("recovery", ALL, f"VPN-сервер снова доступен, перерыв {_minutes(first, now)} мин."))
    return actions


def mark_delivered(con, actions: list[Action]) -> None:  # noqa: ANN001
    for a in actions:
        if a.kind == "down":
            _save(con, ALL, alerted=1)
        elif a.kind == "recovery":
            _save(con, ALL, alerted=0, first_fail_at=None)
        else:
            _save(con, a.label, alerted=1)


def telegram_sender(token: str) -> Sender:
    """Простой POST на sendMessage. Токен в адресе: адрес и тело ошибки в журнал не пишем, только класс ошибки."""
    def send(chat_id: int, text: str) -> bool:
        body = json.dumps({"chat_id": chat_id, "text": text}).encode()
        req = urllib.request.Request(f"https://api.telegram.org/bot{token}/sendMessage", data=body,
                                     headers={"Content-Type": "application/json"}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=TELEGRAM_TIMEOUT_SECONDS) as resp:   # noqa: S310 — https, адрес фиксирован
                return 200 <= resp.status < 300
        except urllib.error.HTTPError as exc:
            log.warning("telegram: HTTP %s", exc.code)
        except Exception as exc:  # noqa: BLE001
            log.warning("telegram: %s", type(exc).__name__)
        return False
    return send


def deliver(actions: list[Action], recipients: tuple[int, ...], sender: Sender) -> list[Action]:
    """Отправляет каждое сообщение каждому получателю; доставленным считается дошедшее хотя бы до одного.
    Без получателей слать некому: помечаем доставленным, чтобы не крутить одно и то же, но пишем предупреждение."""
    done = []
    for a in actions:
        if not recipients:
            log.warning("%s: получателей нет (RY007_BOT_ALLOWED_TELEGRAM_IDS пуст)", a.kind)
            done.append(a)
            continue
        ok = False
        for chat_id in recipients:
            try:
                ok = bool(sender(chat_id, a.text)) or ok
            except Exception as exc:  # noqa: BLE001
                log.warning("отправка: %s", type(exc).__name__)
        if ok:
            done.append(a)
    return done


def run_once(db: Database, cfg: Config, recipients: tuple[int, ...], sender: Sender,
             connector: Connector = real_connector) -> list[Result]:
    results = probe_all(cfg, connector)
    with db.transaction() as con:
        actions = record_and_evaluate(con, results, clock.now())
    delivered = deliver(actions, recipients, sender) if actions else []
    if delivered:
        with db.transaction() as con:
            mark_delivered(con, delivered)
    log.info("проба: %s", " ".join(f"{r.label}={r.code}/{r.ms}мс{'' if r.tcp_ok else '/tcp-нет'}" for r in results))
    return results


def main(argv: list[str] | None = None, *, connector: Connector = real_connector, sender: Sender | None = None) -> int:
    logging.basicConfig(level=logging.INFO, stream=sys.stderr, format="%(levelname)s %(name)s: %(message)s")
    try:
        cfg = Config.from_env()
    except ValueError as exc:
        log.error("%s", exc)
        return 2
    if cfg is None:
        log.info("не настроено (RY007_VPN_PROBE_TARGETS и RY007_VPN_PROBE_SNI)")
        return 0
    from .config import Settings
    from . import migrations
    settings = Settings.from_env()
    db = Database(settings.db_path)
    with db.read() as con:
        migrations.run(con)
    send = sender or telegram_sender(settings.telegram_bot_token)
    if sender is None and not settings.telegram_bot_token:
        log.warning("RY007_BOT_TOKEN пуст: сообщения отправляться не будут")
        send = lambda _c, _t: False   # noqa: E731
    run_once(db, cfg, settings.bot_allowed_telegram_ids, send, connector)
    return 0


if __name__ == "__main__":
    sys.exit(main())
