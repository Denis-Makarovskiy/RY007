# Приложение VPN RY007 (`org.ry007.vpn`)

Отдельный APK со своей подписью: туннель до общего сервера в Казахстане (Xray, VLESS + Reality + Vision, раздельная
маршрутизация) и наши меры внутри обработчика соединений ядра (блок сайта, окна связи, скорость, задержка).
Решение и разбор безопасности: [ADR-008](../docs/decisions/ADR-008-vpn-kz.md). Значка и экранов нет, управляет агент.
К серверу управления приложение не обращается: настройки приходят от агента, подпись сервера проверяется заново.

## Состав

| Путь | Что |
|---|---|
| `core/ctl/` | Чистый Go без зависимостей: решение по соединению (`Decide`), блок сайта, окна, ведро скорости, задержка, DNS NXDOMAIN, раздельная маршрутизация, часы по серверному времени. `go test` |
| `core/xraycore/` | Обёртка Xray-core (MPL-2.0, без правок исходников): наш исходящий обработчик `ry007ctl`, вход tun, проба. Собирается и тестируется на хосте; AAR — `gomobile bind` |
| `app/src/main/java/org/ry007/vpn/core/` | Чистая Java: проверка подписи конфигурации (`ry007/vpn-config/v1\n`), разбор, проверка вызывающего, хранилище |
| `app/src/main/java/org/ry007/vpn/` | Android: `Ry007VpnService`, `ControlService` (канал агента), `UidLookupImpl`, заглушка ядра |
| `app/src/xray/java/` | `GoCoreEngine`: входит в сборку, только если есть `app/libs/xraycore.aar` |
| `tools/gen_vpn_config_vectors.py` | Векторы подписи от настоящего кода сервера (`app/src/test/resources`) |

## Сеть по приложениям (ADR-017 п. 3)

Счётчик по приложению и часу (серверное время): байты вверх и вниз, соединения, до 20 доменов (зарегистрированный домен, неизвестное имя `?`). Считается в обёртке `link` обработчика, только если агент включил флаг (`setCollectDomains`, транзакция 4 канала управления; по умолчанию выключено, выключение стирает накопленное). Итоги закрытых часов агент забирает транзакцией 5 (`takeNetUsage`, JSON-массив, выдача стирает; открытый час не отдаётся) и шлёт серверу событием `net_usage`. Пределы памяти: 200 приложений и 60 рабочих доменов на час, 48 закрытых часов; сверх того счётчик `net_overflow` в `stats` состояния. Подробности и отступления: [ADR-017](../docs/decisions/ADR-017-data-collection-v2.md).

## Проверки

```
cd vpn/core/ctl && go vet ./... && go test -race ./...
cd vpn/core/xraycore && go vet ./... && go test ./...      # нужен Go 1.26 (go.mod сам скачает набор инструментов)
cd vpn && ../agent/gradlew --no-daemon assembleDebug testDebugUnitTest   # JDK 17 + Android SDK 35 (в CI — job vpn-build)
python vpn/tools/gen_vpn_config_vectors.py                # перегенерировать векторы (venv сервера)
```

Чистую Java-логику (`org.ry007.vpn.core`) можно проверить без Android SDK: компилировать вместе с `Ed25519`, `Base64Url`, `Iso`,
`SecretBox` агента и запускать JUnit (как для агента).

## AAR ядра

```
cd vpn/core/xraycore
go install golang.org/x/mobile/cmd/gomobile@<версия из go.mod> && gomobile init
gomobile bind -target=android/arm64 -androidapi 29 -trimpath -ldflags="-s -w -buildid=" -o ../../app/libs/xraycore.aar .
```

Нужен Android NDK (в CI — job `vpn-core`; job `vpn-build` скачивает её артефакт `xraycore-aar`, сверяет сигнатуры `GoCoreEngine` и собирает APK с ядром). `app/libs/*.aar` в git не кладём. Без AAR приложение собирается с заглушкой:
туннеля нет, интернет идёт напрямую, статус честно говорит `core_unavailable`.

## Секреты

В репозитории нет адресов серверов, ключей Reality, UUID клиентов, ключей подписи. Точки входа, список маршрутов и клиенты
попадают на сервер управления только потоком через SSH (`python -m ry007.vpn_admin ... --stdin`), на сервер VPN — потоком
`export-clients`. Сборка боевого APK берёт отпечаток сертификата агента из свойства Gradle `ry007.vpn.agentCertSha256` (без него `assembleRelease` не собирается), ключ подписи VPN: переменные `RY007_VPN_KEYSTORE_FILE`, `RY007_VPN_KEYSTORE_PASSWORD`, `RY007_VPN_KEY_ALIAS`, `RY007_VPN_KEY_PASSWORD`. Боевой выпуск и установка на телефон агентом: [docs/release.md](../docs/release.md).
