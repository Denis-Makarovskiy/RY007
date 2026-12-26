# Сервер RY007 (ядро)

FastAPI + SQLite (stdlib) + `cryptography`. Пакет `ry007/`, тесты `tests/`. Решения: [ADR-001](../docs/decisions/ADR-001-architecture.md), опора на Pipidaster: [ADR-002](../docs/decisions/ADR-002-reuse-from-pipidaster.md).

## Тесты

```
python3 -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt
python -m pytest -q
```

## Dev-сервер

```
python -m ry007.genkey keys/policy.pem         # ключ подписи политики (в git не попадает: *.pem в .gitignore)
cp .env.example .env                           # поправить значения; настоящий .env в git не кладём
set -a; . ./.env; set +a
RY007_DEV_ENDPOINTS=1 uvicorn --factory ry007.app:create_app --reload
```

`/dev/families` (создание семьи и родителя) работает только при `RY007_DEV_ENDPOINTS=1` и никогда при `RY007_ENV=prod`. Документация API — `/docs` (не в prod).

## Что есть

| Часть | Где |
|---|---|
| Время сервера (`clock.now()`, `clock.frozen()`) | `clock.py` |
| База, миграции `migrations/NNNN_*.sql` с контрольными суммами | `db.py`, `migrations.py` |
| Журнал аудита (кто, что, почему, `principle_ref`; только добавление, триггеры запрещают UPDATE/DELETE) | `audit.py` |
| `Idempotency-Key`: повтор даёт тот же ответ, тот же ключ с другим телом или путём — 409 | `idempotency.py`, `api_common.py` |
| Семья, родитель, подросток, устройство | `families.py`, `devices.py` |
| Вход родителя по Telegram initData (HMAC + срок) | `auth_parent.py`, заголовок `X-Telegram-Init-Data` |
| Привязка: код от родителя -> токен устройства (в БД только хеши) | `devices.py`, `api_device.py` |
| Меры (лестница, params, срок обязателен, истечение по `clock.now()`) | `measures.py` |
| Политика для телефона, подпись Ed25519 | `signing.py`, `GET /v1/device/policy`, `GET /v1/public-key` |
| Сигналы (строгие схемы, `untrusted_*`) | `schemas.py`, `signals.py`, `POST /v1/device/signals` |
| Состояние устройства («unknown», если данных нет или они старые) | `GET /v1/parent/devices/{id}/state` |
| Сервисный слой родителя (одна реализация для HTTP, бота и MCP; канал в аудите) | `parent_service.py` |
| Бот: логика апдейта без сети; транспорт (long polling) отдельно | `bot/handler.py`, `bot/transport.py` (`python -m ry007.bot`) |
| Уведомления: outbox, тексты, отправка через интерфейс `Sender` | `notify/outbox.py`, `notify/texts.py` |
| MCP (`/mcp`, Bearer-токен родителя), токены | `mcp/server.py`, `mcp/tools.py`, `mcp/tokens.py` |
| Журнал работы функций и сводка (в т.ч. функция `agent`: события работы агента) | `health.py` |
| Mini App родителя: раздача `/app/`, заголовки безопасности ([ADR-004](../docs/decisions/ADR-004-miniapp.md)) | `api_miniapp.py`, каталог `../miniapp/` |

Эндпоинты родителя (`/v1/parent/...`): `me`, `family/settings`, `devices`, `devices/enroll-codes`, `devices/{id}/revoke`, `devices/overview` (устройства с состоянием, для Mini App), `devices/{id}/state`, `measures` (создать, список активных, `{id}/revoke`), `signals`, `red-flags`, `ui-events` (события интерфейса Mini App); с ADR-017: `family/collect` (выключатели сбора доменов и связи), `family/night` (ночное окно), `devices/{id}/day?date=ГГГГ-ММ-ДД` (суточный отчёт в поясе семьи, не старше 31 суток). Устройства (`/v1/device/...`): `enroll`, `policy`, `signals`. Цель дня (ADR-019): `devices/{id}/day-goal` (GET: цель и прогресс за сегодня; POST: задать), `devices/{id}/day-goal/clear`, `devices/{id}/day-goal/mark`, `day-goal/claims/{id}/decide`. Итог по мерам (ADR-022): `devices/{id}/measures-report?date=ГГГГ-ММ-ДД` (24 часа до 09:00 по часам семьи).

