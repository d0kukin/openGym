# openGym Lab для Android

Этап 0 готовит изолированную сборку и тестовый стенд. В этом APK ещё нет BLE, записи RR и расчёта HRV.
[Архитектура и план проверки](ble-heart-rate.md) · [Две схемы для браузера](ble-architecture.html) · [Синтетические данные](ble-fixtures.json)

## Какую сборку устанавливать

| Вариант телефона | Идентификатор | Назначение |
|---|---|---|
| Официальный Standard, Plus, HD | `ch.duartesantos.opengym` | Основной дневник |
| Исходный `sideloadDebug` | `ch.duartesantos.opengym.test` | Контрольная сборка с тестовым приёмником. Оставить на стенде |
| **openGym Lab**, `offlineDebug` | `ch.duartesantos.opengym.offline.lab` | Локальные тестовые тренировки |
| Исходный `offlineRelease` | `ch.duartesantos.opengym.offline` | Отдельная редакция upstream |

Установить только проверенный `openGym-Lab-1.4.7-debug.apk`. Проверить SHA-256 по файлу рядом с APK.
При первом запуске выбрать локальный режим, использовать вымышленные данные. Официальный дневник
оставить установленным. Если установщик предлагает заменить **openGym** или удалить данные, прервать.
Внутри интерфейса остаётся оформление upstream, на рабочем столе и в системных диалогах имя **openGym Lab**.

Для обновления Lab сохранять тот же ID и локальный ключ подписи. Смена ключа потребует отдельной
миграции. Не удалять старое приложение ради исправления ошибки подписи. APK отладочный, поэтому
не использовать Lab как единственный экземпляр реального дневника и не давать чужому компьютеру
доступ по ADB. Если обновление устанавливается по USB, явно выбрать серийный номер устройства.

```sh
sha256sum -c openGym-Lab-1.4.7-debug.apk.sha256
adb -s "$SERIAL" install -r openGym-Lab-1.4.7-debug.apk
adb -s "$SERIAL" shell pm list packages -U ch.duartesantos.opengym
```

## Границы изоляции

- Пакет определён только для `offlineDebug` в [app/build.gradle](../../frontend/android/app/build.gradle).
  Сохраняются Java namespace, идентификаторы релизов и другие debug-варианты. Установки получают
  разные UID, закрытые каталоги, WebView localStorage, ключи и провайдеры файлов.
- [Наложение ресурсов и манифеста](../../frontend/android/app/src/offlineDebug/) задаёт имя,
  отключает автоматические системные копии через `allowBackup`, обработчики внешних ссылок,
  NFC и ярлыки с общей схемой. Разрешения Health Connect на запись удалены. Чтение возможно
  только после выдачи разрешения. В тестах не включать Health Connect и не импортировать личный архив.
  Переключатели основного приложения могут остаться видимыми.
- Канал Offline исключает INTERNET, штатную установку обновлений, сетевую синхронизацию,
  интеграции Wear OS, Garmin и ML Kit. Автономный BLE GATT не требует INTERNET.
  Каталожные анимации из публичного дерева имеют разрешение 180 px. HD-материалы сюда не входят.
- Автокопии дневника по умолчанию выключены. Оставить их выключенными или выбрать отдельную
  папку для тестов. Для явно выбранной через системный диалог папки Android (SAF) Lab пишет и
  удаляет только имена `lab-opengym-backup-YYYY-MM-DD.json` и их штатные числовые варианты.
  Общий путь по умолчанию `Documents/openGym` и ручной экспорт сохраняют поведение upstream.
  Не направлять ручной экспорт в рабочий архив. Выбранный в системном диалоге провайдер
  может синхронизировать файлы самостоятельно. Это отдельный канал передачи данных.
- Сырые логи nRF, дампы, данные тренировок и ключи хранятся вне репозитория. В `.gitignore`
  есть резервные исключения. Перед коммитом отдельно проверять перечень файлов и содержимое diff.

## Воспроизведение на Linux x86-64

