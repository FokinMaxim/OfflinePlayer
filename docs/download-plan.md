# Скачивание роликов с YouTube через youtubedl-android

## Context

Продуктовая цель OfflinePlayer — скачать видео на телефон и посмотреть его в авиарежиме. Сейчас
приложение ведёт только карточки медиатеки и синхронизирует их с сервером курса: поля
`downloadStatus` и `position` в `SavedMedia` описывают намерение, но байты никто не качает и файла
на диске нет.

Задача закрывает первую половину цели: по ссылке на YouTube приложение скачивает файл в свой
каталог, показывает статус и прогресс в списке и даёт управлять загрузкой. Плеер — следующая
задача, в эту не входит.

Решения, принятые с пользователем: ABI `arm64-v8a` + `x86_64`; FFmpeg подключаем; фоновая работа
через foreground service; проверка ссылки автоматически с задержкой после ввода; очередь строго по
одной загрузке; управление — одна кнопка в строке списка, она же индикатор статуса.

## Библиотека

`io.github.junkfood02.youtubedl-android:library:0.18.1` + `:ffmpeg:0.18.1` с Maven Central. Это та
же библиотека, на которую ссылается `yausername/youtubedl-android` — его README сам указывает эти
координаты, оригинальный артефакт на JitPack не обновляется. Внутри Python 3.8 и yt-dlp, поэтому
APK заметно потяжелеет. Лицензия — GPL-3.0.

API (проверен по исходникам): `YoutubeDL.getInstance()` — Kotlin `object`; `init(context)`,
`getInfo(url): VideoInfo`, `execute(request, processId, callback: (Float, Long, String) -> Unit)`,
`destroyProcessById(id): Boolean`, `updateYoutubeDL(context, channel)`. Все вызовы, порождающие
процесс yt-dlp, **блокирующие**; бросают `YoutubeDLException`, `InterruptedException`,
`CanceledException`.

## Этап 1. Зависимости и инициализация

- `gradle/libs.versions.toml`: `youtubedlAndroid = "0.18.1"`, две библиотеки.
- `app/build.gradle.kts`: `ndk { abiFilters += listOf("arm64-v8a", "x86_64") }` и
  `packaging { jniLibs { useLegacyPackaging = true } }` — без распаковки нативных библиотек
  Python не стартует.
