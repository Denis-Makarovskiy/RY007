#!/usr/bin/env bash
# Тесты deploy/vpn/ry007_clients.sh на образце конфигурации Xray с ЧУЖИМИ клиентами. Нужны bash, jq, flock.
# Настоящих xray и systemctl не требуется: подставляются заглушки. Все значения выдуманные.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/../ry007_clients.sh"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
pass=0; failn=0
ok() { pass=$((pass+1)); echo "  ok: $1"; }
bad() { failn=$((failn+1)); echo "  ПРОВАЛ: $1"; }
check() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

# Выдуманные UUID (сгенерированы для тестов, нигде не используются).
FOREIGN1="11111111-1111-4111-8111-111111111111"
FOREIGN2="22222222-2222-4222-8222-222222222222"
FOREIGN3="33333333-3333-4333-8333-333333333333"
OURS1="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
OURS2="bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
L1="ry007-0123456789ab"
L2="ry007-ba9876543210"

# Образец в стиле сервера Pipidaster: тот же вид, что даёт jq -s (два входа VLESS и служебный api-in).
mkcfg() { # $1 — путь
  jq -n --arg f1 "$FOREIGN1" --arg f2 "$FOREIGN2" --arg f3 "$FOREIGN3" '
    {log:{loglevel:"warning", access:"none"}, stats:{}, api:{tag:"api", services:["StatsService"]},
     inbounds:[
       {tag:"in-kz-1", listen:"0.0.0.0", port:443, protocol:"vless",
        settings:{clients:[{id:$f1, flow:"xtls-rprx-vision", email:"dev-aaaa1111"},
                           {id:$f2, flow:"xtls-rprx-vision", email:"dev-bbbb2222"},
                           {id:$f3, flow:"xtls-rprx-vision", email:"ry007x-not-ours"}], decryption:"none"},
        streamSettings:{network:"tcp", security:"reality", realitySettings:{show:false, dest:"www.example.org:443", serverNames:["www.example.org"], privateKey:"FAKE-PRIVATE-KEY-FOR-TESTS", shortIds:["0123abcd"]}},
        sniffing:{enabled:false}},
       {tag:"in-kz-2", listen:"0.0.0.0", port:8444, protocol:"vless",
        settings:{clients:[{id:$f1, flow:"xtls-rprx-vision", email:"dev-aaaa1111"},
                           {id:$f2, flow:"xtls-rprx-vision", email:"dev-bbbb2222"},
                           {id:$f3, flow:"xtls-rprx-vision", email:"ry007x-not-ours"}], decryption:"none"},
        streamSettings:{network:"tcp", security:"reality", realitySettings:{show:false, dest:"www.example.org:443", serverNames:["www.example.org"], privateKey:"FAKE-PRIVATE-KEY-FOR-TESTS-2", shortIds:["4567ef01"]}},
        sniffing:{enabled:false}},
       {tag:"api-in", listen:"127.0.0.1", port:10085, protocol:"dokodemo-door", settings:{address:"127.0.0.1"}}],
     outbounds:[{tag:"direct", protocol:"freedom"}, {tag:"block", protocol:"blackhole"}],
     routing:{domainStrategy:"AsIs", rules:[{type:"field", inboundTag:["api-in"], outboundTag:"api"}]}}' > "$1"
}

