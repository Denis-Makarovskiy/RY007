#!/usr/bin/env bash
# Клиенты RY007 на общем сервере Xray: добавить, убрать, показать. НЕ разрушающий.
# Решение: ADR-008 п. 7, процедура и риски: docs/deploy.md (раздел про VPN).
#
#   ry007_clients.sh [--dry-run] [--config ПУТЬ] [--state-dir КАТАЛОГ] [--backup-dir КАТАЛОГ] [--xray ПУТЬ] list
#   ry007_clients.sh [--dry-run] ... add              # stdin: ОДНА строка «ry007-<12 hex> <uuid>»
#   ry007_clients.sh [--dry-run] ... apply [--prune]  # stdin: строки «метка uuid» (вывод `ry007.vpn_admin export-clients`)
#   ry007_clients.sh [--dry-run] ... remove МЕТКА     # метка не секрет, UUID не нужен
#   ry007_clients.sh [--dry-run] ... sync             # вернуть в конфигурацию клиентов из нашего реестра (если чужой скрипт заменил список)
#   ry007_clients.sh ... verify                       # реестр и конфигурация согласованы, xray принимает файл
#
# Правила (проверяются тестами deploy/vpn/tests/test-ry007-clients.sh):
#  1. Меняются ТОЛЬКО клиенты с меткой (email) на «ry007-». Все остальные записи (клиенты другого продукта, точки входа, ключи
#     Reality, маршрутизация) остаются как были: до и после сравниваются в компактной сериализации; расхождение — отказ без записи.
#     Файл пишется через jq с его обычным отступом; для файла, созданного jq (как у сервера Pipidaster), добавление и удаление нашего
#     клиента возвращает файл побайтно прежним (тест).
#  2. Перед записью: резервная копия, xray run -test на новом файле. Не прошёл — прежний файл не тронут.
#  3. После перезапуска Xray должен быть active; иначе возврат копии и повторный перезапуск.
#  4. UUID читаются только из stdin (не из аргументов и не с терминала), в аргументы ЛЮБЫХ команд (jq, cp, mv...) и на экран не
#     попадают, в сообщениях их нет: данные с UUID передаются в jq через --slurpfile <(...) или stdin (тест с логом аргументов).
#  5. --dry-run ничего не пишет и не перезапускает, печатает план.
#  7. Согласованность проверяется ПО КАЖДОМУ VLESS-входу отдельно (на общем сервере их два: список клиентов один и тот же):
#     каждый клиент реестра должен быть в каждом входе с тем же UUID. Нет в одном входе — sync добавляет только туда.
#     Метка с другим UUID в любом входе (или в реестре) — отказ без записи, команда завершается с ошибкой.
#  6. Свой реестр (state-dir/clients.json, 0600) — источник правды для sync: чужой скрипт может заменить весь список клиентов
#     в конфигурации, sync возвращает наших.
set -euo pipefail
{ set +x; } 2>/dev/null   # xtrace вывел бы секреты

PREFIX="ry007-"
CONFIG="${RY007_XRAY_CONFIG:-/etc/pipidaster-vpn/config.json}"
STATE_DIR="${RY007_VPN_STATE_DIR:-/etc/ry007-vpn}"
BACKUP_DIR="${RY007_VPN_BACKUP_DIR:-/var/backups/ry007-vpn}"
XRAY_BIN="${RY007_XRAY_BIN:-/opt/pipidaster-vpn/xray/current/xray}"
XRAY_UNIT="${RY007_XRAY_UNIT:-pipidaster-vpn-xray.service}"
RELOAD_CMD="${RY007_RELOAD_CMD:-}"        # по умолчанию systemctl restart "$XRAY_UNIT"; в тестах подменяется
ACTIVE_CMD="${RY007_ACTIVE_CMD:-}"        # по умолчанию systemctl is-active --quiet "$XRAY_UNIT"
LOCK_FILE="${RY007_VPN_LOCK:-/run/lock/ry007-vpn-clients.lock}"
KEEP_BACKUPS="${RY007_VPN_KEEP_BACKUPS:-20}"
DRY=0
LAST_BACKUP=""
CONFIG_CHANGED=0
BASE_SUM=""

