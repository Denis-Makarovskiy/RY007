#!/usr/bin/env bash
# Создаёт два ключа подписи релиза (агент и приложение VPN, ADR-008: ключи разные) ВНЕ репозитория и печатает точные команды
# `gh secret set`, которые кладут их в секреты GitHub Actions. Запускает владелец у себя на компьютере (нужны keytool и openssl).
#
#   bash scripts/make_release_keystores.sh [КАТАЛОГ] [владелец/репозиторий]
#
# КАТАЛОГ по умолчанию ~/ry007-release-keys. Пароли пишутся только в файлы (права 0600) и в терминал/историю не попадают:
# команды `gh secret set` читают значения из файлов через stdin. Сам скрипт ничего не отправляет в GitHub.
# Потеря ключа агента = сброс каждого телефона до заводских (обновить агента с другой подписью нельзя). Сделайте копию каталога
# (флешка в сейф, менеджер паролей), но НЕ в репозиторий и не в облако без шифрования.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-$HOME/ry007-release-keys}"
REPO="${2:-}"

for tool in keytool openssl; do
  command -v "$tool" >/dev/null 2>&1 || { echo "Нужен $tool (JDK 17 и openssl)." >&2; exit 2; }
done

# Каталог не должен лежать внутри репозитория: ключи в git не попадают никогда.
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
case "$OUT/" in
  "$ROOT"/*) echo "ОШИБКА: каталог $OUT внутри репозитория. Выберите другой, вне $ROOT." >&2; exit 2 ;;
esac

if [ -z "$REPO" ]; then
  url="$(git -C "$ROOT" remote get-url origin 2>/dev/null || true)"
  REPO="$(printf '%s' "$url" | sed -E 's#^.*github\.com[:/]##; s#\.git$##')"
  [ -n "$REPO" ] || REPO="<владелец>/<репозиторий>"
fi

umask 077
chmod 700 "$OUT"

make_one() { # имя(agent|vpn) заголовок
  local name="$1" title="$2"
  local ks="$OUT/ry007-$name.keystore" pass="$OUT/ry007-$name.pass" b64="$OUT/ry007-$name.keystore.b64" alias_="ry007-$name"
  if [ -e "$ks" ] || [ -e "$pass" ]; then
    echo "ОШИБКА: $ks или $pass уже есть. Не перезаписываю (потеряете старый ключ). Уберите их сами, если уверены." >&2
    exit 2
  fi
  # 32 знака [A-Za-z0-9]: без символов, которые ломают оболочку и Gradle. Без перевода строки в конце файла.
  printf '%s' "$(openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | head -c 32)" > "$pass"
  keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$ks" -alias "$alias_" -keyalg RSA -keysize 4096 \
    -validity 36500 -dname "CN=RY007 $title, O=RY007" -storepass:file "$pass" >/dev/null
  # PKCS12: пароль ключа равен паролю хранилища
  base64 < "$ks" | tr -d '\n' > "$b64"
  chmod 600 "$ks" "$pass" "$b64"
  local sha
  sha="$(keytool -exportcert -alias "$alias_" -keystore "$ks" -storepass:file "$pass" | openssl dgst -sha256 -hex | sed 's/^.*= //')"
  echo "Ключ $title создан: $ks"
  echo "  отпечаток сертификата (SHA-256, публичный, не секрет): $sha"
  echo
}

echo "Каталог ключей: $OUT"
echo
make_one agent "Agent"
make_one vpn "VPN"

cat <<EOS
Дальше: войдите в gh (gh auth login) и выполните эти команды. Значения читаются из файлов, в историю они не попадают.
Репозиторий: $REPO

EOS
for name in agent vpn; do
  up="$(printf '%s' "$name" | tr 'a-z' 'A-Z')"
  cat <<EOS
gh secret set RY007_${up}_KEYSTORE_B64 --repo $REPO < "$OUT/ry007-$name.keystore.b64"
gh secret set RY007_${up}_KEYSTORE_PASSWORD --repo $REPO < "$OUT/ry007-$name.pass"
gh secret set RY007_${up}_KEY_PASSWORD --repo $REPO < "$OUT/ry007-$name.pass"
printf '%s' ry007-$name | gh secret set RY007_${up}_KEY_ALIAS --repo $REPO

EOS
done
cat <<EOS
Проверка: gh secret list --repo $REPO   (должно быть 8 секретов RY007_AGENT_* и RY007_VPN_*; значения GitHub не показывает).
После этого файлы .b64 можно удалить, а каталог $OUT сохранить в надёжном месте. Подробности: docs/release.md.
EOS
