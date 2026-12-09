# Установка агента по QR (владелец устройства)

Агент становится владельцем устройства (Device Owner) только при первой настройке телефона, до входа в аккаунт Google. На
телефоне, который уже настроен, нужен сброс к заводским настройкам (данные пропадут). Решение и причины — [ADR-005](decisions/ADR-005-agent-core.md).

**В репозитории нет адресов сервера, ссылок на APK и контрольных сумм.** Они подставляются при выдаче телефона.

## Что нужно заранее

1. Подписанный APK агента (`org.ry007.agent`), выложенный по https-адресу, который телефон откроет при настройке (после первого экрана настройки у телефона уже есть Wi-Fi: его можно передать в QR).
2. Адрес сервера RY007 (https).
3. Отпечаток публичного ключа подписи политик (**обязателен для боевой сборки**: закрепляет ключ сервера ещё до привязки, иначе подмена адреса сервера в QR обошла бы подпись; ADR-006). Получить:

```
curl -s https://HOST/v1/public-key | python3 -c "import sys,json,base64,hashlib; k=json.load(sys.stdin)['public_key']; print(hashlib.sha256(base64.urlsafe_b64decode(k+'='*(-len(k)%4))).hexdigest())"
```

## Сборка JSON для QR

```
python agent/tools/make_provisioning_json.py \
  --apk-url https://HOST/ry007-agent.apk --apk-file ./app-release.apk \
  --server-url https://HOST --key-sha256 <64 hex> [--wifi-ssid ИМЯ --wifi-password ПАРОЛЬ] > qr.json
```

Без `--key-sha256` скрипт откажется собирать боевой QR. Для **отладочной** сборки агента отпечаток можно пропустить явным флагом
`--debug-build-no-key`; боевая сборка такой QR отвергнет при привязке (`pin_required`: «В QR нет отпечатка ключа сервера»).

Шаблон результата (значения в угловых скобках подставляются скриптом):

```json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": "org.ry007.agent/org.ry007.agent.dpc.AgentAdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": "<https-адрес APK>",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM": "<SHA-256 файла APK, base64url без заполнения>",
  "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": false,
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
  "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE": {
    "org.ry007.agent.SERVER_URL": "<https-адрес сервера>",
    "org.ry007.agent.PUBLIC_KEY_SHA256": "<отпечаток ключа подписи, 64 hex>"
  }
}
```

Ключ `org.ry007.agent.PUBLIC_KEY_SHA256` обязателен в боевом QR; необязательные ключи extras: `org.ry007.agent.LOCATION_INTERVAL_MINUTES` (период геолокации; нет ключа — выключено),
`org.ry007.agent.DEV_ALLOW_DEBUGGING=1` (**только для разработки**: оставляет отладку по USB; боевой QR его не содержит).

Контрольная сумма считается от того APK, который лежит по ссылке. Изменили APK — пересоберите QR.

## Установка

1. Сброс телефона к заводским настройкам (если он уже настроен).
2. На первом экране («Добро пожаловать») 6 раз коснуться экрана в одном месте. Телефон предложит отсканировать QR.
3. Отсканировать QR из `qr.json` (любым генератором QR). Телефон скачает агент, проверит контрольную сумму, назначит его владельцем.
4. Дальше обычная первичная настройка. Открыть приложение RY007: подросток читает условия, нажимает «Согласен», вводит код привязки (родитель берёт его в Mini App: «Добавить телефон»).
5. Включить вручную то, что система не даёт выдать владельцу (экран состояния покажет список): доступ к статистике использования; на Xiaomi — «Автозапуск» и «Без ограничений» в батарее.

## Для разработки без QR (эмулятор, отладочный телефон без аккаунтов)

```
adb shell dpm set-device-owner org.ry007.agent/.dpc.AgentAdminReceiver
```

Телефон должен быть без аккаунтов. Адрес сервера в этом режиме вводится в приложении (разрешено только в отладочной сборке или
когда агент не владелец). Для http-сервера на компьютере (`10.0.2.2`) нужна отладочная сборка.
