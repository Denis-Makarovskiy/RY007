"""Конфигурация VPN для устройства (ADR-008): подписанный конверт `ry007/vpn-config/v1\\n || envelope`.

В конверте: данные туннеля (точки входа и клиентский UUID этого устройства), раздельная маршрутизация и «меры VPN» —
блок сайтов, замедление приложений и (ADR-021) замедление всего интернета с готовыми отрезками времени, действующие сейчас. Причин мер, принципов и имён в нём нет: приложению VPN нужны
только исполняемые поля. У точки входа может быть свой UUID клиента `client_id` (ADR-020); нет — действует общий UUID туннеля. Секреты (UUID клиента, ключи точек входа) в git, логи и журнал аудита не попадают: они лежат в
БД, туда их кладёт только `ry007.vpn_admin` из потока stdin. Нет клиента или точек входа — `tunnel: null`: приложение
работает в режиме «только меры» (без туннеля), а не «всё хорошо»."""
from __future__ import annotations

import hashlib
import ipaddress
import json
import re
import sqlite3
import uuid
from typing import Any

from . import clock, slowdown
from .errors import ApiError

CONFIG_PREFIX = b"ry007/vpn-config/v1\n"
LABEL_PREFIX = "ry007-"
FINGERPRINTS = ("chrome", "firefox", "safari", "ios", "android", "edge", "random")
MAX_ROUTES = 5000
_LABEL = re.compile(r"^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
_HEX = re.compile(r"^[0-9a-f]{0,16}$")
_KEY = re.compile(r"^[A-Za-z0-9_-]{43}$")
_TAG = re.compile(r"^[a-z0-9-]{1,32}$")


def client_label(device_id: str) -> str:
    """Метка клиента на сервере VPN: префикс продукта и короткий хеш. Имён и семей в ней нет."""
    return LABEL_PREFIX + hashlib.sha256(device_id.encode()).hexdigest()[:12]


def _bad(detail: str) -> ApiError:
    return ApiError(400, "validation_error", detail)


def valid_suffix(value: str) -> str | None:
    d = value.strip().lower().rstrip(".")
    labels = d.split(".")
    if not d or len(d) > 253 or len(labels) < 2 or not all(_LABEL.match(x) for x in labels) or labels[-1].isdigit():
        return None
    return d


# ---- сборка конфигурации ----

def _controls(con: sqlite3.Connection, device_id: str) -> dict[str, list[dict[str, Any]]]:
    rows = con.execute("SELECT * FROM measure WHERE device_id=? AND status='active' AND expires_at>? AND kind IN "
                       "('block_site','app_slowdown','device_slowdown') ORDER BY created_at, id",
                       (device_id, clock.iso(clock.now()))).fetchall()
    sites: list[dict[str, Any]] = []
    slow: list[dict[str, Any]] = []
    device_slow: list[dict[str, Any]] = []
    for r in rows:
        if r["kind"] == "block_site":
            sites.append({"id": r["id"], "suffix": r["target"], "expires_at": r["expires_at"]})
        elif r["kind"] == "device_slowdown":
            # ADR-021: готовые отрезки в UTC по часам семьи; конфигурация стабильна между семейными полуночами
            p = json.loads(r["params_json"])
            pairs = slowdown.row_intervals(con, r)
            if pairs:
                device_slow.append({"id": r["id"], "kbps": p["kbps"], "expires_at": r["expires_at"],
                                    "intervals": slowdown.iso_pairs(pairs)})
        else:
            p = json.loads(r["params_json"])
            item: dict[str, Any] = {"id": r["id"], "package": r["target"], "mode": p["mode"], "expires_at": r["expires_at"]}
            for key in ("window_seconds", "period_minutes", "kbps", "delay_ms"):
                if key in p:
                    item[key] = p[key]
            slow.append(item)
    out: dict[str, list[dict[str, Any]]] = {"block_sites": sites, "slowdowns": slow}
    if device_slow:   # ключа нет, пока меры нет: прежние конфигурации остаются побайтно прежними (как client_id у точек, ADR-020)
        out["device_slowdowns"] = device_slow
    return out


def _tunnel(con: sqlite3.Connection, device_id: str) -> dict[str, Any] | None:
    client = con.execute("SELECT user_uuid FROM vpn_client WHERE device_id=? AND revoked_at IS NULL", (device_id,)).fetchone()
    eps = con.execute("SELECT * FROM vpn_endpoint WHERE active=1 ORDER BY position, tag").fetchall()
    if client is None or not eps:
        return None
    own = {r["endpoint_tag"]: r["user_uuid"] for r in
           con.execute("SELECT endpoint_tag, user_uuid FROM vpn_endpoint_client WHERE device_id=?", (device_id,))}
    out = []
    for e in eps:
        item = {"tag": e["tag"], "address": e["address"], "port": e["port"], "sni": e["sni"],
                "public_key": e["public_key"], "short_id": e["short_id"], "fingerprint": e["fingerprint"]}
        if e["tag"] in own:   # свой UUID точки (ADR-020); нет — ключа нет, старые конфигурации не меняются
            item["client_id"] = own[e["tag"]]
        out.append(item)
    return {"client_id": client["user_uuid"], "flow": "xtls-rprx-vision", "mtu": 1400, "endpoints": out}


def _split(con: sqlite3.Connection) -> dict[str, Any]:
    r = con.execute("SELECT * FROM vpn_routes WHERE id=1").fetchone()
    if r is None:
        return {"mode": "off", "routes_version": 0, "vpn_suffixes": [], "vpn_cidrs": [], "direct_suffixes": []}
    return {"mode": r["split_mode"], "routes_version": r["version"], "vpn_suffixes": json.loads(r["vpn_suffixes_json"]),
            "vpn_cidrs": json.loads(r["vpn_cidrs_json"]), "direct_suffixes": json.loads(r["direct_suffixes_json"])}


def _dns(con: sqlite3.Connection) -> list[str]:
    r = con.execute("SELECT dns_json FROM vpn_routes WHERE id=1").fetchone()
    return json.loads(r["dns_json"]) if r else []


def build_config(con: sqlite3.Connection, device_id: str, apk: dict[str, Any] | None = None) -> dict[str, Any]:
    """Содержимое envelope. `content_version` — хеш содержимого без времени: телефон видит, изменилось ли оно.
    `apk` (ожидаемые APK, см. `ry007.apk`) подписан вместе с конфигурацией, но в `content_version` не входит: смена версии
    APK не должна заставлять приложение VPN заново принимать ту же конфигурацию. Нет предложения — ключа `apk` нет."""
    body = {"v": 1, "device_id": device_id, "tunnel": _tunnel(con, device_id), "split": _split(con),
            "controls": _controls(con, device_id), "dns": _dns(con), "bypass_packages": []}
    digest = hashlib.sha256(json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()[:16]
    now = clock.iso(clock.now())
    out = {**body, "content_version": digest, "server_time": now}
    if apk:
        out["apk"] = apk
    return out


def envelope_bytes(cfg: dict[str, Any]) -> bytes:
    return json.dumps(cfg, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


# ---- администрирование (только через ry007.vpn_admin; секреты читаются из stdin) ----

PIPIDASTER_TRANSPORTS = ("vless-reality-vision", "tcp-reality", "vision", "xtls-rprx-vision")  # первое — то, что реально печатает client-params
_PIPIDASTER_FIELDS = {"id", "address", "port", "sni", "public_key", "short_id", "fingerprint", "transport"}


def adapt_pipidaster_endpoints(data: Any) -> list[dict[str, Any]]:
    """Вывод `client-params` другого продукта `{v:1, endpoints:[{id, ..., transport}]}` -> список для `import_endpoints`.
    id -> tag. `transport` отбрасывается, только если это поддерживаемый нами Reality/Vision поверх TCP; любое другое значение,
    неизвестное поле или иная версия — отказ (лучше не импортировать, чем получить точку, к которой клиент не подключится)."""
    if not isinstance(data, dict) or data.get("v") != 1 or set(data) - {"v", "endpoints"} or not isinstance(data.get("endpoints"), list):
        raise _bad("pipidaster: ожидается {v:1, endpoints:[...]}.")
    out: list[dict[str, Any]] = []
    for e in data["endpoints"]:
        if not isinstance(e, dict) or set(e) - _PIPIDASTER_FIELDS or "id" not in e:
            raise _bad("pipidaster: неизвестные или пропущенные поля точки входа.")
        if "transport" in e and e["transport"] not in PIPIDASTER_TRANSPORTS:
            raise _bad("pipidaster: transport не поддерживается (нужен VLESS Reality + Vision поверх TCP).")
        item = {k: v for k, v in e.items() if k not in ("id", "transport")}
        item["tag"] = e["id"]
        out.append(item)
    return out


def existing_endpoints(con: sqlite3.Connection) -> list[dict[str, Any]]:
    """Текущие точки входа в формате `import_endpoints` (по порядку позиций) — для `--prepend` и `endpoint-export`."""
    return [{"tag": e["tag"], "address": e["address"], "port": e["port"], "sni": e["sni"], "public_key": e["public_key"],
             "short_id": e["short_id"], "fingerprint": e["fingerprint"]}
            for e in con.execute("SELECT * FROM vpn_endpoint ORDER BY position, tag")]


def prepend_endpoints(con: sqlite3.Connection, items: list[dict[str, Any]]) -> int:
    """Новые точки — в начало, за ними прежние в прежнем порядке; совпавший тег заменяется новой точкой (на новой позиции).
    Проверка и предел 1–8 — как в `import_endpoints` (по итоговому списку)."""
    if not isinstance(items, list):
        raise _bad("endpoints: список из 1–8 точек.")
    new_tags = {e.get("tag") for e in items if isinstance(e, dict)}
    return import_endpoints(con, items + [e for e in existing_endpoints(con) if e["tag"] not in new_tags])


def import_endpoints(con: sqlite3.Connection, items: list[dict[str, Any]]) -> int:
    """Полностью заменяет список точек входа. Проверка формы; значения секретами не считаем (публичный ключ Reality
    публичный), но в журнал и вывод не пишем."""
    if not isinstance(items, list) or not 1 <= len(items) <= 8:
        raise _bad("endpoints: список из 1–8 точек.")
    seen: set[str] = set()
    rows = []
    for pos, e in enumerate(items):
        if not isinstance(e, dict) or set(e) - {"tag", "address", "port", "sni", "public_key", "short_id", "fingerprint"}:
            raise _bad("endpoints: неизвестные или пропущенные поля.")
        tag, addr, sni = str(e.get("tag", "")), str(e.get("address", "")).strip(), str(e.get("sni", "")).strip()
        port, pub, sid, fp = e.get("port"), str(e.get("public_key", "")), str(e.get("short_id", "")), e.get("fingerprint", "chrome")
        if not _TAG.match(tag) or tag in seen:
            raise _bad("endpoints.tag: [a-z0-9-], уникальный.")
        seen.add(tag)
        if not addr or len(addr) > 253 or any(c in addr for c in " /\\\"'<>"):
            raise _bad("endpoints.address.")
        if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
            raise _bad("endpoints.port.")
        if not sni or len(sni) > 253 or not _KEY.match(pub) or not _HEX.match(sid) or fp not in FINGERPRINTS:
            raise _bad("endpoints: sni, public_key (43 символа base64url), short_id (до 16 hex), fingerprint.")
        rows.append((str(uuid.uuid4()), tag, addr, port, sni, pub, sid, fp, pos))
    con.execute("DELETE FROM vpn_endpoint")
    now = clock.iso(clock.now())
    con.executemany("INSERT INTO vpn_endpoint(id, tag, address, port, sni, public_key, short_id, fingerprint, position, active, "
                    "created_at) VALUES(?,?,?,?,?,?,?,?,?,1,?)", [(*r, now) for r in rows])
    return len(rows)


def import_routes(con: sqlite3.Connection, data: dict[str, Any]) -> int:
    """Список раздельной маршрутизации: version растёт на 1 при каждом импорте."""
    if not isinstance(data, dict) or set(data) - {"mode", "vpn_suffixes", "vpn_cidrs", "direct_suffixes", "dns"}:
        raise _bad("routes: mode, vpn_suffixes, vpn_cidrs, direct_suffixes, dns.")
    dns = []
    for x in data.get("dns", []):
        try:
            dns.append(str(ipaddress.ip_address(str(x))))
        except ValueError:
            raise _bad("routes.dns: IP-адреса.") from None
    if len(dns) > 4:
        raise _bad("routes.dns: не больше 4 адресов.")
    mode = data.get("mode", "list")
    if mode not in ("off", "list"):
        raise _bad("routes.mode: off или list.")
    vs = [valid_suffix(str(x)) for x in data.get("vpn_suffixes", [])]
    ds = [valid_suffix(str(x)) for x in data.get("direct_suffixes", [])]
    if None in vs or None in ds:
        raise _bad("routes: суффиксы вида example.com.")
    cidrs = []
    for x in data.get("vpn_cidrs", []):
        try:
            cidrs.append(str(ipaddress.ip_network(str(x), strict=False)))
        except ValueError:
            raise _bad("routes.vpn_cidrs: CIDR.") from None
    if max(len(vs), len(ds), len(cidrs)) > MAX_ROUTES:
        raise _bad(f"routes: не больше {MAX_ROUTES} записей в списке.")
    row = con.execute("SELECT version FROM vpn_routes WHERE id=1").fetchone()
    version = (row["version"] if row else 0) + 1
    con.execute("INSERT OR REPLACE INTO vpn_routes(id, version, split_mode, vpn_suffixes_json, vpn_cidrs_json, "
                "direct_suffixes_json, dns_json, updated_at) VALUES(1,?,?,?,?,?,?,?)",
                (version, mode, json.dumps(sorted(set(vs))), json.dumps(sorted(set(cidrs))), json.dumps(sorted(set(ds))),
                 json.dumps(dns), clock.iso(clock.now())))
    return version


def _uuid(value: str) -> str:
    try:
        u = uuid.UUID(value.strip())
    except (ValueError, AttributeError):
        raise _bad("client_uuid: ожидается UUID.") from None
    if str(u) != value.strip().lower():
        raise _bad("client_uuid: ожидается UUID в каноническом виде (8-4-4-4-12).")
    return str(u)


def _active_client(con: sqlite3.Connection, device_id: str) -> None:
    dev = con.execute("SELECT status FROM device WHERE id=?", (device_id,)).fetchone()
    if dev is None or dev["status"] != "active":
        raise ApiError(404, "not_found", "Устройство не найдено или отозвано.")
    if con.execute("SELECT 1 FROM vpn_client WHERE device_id=? AND revoked_at IS NULL", (device_id,)).fetchone() is None:
        raise ApiError(404, "not_found", "У устройства нет действующего клиента VPN.")


def set_endpoint_client(con: sqlite3.Connection, device_id: str, tag: str, user_uuid: str) -> None:
    """Свой UUID устройства на точке `tag` (ADR-020). Повтор заменяет значение. UUID — секрет: не логируем."""
    if not _TAG.match(tag):
        raise _bad("endpoint: [a-z0-9-], до 32 символов.")
    value = _uuid(user_uuid)
    _active_client(con, device_id)
    con.execute("INSERT INTO vpn_endpoint_client(device_id, endpoint_tag, user_uuid, created_at) VALUES(?,?,?,?) "
                "ON CONFLICT(device_id, endpoint_tag) DO UPDATE SET user_uuid=excluded.user_uuid, created_at=excluded.created_at",
                (device_id, tag, value, clock.iso(clock.now())))


def unset_endpoint_client(con: sqlite3.Connection, device_id: str, tag: str) -> bool:
    return con.execute("DELETE FROM vpn_endpoint_client WHERE device_id=? AND endpoint_tag=?", (device_id, tag)).rowcount > 0


def ensure_client(con: sqlite3.Connection, device_id: str) -> tuple[str, bool]:
    """Клиент устройства: (label, создан_ли_сейчас). Повторный вызов идемпотентен (UUID не меняется)."""
    dev = con.execute("SELECT status FROM device WHERE id=?", (device_id,)).fetchone()
    if dev is None or dev["status"] != "active":
        raise ApiError(404, "not_found", "Устройство не найдено или отозвано.")
    row = con.execute("SELECT label, revoked_at FROM vpn_client WHERE device_id=?", (device_id,)).fetchone()
    if row is not None:
        if row["revoked_at"] is None:
            return row["label"], False
        con.execute("UPDATE vpn_client SET user_uuid=?, revoked_at=NULL, created_at=? WHERE device_id=?",
                    (str(uuid.uuid4()), clock.iso(clock.now()), device_id))
        con.execute("DELETE FROM vpn_endpoint_client WHERE device_id=?", (device_id,))   # старые значения чужих серверов не воскрешаем
        return row["label"], True
    label = client_label(device_id)
    con.execute("INSERT INTO vpn_client(device_id, user_uuid, label, created_at) VALUES(?,?,?,?)",
                (device_id, str(uuid.uuid4()), label, clock.iso(clock.now())))
    return label, True


def revoke_client(con: sqlite3.Connection, device_id: str) -> bool:
    con.execute("DELETE FROM vpn_endpoint_client WHERE device_id=?", (device_id,))
    return con.execute("UPDATE vpn_client SET revoked_at=? WHERE device_id=? AND revoked_at IS NULL",
                       (clock.iso(clock.now()), device_id)).rowcount > 0


def export_clients(con: sqlite3.Connection) -> list[tuple[str, str]]:
    """Пары (метка, UUID) действующих клиентов — для потока на сервер VPN. Вызывается только из CLI в канал без TTY."""
    return [(r["label"], r["user_uuid"]) for r in
            con.execute("SELECT label, user_uuid FROM vpn_client WHERE revoked_at IS NULL ORDER BY label")]
