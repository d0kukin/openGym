# Какие интеграции openGym пригодились для нагрудного ремня

Проверка 20 декабря 2026 года на [Lab.3](https://github.com/d0kukin/openGym/releases/tag/lab-1.4.7-3)
и исходниках openGym 1.4.7. [Сценарии на Android](examples/README.md) ·
[Проверка своего JSON](README.md) · [Как подключить датчик](../LAB_TEST.md).

**Для Coospo H808S достаточно выбрать его на главной в «Пульсометр».** Перед тренировкой
включите «Автостарт с тренировкой». Можно оставить Health Connect, часы и интернет выключенными.
Lab получает исходный пакет `2A37` напрямую, сохраняет время приёма, BPM, состояние контакта
и все RR в порядке передачи. Датчик может передавать только пульс.
[Стандарт HRS](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/HRS_v1.0/out/en/index-en.html)
допускает пакеты без RR и устройства без индикатора контакта.

## Как устроено меню

Сверены [каталог в коде](../../../frontend/src/lib/integrations.js),
[правила Offline](../../../frontend/src/lib/build-caps.js),
[отрисовка](../../../frontend/src/views/Integrations.jsx) и
[руководство upstream](../../INTEGRATIONS.md).
В каталоге 12 карточек, включая openNutrition. Названия восьми марок в блоке
«Работает с» идут отдельным списком. Тест `directory()` прошёл для Android Offline,
обычного Android, iOS и браузера с настроенными провайдерами.
На эмуляторе с опубликованным APK и включёнными локальными модулями видны три карточки.

| Карточка | В Lab на Android | Зачем она может пригодиться |
|---|---|---|
| [Health Connect](../../../frontend/android/app/src/main/java/ch/duartesantos/opengym/HealthConnectPlugin.java) | Да, только чтение с разрешением | Исторические пары «время, BPM» и отдельный показатель RMSSD. Потока байтов HRS, контакта и отдельных RR этот импорт не даёт |
| [Импорт файла](../../DATA_IMPORTS.md) | Да | Перенос истории из Strong, FitNotes, CSV Hevy, GymMane или Apple Health. План тренировок импортируется отдельно |
| [Таблица CSV](../../../frontend/src/lib/export-csv.js) | Да | Строки дневника по подходам. В `WORKOUT_COLUMNS` нет BPM и RR. Для пакетов и интервалов нужен JSON или ZIP из «Пульсометра» |
| [Apple Health](../../MOBILE.md) | Только iOS | Импорт исторических данных. Подходит как пример привязки пульса к дневнику |
| [Hevy](../../../frontend/src/lib/import-hevy.js) | Сетевой импорт выключен | Разовый перенос истории по ключу Hevy Pro. Файл CSV можно открыть локально |
| [Strava](../../../api/integrations/providers/strava.js) | Выключена | Выгрузка завершённых тренировок с сервера |
| [WebDAV](../../WEBDAV_BACKUP.md) | Выключен | Копия дневника. Отдельная [база Lab](../../../frontend/android/app/src/offlineDebug/java/ch/duartesantos/opengym/telemetry/TelemetryStore.java) живёт в `noBackupFilesDir` и в обычный бэкап не входит |
| [Календарь](../../CALENDAR.md) | Выключен | План и завершённые занятия через ленту сервера |
| [Webhooks](../../../api/integrations/events.js) | Выключены | На сервере есть начало, завершение, рекорд и взвешивание. Событий каждого подхода и уведомлений HRS нет |
| [AI Coach](../../AI_COACH.md) | Выключен | Работает с контекстом тренировок. Для разбора пакетов отдельный локальный инструмент проще |
| [MCP](../../../mcp/README.md) | Выключен | Доступ к профилю через API или локальную копию данных. Изолированная база телефона ему недоступна |
| [openNutrition](../SISTER_APPS.md) | Выключен | Чтение данных о питании из соседнего приложения |

В самой карточке Health Connect остался общий текст о передаче тренировок и веса.
[Манифест Lab](../../../frontend/android/app/src/offlineDebug/AndroidManifest.xml) исключает
разрешения на запись. В установленном пакете проверены отсутствие `INTERNET` и разрешений
`android.permission.health.WRITE_*`. Разрешения на чтение пульса и HRV во время проверки
не выдавались. Сторонние аккаунты, сервер и часы не подключали.

### Что означают часы и марки

| Надпись | Как данные попадают в openGym |
|---|---|
| Garmin, COROS, Polar, Fitbit, Oura | Если их приложение сохраняет пульс в Health Connect или Apple Health, штатный импорт видит эти измерения |
| Samsung Health | Через тот же канал для пульса и веса |
| Withings, Renpho | Через тот же канал для веса |

Это назначение меток `WORKS_WITH`. Реальный набор данных зависит от приложения производителя,
разрешений и настроек синхронизации. Кнопки отдельного BLE-подключения у меток нет.

Есть и другие способы подключить часы. [Garmin Connect IQ](../../GARMIN.md),
[Wear OS](../../WEAR_OS.md) и [Apple Watch](../../WATCH_SYNC.md) передают события подходов
и агрегаты пульса. [Zepp OS](../../ZEPP_OS.md) использует сервис в приложении Zepp и
серверный ретранслятор. В Lab для Android установлен [локальный WatchBridge](../../../frontend/android/app/src/fdroid/java/ch/duartesantos/opengym/WatchBridgePlugin.java).
На страницах Garmin и Wear OS виден зелёный переключатель и пояснение об отсутствии связи
в этой сборке. Подключить через него Coospo нельзя.

<details>
<summary>Три экрана эмулятора с установленным APK Lab.3</summary>

<img width="260" alt="Три карточки и восемь источников в Интеграциях" src="examples/lab3-integrations.png"> <img width="260" alt="Garmin в сборке без Connect IQ" src="examples/lab3-garmin.png"> <img width="260" alt="Wear OS в сборке без Google Play Services" src="examples/lab3-wear.png">

</details>

## Что уже используется в Lab

1. [Проверка активной тренировки](../../../frontend/src/lib/phone-workout.js) `isLiveWorkout()`
   помогает исключить заднее число и редактирование. Lab дополнительно проверяет импорт,
   режим обучения и явный старт. Восстановление экрана само по себе запись не запускает.
2. [Код часов](../../../frontend/src/lib/watch-sync.ts) выдаёт подходам устойчивые `sid`
   через `ensureSetIds()` даже без часов. [Адаптер Lab](../../../frontend/src/lab/workout.ts)
   отличает левую сторону от правой и использует эту привязку после перестановки строк.
   При экспорте внутренний идентификатор заменяется номером `setRef` в пределах записи.
3. [Регистратор](../../../frontend/src/lab/recorder.ts) слушает штатные хранилища тренировки
   и таймера. Android получает оставшееся время при отправке команды.
   [RestWindow](../../../frontend/android/app/src/offlineDebug/java/ch/duartesantos/opengym/ble/RestWindow.java)
   отсчитывает его по монотонным часам, в том числе когда WebView спит.

[Интеграционный тест](../../../frontend/src/lab/HeartRate.test.jsx) запускает настоящие
`useStore`, `useUI` и `startWatchSync` с заглушками нативных плагинов. На старте у подхода
нет `sid`. В тесте проверены автостарт, галочка, правка повторов, сокращение отдыха с 90 до
45 секунд, отмена, повторная галочка и сохранение. У всех меток один идентификатор,
правка повторов не добавляет галочку, отправок на часы нет. Контрольный прогон в отдельной
копии без вызовов `ensureSetIds()` упал на проверке идентификатора.

## Как получить пульс по подходам без записи в профиль

У openGym уже есть две функции для расчёта среднего и максимума.
[Сравнительный тест](../../../frontend/src/lab/integrations.test.ts) подаёт обеим один ряд.
Первый подход отмечен на 30-й секунде, отдых закончился на 80-й, второй подход отмечен на 95-й.
Входные значения синтетические. На каждом участке они постоянны.

| Метод | До первой галочки | Отдых | До второй галочки |
|---|---|---|---|
| [`hrFromSamples`](../../../frontend/src/lib/heart-rate.js), длительность по числу повторов | 100 / 100 | 120 / 120 | 105 / 120 |
| [`liveHrPatches`](../../../frontend/src/lib/phone-workout.js), с концом таймера | 100 / 100 | 120 / 120 | 90 / 90 |

Для 10 повторов `hrFromSamples` отводит 30 секунд. В окно попадают последние 15 секунд
отдыха. [`workoutSegments`](../../../frontend/src/lib/health-segments.js) решает другую задачу
и оценивает то же упражнение по 3,5 секунды на повтор. На реальной пробной тренировке
при подстановке 10 повторов из плана оценка по 3 секунды захватила около 14 секунд таймера.
Числа повторений в диагностическом JSON нет.

Для будущей сводки на телефоне подходит `liveHrPatches` из кода живой тренировки iPhone.
Её можно вызвать локально и отобразить результат без сохранения. В APK Lab.3 сравнение
по подходам ещё не включено. Проверены следующие ограничения.

- Отметка указывает на нажатие галочки. До первой галочки может попасть подготовка.
  Функция начинает отдых с этой отметки, даже если таймер запущен чуть позже.
  Если после предыдущего таймера прошло меньше 5 с, функция может расширить окно
  до предыдущей галочки. Такой результат нужно скрывать либо помечать как оценку.
- Для односторонних упражнений нужно сохранить связь с `sid` и стороной.
  `liveHrPatches` сводит стороны одной строки по последней галочке. Сопоставление по
  названию упражнения либо текущему индексу теряет смысл при перестановке или отмене.
- Входные времена должны иметь одно начало и единицы. Для сводки нужен BPM от момента
  приёма на телефоне. Нельзя усреднять через паузу, потерю контакта или обрыв связи.
  Наличие BPM без RR допускается. Границы HRV проверяются отдельно.
- `cleanSamples` и `sanitizeHr` принимают только 25–250 уд/мин. Этот диапазон относится к
  отображению. Исходный пакет сохраняется полностью. [`hrLabel`](../../../frontend/src/lib/heart-rate.js)
  и [карточка тренировки](../../../frontend/src/lib/share-card.js) читают агрегаты, без сырых RR.
- [`mergeHeartRate`](../../../frontend/src/lib/health-read.js) меняет сохранённую тренировку и
  её штамп синхронизации. В Lab его для ремня не вызываем. Штатный
  [экспорт FIT](../../../frontend/src/lib/fit-export.js) тоже не включает поток пульса.

Перед изменением интерфейса нужны проверки раздельных сторон, суперсетов, пауз, удаления
и возврата строк, а также поведения с двумя источниками пульса. Сохранять результаты
из Health Connect или часов поверх показаний ремня и наоборот нельзя.

## Готовые реализации вне openGym

**На записях проверены декодер Nordic и формулы HRV из Systole.** Остальные проекты изучены по коду.
Их совместимость с этим ремнём на Pixel отдельно не проверялась. Сторонние библиотеки
в APK не добавлены.

| Проект | Что полезно | Ограничение |
|---|---|---|
| [Nordic Android BLE 2.11.0](https://github.com/nordicsemi/Android-BLE-Library/blob/2.11.0/ble/src/main/java/no/nordicsemi/android/ble/ConnectRequest.java#L86-L237) | Очередь GATT, повторы соединения. Первый кандидат, если возникнет воспроизводимая ошибка транспорта | После восстановления нужны актуальная подписка и проверка свежего пакета. За время разрыва HRS не гарантирует доставку пропущенных данных |
| [BLESSED Android 2.5.3](https://github.com/weliem/blessed-android/blob/2.5.3/app/src/main/java/com/welie/blessedexample/BluetoothHandler.java#L130-L183) | Альтернативная обвязка Android BLE | В [примере парсера](https://github.com/weliem/blessed-android/blob/2.5.3/app/src/main/java/com/welie/blessedexample/HeartRateMeasurement.java#L9-L25) остаётся лишь BPM |
| [Polar SDK 9.1.0](https://github.com/polarofficial/polar-ble-sdk/blob/9.1.0/sources/Android/android-communications/library/src/sdk/java/com/polar/sdk/impl/BDBleApiImpl.kt#L1156-L1169) | [Модель](https://github.com/polarofficial/polar-ble-sdk/blob/9.1.0/sources/Android/android-communications/library/src/sdk/java/com/polar/sdk/api/model/PolarHrData.kt) различает RR в тиках и миллисекундах | В исследованной ветке поиска есть проверка идентификатора Polar. Выбирать этот SDK для универсального H808S оснований нет |
| [RRStreamer](https://github.com/abcsds/RRStreamer/blob/d80316e23c1c609a6e9dab05e49cec00e921cf3f/app/src/main/java/io/github/abcsds/rrstreamer/ble/HeartRateParser.kt#L56-L108) | Контакт, несколько RR, неполные пакеты | Lab нужны целые тики до окончания анализа |
| [HRBridge](https://github.com/Bob-ee/HRBridge/blob/efb9689e1b5f42683c8e7a6e202c48d4cb472359/shared/src/main/java/com/example/runh10/shared/ble/HeartRateBleClient.kt#L143-L228) | Отменяемые повторы, [запись отдельных RR](https://github.com/Bob-ee/HRBridge/blob/efb9689e1b5f42683c8e7a6e202c48d4cb472359/mobile/src/main/java/com/example/runh10/record/PhoneRecordController.kt#L310-L320) | Время получения общее у всех RR одного пакета. Важны также индекс интервала и контакт |
| [RunnerUp](https://github.com/jonasoreland/runnerup/blob/0513d1e9ac62cbb8c753c56a1979ea9c948008c3/hrdevice/src/org/runnerup/hr/RetryingHRProviderProxy.java#L157-L299) | Отмена повторов после остановки, защита от запоздалых ответов | [Приёмник](https://github.com/jonasoreland/runnerup/blob/0513d1e9ac62cbb8c753c56a1979ea9c948008c3/hrdevice/src/org/runnerup/hr/AndroidBLEHRProvider.java#L88-L145) ориентирован на BPM. В Lab устаревшее значение скрывается |
| [Systole](https://github.com/LegrandNico/systole/blob/main/src/systole/hrv.py#L14-L204) | Сверка формул HRV по непрерывному участку | [Автоматическая коррекция](https://github.com/LegrandNico/systole/blob/main/src/systole/correction.py#L238-L338) изменяет ряд. Проверять на копии |
| [NeuroKit2](https://github.com/neuropsychology/NeuroKit/blob/master/neurokit2/hrv/hrv_time.py#L143-L179) | Второй вариант для анализа RR на компьютере | В изученной версии другой знаменатель для pNN50 |
| [GoldenCheetah](https://github.com/GoldenCheetah/GoldenCheetah/blob/master/src/FileIO/CsvRideFile.cpp#L1513-L1569) | Локальный просмотр данных и фильтров | Для импорта пары CSV и RR нужен совместимый основной файл. Формат ZIP из Lab отличается |
| [bpm_analysis](https://github.com/WolfExplode/bpm_analysis/blob/main/tools/hr_reactivity.py#L342-L405) | Отдельный просмотр контрольных точек HRR | Другой исходный пульс и интерполяция при пропусках. Для проверки HRR Lab напрямую не подходит |

Например, для ряда `[800, 850, 910, 910]` мс строго больше 50 мс одна из трёх разностей.
По формулам Systole и Lab выходит 33,33 %, у NeuroKit2 в рассмотренном коде 25 %.
Это пример арифметики. Окно из четырёх интервалов в приложении слишком короткое для HRV.

## Сверка HRV с Systole

[Проверка на компьютере](compare-hrv.py) использует
[Systole 0.3.1](https://pypi.org/project/systole/0.3.1/) и один JSON схемы 1.
`summary.hrv` задаёт границы по номерам пакета и RR в пакете. Скрипт берёт тики между
ними, переводит в миллисекунды без округления и передаёт в `time_domain` как `rr_ms`.
Он отклоняет разрывы, исключённые интервалы и неверное число пар. Скрипт не меняет
запись и выводит число интервалов без значений пульса. Файлы без оценки HRV не сравниваются.

Во всех четырёх записях Pixel и трёх [примерах Lab.3](examples/README.md) совпали RMSSD,
SDNN и pNN50 с учётом округления Systole до шести знаков. Например, при паузе в длинном
примере приложение выбрало 357 из 396 RR. Для HRV использованы 356 соседних пар.
Остальные 39 RR относятся к участку после паузы. Ненулевые расчёты и строгую границу
50 мс проверили по разделу `mathOnly` в [синтетических примерах](../ble-fixtures.json).

Здесь мы проверяем формулы на участке, который выбрала Lab. Он может занимать лишь часть
тренировки. Для проверки фильтра и выбора самого длинного участка по времени нужен
[повторный разбор пакетов](README.md#повторный-разбор-json).

На Linux с Python 3.12 и `venv` из корня проекта выполните следующие команды.
Пакеты устанавливаются один раз в отдельное окружение. Для расчётов сеть не нужна.

```bash
set -eu
envdir="$HOME/.venvs/opengym-hrv"
python3.12 -m venv "$envdir"
"$envdir/bin/python" -m pip install 'systole==0.3.1' 'pandas==2.2.3' 'numba==0.61.2' 'scipy==1.15.3'
probe=docs/dev/field-diagnostics
for capture in "$probe"/examples/*.json; do
  "$envdir/bin/python" -I "$probe/compare-hrv.py" < "$capture"
done
```

Для своей записи используйте `"$envdir/bin/python" -I "$probe/compare-hrv.py" < "$HOME/Downloads/capture.json"`.

## Сверка с Nordic на компьютере

[Скрипт](compare-nordic.sh) берёт скомпилированные классы из двух AAR
[выпуска 2.11.0](https://github.com/nordicsemi/Android-BLE-Library/releases/tag/2.11.0).
[Проверка](NordicCheck.java) сопоставляет исходные байты, BPM, контакт с учётом неизвестного
статуса, энергию и порядок всех RR с [парсером Nordic](https://github.com/nordicsemi/Android-BLE-Library/blob/2.11.0/ble-common/src/main/java/no/nordicsemi/android/ble/common/callback/hr/HeartRateMeasurementDataCallback.java#L51-L98).
Используются JVM и заглушки классов Android. Радиосвязь и работу фоновой службы эта сверка не проверяет.

На четырёх записях Pixel совпали все **4 205 измерений и 5 876 исходных RR**.
Подсчёт выполнен до фильтрации. Для двух уведомлений без RR оба декодера вернули пустой список.
На повреждённых примерах оба отклонили `16 48` и `16 48 01`. Для `16 48 00 04 FF` и
`06 48 11` Nordic сохранил результат, проигнорировав лишний байт. Lab хранит оригинал и
выставляет `odd_rr` или `trailing_bytes`. Поэтому Nordic используем для независимой проверки.

Из корня полного клона на Linux нужны JDK 21, Android SDK Platform 36 в `ANDROID_HOME`,
`unzip`, `sha256sum` и `jq`. Один раз загрузите зависимости с Maven Central.

```bash
cache="${XDG_CACHE_HOME:-$HOME/.cache}/openGym-Lab"
mkdir -p "$cache"
for name in ble ble-common; do
  file="$name-2.11.0.aar"
  curl -fsSL "https://repo.maven.apache.org/maven2/no/nordicsemi/android/$name/2.11.0/$file" -o "$cache/$file"
done
```

Дальше сеть не используется. Скрипт сверяет SHA-256 перед извлечением `classes.jar`.
Слева в конвейере нужны только пакеты `measurement`. Характеристика батареи имеет другой формат.

```bash
set -o pipefail
probe=docs/dev/field-diagnostics
jq -r '.measurement[].hex | gsub(" "; "")' docs/dev/ble-fixtures.json | bash "$probe/compare-nordic.sh"
jq -r '.events[] | select(.kind == "measurement") | .hex' "$probe"/examples/*.json | bash "$probe/compare-nordic.sh"
```

Ожидается 15 измерений и 15 RR на пакетах для тестирования парсера, 444 измерения
и 711 RR на трёх записях эмулятора. В обоих случаях отдельно проверяются четыре повреждённых
пакета. Для проверки меню, идентификаторов и расчётов в подкаталоге `frontend` после `npm ci`
выполните `npm test` для всей сборки или следующую команду для целевого прогона.

```bash
cd frontend
node_modules/.bin/vitest run src/lab/ src/lib/integrations.test.js src/views/Integrations.test.jsx \
  src/lib/phone-workout.test.js src/lib/heart-rate.samples.test.js src/lib/supersetFlow.test.js
```
