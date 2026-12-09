# miniapp

Telegram Mini App родителя: устройства семьи, меры, красные флажки, привязка телефона, настройки. Решение: [ADR-004](../docs/decisions/ADR-004-miniapp.md). Чистые HTML/CSS/JS, без сборки.

## Посмотреть в мок-режиме (без Telegram и без сервера API)

Нужен только сервер, который раздаёт статику (или любой статический сервер на `localhost`):

```
cd server && python -m uvicorn --factory ry007.app:create_app --port 8000
# открыть http://localhost:8000/app/?mock=1
```

Параметры мока (только `localhost` и `127.0.0.1`): `?mock=1` — данные из `mock/*.json`; `&theme=dark|light`; `&mock_net_fail=1` — первый запрос создания меры обрывается сетью (проверка повтора с тем же ключом). Журнал запросов мока — `window.__mockLog`. Все имена и пакеты в `mock/` выдуманы.

## Как устроено

| Файл | Что |
|---|---|
| `index.html` | оболочка; скрипт только `js/main.js` (модуль) |
| `js/main.js` | маршрутизатор по hash, вкладки, брошенные формы, события интерфейса |
| `js/api.js` | запросы к `/v1/parent/*`: заголовок `X-Telegram-Init-Data`, `Idempotency-Key`, повтор при сбое сети |
| `js/mock.js` | мок сервера в памяти страницы |
| `js/telegram.js` | WebApp SDK, темы Telegram (`themeParams` через CSSOM), режим разработки |
| `js/events.js` | события интерфейса -> `POST /v1/parent/ui-events` (без персональных данных) |
| `js/util.js` | `h()` строит DOM только текстовыми узлами (без `innerHTML`), время сервера, часовой пояс семьи |
| `js/labels.js` | тексты |
| `js/screens/*` | главная, устройство, новая мера (форма и подтверждение), добавить телефон, настройки |

Сервер раздаёт каталог по `/app/` с `Content-Security-Policy` (без inline-скриптов и стилей) и другими заголовками безопасности. Наружу выходят только `index.html`, `css/`, `js/`, `mock/` (не в prod).

## Тесты

Сервер: `cd server && python -m pytest -q` (раздача, заголовки, `devices/overview`, `ui-events`).

Сквозной тест в мок-режиме (Playwright, Chromium, без `@playwright/test`):

```
cd miniapp && npm install --no-save playwright && npx playwright install chromium
RY007_PYTHON=/путь/к/venv/bin/python node tests/run.js
```

Тест сам поднимает сервер, проходит главную -> устройство -> новая мера -> подтверждение, проверяет «Неизвестно», пустую причину, вывод фрагмента флажка как текста, повтор с тем же ключом, отсутствие ошибок консоли и нарушений CSP, и кладёт скриншоты при ширине 390 px в `/tmp/ry007-shots/` (`RY007_SHOTS`).