# Заглушки xray и «перезапуска».
cat > "$T/xray" <<'EOF'
#!/usr/bin/env bash
# run -test -config FILE -format json
f=""; while [ $# -gt 0 ]; do [ "$1" = "-config" ] && f="$2"; shift; done
[ -n "${FAKE_XRAY_FAIL:-}" ] && exit 1
jq -e '.inbounds|length>0' "$f" >/dev/null 2>&1
EOF
chmod +x "$T/xray"

setup() { # свежий стенд
  rm -rf "$T/w"; mkdir -p "$T/w"
  mkcfg "$T/w/config.json"; chmod 640 "$T/w/config.json"
  : > "$T/w/reloads"
  export RY007_XRAY_CONFIG="$T/w/config.json" RY007_VPN_STATE_DIR="$T/w/state" RY007_VPN_BACKUP_DIR="$T/w/backup"
  export RY007_XRAY_BIN="$T/xray" RY007_VPN_LOCK="$T/w/lock" RY007_WAIT_STEP=0
  export RY007_RELOAD_CMD="echo r >> $T/w/reloads" RY007_ACTIVE_CMD="test ! -f $T/w/inactive"
  unset FAKE_XRAY_FAIL
}
run() { bash "$SCRIPT" "$@"; }
foreign_of() { jq -c '[.inbounds[] | select(.settings.clients) | .settings.clients[] | select((.email // "")|startswith("ry007-")|not)]' "$1"; }
reloads() { wc -l < "$T/w/reloads" | tr -d ' '; }

echo "== добавление"
setup; cp "$T/w/config.json" "$T/orig.json"
out="$(echo "$L1 $OURS1" | run add 2>&1)"; rc=$?
check "add завершился успешно" "[ $rc = 0 ]"
check "клиент появился в обоих VLESS-входах" "[ \"\$(jq '[.inbounds[]|select(.protocol==\"vless\")|.settings.clients[]|select(.email==\"$L1\")]|length' $T/w/config.json)\" = 2 ]"
check "у клиента flow Vision и верный id" "[ \"\$(jq -r '.inbounds[0].settings.clients[-1]|.flow+\" \"+.id' $T/w/config.json)\" = \"xtls-rprx-vision $OURS1\" ]"
check "чужие клиенты не изменились (побайтно в компактной записи)" "[ \"\$(foreign_of $T/orig.json)\" = \"\$(foreign_of $T/w/config.json)\" ]"
check "всё, кроме клиентов RY007, не изменилось (точки входа, ключи, маршрутизация)" "[ \"\$(jq -c '.inbounds|=map(if .settings.clients then .settings.clients|=map(select(.email|startswith(\"ry007-\")|not)) else . end)' $T/w/config.json)\" = \"\$(jq -c . $T/orig.json)\" ]"
check "вход api-in без клиентов не тронут" "[ \"\$(jq -c '.inbounds[2]' $T/w/config.json)\" = \"\$(jq -c '.inbounds[2]' $T/orig.json)\" ]"
check "diff содержит только добавленные строки" "! diff $T/orig.json $T/w/config.json | grep -q '^<'"
check "перезапуск был ровно один" "[ \"\$(reloads)\" = 1 ]"
check "права файла сохранены (640)" "[ \"\$(stat -c %a $T/w/config.json)\" = 640 ]"
check "копия сделана и совпадает с исходной" "[ \"\$(ls $T/w/backup | wc -l | tr -d ' ')\" = 1 ] && cmp -s $T/w/backup/config.json.* $T/orig.json"
check "реестр 0600 и содержит метку" "[ \"\$(stat -c %a $T/w/state/clients.json)\" = 600 ] && jq -e 'any(.[]; .label==\"$L1\")' $T/w/state/clients.json >/dev/null"
check "UUID не напечатан" "! grep -q '$OURS1' <<<\"\$out\""

echo "== повторное add идемпотентно"
out="$(echo "$L1 $OURS1" | run add 2>&1)"
check "повтор не меняет файл и не перезапускает" "[ \"\$(reloads)\" = 1 ] && grep -q 'не изменилась' <<<\"\$out\""
out="$(echo "$L1 $OURS2" | run add 2>&1)"; rc=$?
check "та же метка с другим UUID — отказ" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\" && ! grep -q '$OURS2' <<<\"\$out\""

echo "== убрать: возвращает файл побайтно прежним"
run remove "$L1" >/dev/null 2>&1; rc=$?
check "remove успешен" "[ $rc = 0 ]"
check "файл побайтно равен исходному" "cmp -s $T/orig.json $T/w/config.json"
check "реестр пуст" "[ \"\$(jq length $T/w/state/clients.json)\" = 0 ]"

echo "== remove не трогает чужих"
setup; cp "$T/w/config.json" "$T/orig.json"
out="$(run remove dev-aaaa1111 2>&1)"; rc=$?
check "чужую метку удалить нельзя" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json"
out="$(run remove ry007x-not-ours 2>&1)"; rc=$?
check "похожую на нашу, но не нашу метку удалить нельзя" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json"
out="$(run remove ry007-ffffffffffff 2>&1)"; rc=$?
check "несуществующего нашего — отказ, файл цел" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json"

echo "== проверка ввода"
setup; cp "$T/w/config.json" "$T/orig.json"
for bad in "dev-aaaa1111 $OURS1" "ry007-0123456789ab not-a-uuid" "ry007-XYZ $OURS1" "ry007-0123456789ab $OURS1 extra" ""; do
  out="$(printf '%s\n' "$bad" | run add 2>&1)"; rc=$?
  check "отказ на вводе «${bad:0:22}…»" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json && ! grep -q '$OURS1' <<<\"\$out\""
done
out="$(printf '%s %s\n%s %s\n' "$L1" "$OURS1" "$L2" "$OURS2" | run add 2>&1)"; rc=$?
check "add принимает ровно одну строку" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json"
out="$(echo "$L1 $FOREIGN1" | run add 2>&1)"; rc=$?
check "UUID чужого клиента — отказ, файл цел, UUID не напечатан" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json && ! grep -q '$FOREIGN1' <<<\"\$out\""
if command -v script >/dev/null 2>&1; then
  out="$(script -qec "bash $SCRIPT add" /dev/null </dev/null 2>&1 || true)"
  check "с терминала add не читает" "grep -q 'stdin' <<<\"\$out\" && cmp -s $T/orig.json $T/w/config.json"
else echo "  (пропущено: нет утилиты script для проверки терминала)"; fi

echo "== --dry-run"
setup; cp "$T/w/config.json" "$T/orig.json"
out="$(echo "$L1 $OURS1" | run --dry-run add 2>&1)"; rc=$?
check "dry-run: план напечатан, файл цел, перезапуска нет, ни реестра, ни копии" "[ $rc = 0 ] && grep -q 'dry-run' <<<\"\$out\" && cmp -s $T/orig.json $T/w/config.json && [ \"\$(reloads)\" = 0 ] && [ ! -e $T/w/state ] && [ ! -e $T/w/backup ] && ! grep -q '$OURS1' <<<\"\$out\""
echo "$L1 $OURS1" | run add >/dev/null 2>&1
cp "$T/w/config.json" "$T/with.json"
out="$(run --dry-run remove "$L1" 2>&1)"
check "dry-run remove ничего не меняет" "cmp -s $T/with.json $T/w/config.json && [ \"\$(jq length $T/w/state/clients.json)\" = 1 ]"

echo "== xray -test отвергает"
setup; cp "$T/w/config.json" "$T/orig.json"
out="$(echo "$L1 $OURS1" | FAKE_XRAY_FAIL=1 run add 2>&1)"; rc=$?
check "файл не тронут, перезапуска нет, реестр не записан" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json && [ \"\$(reloads)\" = 0 ] && [ ! -e $T/w/state/clients.json ]"
check "в каталоге конфигурации не осталось временных файлов" "[ \"\$(ls -A $T/w | grep -c 'ry007-clients')\" = 0 ]"

echo "== Xray не поднялся после перезапуска: откат"
setup; cp "$T/w/config.json" "$T/orig.json"; touch "$T/w/inactive"
out="$(echo "$L1 $OURS1" | run add 2>&1)"; rc=$?
check "прежняя конфигурация возвращена, реестр не записан" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json && [ ! -e $T/w/state/clients.json ] && [ \"\$(reloads)\" = 2 ]"

echo "== список"
setup
printf '%s %s\n' "$L1" "$OURS1" | run add >/dev/null 2>&1
out="$(run list 2>&1)"
check "list показывает метки и число чужих, без UUID" "grep -q '$L1' <<<\"\$out\" && grep -q 'чужих клиентов.*: 6' <<<\"\$out\" && ! grep -q -e '$OURS1' -e '$FOREIGN1' -e 'dev-aaaa1111' <<<\"\$out\""

echo "== чужой скрипт заменил список клиентов; sync возвращает наших и не трогает чужих"
setup
printf '%s %s\n%s %s\n' "$L1" "$OURS1" "$L2" "$OURS2" | run apply >/dev/null 2>&1
check "apply добавил двоих" "[ \"\$(run list | grep -c 'ry007-')\" = 2 ]"
# имитация apply-clients другого продукта: список заменён одним новым чужим клиентом
NEWF="44444444-4444-4444-8444-444444444444"
jq --arg u "$NEWF" '.inbounds |= map(if .settings.clients then .settings.clients = [{id:$u, flow:"xtls-rprx-vision", email:"dev-cccc3333"}] else . end)' "$T/w/config.json" > "$T/w/c2" && mv "$T/w/c2" "$T/w/config.json"
chmod 640 "$T/w/config.json"
out="$(run verify 2>&1)"; rc=$?
check "verify видит расхождение" "[ $rc != 0 ] && grep -q 'нет (запустите sync)' <<<\"\$out\""
cp "$T/w/config.json" "$T/replaced.json"
out="$(run sync 2>&1)"; rc=$?
check "sync вернул клиентов RY007" "[ $rc = 0 ] && [ \"\$(run list | grep -c 'ry007-')\" = 2 ]"
check "чужой клиент после замены остался (ровно тот, что прислал другой продукт)" "[ \"\$(foreign_of $T/replaced.json)\" = \"\$(foreign_of $T/w/config.json)\" ]"
check "verify зелёный" "run verify >/dev/null 2>&1"
out="$(run sync 2>&1)"
check "повторный sync ничего не делает" "grep -q 'на месте' <<<\"\$out\""

echo "== apply --prune"
setup
printf '%s %s\n%s %s\n' "$L1" "$OURS1" "$L2" "$OURS2" | run apply >/dev/null 2>&1
cp "$T/w/config.json" "$T/before.json"
printf '%s %s\n' "$L2" "$OURS2" | run apply --prune >/dev/null 2>&1
check "--prune убрал отсутствующего в потоке, оставил нужного" "[ \"\$(run list | grep -c 'ry007-')\" = 1 ] && [ \"\$(run list | grep -c '$L2')\" = 1 ]"
check "чужие клиенты те же" "[ \"\$(foreign_of $T/before.json)\" = \"\$(foreign_of $T/w/config.json)\" ]"
out="$(printf '' | run apply --prune 2>&1)"; rc=$?
check "пустой поток с --prune отвергнут (не сносит всех)" "[ $rc != 0 ] && [ \"\$(run list | grep -c '$L2')\" = 1 ]"

echo "== ротация копий"
setup
for i in 1 2 3 4 5 6; do
  l="ry007-$(printf '%012x' "$i")"; u="aaaaaaaa-aaaa-4aaa-8aaa-$(printf '%012x' "$i")"
  echo "$l $u" | RY007_VPN_KEEP_BACKUPS=3 run add >/dev/null 2>&1; sleep 0.01
done
check "хранится не больше 3 копий" "[ \"\$(ls $T/w/backup | wc -l | tr -d ' ')\" = 3 ]"

# ---------------------------------------------------------------- два VLESS-входа: проверка по каждому входу
# Вспомогательное: убрать нашу метку из входа N (0 или 1) или подменить её UUID во всех входах/в одном.
drop_from_inbound() { jq --argjson n "$2" --arg l "$3" '.inbounds[$n].settings.clients |= map(select(.email != $l))' "$1" > "$1.x" && mv "$1.x" "$1" && chmod 640 "$1"; }
set_uuid() { jq --arg l "$2" --arg u "$3" '.inbounds |= map(if .settings.clients then .settings.clients |= map(if .email==$l then .id=$u else . end) else . end)' "$1" > "$1.x" && mv "$1.x" "$1" && chmod 640 "$1"; }
n_in() { jq "[.inbounds[$2].settings.clients[]|select(.email==\"$3\")]|length" "$1"; }

echo "== клиент пропал только со второго входа"
setup
printf '%s %s\n%s %s\n' "$L1" "$OURS1" "$L2" "$OURS2" | run apply >/dev/null 2>&1
drop_from_inbound "$T/w/config.json" 1 "$L1"
cp "$T/w/config.json" "$T/part.json"
out="$(run verify 2>&1)"; rc=$?
check "verify не зелёный (клиент есть в первом входе, но нет во втором)" "[ $rc != 0 ] && grep -q 'во входе in-kz-2 нет' <<<\"\$out\" && grep -q '$L1' <<<\"\$out\""
out="$(run --dry-run sync 2>&1)"; rc=$?
check "dry-run sync показывает добавление и ничего не пишет" "[ $rc = 0 ] && grep -q 'dry-run' <<<\"\$out\" && grep -q 'in-kz-2=1' <<<\"\$out\" && cmp -s $T/part.json $T/w/config.json"
r0="$(reloads)"
out="$(run sync 2>&1)"; rc=$?
check "sync вернул клиента во второй вход" "[ $rc = 0 ] && [ \"\$(n_in $T/w/config.json 1 $L1)\" = 1 ] && [ \"\$(n_in $T/w/config.json 0 $L1)\" = 1 ] && [ \"\$(reloads)\" = $((r0+1)) ]"
check "первый вход и чужие клиенты не изменились, второй изменён только добавлением" "[ \"\$(jq -c '.inbounds[0]' $T/part.json)\" = \"\$(jq -c '.inbounds[0]' $T/w/config.json)\" ] && [ \"\$(foreign_of $T/part.json)\" = \"\$(foreign_of $T/w/config.json)\" ]"
check "verify зелёный" "run verify >/dev/null 2>&1"
out="$(run sync 2>&1)"
check "повторный sync ничего не делает" "grep -q 'на месте' <<<\"\$out\""

echo "== неверный UUID в обоих входах: verify падает, sync и apply отказывают"
setup
printf '%s %s\n' "$L1" "$OURS1" | run add >/dev/null 2>&1
set_uuid "$T/w/config.json" "$L1" "$OURS2"
cp "$T/w/config.json" "$T/wrong.json"; r0="$(reloads)"; reg0="$(cat $T/w/state/clients.json)"
out="$(run verify 2>&1)"; rc=$?
check "verify: другой UUID во всех входах — не согласовано, UUID не напечатан" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\" && grep -q 'in-kz-1' <<<\"\$out\" && grep -q 'in-kz-2' <<<\"\$out\" && ! grep -q -e '$OURS1' -e '$OURS2' <<<\"\$out\""
out="$(run sync 2>&1)"; rc=$?
check "sync отказывает, файл и реестр не тронуты, перезапуска нет" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\" && cmp -s $T/wrong.json $T/w/config.json && [ \"\$(reloads)\" = $r0 ] && [ \"\$(cat $T/w/state/clients.json)\" = \"\$reg0\" ] && ! grep -q -e '$OURS1' -e '$OURS2' <<<\"\$out\""
out="$(run --dry-run sync 2>&1)"; rc=$?
check "dry-run sync тоже отказывает" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\""
out="$(echo "$L1 $OURS1" | run apply 2>&1)"; rc=$?
check "apply с потоком, где UUID не равен тому, что в конфигурации, — отказ без записи" "[ $rc != 0 ] && cmp -s $T/wrong.json $T/w/config.json && [ \"\$(reloads)\" = $r0 ]"

echo "== неверный UUID только во втором входе"
setup
printf '%s %s\n' "$L1" "$OURS1" | run add >/dev/null 2>&1
jq --arg l "$L1" --arg u "$OURS2" '.inbounds[1].settings.clients |= map(if .email==$l then .id=$u else . end)' "$T/w/config.json" > "$T/w/c2" && mv "$T/w/c2" "$T/w/config.json"; chmod 640 "$T/w/config.json"
out="$(run verify 2>&1)"; rc=$?
check "verify видит расхождение именно во втором входе" "[ $rc != 0 ] && grep -q 'in-kz-2' <<<\"\$out\" && ! grep -q 'in-kz-1' <<<\"\$out\""
out="$(run sync 2>&1)"; rc=$?
check "sync отказывает" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\""

echo "== apply: метка в реестре с другим UUID, чем в потоке"
setup
printf '%s %s\n' "$L1" "$OURS1" | run add >/dev/null 2>&1
drop_from_inbound "$T/w/config.json" 0 "$L1"; drop_from_inbound "$T/w/config.json" 1 "$L1"   # конфигурацию стёрли, реестр помнит
cp "$T/w/config.json" "$T/wiped.json"; r0="$(reloads)"; reg0="$(cat $T/w/state/clients.json)"
out="$(echo "$L1 $OURS2" | run apply 2>&1)"; rc=$?
check "apply отказывает: реестр и конфигурация не разойдутся" "[ $rc != 0 ] && grep -q 'другим UUID' <<<\"\$out\" && cmp -s $T/wiped.json $T/w/config.json && [ \"\$(cat $T/w/state/clients.json)\" = \"\$reg0\" ] && [ \"\$(reloads)\" = $r0 ] && ! grep -q '$OURS2' <<<\"\$out\""
out="$(echo "$L1 $OURS2" | run apply --prune 2>&1)"; rc=$?
check "apply --prune отказывает до любых записей" "[ $rc != 0 ] && cmp -s $T/wiped.json $T/w/config.json && [ \"\$(reloads)\" = $r0 ]"

echo "== реестр не записался после записи конфигурации"
setup; cp "$T/w/config.json" "$T/orig.json"
mkdir -p "$T/w/state/clients.json.new"      # запись реестра упадёт
out="$(echo "$L1 $OURS1" | run add 2>&1)"; rc=$?
check "конфигурация возвращена из копии, ошибка внятная, UUID нет" "[ $rc != 0 ] && cmp -s $T/orig.json $T/w/config.json && grep -q 'реестр' <<<\"\$out\" && grep -q 'возвращена' <<<\"\$out\" && ! grep -q '$OURS1' <<<\"\$out\" && [ \"\$(reloads)\" = 2 ]"

# ---------------------------------------------------------------- UUID не в аргументах команд
echo "== ни один UUID не попадает в аргументы процессов"
setup
mkdir -p "$T/shim"; : > "$T/argv.log"
for c in jq cp mv cmp tr sha256sum flock chmod chown mktemp cat grep wc ls xargs rm date sort sed awk head tail stat mkdir dirname; do
  real="$(command -v "$c" 2>/dev/null || true)"
  [ -n "$real" ] && [ -x "$real" ] || continue
  printf '#!/bin/bash\nprintf "%%s" "%s" >> "%s"; for a in "$@"; do printf " [%%s]" "$a" >> "%s"; done; echo >> "%s"\nexec "%s" "$@"\n' "$c" "$T/argv.log" "$T/argv.log" "$T/argv.log" "$real" > "$T/shim/$c"
  chmod +x "$T/shim/$c"
done
# xray-заглушка с журналом аргументов
printf '#!/usr/bin/env bash\necho "xray $*" >> "%s"\nexec "%s" "$@"\n' "$T/argv.log" "$T/xray" > "$T/xray-logged"; chmod +x "$T/xray-logged"
export RY007_XRAY_BIN="$T/xray-logged"
srun() { PATH="$T/shim:$PATH" bash "$SCRIPT" "$@"; }
check "канарейка: shim действительно логирует аргументы" "PATH=$T/shim:\$PATH jq -n --arg x CANARY-$OURS1 '1' >/dev/null && grep -q 'CANARY-$OURS1' $T/argv.log"
: > "$T/argv.log"
printf '%s %s\n%s %s\n' "$L1" "$OURS1" "$L2" "$OURS2" | srun apply >/dev/null 2>&1
echo "$L1 $OURS1" | srun --dry-run add >/dev/null 2>&1
printf '%s %s\n' "$L2" "$OURS2" | srun apply --prune >/dev/null 2>&1
printf '%s %s\n' "$L1" "$OURS1" | srun add >/dev/null 2>&1
drop_from_inbound "$T/w/config.json" 1 "$L2"
srun sync >/dev/null 2>&1; srun verify >/dev/null 2>&1; srun list >/dev/null 2>&1; srun remove "$L2" >/dev/null 2>&1
echo "$L1 $FOREIGN1" | srun add >/dev/null 2>&1
check "лог аргументов не пуст (сценарии действительно шли)" "[ \$(wc -l < $T/argv.log) -gt 40 ]"
check "в аргументах нет ни наших, ни чужих UUID" "! grep -q -i -e '$OURS1' -e '$OURS2' -e '$FOREIGN1' -e '$FOREIGN2' -e '$FOREIGN3' $T/argv.log"
export RY007_XRAY_BIN="$T/xray"

echo
echo "итого: успешно $pass, провалено $failn"
[ "$failn" = 0 ]
