#!/usr/bin/env bash
# Шаги боевой сборки для .github/workflows/release.yml. Вынесены в скрипт, чтобы их можно было проверить без GitHub.
# Пароли и ключи приходят только через переменные окружения (секреты Actions); в вывод они не попадают.
#
#   release_ci.sh check                          все секреты на месте (иначе ошибка с именами недостающих)
#   release_ci.sh prepare КАТАЛОГ                раскодировать хранилища, проверить пароли, вывести отпечатки сертификатов
#   release_ci.sh verify APK ОТПЕЧАТОК_HEX       APK подписан ровно этим сертификатом (apksigner)
#   release_ci.sh b64url ОТПЕЧАТОК_HEX           SHA-256 сертификата в url-safe base64 без заполнения (для QR)
set -euo pipefail

SECRETS=(RY007_AGENT_KEYSTORE_B64 RY007_AGENT_KEYSTORE_PASSWORD RY007_AGENT_KEY_PASSWORD RY007_AGENT_KEY_ALIAS
         RY007_VPN_KEYSTORE_B64 RY007_VPN_KEYSTORE_PASSWORD RY007_VPN_KEY_PASSWORD RY007_VPN_KEY_ALIAS)

err() { echo "::error::$*" >&2; }

cmd_check() {
  local missing=()
  for n in "${SECRETS[@]}"; do [ -n "${!n:-}" ] || missing+=("$n"); done
  if [ "${#missing[@]}" -gt 0 ]; then
    err "Не заданы секреты репозитория: ${missing[*]}. Создайте ключи (bash scripts/make_release_keystores.sh) и положите их в секреты, см. docs/release.md. Релиз без подписи не собираем."
    return 1
  fi
  echo "Секреты подписи на месте (значения не показываются)."
}

cert_hex() { # хранилище алиас переменная_с_паролем
  keytool -exportcert -alias "$2" -keystore "$1" -storepass:env "$3" | sha256sum | cut -d' ' -f1
}

cmd_prepare() {
  local dir="$1"
  umask 077
  mkdir -p "$dir"
  for who in AGENT VPN; do
    local lower b64 alias_ pass ks
    lower="$(printf '%s' "$who" | tr 'A-Z' 'a-z')"
    ks="$dir/ry007-$lower.keystore"
    b64="RY007_${who}_KEYSTORE_B64"; alias_="RY007_${who}_KEY_ALIAS"; pass="RY007_${who}_KEYSTORE_PASSWORD"
    printf '%s' "${!b64}" | base64 -d > "$ks" || { err "RY007_${who}_KEYSTORE_B64 не раскодируется (base64)."; return 1; }
    if ! keytool -list -keystore "$ks" -alias "${!alias_}" -storepass:env "$pass" >/dev/null 2>&1; then
      err "Хранилище $lower не открывается: проверьте пароль и алиас (RY007_${who}_KEYSTORE_PASSWORD, RY007_${who}_KEY_ALIAS)."
      return 1
    fi
    local sha
    sha="$(cert_hex "$ks" "${!alias_}" "$pass")"
    [[ "$sha" =~ ^[0-9a-f]{64}$ ]] || { err "Не удалось получить отпечаток сертификата $lower."; return 1; }
    echo "Сертификат $lower: SHA-256 $sha"
    if [ -n "${GITHUB_ENV:-}" ]; then
      echo "RY007_${who}_KEYSTORE_FILE=$ks" >> "$GITHUB_ENV"
      echo "${who}_CERT_SHA256=$sha" >> "$GITHUB_ENV"
    fi
  done
  if [ "$(cert_hex "$dir/ry007-agent.keystore" "$RY007_AGENT_KEY_ALIAS" RY007_AGENT_KEYSTORE_PASSWORD)" = \
       "$(cert_hex "$dir/ry007-vpn.keystore" "$RY007_VPN_KEY_ALIAS" RY007_VPN_KEYSTORE_PASSWORD)" ]; then
    err "Ключи агента и VPN одинаковые. По ADR-008 это должны быть разные ключи."
    return 1
  fi
}

cmd_verify() {
  local apk="$1" want="$2" apksigner out
  # Стабильная build-tools (без -rc/preview), самая новая.
  apksigner="$(ls -d "${ANDROID_HOME:-/nonexistent}"/build-tools/*/apksigner 2>/dev/null | grep -Ev -- '-(rc|preview)' | sort -V | tail -1 || true)"
  [ -n "$apksigner" ] || { err "apksigner не найден в ANDROID_HOME/build-tools."; return 1; }
  out="$("$apksigner" verify --print-certs "$apk")" || { err "apksigner: $apk не проходит проверку подписи."; return 1; }
  local got count
  # Формат строки зависит от версии apksigner: «Signer #1 certificate SHA-256 digest: …», для подписи по
  # диапазонам SDK (v3.1) «Signer (minSdkVersion=…, maxSdkVersion=…) certificate SHA-256 digest: …», а build-tools 37
  # пишет по схеме подписи: «V2 Signer: certificate SHA-256 digest: …». Берём все такие строки,
  # одинаковые сертификаты считаем одним: разрешён ровно один сертификат.
  got="$(printf '%s\n' "$out" | sed -nE 's/^(V[0-9.]+ )?Signer[^:]*:? certificate SHA-256 digest: *([0-9a-fA-F]{64}) *$/\2/p' | tr 'A-F' 'a-f' | sort -u)"
  count="$(printf '%s\n' "$got" | grep -c . || true)"
  if [ "$count" != 1 ] || [ "$got" != "$want" ]; then
    err "$apk подписан не тем сертификатом (ожидался $want, получено: ${got:-ничего})."
    echo "Строки сертификатов от $apksigner (публичные):" >&2
    printf '%s\n' "$out" | grep -i 'certificate' >&2 || echo "  (строк с certificate нет)" >&2
    return 1
  fi
  echo "Подпись $apk проверена: сертификат $got"
}

cmd_b64url() {
  [[ "$1" =~ ^[0-9a-fA-F]{64}$ ]] || { err "ожидается 64 hex"; return 1; }
  python3 -c 'import base64,sys; print(base64.urlsafe_b64encode(bytes.fromhex(sys.argv[1])).rstrip(b"=").decode())' "$1"
}

case "${1:-}" in
  check) cmd_check ;;
  prepare) cmd_prepare "${2:?каталог}" ;;
  verify) cmd_verify "${2:?apk}" "${3:?отпечаток}" ;;
  b64url) cmd_b64url "${2:?hex}" ;;
  *) echo "использование: $0 check | prepare КАТАЛОГ | verify APK HEX | b64url HEX" >&2; exit 2 ;;
esac
