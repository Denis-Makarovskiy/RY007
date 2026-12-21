"""Администрирование VPN: `python -m ry007.vpn_admin <команда>`. Секреты читаются только из stdin и пишутся только в stdout,
который не терминал (поток по SSH, ADR-008): ни аргументов с секретами, ни вывода на экран. Каждая команда пишется в аудит
(без секретов).

  endpoint-import   JSON-список точек входа из stdin (замена списка целиком); --from-pipidaster принимает вывод
                    `client-params` другого продукта {v:1, endpoints:[{id,...}]} (id -> tag; чужой transport — отказ);
                    --prepend: новые точки встают в начало, прежние идут за ними в своём порядке, совпавший тег
                    заменяется новой точкой (предел 1–8 по итоговому списку)
  endpoint-export   текущий список точек в формате endpoint-import (с tag) в stdout; на терминал не выводится
                    (копия перед изменениями и откат: `endpoint-export > f`, потом `endpoint-import < f`)
  routes-import     JSON списка раздельной маршрутизации из stdin
  client-new        --device ID: завести клиента (идемпотентно); вывода нет
  client-revoke     --device ID
  client-endpoint-set    --device ID --endpoint TAG: свой UUID клиента на точке (ADR-020); одна строка с UUID из stdin,
                    не терминал; UUID нигде не печатается и в аудит не пишется (только device_id и tag)
  client-endpoint-unset  --device ID --endpoint TAG
  export-clients    строки «метка UUID» в stdout (в канал `ssh ... apply-clients`); на терминал не выводится
  status            счётчики (в т.ч. endpoint_clients: null, если таблицы ещё нет), без секретов; миграции НЕ запускает (нет схемы — «неизвестно»)"""
from __future__ import annotations

import argparse
import json
import sqlite3
import sys

from . import audit, migrations, vpn
from .config import Settings
from .db import Database
from .errors import ApiError


def _stdin_json() -> object:
    if sys.stdin.isatty():
        raise SystemExit("секреты читаются только из потока (stdin не терминал)")
    return json.loads(sys.stdin.read())


def _stdin_line() -> str:
    """Ровно одна строка (секрет). Терминал не принимаем; содержимое в сообщения об ошибках не попадает."""
    if sys.stdin.isatty():
        raise SystemExit("секреты читаются только из потока (stdin не терминал)")
    lines = [x for x in sys.stdin.read().splitlines() if x.strip()]
    if len(lines) != 1:
        raise ApiError(400, "validation_error", "stdin: ожидается ровно одна строка.")
    return lines[0].strip()


def _audit(con, action: str, details: dict) -> None:  # noqa: ANN001
    audit.write(con, family_id=None, actor_type="system", actor_id="vpn_admin", action=action, object_type="vpn",
                reason="административная команда VPN", details=details)


def _count_or_none(con, sql: str):  # noqa: ANN001, ANN202
    try:
        return con.execute(sql).fetchone()[0]
    except sqlite3.OperationalError:   # миграция 0017 ещё не применена: «неизвестно», а не 0
        return None


def _status(db: Database, out) -> int:  # noqa: ANN001
    try:
        with db.read() as con:
            q = lambda sql: con.execute(sql).fetchone()[0]  # noqa: E731
            print(json.dumps({"endpoints": q("SELECT COUNT(*) FROM vpn_endpoint WHERE active=1"),
                              "clients": q("SELECT COUNT(*) FROM vpn_client WHERE revoked_at IS NULL"),
                              "routes_version": q("SELECT COALESCE(MAX(version),0) FROM vpn_routes"),
                              "endpoint_clients": _count_or_none(con, "SELECT COUNT(*) FROM vpn_endpoint_client")}), file=out)
    except sqlite3.OperationalError:
        print("неизвестно: схема базы не создана (миграции status не запускает)", file=out)
        return 1
    return 0