- `AndroidManifest.xml`: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`;
  `<service android:name=".download.DownloadService" android:foregroundServiceType="dataSync"
  android:exported="false"/>`. `INTERNET` уже есть.
- Разрешение на уведомления (API 33+) спрашиваем в `MainActivity.onCreate` (`MainActivity.kt:14`)
  рядом с `enableEdgeToEdge()`.
- Инициализацию библиотеки **не** вешаем на `OfflinePlayerApp.onCreate` (там сейчас только включение
  отладки корутин, `OfflinePlayerApp.kt:17-19`): распаковка Python занимает секунды. Её делает сам
  клиент при первом обращении (`ensureInitialized`, под `Mutex`, на `Dispatchers.IO`).
- Однократное `updateYoutubeDL(context, UpdateChannel.NIGHTLY)` в `appScope` при старте: встроенный
  бинарник от ноября 2025 перестаёт работать с YouTube довольно быстро. Ошибка обновления — только
  в лог, дальше работаем на встроенной версии.

## Этап 2. Путь к файлу в модели

- `SavedMedia` (`media/SavedMedia.kt`) получает `val localFileName: String? = null` — имя файла,
  не полный путь: каталог вычисляется из `Context` и на разных устройствах разный.
- `SavedMediaJson.kt:39-41` — писать ключ только когда не null; в `parse` (`:90`) читать как
  необязательный, чтобы старые файлы медиатеки читались без изменений.
- `StorageObjectMapper.kt:20` — `DEVICE_LOCAL_FIELD` превращается в список из двух полей
  (`downloadStatus`, `localFileName`), `:24` удаляет оба: путь к файлу на сервер не уходит.
- `DefaultMediaRepository.applyServerList` (`:176-178`) — сохранять свой `localFileName` рядом с
  `downloadStatus`, иначе синхронизация «забудет» скачанный файл.

## Этап 3. Слой загрузки — новый пакет `download/`

Каждый компонент с KDoc-блоком «Компонент: Вход / Выход / Конфигурация / Зависимости».

**`VideoDownloader`** — интерфейс, который видят остальные; единственная реализация
`YoutubeDlClient` знает про библиотеку. Методы main-safe suspend, внутри `withContext(io)`:

```kotlin
suspend fun fetchInfo(url: String): RemoteVideoInfo          // название, длительность
suspend fun download(id: UUID, url: String, audioOnly: Boolean, onProgress: (Int) -> Unit): String
fun cancel(id: UUID)                                          // destroyProcessById, processId = id карточки
```

Ошибки библиотеки переводятся в свою иерархию `DownloadError` (`VideoNotFound`, `NetworkUnavailable`,
`Canceled`, `Failed(message)`) — по образцу `network/NetworkExceptions.kt`. `CancellationException`
не ловится; `CanceledException` библиотеки становится `Canceled`.

Форматы заданы в AppGraph. Для видео используется `bv*[height<=1080]+ba/b[height<=1080]/b[height<=?1080]`.
Сначала выбирается видео известной высоты до 1080p. Последний вариант допускает файл
с неизвестной высотой, как у прямой ссылки на MP4. Фактическое разрешение такого файла
после скачивания не ограничивается. Для аудио используется `ba[ext=m4a]/ba`. Признак аудио — уже существующее поле
`SavedMedia.isOnlyAudio`, которое по умолчанию истинно для `Podcast` и `Music`. Шаблон имени —
`-o <dir>/<uuid>.%(ext)s`, плюс `-c` для докачки после паузы.

**`DownloadFiles`** — каталог `getExternalFilesDir(DIRECTORY_MOVIES)` (по лекции 08: большие файлы,
разрешений не нужно, удаляются вместе с приложением), поиск готового файла по префиксу-UUID,
удаление файла и остатков `.part`.

**`MediaDownloads`** — очередь. Внутри `MutableStateFlow<List<UUID>>` и один рабочий цикл в
`appScope` из `AppGraph` с `CoroutineName("download-queue")`: ждёт непустую очередь, берёт голову,
качает, снимает голову. Поэтому загрузка идёт строго по одной, а снятие с паузы — это просто
удаление из списка (из `Channel` элемент не вынуть).

```kotlin
fun toggle(media: SavedMedia)      // одно нажатие кнопки; решение по текущему статусу
fun enqueue(media: SavedMedia)     // после сохранения карточки в редакторе
fun removeFile(id: UUID)           // при окончательном удалении карточки
val progress: StateFlow<Map<UUID, Int>>
```

`toggle`: `Downloading` → `cancel` + статус `Queued`; `Queued` → в очередь; `Failed` → в очередь
заново; `Completed` → ничего. Статусы пишутся через `repository.save(media.copy(...))`, то есть
переживают перезапуск; проценты живут только в `progress` — писать их на диск нельзя.

Запуск и остановку сервиса компонент получает лямбдами (`startService: () -> Unit`,
`stopService: () -> Unit`) — так он остаётся без `Context` и тестируется на JVM.

При старте все записи в статусе `Downloading` переводятся в `Queued`: процесс yt-dlp не переживает
смерть приложения. Сами они не возобновляются — пользователь нажимает play.

Семантика статусов остаётся в рамках существующего enum из четырёх значений (его требует ДЗ 1):
`Queued` значит «не качается, можно запустить» — и ожидание в очереди, и пауза. Разница между ними
видна только внутри очереди.

**`DownloadService`** — foreground service типа `dataSync`, без логики загрузки: держит процесс
живым и рисует уведомление с названием и прогрессом, подписавшись на `MediaDownloads.progress`.
Граф достаёт через `(application as OfflinePlayerApp).graph`, поэтому `MediaDownloads` в `AppGraph`
придётся сделать публичным (остальные зависимости остаются приватными). Старт — только пока
приложение на экране (запуск FGS из фона запрещён), что совпадает с нашим сценарием: очередь
наполняется нажатием кнопки или сохранением карточки. На Android 15+ у `dataSync` лимит 6 часов в
сутки — для роликов хватает, но `onTimeout` обработаем, чтобы не ловить исключение.

`AppGraph` (`di/AppGraph.kt:88-109`) собирает всё это и отдаёт `MediaDownloads` в обе ViewModel
через `initializer`-блоки.

## Этап 4. Список: кнопка-индикатор

- Новый `DownloadStatusButton(status, progress, onClick)` в `ui/list/`: `Downloading` — пауза поверх
  кругового индикатора с процентами; `Queued` — play; `Failed` — повтор, красный; `Completed` —
  зелёная галочка, нажатие ничего не делает.
- `MediaListItem.kt:125-132` — кнопка встаёт в ряд действий рядом с «Изменить»/«Удалить»; сигнатуры
  `MediaListItem` (`:84`) и `SwipeableMediaListItem` (`:47`) получают `progress: Int?` и
  `onDownloadClick: () -> Unit`. Высоту по-прежнему не задаём. Текстовый статус в строке
  (`:115-122`) убираем — его заменяет кнопка.
- `LibraryState` — новое поле `progressById: Map<UUID, Int>`; `LibraryAction` — `DownloadButtonClicked(media)`
  и `DownloadProgressChanged(progressById)`; `LibraryActionExecutor.execute` получает две ветки
  (первая состояние не меняет — это эффект, вторая кладёт карту), `else` по-прежнему нет.
- `LibraryViewModel`: ещё один `launch` с `CoroutineName("observe-downloads")` на `downloads.progress`,
  в `runEffect` ветка `DownloadButtonClicked` → `downloads.toggle(action.media)`.
- `MediaListScreen.kt:125-130` — прокинуть прогресс и колбэк в строку.
- Удаление карточки: файл удаляется, когда удаление стало окончательным (снекбар «Отменить» закрылся,
  действие `UndoOfferDismissed`), иначе отмена вернёт карточку без файла.

## Этап 5. Редактор: проверка ссылки

- `MediaEditState.Editing` (`MediaEditViewModel.kt:26`) получает поле `urlCheck`:
  `Idle | Checking | Found(title, durationSeconds) | NotFound(message)`.
- Появляется `fun onUrlChanged(url: String)`: кладёт значение в `MutableStateFlow`, на котором висит
  `debounce(800)` + `flatMapLatest { fetchInfo }`, поэтому лишние проверки отменяются сами
  (отмена — штатная `CancellationException`, не ошибка).
- `UrlField` (`MediaEditScreen.kt:176`) получает результат проверки и показывает его в уже
  существующем `supportingText` (`:182`): «Проверяем…», название ролика или текст ошибки.
- Если поле «Название» пустое, найденное название подставляется в черновик — `LaunchedEffect` в
  `MediaEditScreen`, который владеет черновиком (`:83-89`). Введённое вручную не трогаем.
- Сохранение не блокируем (`canSave` на `:100` остаётся синтаксическим): невалидная ссылка приведёт
  к статусу `Failed` с понятной причиной. После `repository.save` в `MediaEditViewModel.save`
  (`:73-91`) вызывается `downloads.enqueue(media)`. Если у существующей карточки ссылка изменилась —
  старый файл удаляется и загрузка начинается заново.

Побочный эффект, который надо знать: каждая смена статуса — это `repository.save`, а он поднимает
`changedAt` и запускает синхронизацию с сервером. На одну загрузку приходится две-три лишних
синхронизации; проценты не сохраняются вовсе, иначе их были бы сотни.

## Этап 6. Тесты

В том же стиле, что и существующие (ручные фейки с публичными `var`-рычагами, `runTest`,
`MainDispatcherRule`); `FakeVideoDownloader` кладём к остальным в `test/testing/Fakes.kt`.

- `MediaDownloadsTest`: загрузки идут по одной; пауза отменяет процесс и ставит `Queued`; повтор
  после `Failed`; успех сохраняет `Completed` и имя файла; `Downloading` при старте превращается в
  `Queued`; `CancellationException` пробрасывается.
- `MediaEditViewModelTest` — дополнить: проверка откладывается и отменяется при новом вводе
  (виртуальное время `runTest`), `Found`/`NotFound`, подстановка названия только в пустое поле.
- `LibraryActionExecutorTest` — дополнить новыми действиями.
- `SavedMediaJsonTest` — round-trip с `localFileName` и без него.
- `StorageObjectMapperTest` — `localFileName` не уходит на сервер.

## Проверка руками

1. `./gradlew test` — зелёный.
2. Сборка на реальном телефоне (arm64). Создать карточку со ссылкой: под полем появляется название,
   после сохранения строка показывает прогресс, в шторке — уведомление.
3. Свернуть приложение — загрузка продолжается; вернуться — прогресс на месте.
4. Пауза → play, прогресс замер; play → докачивается с того же места, а не с нуля.
5. Авиарежим в середине загрузки → `Failed`, «Повторить» запускает заново.
6. `MediaType.Music` — скачивается только аудио (проверить расширение файла).
7. Файл лежит в `Android/data/com.example.offlineplayer/files/Movies/` и переживает перезапуск.
8. Удаление свайпом: файл исчезает; «Отменить» возвращает и карточку, и файл.

## Что останется после

Плеер на media3 с перемоткой и сохранением позиции — следующая задача, она и закроет продуктовую
цель. ДЗ 8 (Room) на этот код почти не влияет: `localFileName` станет ещё одной колонкой.