die() { echo "ОШИБКА: $*" >&2; exit 1; }
warn() { echo "ВНИМАНИЕ: $*" >&2; }
plan() { echo "[dry-run] $*"; }

# ------------------------------------------------------------------ разбор ключей
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1; shift;;
    --config) CONFIG="${2:?--config ПУТЬ}"; shift 2;;
    --state-dir) STATE_DIR="${2:?--state-dir КАТАЛОГ}"; shift 2;;
    --backup-dir) BACKUP_DIR="${2:?--backup-dir КАТАЛОГ}"; shift 2;;
    --xray) XRAY_BIN="${2:?--xray ПУТЬ}"; shift 2;;
    -h|--help) sed -n 2,22p "$0"; exit 0;;
    *) break;;
  esac
done
CMD="${1:-}"
if [ $# -gt 0 ]; then shift; fi
[ -n "$CMD" ] || die "нужна команда: list | add | apply | remove | sync | verify (см. --help)"

command -v jq >/dev/null 2>&1 || die "нужен jq"
[ -f "$CONFIG" ] || die "нет файла конфигурации Xray: $CONFIG"

REGISTRY="$STATE_DIR/clients.json"
UUID_RE='^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
LABEL_RE='^ry007-[0-9a-f]{12}$'

valid_uuid() { [[ "$1" =~ $UUID_RE ]]; }
valid_label() { [[ "$1" =~ $LABEL_RE ]]; }

# ------------------------------------------------------------------ вспомогательное
# VLESS-входы со списком клиентов. Остальные (например, api-in) не трогаем.
JQ_VLESS='(.inbounds[]? | select(.protocol=="vless" and ((.settings.clients|type)=="array")))'

foreign_snapshot() { # всё содержимое без наших клиентов: компактная сериализация для сравнения до и после
  jq -c --arg p "$PREFIX" '
    (.inbounds) |= map(if (.protocol=="vless" and ((.settings.clients|type)=="array"))
                       then .settings.clients |= map(select(((.email // "")|startswith($p))|not)) else . end)' "$1"
}

own_labels() { jq -r --arg p "$PREFIX" '[ '"$JQ_VLESS"' | .settings.clients[] | (.email // "") | select(startswith($p)) ] | unique | .[]' "$1"; }
foreign_count() { jq --arg p "$PREFIX" '[ '"$JQ_VLESS"' | .settings.clients[] | select(((.email // "")|startswith($p))|not) ] | length' "$1"; }
inbound_count() { jq '[ '"$JQ_VLESS"' ] | length' "$1"; }

# jq с JSON-массивом $1 как $reg[0]. Данные идут через --slurpfile <(...): в argv попадает только /dev/fd/N, а не UUID.
jq_reg() { local reg="$1"; shift; jq --slurpfile reg <(printf '%s\n' "$reg") "$@"; }

# Расхождения реестра ($1, JSON [{label,user_id}]) с каждым VLESS-входом конфигурации $2.
# Строки «missing<TAB>вход<TAB>метка» и «mismatch<TAB>вход<TAB>метка». UUID не печатается.
inbound_diff() {
  jq_reg "$1" -r '
    $reg[0] as $r
    | [ (.inbounds // []) | to_entries[] | select(.value.protocol=="vless" and ((.value.settings.clients|type)=="array")) ] as $ins
    | $ins[] | (.value.tag // ("#" + (.key|tostring))) as $t | .value.settings.clients as $cl
    | $r[] | . as $a
    | ( [ $cl[] | select(.email == $a.label) ] ) as $m
    | if ($m|length)==0 then "missing\t\($t)\t\($a.label)"
      elif ($m | any(.[]; ((.id // "")|ascii_downcase) != $a.user_id)) then "mismatch\t\($t)\t\($a.label)"
      else empty end' "$2"
}

lock() {
  if [ "$DRY" = 1 ]; then return 0; fi
  mkdir -p "$(dirname "$LOCK_FILE")" 2>/dev/null || true
  exec 9>"$LOCK_FILE" || die "не могу открыть замок $LOCK_FILE"
  flock -n 9 || die "другая операция с клиентами RY007 уже идёт (замок $LOCK_FILE)"
}

load_registry() { # JSON реестра; нет файла — []
  if [ -f "$REGISTRY" ]; then
    jq -c 'if type=="array" then . else error("реестр не массив") end' "$REGISTRY" || die "реестр $REGISTRY повреждён"
  else echo '[]'; fi
}

save_registry() { # stdin -> реестр (0600), с копией прежнего
  # Возврат 1 с сообщением (не die): вызывающий после записи конфигурации должен успеть вернуть согласованность.
  if [ "$DRY" = 1 ]; then cat >/dev/null; return 0; fi
  (umask 077; mkdir -p "$STATE_DIR" && cat > "$REGISTRY.new") || { warn "не могу записать реестр $REGISTRY.new"; return 1; }
  jq -e 'type=="array" and all(.[]; (.label|test("^ry007-[0-9a-f]{12}$")) and (.user_id|type=="string"))' "$REGISTRY.new" >/dev/null 2>&1 \
    || { rm -f "$REGISTRY.new"; warn "внутренняя ошибка реестра"; return 1; }
  chmod 600 "$REGISTRY.new" || return 1
  if [ -f "$REGISTRY" ]; then cp -p "$REGISTRY" "$REGISTRY.prev" || return 1; fi
  mv -f "$REGISTRY.new" "$REGISTRY" || { warn "не могу заменить реестр $REGISTRY"; return 1; }
}

do_backup() { # копия текущей конфигурации; хранится KEEP_BACKUPS наших копий
  (umask 077; mkdir -p "$BACKUP_DIR")
  LAST_BACKUP="$BACKUP_DIR/config.json.$(date -u +%Y%m%dT%H%M%S).$$"
  (umask 077; cp -p "$CONFIG" "$LAST_BACKUP")
  # ротация: только наши файлы config.json.* в нашем каталоге
  # shellcheck disable=SC2012
  ls -1t "$BACKUP_DIR"/config.json.* 2>/dev/null | tail -n +"$((KEEP_BACKUPS+1))" | xargs -r rm -f
}

xray_test() { # файл -> 0, если xray принимает; вывод глушим (в нём могут быть ключи)
  [ -x "$XRAY_BIN" ] || die "не найден исполняемый xray: $XRAY_BIN (задайте --xray)"
  "$XRAY_BIN" run -test -config "$1" -format json >/dev/null 2>&1
}

reload_xray() {
  if [ -n "$RELOAD_CMD" ]; then bash -c "$RELOAD_CMD" >/dev/null 2>&1; else systemctl restart "$XRAY_UNIT"; fi
}
is_active() {
  if [ -n "$ACTIVE_CMD" ]; then bash -c "$ACTIVE_CMD" >/dev/null 2>&1; else systemctl is-active --quiet "$XRAY_UNIT"; fi
}
wait_active() { local _; for _ in 1 2 3 4 5 6 7 8 9 10; do if is_active; then return 0; fi; sleep "${RY007_WAIT_STEP:-1}"; done; return 1; }

# Записать новую конфигурацию из файла $1 вместо $CONFIG: проверки, копия, перезапуск, откат.
commit_config() {
  local new="$1" before after
  LAST_BACKUP=""; CONFIG_CHANGED=0
  before="$(foreign_snapshot "$CONFIG")"; after="$(foreign_snapshot "$new")"
  if [ "$before" != "$after" ]; then rm -f "$new"; die "проверка: чужие записи изменились бы; ничего не записано (ошибка скрипта, сообщите)"; fi
  if ! xray_test "$new"; then rm -f "$new"; die "xray run -test отверг новую конфигурацию; прежняя не тронута"; fi
  if cmp -s "$new" "$CONFIG"; then rm -f "$new"; echo "конфигурация не изменилась, перезапуск не нужен"; return 0; fi
  do_backup
  chmod --reference="$CONFIG" "$new" 2>/dev/null || true
  chown --reference="$CONFIG" "$new" 2>/dev/null || true
  # общего замка с чужим скриптом нет: сверяем с тем, на чём считали
  if [ -n "$BASE_SUM" ] && [ "$(sha256sum < "$CONFIG")" != "$BASE_SUM" ]; then rm -f "$new"; die "конфигурацию изменил кто-то другой во время работы; повторите команду"; fi
  mv -f "$new" "$CONFIG"
  CONFIG_CHANGED=1
  if ! reload_xray || ! wait_active; then
    warn "Xray не поднялся с новой конфигурацией, возвращаю копию"
    cp -p "$LAST_BACKUP" "$CONFIG"
    reload_xray || true
    die "применение остановлено, прежняя конфигурация возвращена (журнал: journalctl -u $XRAY_UNIT)"
  fi
  echo "конфигурация применена, Xray работает; перезапуск прервал текущие соединения (и других продуктов тоже)"
}

new_tmp() { (umask 077; mktemp "$(dirname "$CONFIG")/.ry007-clients.XXXXXX" 2>/dev/null || mktemp); }

# jq-фильтр (запускать через jq_reg): добавить клиентов $reg[0] (JSON [{label,user_id}]) в каждый VLESS-вход, где метки ещё нет.
# Данные не в --arg/--argjson: аргументы видны в /proc/*/cmdline.
add_filter() {
  cat <<'JQ'
$reg[0] as $add
| (.inbounds) |= map(
    if (.protocol=="vless" and ((.settings.clients|type)=="array")) then
      .settings.clients as $cur
      | .settings.clients += [ $add[] | select(. as $a | ($cur | any(.[]; .email == $a.label)) | not)
                                | {id:.user_id, flow:"xtls-rprx-vision", email:.label} ]
    else . end)
JQ
}

# ------------------------------------------------------------------ команды
cmd_list() {
  echo "клиентов RY007 в конфигурации Xray:"; local n=0 l
  while IFS= read -r l; do if [ -n "$l" ]; then echo "  $l"; n=$((n+1)); fi; done < <(own_labels "$CONFIG")
  if [ "$n" -eq 0 ]; then echo "  (нет)"; fi
  echo "чужих клиентов (не трогаем, не показываем): $(foreign_count "$CONFIG")"
  echo "VLESS-входов: $(inbound_count "$CONFIG")"
  echo "в реестре RY007: $(load_registry | jq length)"
}

# Читает из stdin строки «метка uuid», печатает JSON [{label,user_id}]; значения не выводит. $1 — максимум строк (0 — без предела).
read_pairs() {
  local max="$1" line label uid extra n=0 out='[]'
  if [ -t 0 ]; then die "$CMD читает «метка uuid» из stdin (UUID секретен, в аргументы и с терминала не передаётся)"; fi
  while IFS= read -r line || [ -n "$line" ]; do
    if [ -z "${line//[[:space:]]/}" ]; then continue; fi
    n=$((n+1))
    label=""; uid=""; extra=""
    read -r label uid extra <<<"$line" || true
    if [ -n "$extra" ] || ! valid_label "$label" || ! valid_uuid "$uid"; then die "строка №$n: ожидается «ry007-<12 hex> <uuid>»"; fi
    if [ "$max" != 0 ] && [ "$n" -gt "$max" ]; then die "ожидалась одна строка"; fi
    out="$(RY007_L="$label" RY007_U="$(tr 'A-F' 'a-f' <<<"$uid")" jq -c '. + [{label:env.RY007_L, user_id:env.RY007_U}]' <<<"$out")"
  done
  if [ "$n" -eq 0 ]; then die "пустой ввод"; fi
  printf '%s\n' "$out"
}

check_no_uuid_clash() { # $1 — JSON новых; тот же UUID у чужого клиента — отказ
  local clash
  clash="$(jq_reg "$1" -r --arg p "$PREFIX" '
    $reg[0] as $add
    | [ '"$JQ_VLESS"' | .settings.clients[] | select(((.email // "")|startswith($p))|not) | (.id|ascii_downcase) ] as $foreign
    | [ $add[] | select(.user_id as $u | $foreign | index($u)) | .label ] | .[]' "$CONFIG")"
  if [ -n "$clash" ]; then die "UUID клиента $clash совпал с чужим клиентом; ничего не изменено"; fi
}

# Отказ без записи, если метка из $1 (JSON [{label,user_id}]) уже есть с ДРУГИМ UUID в реестре или в любом VLESS-входе.
# Иначе конфигурация и реестр разошлись бы (или клиент в одном входе работал бы не с тем UUID). UUID не печатается.
check_additions() {
  local pairs="$1" bad="" kind t l
  while IFS= read -r l; do if [ -n "$l" ]; then bad+=" $l(реестр)"; fi; done < <(
    jq_reg "$pairs" -r '. as $r | $reg[0][] | select(. as $a | $r | any(.[]; .label==$a.label and .user_id != $a.user_id)) | .label' <<<"$(load_registry)")
  while IFS=$'\t' read -r kind t l; do
    if [ "$kind" = mismatch ]; then bad+=" $l(вход $t)"; fi
  done < <(inbound_diff "$pairs" "$CONFIG")
  if [ -n "$bad" ]; then die "уже есть с другим UUID:$bad; ничего не записано; для замены сначала remove (или разберите расхождение вручную)"; fi
}

# Конфигурация уже записана, а реестр записать не удалось: вернуть прежнюю конфигурацию (в том же замке) или сказать, как.
restore_after_registry_failure() {
  if [ "$CONFIG_CHANGED" = 1 ] && [ -n "$LAST_BACKUP" ]; then
    warn "реестр не записан после изменения конфигурации; возвращаю копию"
    if cp -p "$LAST_BACKUP" "$CONFIG" && reload_xray && wait_active; then
      die "реестр $REGISTRY не записан; прежняя конфигурация возвращена из копии; исправьте причину и повторите команду"
    fi
    die "реестр $REGISTRY не записан И вернуть конфигурацию не удалось. Вручную (root): cp -p $LAST_BACKUP $CONFIG && systemctl restart $XRAY_UNIT; затем ry007-clients verify"
  fi
  die "реестр $REGISTRY не записан; конфигурация не менялась; исправьте причину и повторите команду"
}

apply_additions() { # $1 — JSON [{label,user_id}] -> конфигурация, затем реестр
  local pairs="$1" new reg n_new d
  if [ "$(inbound_count "$CONFIG")" -eq 0 ]; then die "в конфигурации нет VLESS-входов с клиентами"; fi
  check_no_uuid_clash "$pairs"
  check_additions "$pairs"
  BASE_SUM="$(sha256sum < "$CONFIG")"
  d="$(inbound_diff "$pairs" "$CONFIG")"
  n_new=0; if [ -n "$d" ]; then n_new="$(grep -c '^missing' <<<"$d" || true)"; fi
  new="$(new_tmp)"
  jq_reg "$pairs" "$(add_filter)" "$CONFIG" > "$new" || { rm -f "$new"; die "jq не смог собрать конфигурацию"; }
  reg="$(jq_reg "$pairs" -c '. as $r | $r + [ $reg[0][] | select(.label as $l | ($r|any(.[]; .label==$l))|not) ]' <<<"$(load_registry)")"
  if [ "$DRY" = 1 ]; then
    plan "добавить записей клиентов RY007 (вход × метка): $n_new (метки: $(jq -r '[.[].label]|join(", ")' <<<"$pairs"))"
    if [ -n "$d" ]; then plan "по входам: $(awk -F'\t' '$1=="missing"{c[$2]++} END{for(k in c) printf "%s=%d ", k, c[k]}' <<<"$d")"; fi
    plan "чужих клиентов, которые не меняются: $(foreign_count "$CONFIG"); проверка xray run -test; копия; перезапуск $XRAY_UNIT"
    rm -f "$new"; return 0
  fi
  commit_config "$new"
  save_registry <<<"$reg" || restore_after_registry_failure
}

remove_label() {
  local label="$1" new reg_before
  if ! valid_label "$label"; then die "метка должна иметь вид ry007-<12 hex>; чужие записи этим скриптом не удаляются"; fi
  if ! own_labels "$CONFIG" | grep -qx "$label" && ! load_registry | jq -e --arg l "$label" 'any(.[]; .label==$l)' >/dev/null; then
    die "клиента $label нет ни в конфигурации, ни в реестре"
  fi
  BASE_SUM="$(sha256sum < "$CONFIG")"
  new="$(new_tmp)"
  jq --arg l "$label" '(.inbounds) |= map(if (.protocol=="vless" and ((.settings.clients|type)=="array")) then .settings.clients |= map(select(.email != $l)) else . end)' "$CONFIG" > "$new"
  if [ "$DRY" = 1 ]; then plan "убрать клиента $label (чужие не меняются), xray run -test, копия, перезапуск $XRAY_UNIT"; rm -f "$new"; return 0; fi
  # из реестра убираем первым: при сбое лучше лишний клиент в конфигурации (его покажет verify), чем воскрешение отозванного
  reg_before="$(load_registry)"
  load_registry | jq -c --arg l "$label" 'map(select(.label != $l))' | save_registry || { rm -f "$new"; die "реестр не записан; конфигурация не менялась"; }
  if ! ( commit_config "$new" ); then
    printf '%s\n' "$reg_before" | save_registry || warn "реестр не удалось вернуть; запустите verify"
    exit 1
  fi
  echo "убран $label"
}

cmd_add() { lock; apply_additions "$(read_pairs 1)"; }

cmd_apply() {
  local prune=0 pairs gone l
  while [ $# -gt 0 ]; do case "$1" in --prune) prune=1; shift;; *) die "apply: неизвестный аргумент $1";; esac; done
  lock
  pairs="$(read_pairs 0)"
  if [ "$(jq '[.[].label] | length != (unique|length)' <<<"$pairs")" = true ]; then die "в потоке повторяется метка"; fi
  check_additions "$pairs"   # отказ до любых записей, в том числе до prune
  if [ "$prune" = 1 ]; then
    # убрать наши метки из реестра, которых нет в потоке (пустой поток отвергнут в read_pairs)
    gone="$(jq_reg "$pairs" -r '($reg[0]|map(.label)) as $keep | .[] | select(.label as $l | ($keep|index($l))|not) | .label' <<<"$(load_registry)")"
    for l in $gone; do remove_label "$l"; done
  fi
  apply_additions "$pairs"
}

cmd_remove() {
  if [ $# -ne 1 ]; then die "remove МЕТКА"; fi
  lock; remove_label "$1"
}

cmd_sync() {
  local reg d kind t l
  lock
  reg="$(load_registry)"
  if [ "$(jq length <<<"$reg")" -eq 0 ]; then echo "реестр пуст, синхронизировать нечего"; return 0; fi
  check_additions "$reg"   # метка с другим UUID в любом входе — отказ, ничего не пишем
  d="$(inbound_diff "$reg" "$CONFIG")"
  if [ -z "$d" ]; then echo "все клиенты RY007 из реестра на месте во всех VLESS-входах"; return 0; fi
  while IFS=$'\t' read -r kind t l; do warn "во входе $t не хватает клиента $l (вероятно, список заменил другой скрипт)"; done <<<"$d"
  apply_additions "$reg"
}

cmd_verify() {
  local rc=0 l kind t reg
  reg="$(load_registry)"
  while IFS=$'\t' read -r kind t l; do
    case "$kind" in
      missing) echo "в реестре есть $l, а во входе $t нет (запустите sync)"; rc=1;;
      mismatch) echo "во входе $t клиент $l с другим UUID, чем в реестре (sync откажет; разберите вручную)"; rc=1;;
    esac
  done < <(inbound_diff "$reg" "$CONFIG")
  while IFS= read -r l; do
    if [ -z "$l" ]; then continue; fi
    if ! jq -e --arg l "$l" 'any(.[]; .label==$l)' <<<"$reg" >/dev/null; then echo "в конфигурации есть $l, а в реестре нет"; rc=1; fi
  done < <(own_labels "$CONFIG")
  if [ "$(inbound_count "$CONFIG")" -eq 0 ]; then echo "нет VLESS-входов"; rc=1; fi
  if ! xray_test "$CONFIG"; then echo "xray run -test отверг текущую конфигурацию"; rc=1; fi
  if [ "$rc" = 0 ]; then echo "verify: согласовано (VLESS-входов: $(inbound_count "$CONFIG"), клиентов RY007 в реестре: $(jq length <<<"$reg"), чужих клиентов: $(foreign_count "$CONFIG"))"; fi
  return "$rc"
}

case "$CMD" in
  list) cmd_list;;
  add) cmd_add;;
  apply) cmd_apply "$@";;
  remove) cmd_remove "$@";;
  sync) cmd_sync;;
  verify) cmd_verify;;
  *) die "неизвестная команда: $CMD";;
esac