Подписанная политика: `{key_id, version, server_time, envelope, signature}`. `envelope` — base64url байтов JSON; подпись Ed25519 над `b"ry007/policy/v1\n" + байты envelope`. `version` — хеш активного набора мер, поэтому меняется и при истечении меры. Если `show_reasons_to_teen=false`, поля `reason` в политике нет.

## Бот и MCP

Решение: [ADR-003](../docs/decisions/ADR-003-bot-and-mcp.md). Бот запускается отдельным процессом (`RY007_BOT_TOKEN` в окружении, база общая с веб-сервером): `python -m ry007.bot`. Команды: `/start` (создать семью), `/add_phone` (код привязки), `/status`, `/flags`, `/day` (итоги дня: `/day`, `/day вчера`, `/day 2026-12-14`), `/effect` (итог по мерам за сутки до 09:00: `/effect`, `/effect вчера`, `/effect 2026-12-14`, ADR-022; утром приходит сам), `/mcp_token`, `/advisor_token` (токен ИИ-помощника только для советов, ADR-016), `/mcp_revoke`, `/help`. Кнопки «Да» и «Нет» на карточке предложения ИИ приходят как `callback_query` (`adv:y|n:<uuid>`). Красные флажки и попытки обхода попадают в очередь уведомлений при приёме сигналов; бот отправляет их сам каждые 10 секунд (с ADR-013 каждый флажок идёт сразу, сводки нет). Красные флажки с телефона (ADR-013): события `red_flag` приходят обычным путём сигналов, переключатель семьи `POST /v1/parent/family/red-flags`, раздел политики `device.red_flags`, переменные `RY007_HELPLINE_PHONE`, `RY007_HELPLINE_LABEL`, `RY007_RED_FLAGS_PACKAGES`, флажки здоровья `red_flags_blind` и `red_flags_no_text`.

MCP: `POST /mcp` (streamable HTTP, `Authorization: Bearer <токен из /mcp_token>`). Инструменты: `devices_list`, `device_state`, `measures_list`, `measure_create`, `measure_revoke`, `signals_recent`, `red_flags_list`, `settings_get`, `settings_set`, `enroll_code_create`, а с ADR-016: `principles_list`, `principle_add`, `principle_update`, `advice_create`, `advice_list`, `precedents_list`, `precedent_delete`, а с ADR-017 `day_report(device_id, date?)` (обе роли); `settings_set` принимает ещё `collect_domains`, `collect_comms`, `night_start`, `night_end`. Изменяющие требуют `parent_confirmed=true`; токен роли `advisor` (`/advisor_token`) только читает и вызывает `advice_create`, на изменяющие отвечает `forbidden_role`. HTTP для Mini App: `GET/POST /v1/parent/principles`, `POST /v1/parent/principles/{id}`, `GET /v1/parent/precedents`, `POST /v1/parent/precedents/{id}/delete`, `GET /v1/parent/advice/{id}`; `POST /v1/parent/measures` принимает `principle_id` и `advice_id`. Цель дня (ADR-019): `day_goal_get` (обе роли), `day_goal_set`, `day_goal_clear`, `day_goal_mark` (только роль parent, `parent_confirmed=true`). Итог по мерам (ADR-022): `measures_report(device_id, date?)` (обе роли).

Общий дневной лимит на развлечения (ADR-023): мера `group_limit` (`target_kind=device`, `target` пустой; `params`: `minutes` 1–600, `redirect_package`, `auto_categories`, `packages` до 60, `exclude` до 30), не больше одной действующей на устройство (`409`). Ставит только родитель (`POST /v1/parent/measures`, MCP `measure_create`). В `measures` политики не входит: телефон получает раздел `device.group_limit` (14 суток семьи вперёд) и присылает события `group_limit_progress`, `group_limit_redirect` и `agent_event` `group_limit_install`. В списке мер есть `progress` за текущие сутки семьи (`data: unknown`, пока телефон ничего не прислал или нет доступа к статистике). Флажки здоровья: `group_limit_redirect_failed`, `group_limit_stale`.

Меру от имени ИИ создаёт только внутренний вызов `measures.create(..., created_by="ai")`; HTTP-входа нет.

## Петля обратной связи

Что измеряем (таблица `feature_event`, сводка `health.summary()`, флажки `health.flags()` — функции для администратора, HTTP пока нет):

