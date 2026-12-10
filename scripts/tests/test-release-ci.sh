#!/usr/bin/env bash
# Проверка `release_ci.sh verify` на поддельном apksigner: разные форматы вывода разных версий build-tools.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
A=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
B=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
fail=0
mk() { # версия текст
  mkdir -p "$T/sdk/build-tools/$1"
  printf '#!/bin/sh\ncat <<"X"\n%s\nX\n' "$2" > "$T/sdk/build-tools/$1/apksigner"; chmod +x "$T/sdk/build-tools/$1/apksigner"
}
run() { # ожидание(0|1) описание отпечаток
  local rc=0; ANDROID_HOME="$T/sdk" bash "$ROOT/scripts/release_ci.sh" verify x.apk "$3" >/dev/null 2>&1 || rc=1
  if [ "$rc" = "$1" ]; then echo "ok   $2"; else echo "FAIL $2 (код $rc, ждали $1)"; fail=1; fi
}
reset() { rm -rf "$T/sdk"; }

reset; mk 34.0.0 "Signer #1 certificate DN: CN=RY007
Signer #1 certificate SHA-256 digest: $A
Signer #1 certificate SHA-1 digest: 0000"
run 0 "классический формат" "$A"
run 1 "чужой сертификат" "$B"

reset; mk 36.0.0 "Signer (minSdkVersion=28, maxSdkVersion=2147483647) certificate DN: CN=RY007
Signer (minSdkVersion=28, maxSdkVersion=2147483647) certificate SHA-256 digest: $A
Signer #1 certificate SHA-256 digest: $A"
run 0 "формат с диапазоном SDK, тот же сертификат дважды" "$A"

reset; mk 36.0.0 "Signer #1 certificate SHA-256 digest: $A
Signer #2 certificate SHA-256 digest: $B"
run 1 "два разных сертификата" "$A"

reset; mk 35.0.0 "Signer #1 certificate SHA-256 digest: $A"; mk 37.0.0-rc1 "мусор"
run 0 "preview build-tools пропускается" "$A"

reset; mk 37.0.0 "V2 Signer: certificate DN: CN=RY007 Agent, O=RY007
V2 Signer: certificate SHA-256 digest: $A
V2 Signer: certificate SHA-1 digest: 0000
V3 Signer: certificate SHA-256 digest: $A"
run 0 "build-tools 37: строки по схемам подписи V2/V3" "$A"
run 1 "build-tools 37: чужой сертификат" "$B"

reset; mk 37.0.0 "V2 Signer: certificate SHA-256 digest: $A
V3 Signer: certificate SHA-256 digest: $B"
run 1 "build-tools 37: разные сертификаты в V2 и V3" "$A"

reset; mk 34.0.0 "Verifies"
run 1 "нет строк сертификата" "$A"
exit $fail
