# ADR-014. Защита от сброса: вход через Google вместо ввода числового ID

Статус: принято (2026-12-10). Дополняет ADR-010 и ADR-012 (п. 8).

**Контекст.** Владелец: «сделай нормальную авторизацию через Google, как в Pipidaster: там я никакого кода не указываю, просто нажал и всё».
Искать числовой ID аккаунта через People API слишком сложно.

**Решение.**
1. В Mini App («Настройки», «Защита от сброса») кнопка «Войти через Google». Сервер выдаёт одноразовую ссылку (`POST /v1/parent/family/frp-google-link`,
   билет на 10 минут, не больше 10 в час на родителя), Mini App открывает её во внешнем браузере (`Telegram.WebApp.openLink`).
2. `GET /v1/public/frp/google/start` → вход Google (OpenID Connect, код авторизации, PKCE S256, `openid email`, `prompt=select_account`).
   `GET /v1/public/frp/google/callback` меняет код на `id_token`, проверяет подпись RS256 по JWKS Google, `iss`, `aud`, `exp`, `iat`, `nonce`,
   `email_verified`, `sub` (5–30 цифр), и добавляет `sub` в `family_frp_account` (до 5, без повторов). Дальше всё как в ADR-012: ID идёт в
   подписанную политику `device.frp_accounts`.
3. Безопасность: в БД только хеш билета; секрет PKCE выводится из билета и не хранится; первый браузер получает cookie-метку, чужой браузер
   не завершит вход и не сожжёт билет; билет гасится до запроса в Google; токены Google не хранятся; почта хранится только скрытой
   (`d***@gmail.com`) для экрана родителя; в аудит и журналы не идут ни ID, ни почта, ни секрет клиента.
4. Настройка сервера: `RY007_GOOGLE_OAUTH_CLIENT_ID`, `RY007_GOOGLE_OAUTH_CLIENT_SECRET` (клиент OAuth «Веб-приложение» в Google Cloud) и https-адрес
   (`RY007_PUBLIC_URL` или из `RY007_MINIAPP_URL`). Адрес возврата в Google Cloud: `<адрес>/v1/public/frp/google/callback`. Без настройки
   кнопки нет, остаётся ввод ID вручную (он же остаётся запасным путём под «Ввести ID вручную»).

**RY007-ASSUMPTION** (как у Pipidaster): числовой `sub` Google — та строка, которую ждёт `setFactoryResetProtectionAccounts`. Проверяется на телефоне:
агент читает политику обратно и сообщает `frp: on`.