- **Признак работы:** успех и сбой с причиной для `enroll` (`enroll_code_invalid`, `enroll_code_expired`, `enroll_replay_refused`, `rate_limited`), `policy` (`no_token`, `invalid_token`, `device_revoked`, `signing_key_missing`), `signals` (число принятых событий, отказы). Состояние устройства: «unknown» отличается от «ok».
- **Бот, MCP, уведомления** (`bot`, `mcp`, `notify` в `feature_event`; `health.summary()` отдаёт `success_reasons` по командам и инструментам, `notifications` по состояниям очереди): флажки `notifications_stuck`, `notifications_dead`, `bot_error_rate_high`, `mcp_error_rate_high`. Подробно в ADR-003.
- **Признак использования:** воронка привязки (выдано кодов, использовано, истекло неиспользованным), принято сигналов, число активных устройств.
- **Признак неудобства:** доля отказов привязки, брошенные коды, повторы привязки.
- **Сигнал нам (флажки, без тревоги родителям):** `enroll_failure_rate_high` (от 5 попыток, больше половины отказов), `silent_devices` (активное устройство молчит больше суток), `enroll_codes_abandoned`.
- **Срок проверки:** через 3 и 7 суток после первой выкатки, затем раз в 14. Успех: привязка проходит с первого раза, молчащих устройств нет.

## Mini App

Статика раздаётся по `/app/` (каталог `../miniapp/`, переопределяется `RY007_MINIAPP_DIR`) с CSP, `nosniff` и `Referrer-Policy: no-referrer`; `mock/` не отдаётся при `RY007_ENV=prod`. Интерфейс шлёт лёгкие события (`screen_opened`, `measure_created`, `measure_revoked`, `enroll_code_shown`, `settings_changed`, `form_abandoned`, `error` с кодом) на `POST /v1/parent/ui-events` (до 20 в пакете, `RY007_UI_EVENTS_PER_MINUTE` пакетов в минуту на родителя; лишние поля — 422). Сервер пишет их в `feature_event` (функция `miniapp`); `health.summary()["miniapp"]` отдаёт открытия экранов, созданные и снятые меры, брошенные формы, ошибки по кодам, флажок `miniapp_error_rate_high`. Подробно в ADR-004.

## Допущения (`RY007-ASSUMPTION` в коде)

Срок меры не больше 30 суток; код привязки живёт 15 минут; initData принимается на каждом запросе не старше 24 часов (без сессий); состояние старше 30 минут — «unknown»; диапазоны параметров замедления и паузы; повтор привязки тем же ключом выдаёт новый токен только до первого обращения устройства и не дольше 10 минут; родитель принадлежит одной семье.

## Сбор данных v2 (ADR-017)

События телефона `app_session`, `screen`, `lifecycle`, `net_usage`, `call`, `sms`, `msg_count` и новые поля `device_state` (`timezone`, `charging_source`, `headphones`, `comms`, `collect`) приходят обычным `POST /v1/device/signals`; у любого события может быть `event_id` (UUID v4): повтор отбрасывается, в здоровье это `signals`/`duplicate_dropped`. Выключенный сбор: `net_usage` при `collect_domains=0`, `call`, `sms`, `msg_count` при `collect_comms=0` не сохраняются (`collect`/`dropped_disabled:<тип>`). Раздел подписанной политики `device.collect = {domains, comms}`. Подробные события хранятся 30 суток (ленивая уборка раз в сутки на семью). Модули: `collect.py`, `silence.py` (причины молчания), `day.py` (отчёт дня), `system_apps.py`. Флажки здоровья: `collect_sessions_missing`, `collect_dupes_high`, `collect_silence_unknown`. Векторы политики: `python agent/tools/gen_policy_vectors.py` (есть `collect_off`, `bad_collect_section`).

Цель дня (ADR-019): `server/ry007/day_goal.py`, миграция `0016_day_goal.sql`. Раздел политики `device.day_goal` есть только в день из `weekdays`; события телефона `goal_progress`, `goal_unlock`, `goal_gate`, `goal_claim`, `goal_completed`; бот: `/goal` и кнопки «Засчитать» / «Нет» (`gc:y|n:<id>`); флажки здоровья `day_goal_progress_stale`, `day_goal_activity_unknown`.
