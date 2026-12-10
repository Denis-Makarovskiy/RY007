#!/usr/bin/env bash
# Сводка «здоровья функций» RY007 (петля обратной связи): что работает, чем пользуются, флажки для нас. Секретов в выводе нет.
#   sudo -u ry007 /opt/ry007/app/deploy/health-report.sh        # читает /etc/ry007/ry007.env (нужны права на него)
# Смотрим через 3 и 7 суток после выкатки, затем раз в 14 (docs/deploy.md, раздел «Петля обратной связи»).
set -euo pipefail
PY="${RY007_PYTHON:-/opt/ry007/venv/bin/python}"
ENV_FILE="${RY007_ENV_FILE:-/etc/ry007/ry007.env}"
cd /opt/ry007/app/server
PYTHONPATH=/opt/ry007/app/server "$PY" - "$ENV_FILE" <<'PYEOF'
import json, os, sys
from pathlib import Path
from ry007 import frp, health, prodcheck
os.environ.update(prodcheck.parse_env_file(Path(sys.argv[1])))
from ry007.config import Settings
from ry007.db import Database
s = Settings.from_env()
if not Path(s.db_path).is_file():
    sys.exit(f"нет базы {s.db_path}: сервис ещё не запускался")
with Database(s.db_path).read() as con:
    print(json.dumps(health.summary(con, unknown_after_seconds=s.unknown_after_seconds), ensure_ascii=False, indent=1, default=str))
    from ry007 import signing, trust
    cur = signing.load_signer(s); nxt = trust.load_next_signer(s); urls, _ = trust.parse_urls(s.server_urls)
    print(json.dumps({"trust": health.trust_summary(con, current_key_id=cur.key_id if cur else None,
                      next_key_id=nxt.key_id if nxt else None, primary_url=urls[0] if urls else None)}, ensure_ascii=False, indent=1))
    print("флажки:", health.flags(con, frp_configured=frp.configured(s)) or "нет")
PYEOF