База — [1160bc003](https://github.com/DuarteSantos8/openGym/commit/1160bc003c7f568482331a089dcba18e6a472036).
От [v1.4.7](https://github.com/DuarteSantos8/openGym/releases/tag/v1.4.7) отличается только
`kubernetes/deployment.yaml`. Работать в полном клоне. Нужны bash, git, JDK 21, curl, tar, xz,
unzip, coreutils, grep, sed и доступ к публичным репозиториям зависимостей. Сервер приложения не нужен.
Проверено на Ubuntu 24.04 с OpenJDK 21.0.13.1, Node 22.24.0, npm 10.9.9, Android CLI tools 19.0,
API 36 rev. 2, Build Tools 35.0.0, platform-tools 37.0.3, Gradle 8.14.3, AGP 8.13.0.
JDK и platform-tools получают исправления независимо от репозитория.

Из корня ветки Lab выполнить один раз. Установщик работает в домашнем каталоге.
Для новой установки SDK прочитать и принять нужные лицензии интерактивно.

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export LAB_HOME="$HOME/.local/share/opengym-lab"
scripts/android/setup-lab.sh
source "$LAB_HOME/env.sh"
```

Для каждой сборки в новой оболочке задать те же `JAVA_HOME`, `LAB_HOME` и прочитать `env.sh`.
Скрипт проверяет JDK, Node и Gradle wrapper, устанавливает зависимости по lock-файлу,
собирает мобильный бандл, выполняет cap sync, тесты модуля телефона и проверку подписанного APK.
На Linux предупреждения об отсутствии Xcode и CocoaPods относятся к iOS.

```bash
scripts/android/build-lab.sh
apk=frontend/android/app/build/outputs/apk/offline/debug/app-offline-debug.apk
scripts/android/check-lab.sh "$apk"
bash scripts/android/check-offline.sh "$apk"
(cd frontend && npm run typecheck && npm test)
```

Для контрольного APK использовать отдельное рабочее дерево чистого upstream. Из его корня
после загрузки переменных окружения выполнить следующие команды.

```bash
test "$(git rev-parse HEAD)" = 1160bc003c7f568482331a089dcba18e6a472036
test -z "$(git status --porcelain)"
cd frontend
npm ci --no-audit --no-fund
npm run build:mobile
cd android
./gradlew --no-daemon --max-workers=3 :app:assembleSideloadDebug :app:testSideloadDebugUnitTest
git status --short
```

Выход контрольной сборки — `app/build/outputs/apk/sideload/debug/app-sideload-debug.apk`.
Ветка Lab фиксирует SHA-256 дистрибутива Gradle в свойствах wrapper. При обновлении wrapper
сверить отдельно хеши ZIP и JAR с [таблицей Gradle](https://gradle.org/release-checksums/).
Повторяемость процедуры не гарантирует побайтового совпадения архивов. При сравнении
проверять содержимое каждой записи, сертификат и манифест, а перед установкой именно хеш
полученного APK.

## Повторная проверка после обновления upstream

1. Сохранить текущий SHA и рабочий APK. Выполнить `git fetch upstream main`, изучить изменения
   в мобильной сборке, BackupFolderPlugin, хранении, обработчиках тренировок и тестах. Обновиться
   в отдельной локальной ветке и проверить результат до слияния. Для upstream отключена отправка.
2. Проверить `offlineDebug`, обе release-конфигурации и `sideloadDebug`. Проверка Lab должна
   отклонить контрольный APK. Проверить отсутствие разрешений на сеть и запись в Health Connect,
   чужих provider authorities и обработчиков `opengym://`.
3. На пустом эмуляторе установить официальный APK и Lab. Сверить UID, открыть оба приложения.
   Создать учебный план только в Lab. Проверить `adb install -r` новой сборки поверх прежней.
   После перезапуска сохраняются план, его файл и данные WebView. Пакет, версия и время
   обновления официального приложения не меняются.
4. В тестовой общей SAF-папке создать старую копию Lab, две копии с обычными именами и
   произвольный файл. Записать свежую копию Lab и запустить её очистку с лимитом один.
   Должна исчезнуть только прежняя копия Lab. Проверить ссылки и NFC через package manager.
5. Повторить на Pixel с реальным HD только проверку соседства и видимости ярлыков.
   Без очистки приложений, работы с основным дневником и тестов на его настоящих копиях.
   Для отката удалить исключительно Lab, предварительно сохранив нужные тестовые данные.

Источники в проекте — [CLAUDE.md](../../CLAUDE.md), [архитектура](../ARCHITECTURE.md),
[мобильная сборка и Health Connect](../MOBILE.md), [условия использования медиа](../../NOTICE.md).
Механизмы Android описаны в [вариантах сборки](https://developer.android.com/build/build-variants),
[ApplicationVariant](https://developer.android.com/reference/tools/gradle-api/8.13/com/android/build/api/variant/ApplicationVariant)
и [правилах объединения манифестов](https://developer.android.com/build/manage-manifests).
