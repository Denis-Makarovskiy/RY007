#!/usr/bin/env bash
# Резервная копия базы RY007 через SQLite online backup API (безопасно при работающем сервере), проверка копии и ротация.
#   deploy/backup-db.sh                       # из окружения (RY007_DB_PATH, RY007_BACKUP_DIR, RY007_BACKUP_KEEP)
# Запускается таймером ry007-backup.timer от пользователя ry007. Выход не 0 — копия не сделана или не прошла проверку.
set -euo pipefail
SRC="${RY007_DB_PATH:-/var/lib/ry007/ry007.sqlite3}"
DST="${RY007_BACKUP_DIR:-/var/backups/ry007}"
KEEP="${RY007_BACKUP_KEEP:-14}"
PY="${RY007_PYTHON:-}"
if [ -z "$PY" ]; then if [ -x /opt/ry007/venv/bin/python ]; then PY=/opt/ry007/venv/bin/python; else PY=python3; fi; fi

[ -f "$SRC" ] || { echo "ОШИБКА: нет базы $SRC" >&2; exit 1; }
case "$KEEP" in ''|*[!0-9]*) echo "ОШИБКА: RY007_BACKUP_KEEP не число" >&2; exit 1;; esac
[ "$KEEP" -ge 1 ] || { echo "ОШИБКА: RY007_BACKUP_KEEP должно быть не меньше 1" >&2; exit 1; }
(umask 077; mkdir -p "$DST")

stamp="$(date -u +%Y%m%d-%H%M%S)"
out="$DST/ry007-$stamp.sqlite3"
tmp="$out.partial"
trap 'rm -f "$tmp" "$tmp-wal" "$tmp-shm"' EXIT

(umask 077; "$PY" -I - "$SRC" "$tmp" <<'PYEOF'
import sqlite3, sys
src_path, dst_path = sys.argv[1], sys.argv[2]
src = sqlite3.connect(f"file:{src_path}?mode=ro", uri=True, timeout=30)
dst = sqlite3.connect(dst_path)
with dst:
    src.backup(dst)
ok = dst.execute("PRAGMA integrity_check").fetchone()[0]
dst.execute("PRAGMA journal_mode=DELETE")
dst.close(); src.close()
if ok != "ok":
    sys.exit("integrity_check копии: " + ok)
PYEOF
)
chmod 600 "$tmp"
mv -f "$tmp" "$out"
trap - EXIT

# ротация: только наши файлы ry007-*.sqlite3, остаются KEEP самых новых
# shellcheck disable=SC2012
ls -1t "$DST"/ry007-*.sqlite3 2>/dev/null | tail -n +"$((KEEP+1))" | xargs -r rm -f
echo "копия готова: $out (хранится не больше $KEEP)"
