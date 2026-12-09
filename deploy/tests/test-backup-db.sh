#!/usr/bin/env bash
# Тест deploy/backup-db.sh: копия через backup API, права 0600, проверка, ротация, отказ без базы.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
pass=0; failn=0
check() { if eval "$2"; then pass=$((pass+1)); echo "  ok: $1"; else failn=$((failn+1)); echo "  ПРОВАЛ: $1"; fi; }
PYBIN="${RY007_PYTHON:-python3}"
"$PYBIN" - "$T/db.sqlite3" <<'PYEOF'
import sqlite3, sys
c = sqlite3.connect(sys.argv[1]); c.execute("PRAGMA journal_mode=WAL"); c.execute("CREATE TABLE t(x)"); c.execute("INSERT INTO t VALUES(42)"); c.commit()
PYEOF
export RY007_DB_PATH="$T/db.sqlite3" RY007_BACKUP_DIR="$T/b" RY007_PYTHON="$PYBIN"
for i in 1 2 3 4 5; do RY007_BACKUP_KEEP=3 bash "$HERE/../backup-db.sh" >/dev/null 2>&1; rc=$?; sleep 1.1; done
check "скрипт завершился успешно" "[ $rc = 0 ]"
check "хранится ровно 3 копии (ротация)" "[ \"\$(ls $T/b/ry007-*.sqlite3 | wc -l | tr -d ' ')\" = 3 ]"
f="$(ls -1t "$T"/b/ry007-*.sqlite3 | head -1)"
check "права копии 0600" "[ \"\$(stat -c %a $f)\" = 600 ]"
check "копия содержит данные" "[ \"\$($PYBIN -c \"import sqlite3,sys;print(sqlite3.connect(sys.argv[1]).execute('select x from t').fetchone()[0])\" $f)\" = 42 ]"
check "временных файлов не осталось" "[ -z \"\$(ls $T/b | grep partial)\" ]"
RY007_DB_PATH="$T/none.sqlite3" bash "$HERE/../backup-db.sh" >/dev/null 2>&1; rc=$?
check "нет базы — код не 0" "[ $rc != 0 ]"
echo "итого: успешно $pass, провалено $failn"; [ "$failn" = 0 ]
