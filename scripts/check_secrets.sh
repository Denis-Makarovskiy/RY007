#!/usr/bin/env bash
# Проверка рабочего дерева на секреты и личные данные. Репозиторий публичный.
# Код выхода: 0 — чисто (предупреждения допустимы), 1 — найдено запрещённое.
set -u
cd "$(dirname "$0")/.." || exit 2
fail=0

if command -v gitleaks >/dev/null 2>&1; then
  echo "== gitleaks"
  if gitleaks dir . --no-banner --redact >/dev/null 2>&1 || gitleaks detect --no-git --source . --no-banner --redact >/dev/null 2>&1; then
    echo "gitleaks: чисто"
  else
    echo "gitleaks: НАЙДЕНО (запустите gitleaks dir . для деталей)"; fail=1
  fi
else
  echo "== gitleaks не установлен, пропускаю (CI его запускает)"
fi

# Файлы для просмотра: отслеженные и неигнорируемые, без самого скрипта и .git
if git rev-parse --git-dir >/dev/null 2>&1; then
  files=$(git ls-files -co --exclude-standard | grep -v '^scripts/check_secrets.sh$')
else
  files=$(find . -type f -not -path './.git/*' -not -name check_secrets.sh | sed 's|^\./||')
fi

check() { # имя, регэкспр, ошибка(1)/предупреждение(0)
  local out
  out=$(printf '%s\n' "$files" | xargs -d '\n' -r grep -InE -e "$2" 2>/dev/null | head -20)
  if [ -n "$out" ]; then
    if [ "$3" = 1 ]; then echo "ОШИБКА: $1"; fail=1; else echo "ПРЕДУПРЕЖДЕНИЕ: $1"; fi
    echo "$out" | sed 's/^/    /'
  fi
}

check "токен Telegram-бота" '\b[0-9]{8,10}:[A-Za-z0-9_-]{35}\b' 1
check "приватный ключ" 'BEGIN [A-Z ]*PRIVATE KEY' 1
check "API-ключ sk-..." '\bsk-[A-Za-z0-9_-]{20,}' 1
check "ключ AWS AKIA..." '\bAKIA[0-9A-Z]{16}\b' 1
check "адрес email" '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' 1

ip='\b([0-9]{1,3}\.){3}[0-9]{1,3}\b'
out=$(printf '%s\n' "$files" | xargs -d '\n' -r grep -InE -e "$ip" 2>/dev/null \
  | grep -vE '(^|[^0-9.])(127\.0\.0\.1|0\.0\.0\.0)([^0-9]|$)' | head -20)
if [ -n "$out" ]; then
  # 10.x и 192.168.x в примерах — предупреждение; остальные — ошибка
  bad=$(echo "$out" | grep -vE '(^|[^0-9.])(10\.[0-9]+\.[0-9]+\.[0-9]+|192\.168\.[0-9]+\.[0-9]+)([^0-9]|$)')
  if [ -n "$bad" ]; then echo "ОШИБКА: IPv4-адрес"; echo "$bad" | sed 's/^/    /'; fail=1; fi
  warn=$(echo "$out" | grep -E '(^|[^0-9.])(10\.[0-9]+\.[0-9]+\.[0-9]+|192\.168\.[0-9]+\.[0-9]+)([^0-9]|$)')
  if [ -n "$warn" ]; then echo "ПРЕДУПРЕЖДЕНИЕ: частный IPv4-адрес (допустим в примерах)"; echo "$warn" | sed 's/^/    /'; fi
fi

if [ "$fail" = 0 ]; then echo "check_secrets: чисто"; else echo "check_secrets: ЕСТЬ НАХОДКИ"; fi
exit $fail