def run(argv: list[str], db: Database, out=None) -> int:  # noqa: ANN001
    out = out or sys.stdout
    p = argparse.ArgumentParser(prog="ry007.vpn_admin")
    sub = p.add_subparsers(dest="cmd", required=True)
    imp = sub.add_parser("endpoint-import")
    imp.add_argument("--from-pipidaster", action="store_true")
    imp.add_argument("--prepend", action="store_true")
    sub.add_parser("endpoint-export")
    for name in ("client-endpoint-set", "client-endpoint-unset"):
        sp = sub.add_parser(name)
        sp.add_argument("--device", required=True)
        sp.add_argument("--endpoint", required=True)
    sub.add_parser("routes-import")
    for name in ("client-new", "client-revoke"):
        sub.add_parser(name).add_argument("--device", required=True)
    sub.add_parser("export-clients")
    sub.add_parser("status")
    args = p.parse_args(argv)
    if args.cmd != "status":   # status только читает: не создаёт и не меняет схему
        with db.read() as con:
            migrations.run(con)
    try:
        if args.cmd == "status":
            return _status(db, out)
        if args.cmd == "export-clients":
            if out.isatty():
                raise SystemExit("export-clients пишет секреты: вывод только в канал (ssh ... apply-clients), не на терминал")
            with db.transaction() as con:
                pairs = vpn.export_clients(con)
                _audit(con, "vpn.clients_exported", {"count": len(pairs)})
            for label, user in pairs:
                out.write(f"{label} {user}\n")
            return 0
        if args.cmd == "endpoint-export":
            if out.isatty():
                raise SystemExit("endpoint-export пишет адреса и ключи: вывод только в файл или канал, не на терминал")
            with db.transaction() as con:
                items = vpn.existing_endpoints(con)
                _audit(con, "vpn.endpoints_exported", {"count": len(items)})
            out.write(json.dumps(items, ensure_ascii=False, indent=1) + "\n")
            return 0
        with db.transaction() as con:
            if args.cmd == "endpoint-import":
                data = _stdin_json()
                if args.from_pipidaster:
                    data = vpn.adapt_pipidaster_endpoints(data)
                n = (vpn.prepend_endpoints if args.prepend else vpn.import_endpoints)(con, data)  # type: ignore[arg-type]
                _audit(con, "vpn.endpoints_imported", {"count": n, "prepend": args.prepend})
                print(f"точек входа: {n}", file=out)
            elif args.cmd == "routes-import":
                v = vpn.import_routes(con, _stdin_json())  # type: ignore[arg-type]
                _audit(con, "vpn.routes_imported", {"version": v})
                print(f"версия списка: {v}", file=out)
            elif args.cmd == "client-new":
                label, created = vpn.ensure_client(con, args.device)
                _audit(con, "vpn.client_created" if created else "vpn.client_exists", {"device_id": args.device, "label": label})
                print(f"клиент {label}: {'создан' if created else 'уже есть'}", file=out)
            elif args.cmd == "client-endpoint-set":
                vpn.set_endpoint_client(con, args.device, args.endpoint, _stdin_line())
                _audit(con, "vpn.endpoint_client_set", {"device_id": args.device, "tag": args.endpoint})
                print(f"клиент для {args.endpoint}: задан", file=out)
            elif args.cmd == "client-endpoint-unset":
                done = vpn.unset_endpoint_client(con, args.device, args.endpoint)
                _audit(con, "vpn.endpoint_client_unset", {"device_id": args.device, "tag": args.endpoint, "changed": done})
                print(f"клиент для {args.endpoint}: {'снят' if done else 'не был задан'}", file=out)
            elif args.cmd == "client-revoke":
                done = vpn.revoke_client(con, args.device)
                _audit(con, "vpn.client_revoked", {"device_id": args.device, "changed": done})
                print("отозван" if done else "не было действующего клиента", file=out)
    except ApiError as e:
        print(f"ошибка: {e.detail}", file=sys.stderr)
        return 1
    return 0


def main() -> int:
    return run(sys.argv[1:], Database(Settings.from_env().db_path))


if __name__ == "__main__":
    raise SystemExit(main())
