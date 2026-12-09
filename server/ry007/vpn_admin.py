"""Администрирование VPN: `python -m ry007.vpn_admin <команда>`. Секреты читаются только из stdin и пишутся только в stdout,
который не терминал (поток по SSH, ADR-008): ни аргументов с секретами, ни вывода на экран. Каждая команда пишется в аудит
(без секретов).

  endpoint-import   JSON-список точек входа из stdin (замена списка целиком)
  routes-import     JSON списка раздельной маршрутизации из stdin
  client-new        --device ID: завести клиента (идемпотентно); вывода нет
  client-revoke     --device ID
  export-clients    строки «метка UUID» в stdout (в канал `ssh ... apply-clients`); на терминал не выводится
  status            счётчики, без секретов"""
from __future__ import annotations

import argparse
import json
import sys

from . import audit, migrations, vpn
from .config import Settings
from .db import Database
from .errors import ApiError


def _stdin_json() -> object:
    if sys.stdin.isatty():
        raise SystemExit("секреты читаются только из потока (stdin не терминал)")
    return json.loads(sys.stdin.read())


def _audit(con, action: str, details: dict) -> None:  # noqa: ANN001
    audit.write(con, family_id=None, actor_type="system", actor_id="vpn_admin", action=action, object_type="vpn",
                reason="административная команда VPN", details=details)


def run(argv: list[str], db: Database, out=None) -> int:  # noqa: ANN001
    out = out or sys.stdout
    p = argparse.ArgumentParser(prog="ry007.vpn_admin")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("endpoint-import")
    sub.add_parser("routes-import")
    for name in ("client-new", "client-revoke"):
        sub.add_parser(name).add_argument("--device", required=True)
    sub.add_parser("export-clients")
    sub.add_parser("status")
    args = p.parse_args(argv)
    with db.read() as con:
        migrations.run(con)
    try:
        if args.cmd == "export-clients":
            if out.isatty():
                raise SystemExit("export-clients пишет секреты: вывод только в канал (ssh ... apply-clients), не на терминал")
            with db.transaction() as con:
                pairs = vpn.export_clients(con)
                _audit(con, "vpn.clients_exported", {"count": len(pairs)})
            for label, user in pairs:
                out.write(f"{label} {user}\n")
            return 0
        with db.transaction() as con:
            if args.cmd == "endpoint-import":
                n = vpn.import_endpoints(con, _stdin_json())  # type: ignore[arg-type]
                _audit(con, "vpn.endpoints_imported", {"count": n})
                print(f"точек входа: {n}", file=out)
            elif args.cmd == "routes-import":
                v = vpn.import_routes(con, _stdin_json())  # type: ignore[arg-type]
                _audit(con, "vpn.routes_imported", {"version": v})
                print(f"версия списка: {v}", file=out)
            elif args.cmd == "client-new":
                label, created = vpn.ensure_client(con, args.device)
                _audit(con, "vpn.client_created" if created else "vpn.client_exists", {"device_id": args.device, "label": label})
                print(f"клиент {label}: {'создан' if created else 'уже есть'}", file=out)
            elif args.cmd == "client-revoke":
                done = vpn.revoke_client(con, args.device)
                _audit(con, "vpn.client_revoked", {"device_id": args.device, "changed": done})
                print("отозван" if done else "не было действующего клиента", file=out)
            elif args.cmd == "status":
                q = lambda sql: con.execute(sql).fetchone()[0]  # noqa: E731
                print(json.dumps({"endpoints": q("SELECT COUNT(*) FROM vpn_endpoint WHERE active=1"),
                                  "clients": q("SELECT COUNT(*) FROM vpn_client WHERE revoked_at IS NULL"),
                                  "routes_version": q("SELECT COALESCE(MAX(version),0) FROM vpn_routes")}), file=out)
    except ApiError as e:
        print(f"ошибка: {e.detail}", file=sys.stderr)
        return 1
    return 0


def main() -> int:
    return run(sys.argv[1:], Database(Settings.from_env().db_path))


if __name__ == "__main__":
    raise SystemExit(main())
