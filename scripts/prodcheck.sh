#!/usr/bin/env bash
# Проверки ПЕРЕД перезапуском RY007 на сервере. Без сети, рабочую базу не меняет (миграции идут на копии).
#   scripts/prodcheck.sh [--env-file /etc/ry007/ry007.env] [--strict] [--owner ry007]
# На сервере запускать от root (чтобы прочитать env-файл и ключ) или от ry007:
#   sudo /opt/ry007/app/scripts/prodcheck.sh
# Код выхода 0 — можно перезапускать; не 0 — нельзя. Подробности: docs/deploy.md.
set -euo pipefail
{ set +x; } 2>/dev/null
here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
py="${RY007_PYTHON:-}"
if [ -z "$py" ]; then
  if [ -x /opt/ry007/venv/bin/python ]; then py=/opt/ry007/venv/bin/python; else py=python3; fi
fi
cd "$here/server"
PYTHONPATH="$here/server" exec "$py" -m ry007.prodcheck "$@"
