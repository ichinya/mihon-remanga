# mihon-remanga

[![Последний релиз](https://img.shields.io/github/v/release/ichinya/mihon-remanga?label=%D0%A0%D0%B5%D0%BB%D0%B8%D0%B7&color=3567a8)](https://github.com/ichinya/mihon-remanga/releases/latest)
[![Донат через Donate.Stream](https://img.shields.io/badge/%D0%94%D0%BE%D0%BD%D0%B0%D1%82-Donate.Stream-c74445)](https://donate.stream/ichi)

Расширение-источник [Remanga](https://remanga.org) для Mihon и Tachiyomi-форков.
GitHub Actions проверяет изменения автоматически. На время смены подписи публикацию запускает сопровождающий.

[![Поддержать разработку расширения — отправить донат](.github/assets/donate.webp)](https://donate.stream/ichi)

## Установка

**Вариант 1 — через репозиторий расширений** (рекомендуется, обновления приходят сами):

В приложении: **Ещё → Настройки → Расширения → Репозитории расширений → Добавить**

```
https://raw.githubusercontent.com/ichinya/mihon-remanga/repo/index.min.json
```

Запасная ссылка (GitHub Pages), если raw-адрес не открывается:

```
https://ichinya.github.io/mihon-remanga/index.min.json
```

**Вариант 2 — вручную:** скачать APK и открыть его на телефоне.

- Страница релизов: <https://github.com/ichinya/mihon-remanga/releases/latest>
- Стабильная ссылка на последний APK (имя файла не меняется):
  <https://github.com/ichinya/mihon-remanga/releases/latest/download/Remanga.apk>
- APK с версией в имени (для истории):
  `https://github.com/ichinya/mihon-remanga/releases/latest/download/tachiyomi-ru.remanga-v1.6.N.apk`
  (точное имя — в описании последнего релиза)

## Переход со старого сертификата

Прежний ключ оказался публичным. Идёт [поэтапная смена подписи](docs/signing-key-rotation.md). На первом этапе репозиторий сохраняет прежний отпечаток, а APK содержит подтверждённую историю сертификатов. **Не удаляйте установленное расширение.**

1. Создайте резервную копию библиотеки и прогресса в Mihon. Отдельно сохраните важные загрузки.
2. Установите доступное обновление Remanga через Mihon. На Android 16 в Mihon 0.21.3 этот способ прошёл проверку без удаления расширения. Для Android 13 и новее переходный APK использует новый сертификат, на Android 8–12 используется прежний.
3. Если после смены отпечатка пропала кнопка обновления, сверьтесь с инструкцией официального релиза для вашей версии Android. На совместимых устройствах проверенный APK с цепочкой подписей можно установить поверх старого. При ошибке подписи сохраните установленное расширение и данные Mihon.

## Устройства

![Устройства ReManga по датам: всего и активные за последние 24 часа](stats/devices.svg)

Сплошная линия показывает общее число устройств, которые хотя бы раз связались с сервером. Пунктирная — число активных устройств за последние 24 часа. График обновляется ежедневно.

Пинг отправляется при создании сетевого клиента независимо от настройки отправки ошибок. Для счётчика используется случайный UUID установки. После сброса данных возможен новый UUID. При длительной работе одного клиента время последнего пинга может отставать от фактического чтения. В запрос входят модель устройства, версия Android, версия расширения и два числовых счётчика использования. Сервер сохраняет IP и определяет регион через ip-api.com. Публичный ответ содержит только статус и два общих счётчика.

[Данные по дням (CSV)](stats/devices.csv) · [Публичный счётчик](https://logging.tw1.ru/api.php?action=public)

## Версионирование

Номер `1.6.N` складывается из базы в [build.gradle.kts](src/ru/remanga/build.gradle.kts) и номера запуска GitHub Actions. [Workflow](.github/workflows/build.yml) проверяет форматирование, тесты, lint и собирает неподписанный APK. Push в `main` и pull request не публикуют релиз.

### Настройка выпуска для сопровождающих

1. Для подписи используется окружение GitHub Actions `release` с доступом из `main`. Прежний ключ хранится в `REMANGA_LEGACY_KEYSTORE_BASE64` и `REMANGA_LEGACY_KEYSTORE_PASSWORD`. Для нового предусмотрены `REMANGA_KEYSTORE_BASE64` и `REMANGA_KEYSTORE_PASSWORD`. Формат контейнеров — PKCS12, alias — `remanga`. Храните независимую резервную копию ключей и паролей вне Git.
2. Запустите **Build and publish → Run workflow** для `main`. По умолчанию выполняется пробная подпись и проверка без публикации. Для промежуточного выпуска включите `publish`. Закрытые ключи доступны только шагу подписи. Файл `.github/remanga.lineage` содержит публичные сертификаты и доказательство преемственности.
3. Выпуск требует существующей ветки `repo`. Сценарий проверяет подписи для разных SDK, историю сертификатов, ID источника, имя пакета и возрастание версии. В релиз загружаются два одинаковых APK, затем обновляется индекс. В переходных выпусках `repo.json` сохраняется без изменений. Переключение отпечатка требует отдельной проверки активных установок за 14 суток.

## Структура

- `src/ru/remanga/` — сам источник (KeiSource, libVersion 1.6):
  каталог, поиск с фильтрами (сортировка/тип/возраст), детали, главы всех веток
  переводчиков, страницы; платные главы помечаются 🔒; зеркало для картинок CDN.
- **Диагностика ошибок** хранит дневные файлы в каталоге `logs/remanga` приложения. Настройки источника позволяют экспортировать, отправить или очистить журнал. При переполнении дневного лимита 512 КиБ сохраняются последние полные записи. Автоматическая отправка ошибок выключена по умолчанию.
- `core/`, `compiler/`, `gradle/`, `common/` — сборочная система keiyoushi
  (Apache-2.0), база — форк [avustr-code/extensions-source](https://github.com/avustr-code/extensions-source)
  от [keiyoushi/extensions-source](https://github.com/keiyoushi/extensions-source).

## Сборка локально

Нужны JDK 17 и Android SDK. Для отладки и тестов закрытый ключ не нужен.

```bash
./gradlew :src:ru:remanga:spotlessCheck
./gradlew :src:ru:remanga:testDebugUnitTest :src:ru:remanga:lintRelease :src:ru:remanga:assembleDebug
```

Debug APK появится в `src/ru/remanga/build/outputs/apk/debug/`. Используйте отдельное тестовое устройство или эмулятор. Для сборки неподписанного release задайте `REMANGA_BUILD_NUMBER` и выполните команды ниже. Подпись с ротацией выполняет [отдельный сценарий](.github/scripts/rotation.py) с Android Build Tools 36.0.0.

```bash
./gradlew -PremangaUnsignedApk=true :src:ru:remanga:packageRelease :src:ru:remanga:generateSourceInfo
python -B -m unittest discover -s .github/scripts -p 'test_*.py'
```

## Известные ограничения

- API remanga.org защищён DDoS-Guard с гео-блокировкой: из некоторых стран/сетей
  сайт недоступен по IP (ошибка 403) — лечится только сменой IP/VPN.
- Ошибка `Trust anchor for certification path not found` в приложении при
  работающем в браузере сайте — перехват TLS или подмена DNS на устройстве:
  включите DNS over HTTPS в настройках Mihon (Настройки → Дополнительно) и/или
  системный Приватный DNS (`dns.google`).
