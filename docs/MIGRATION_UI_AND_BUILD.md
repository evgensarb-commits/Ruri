# Досье «Рури» (RU-R1): интерфейс, сборка, тесты

Репозиторий: `C:\Users\user\Documents\deepseek-harness\default-workspace\Ruri`. Собрано с ревизии `a36e988` (merge PR #104, 21 декабря 2026 года), ветка `main`, версия 1.6 / versionCode 7. Код при сборе досье не изменялся.

---

## 1. СБОРКА

### 1.1 Версии и идентификаторы (`app/build.gradle`, `build.gradle`, `settings.gradle`, `gradle.properties`)

| Параметр | Значение | Источник |
|---|---|---|
| applicationId | `com.ruri` | app/build.gradle |
| namespace | `com.ruri` | app/build.gradle |
| rootProject.name | `RU-R1` | settings.gradle |
| compileSdk | 35 | app/build.gradle |
| minSdk | 26 | app/build.gradle |
| targetSdk | 34 | app/build.gradle |
| versionCode | 7 | app/build.gradle |
| versionName | `1.6` | app/build.gradle |
| Java (source/target) | 17 (`VERSION_17`) | app/build.gradle |
| Kotlin jvmTarget | `17` | app/build.gradle |
| JDK в CI | Temurin 17 (`actions/setup-java@v4`) | build.yml |
| Gradle | 8.9 (`gradle/actions/setup-gradle@v4`) | build.yml |
| Android Gradle Plugin | `com.android.application` 8.6.1 | build.gradle |
| Kotlin | `org.jetbrains.kotlin.android` 2.1.0 | build.gradle |
| DSL | Groovy (`.gradle`), файла `.kts` нет | — |
| Gradle wrapper | **нет** (нет `gradlew`, каталога `gradle/`) | список файлов |
| Версионный каталог | нет (`gradle/libs.versions.toml` отсутствует) | — |
| `.gitignore` | нет | список файлов |
| minifyEnabled (release) | false | app/build.gradle |
| unit tests `returnDefaultValues` | true (`android.util.Log` → no-op на JVM) | app/build.gradle |

`gradle.properties`: `org.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8`, `android.useAndroidX=true`, `kotlin.code.style=official`, `android.nonTransitiveRClass=true`.

`settings.gradle`: `pluginManagement.repositories` = google, mavenCentral, gradlePluginPortal; `dependencyResolutionManagement` = `FAIL_ON_PROJECT_REPOS`, repositories google, mavenCentral; `include ':app'` (единственный модуль).

### 1.2 Зависимости (полный список, `app/build.gradle`)

| Область | Координата |
|---|---|
| implementation | `androidx.core:core-ktx:1.13.1` |
| implementation | `androidx.appcompat:appcompat:1.7.0` |
| implementation | `androidx.webkit:webkit:1.11.0` |
| implementation | `androidx.work:work-runtime:2.12.0` |
| testImplementation | `junit:junit:4.13.2` |
| testImplementation | `org.json:json:20240303` |

Других библиотек нет (нет Coroutines, OkHttp, Room, PDFBox, POI — документы и сеть реализованы в коде).

### 1.3 Подпись

| Элемент | Значение |
|---|---|
| signingConfig | `release` |
| storeFile | `file(System.getenv("HOME") + "/ruri.keystore")` |
| storeType | `PKCS12` |
| storePassword | env `RURI_SIGNING_STORE_PASSWORD` |
| keyAlias | env `RURI_SIGNING_ALIAS` |
| keyPassword | env `RURI_SIGNING_KEY_PASSWORD` |
| buildTypes | **и `debug`, и `release` используют `signingConfigs.release`** — debug-сборка подписана тем же постоянным ключом |
| Локальная сборка без ключей | упадёт на шаге подписи: значения берутся из env/HOME без fallback |

Файл keystore в репозитории не хранится. README и docs упоминают, что старая копия keystore осталась в публичной истории Git (задача очистки истории/перевода в private открыта).

Данные последней сборки (GitHub Actions run `50707000274`, 21.12.2026, commit `a36e988`): artifact `ru-r1-apk` 4 604 118 байт, SHA-256 ZIP `20c8e372de153ea06d774a13074e1615de7a44051a7923b3cd63f821013c21d4`; внутри `app-debug.apk` 4 917 137 байт, SHA-256 `3368a4f29c5f2753fd4edf457396d0be8579feea0b642f4e6b40235a5aeeb199`. Обе суммы посчитаны по скачанному артефакту, а не взяты из прежней документации. Хеш сертификата подписи в этом запуске отдельно не сверялся; шаг «Verify APK signature» в workflow завершился успешно.

### 1.4 CI workflow `.github/workflows/build.yml`

| Параметр | Значение |
|---|---|
| name | `Build RU-R1 APK` |
| Триггеры | `push` в `main`; `pull_request` в `main`; `workflow_dispatch` |
| concurrency | `ru-r1-build-${{ github.event.pull_request.number \|\| github.ref }}`, `cancel-in-progress: true` |
| runs-on | `ubuntu-latest` |
| Job | `build` (один) |
| Secrets → env | `RURI_SIGNING_KEYSTORE_BASE64` → `RURI_SIGNING_KEYSTORE_BASE64`; `KEYSTORE_PASSWORD` → `RURI_SIGNING_STORE_PASSWORD`; `KEY_PASSWORD` → `RURI_SIGNING_KEY_PASSWORD`; `KEY_ALIAS` → `RURI_SIGNING_ALIAS` |

Шаги по порядку:

| # | Шаг | Действие |
|---|---|---|
| 1 | Checkout | `actions/checkout@v4` |
| 2 | Setup JDK 17 | `actions/setup-java@v4`, temurin, 17 |
| 3 | Setup Gradle | `gradle/actions/setup-gradle@v4`, `gradle-version: 8.9` |
| 4 | Accept Android licenses | `yes \| sdkmanager --licenses` (ошибки игнорируются) |
| 5 | Compile Kotlin before signing | `gradle --no-daemon clean :app:compileDebugKotlin` |
| 6 | Run unit tests | `gradle --no-daemon :app:testDebugUnitTest` |
| 7 | Upload unit test results on failure | только `if: failure()`; artifact `unit-test-results`; path `app/build/test-results/testDebugUnitTest/*.xml`; `if-no-files-found: ignore` |
| 8 | Restore and verify permanent signing key | проверка, что все 4 secrets непустые; `base64 --decode` → `$HOME/ruri.keystore`; `keytool -list -storetype PKCS12 ... -alias` — при ошибке шаг падает |
| 9 | Assemble signed APK | `gradle --no-daemon assembleDebug` |
| 10 | Verify APK signature | находит `apksigner` в новейшем каталоге `$SDK_ROOT/build-tools`; `apksigner verify --verbose --print-certs`; SHA-256 APK пишется в `GITHUB_ENV` как `APK_SHA256` |
| 11 | Upload APK | `actions/upload-artifact@v4`; name `ru-r1-apk`; path `app/build/outputs/apk/debug/app-debug.apk`; `if-no-files-found: error`; `retention-days: 30` |

Артефакт: **debug-сборка `app-debug.apk`, подписанная release-ключом**. Release buildType в CI не собирается.

---

## 2. МАНИФЕСТ (`app/src/main/AndroidManifest.xml`)

### 2.1 `<queries>` (видимость пакетов, Android 11+)

| Тип | Значение |
|---|---|
| intent | `android.intent.action.SET_ALARM` |
| intent | `android.intent.action.SET_TIMER` |
| package | `com.google.android.deskclock` |
| package | `com.android.deskclock` |
| package | `com.sec.android.app.clockpackage` |
| package | `com.miui.clock` |
| package | `com.coloros.alarmclock` |
| package | `com.oneplus.deskclock` |
| package | `com.transsion.deskclock` |

Назначение (комментарий в манифесте): `resolveActivity` для intent будильника возвращал null без объявления интересов; явные имена пакетов покрывают сборки, фильтрующие intent-запрос.

### 2.2 Разрешения

| Разрешение | Зачем |
|---|---|
| `INTERNET` | запросы к LLM-провайдерам (Transport), чтение страниц (UrlReader) |
| `ACCESS_NETWORK_STATE` | `NetState`/`NetworkDiagnostics`: флаг онлайн и тип сети для диагностики |
| `FOREGROUND_SERVICE` | запуск `RuriService` как foreground-службы |
| `FOREGROUND_SERVICE_SPECIAL_USE` | тип `specialUse` foreground-службы (Android 14+) |
| `RECEIVE_BOOT_COMPLETED` | `BootReceiver` — возобновление работы после перезагрузки |
| `PACKAGE_USAGE_STATS` (`tools:ignore="ProtectedPermissions"`) | `UsageAccessSensor`: имя активного приложения; доступ выдаётся пользователем вручную |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | карточка «жизнь в фоне»: системный диалог исключения из оптимизации батареи |
| `POST_NOTIFICATIONS` | уведомления Рури (Android 13+; запрашивается при первом запуске) |
| `WAKE_LOCK` | удержание CPU для фоновой работы (WorkManager/служба) |
| `SCHEDULE_EXACT_ALARM` | точные будильники (API 31+, отзываемое пользователем) |
| `USE_EXACT_ALARM` | будильники «часового» типа без запроса (API 33+); без обоих разрешений — fallback на `setExactAndAllowWhileIdle`/WorkManager |

### 2.3 `<application>`

| Атрибут | Значение |
|---|---|
| `android:allowBackup` | `false` |
| `android:fullBackupContent` | `@xml/backup_rules` (исключает всё: root, file, database, sharedpref, external) |
| `android:dataExtractionRules` | `@xml/data_extraction_rules` (то же для cloud-backup и device-transfer) |
| `android:label` | `RU-R1` |
| `android:usesCleartextTraffic` | `false` |
| `android:theme` | `@style/Theme.AppCompat.NoActionBar` (из библиотеки AppCompat) |
| `android:icon` | **не задан** (ресурсов `mipmap`/`drawable` в проекте нет) |

### 2.4 Компоненты

| Тип | Класс | Атрибуты | intent-filter / прочее |
|---|---|---|---|
| Activity | `.MainActivity` | `exported="true"`, `launchMode="singleTask"` | `action.MAIN` + `category.LAUNCHER` |
| Service | `.RuriService` | `exported="false"`, `stopWithTask="false"`, `foregroundServiceType="specialUse"` | `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="companion_ai_life"/>` |
| Service | `.NotificationMonitor` | `label="Рури: мониторинг уведомлений"`, `permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"`, `exported="true"` | `action android.service.notification.NotificationListenerService` |
| Receiver | `.BootReceiver` | `exported="true"`, `enabled="true"` | `action android.intent.action.BOOT_COMPLETED` |
| Receiver | `.AlarmReceiver` | `exported="false"` | без intent-filter |
| Provider | `androidx.core.content.FileProvider` | `authorities="${applicationId}.fileprovider"`, `exported="false"`, `grantUriPermissions="true"` | `meta-data android.support.FILE_PROVIDER_PATHS → @xml/filepaths` |

`res/xml/filepaths.xml`: единственный путь `<files-path name="backup_exports" path="backup/exports/" />` (экспорт архива памяти).

Других Activity/Service/Receiver/Provider нет. `AccessibilityService`, `MediaProjection`, камера, микрофон — не объявлены.

---

## 3. ИНТЕРФЕЙС (`app/src/main/assets/index.html`)

Один файл: 2662 строки, ~130 КБ, HTML + CSS + JS вместе. Загружается в `WebView` как `file:///android_asset/index.html`. `<html lang="ru">`, `<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">`, `<meta name="color-scheme" content="dark">`, `<meta name="theme-color" content="#08090d">`, `<title>Рури</title>`.

### 3.1 Настройки WebView и моста (`MainActivity.kt`)

| Параметр | Значение |
|---|---|
| `javaScriptEnabled` | true |
| `domStorageEnabled` | true (страница DOM storage не использует) |
| `allowFileAccess`, `allowContentAccess` | true |
| `allowFileAccessFromFileURLs`, `allowUniversalAccessFromFileURLs` | false |
| `javaScriptCanOpenWindowsAutomatically` | false |
| `safeBrowsingEnabled` | true (API 26+) |
| `shouldOverrideUrlLoading` | пропускает только `file:///android_asset/index.html`; `http(s)` открывает внешним браузером; остальное блокируется |
| `onPageFinished` | вызывает `window.startOnboarding()`, `pushQueueState()`, `openPendingMessageIfReady()` |
| `onShowFileChooser` | системный выбор файла; для изображений `type="image/*"`, для остального `*/*` + снятие `EXTRA_MIME_TYPES` (иначе `.md` нельзя выбрать) |
| Мост | `web.addJavascriptInterface(Bridge(), "Ruri")`; все методы `@JavascriptInterface` во внутреннем классе `Bridge` |
| Обратные вызовы | `web.evaluateJavascript("window.<имя> && window.<имя>(...)")` из `mainHandler.post` |

### 3.2 Общая структура: вкладки, экраны, идентификаторы

Корневой контейнер `#app.app`. Три `<section class="pane" data-pane="…">` плюс нижняя навигация и оверлей онбординга.

| Экран | `id` секции | `data-pane` | Шапка (`.topbar`) | Содержимое |
|---|---|---|---|---|
| ЧАТ (активен по умолчанию, `.pane.on`) | `pane-chat` | `chat` | аватар «Р» (`.avatar`), заголовок «РУРИ» (`.topbar-title`), статус `#chatStatus`; кнопки `#pickImage` (скрепка, svg), `#styleToggle` («РП», `.icon.style-toggle`), `#refreshChat` (svg) | полоса очереди `#queueBar` (`#queueText`), лента `#feed` → `#messages`, композер: `#input` (textarea), `#send` |
| ПАМЯТЬ | `pane-memory` | `memory` | заголовок «ПАМЯТЬ», статус `#memoryStatus` | чипы `#memoryChips`, область `#memoryView` (`.scroll`) |
| НАСТРОЙКИ | `pane-settings` | `settings` | заголовок «НАСТРОЙКИ» | `#settingsScroll` (`.scroll`) с карточками |

Нижняя навигация `nav.tabbar` (`.tab` + `.tab-label`): `data-pane="chat"` → «ЧАТ», `data-pane="memory"` → «ПАМЯТЬ», `data-pane="settings"` → «НАСТРОЙКИ». Переключение — `showTab(name)`.

Чипы памяти (`#memoryChips`, `button.chip[data-chip]`):

| `data-chip` | Подпись | Рендерер |
|---|---|---|
| `L0` (по умолчанию `.on`) | ЖУРНАЛ | `renderJournal` |
| `L1` | ФАКТЫ | `renderFacts` |
| `L2` | ДНЕВНИК | `renderDiary` |
| `INS` | МОИ ВЫВОДЫ | `renderInsights` |
| `L3` | АВТОБИОГРАФИЯ | `renderAutobiography` |
| `L4` | СОСТОЯНИЕ | `renderLifeState` |
| `EMO` | Эмоции | `renderEmotions` |
| `SELF` | Себя | `renderSelfModel` |

Фильтры журнала (`JOURNAL_FILTERS`, `select#journalFilter`): `all` «ВСЕ СОБЫТИЯ», `message` «СООБЩЕНИЯ», `tool_call` «ВЫЗОВЫ», `tool_result` «РЕЗУЛЬТАТЫ», `wake` «ПРОБУЖДЕНИЯ»; кнопка `#journalLoad` «Загрузить 100».

Карточки настроек (`.card` → `.card-label`):

| Карточка | Элементы |
|---|---|
| Подключение | `#keyState`, `#keyInput` (password), `#saveKey`, `#keyStatus` |
| МОДЕЛЬ | `#modelVariant` (select: `free`, `paid`, `routerai`, `closerouter`), `#modelStatus`, `#paidModelInput`, `#savePaidModel`; блок `#routeraiBlock` (`#routeraiKeyInput`, `#saveRouteraiKey`, `#routeraiKeyStatus`, `#routeraiModelInput`, `#saveRouteraiModel`); блок `#closerouterBlock` (`#closeRouterKeyInput`, `#saveCloseRouterKey`, `#closeRouterKeyStatus`, `#closeRouterModelInput`, `#saveCloseRouterModel`) |
| ПОИСК | `#serperKeyInput` (password), `#saveSerperKey`, `#serperKeyStatus`; ключ Serper хранится в зашифрованном слоте, без ключа поиск выключен |
| Личность | `#charName`, `#charStyle`, `#charAppearance`, `#saveCharacter`, `#characterStatus` |
| Правила сцен (РП) | `#sceneRules` (textarea, JSON), `#saveSceneRules`, `#reloadSceneRules`, `#sceneRulesStatus` |
| Внешность на одобрении | `#appearanceProposals`, `#appearanceProposalsRefresh`, `#appearanceProposalsStatus` |
| Резервные копии | `#backupState`, `#backupRefresh`, `#backupCreate`, `#backupSelect`, `#backupVerify`, `#backupRestore`, `#backupStatus` |
| жизнь в фоне | `#batteryAllow`, `#batteryStatus` |
| ДОКУМЕНТЫ | `#pickDocument`, скрытые `#docFile` и `#imageFile`, `#docStatus`, `#docList`, `#visionStatus`, `#checkVision` |
| Диагностика | `#diagHint`, `#diagRun`, `#diagLog`, `#diagState`, `#diagResult`, `#diagLogBox` |
| Длина ответа | `#tokenLimit` (`input[type=range] min=0 max=8192 step=128`), `#tokenLimitStatus` |
| Данные | `#exportBtn`, `#importBtn`, `#dataStatus`, скрытый `#importFile` |
| (подвал) | `.footnote` «Всё хранится только на этом телефоне.» |

Модальные экраны и диалоги:

| Вид | Идентификатор / вызов | Назначение |
|---|---|---|
| Оверлей онбординга | `#onboarding.onboarding` (`.onboarding-card`, `.onboarding-avatar` «Р», `h1` «РУРИ», `#onboardingStart` «Начать», `#onboardingNote`) | показывается, пока в `memory/L4_state.json` нет `onboarding_done: true` |
| Системный `confirm()` | `restoreBackup` | подтверждение восстановления копии |
| Системный `prompt()` | `rejectInsight`, `challengeInsight`, `decideAppearance` (reject) | ввод причины отказа/оспаривания |
| Системный `alert()` | `uploadImage` | ошибки обработки изображения |
| Системный выбор файла | `onShowFileChooser` WebView | документы, изображения, архив импорта |
| Системный share-chooser | `exportArchive` → `Intent.ACTION_SEND` | сохранение архива памяти |

Собственных HTML-модалей (кроме онбординга) нет.

### 3.3 Мост `window.Ruri`: все вызовы `call('имя', …)` из JS

Обёртка: `call(name, args, fallback)` — вызывает `window.Ruri[name].apply(Ruri, args)`, при отсутствии моста/метода, исключении или `null` возвращает `fallback`. Признак ошибки — строка, начинающаяся с `ERROR:` (`isErr`). `hasBridge()` проверяет наличие `Ruri.read`. Всего 61 уникальный метод, 67 мест вызова.

| Метод моста | Где вызывается (функция) | Зачем |
|---|---|---|
| `readLastEvents(filter, limit)` | `collectChatEvents` (`['message', 100]`), `renderJournalList` (`[memoryState.filter, 100]`) | последние события L0: сообщения чата и журнал с фильтром |
| `isMessageDeleted(id)` | `collectChatEvents` | скрыть сообщения, удалённые через tombstone |
| `markReadByCommander(id)` | `markReadRemote` | пометить ответы Рури прочитанными (квитанции) |
| `quotaSummary()` | `refreshStatus` | строка статуса в шапке: метка модели / «ждёт повтора» / ошибка / «Ключ Routeway не задан» |
| `readReceipts()` | `refreshChat` | квитанции `delivered` / `read_by_ruri` для галочек |
| `appendEvent(payloadJson)` | `submitMessage`, `uploadImage` | записать сообщение Командира в L0; натив также ставит его в очередь ответа, помечает доставленным и pending в OfflineQueue |
| `completeChat(callbackId, messageId)` | `submitMessage` (`[cbId, id]`), `uploadImage` (`['auto', id]`) | запустить генерацию ответа (`ChatEngine.respond`) в фоновом потоке |
| `retryPending()` | `retryPending` (кнопка «Повторить») | ручной повтор очереди |
| `deleteMessage(id)` | `deleteMessage` (долгое нажатие 600 мс или кнопка «×») | добавить tombstone |
| `copyText(text)` | `copyMessage` (фолбэк) | нативный буфер обмена, если `navigator.clipboard` недоступен |
| `queueStatus()` | `refreshQueue` | состояние очереди для полосы `#queueBar` |
| `roleplayMode()` | `styleOn`, `refreshStyleToggle` | состояние переключателя «РП» |
| `setRoleplayMode(bool)` | `toggleStyle` | включить/выключить режим ролевой игры |
| `tokenLimit()` | `refreshTokenLimit` | текущий потолок токенов (0 = автоматически) |
| `maxTokenLimit()` | `refreshTokenLimit` | максимум слайдера (8192) |
| `setTokenLimit(n)` | `saveTokenLimit` | сохранить потолок |
| `markOnboardingDone()` | `finishOnboarding` | записать `onboarding_done` в L4 |
| `read(path)` | `readText` → `loadCharacter`, `loadSceneRules`, `startOnboarding`, `saveCharacter` | чтение `core/character.json`, `core/appearance.json`, `core/scene_rules.json`, `memory/L4_state.json` |
| `readMemoryLayer(layer)` | `layerJson` (`L1`,`L2`,`L3`,`EMO`,`SELF`,`L4`), `layerText` (экспорт: `L0`–`L4`) | содержимое слоя памяти |
| `listInsights()` | `renderInsights` | выводы: факты L1 её происхождения (`reflection`, `self_reported`, `night_audit`) и неподтверждённые, плюс мысли L2 |
| `readEventsByIds(idsJson)` | `showInsightSources` | события-основания дословно |
| `challengeClaim(store, id, reason)` | `challengeInsight` | статус `challenged` |
| `rejectClaim(store, id, reason)` | `rejectInsight` | статус `rejected` |
| `rebuildAutobiography()` | `rebuildAutobiography` | пересборка L3 из фактов |
| `rawJournalIndex()` | `journalIndexSummary` (кнопка «Показать журнал») | счётчики записей журнала по типам |
| `routewayKeyState()` | `loadConnection` | наличие ключа Routeway (`has_key`) |
| `setRoutewayKey(key)` | `saveKey` | сохранить ключ Routeway в свой слот |
| `modelVariant()` | `loadModelVariant` | активный вариант `free`/`paid`/`routerai`/`closerouter` |
| `setModelVariant(v)` | `changeModelVariant` | переключить вариант |
| `paidModelId()` | `loadModelVariant` | id платной модели |
| `setPaidModelId(id)` | `savePaidModelId` | переопределить id платной модели |
| `routeraiKeyState()` | `loadRouterai` | `has_key`, `active`, `model` для routerai |
| `setRouteraiKey(key)` | `saveRouteraiKey` | ключ routerai в свой слот |
| `setRouteraiModelId(id)` | `saveRouteraiModel` | id модели routerai |
| `closeRouterKeyState()` | `loadCloseRouter` | то же для closerouter |
| `setCloseRouterKey(key)` | `saveCloseRouterKey` | ключ closerouter |
| `setCloseRouterModelId(id)` | `saveCloseRouterModel` | id модели closerouter |
| `setSerperKey(key)` | `saveSerperKey` | ключ веб-поиска Serper в отдельный зашифрованный слот |
| `serperKeyState()` | `loadSerper` | `{has_key}`: задан ли ключ поиска |
| `write(path, content)` | `saveCharacter` (`core/character.json`, `core/appearance.json`), `saveSceneRules` (`core/scene_rules.json`) | запись identity-файлов; натив разрешает **только** эти три пути (`selfDescribingPaths`), делает snapshot и пишет событие `self_description_changed` |
| `listAppearanceProposals()` | `loadAppearanceProposals` | ожидающие и решённые предложения об изменении внешности |
| `approveAppearanceProposal(id)` | `decideAppearance` | одобрить |
| `rejectAppearanceProposal(id, reason)` | `decideAppearance` | отклонить (с причиной) |
| `revertAppearanceChange(id)` | `decideAppearance` | вернуть прежнее значение |
| `readAutomaticBackupStatus()` | `loadBackups` | число копий, лимит, последняя, список |
| `createAutomaticBackupNow()` | `createBackup` | создать копию |
| `verifyAutomaticBackup(name)` | `verifyBackup` | проверка целостности |
| `restoreAutomaticBackup(name)` | `restoreBackup` | восстановление |
| `getDiagnostics()` | `renderDiagState` | снимок состояния (сеть, маршрут, очередь, память, копии) |
| `runDiagnostics()` | `runLiveDiagnostics` | живая сетевая проверка (до 20 с) |
| `readDiagnosticsLog()` | `toggleDiagLog` | журнал диагностики |
| `isIgnoringBatteryOptimizations()` | `loadBackground` | состояние исключения из оптимизации батареи |
| `requestIgnoreBatteryOptimizations()` | `allowBackground` | открыть системный запрос |
| `listDocuments()` | `loadDocuments` | список загруженных документов |
| `saveDocument(name, base64)` | `uploadDocument` | сохранить документ |
| `deleteDocument(name)` | обработчик `.doc-del` | удалить документ |
| `visionStatus()` | `loadVisionStatus` | состояние поддержки изображений |
| `checkVisionSupport()` | `checkVision` | проба поддержки изображений |
| `describeImage(name, base64)` | `uploadImage` | получить описание изображения |
| `exportArchive(json)` | `exportData` | записать архив в `files/backup/exports/` и открыть share |
| `importArchive(json)` | `importData` | заменить память содержимым архива (обязателен `memory/L0_raw.jsonl`) |

Методы моста, которые страница **не вызывает**: `readPublicRuntimeConfig`, `saveRuntimeConfig`, `readLastLines`, `list`, `exists`, `markCommanderSeen` (вызывается из `onResume`), `hasPostNotificationsPermission`, `requestPostNotificationsPermission`, `openNotificationAccessSettings`, `hasUsageAccess`, `openUsageAccessSettings`, `openUrl`, `routeraiModelId`, `closeRouterModelId`.

### 3.4 Глобальные функции `window.*`, вызываемые из Kotlin

| Функция | Аргументы | Откуда вызывается | Что делает |
|---|---|---|---|
| `window.onNativeChatResult` | `(callbackId, reply, error)` | `completeChat` (успех), `attemptPendingTurn` (`callbackId='auto'`) | снимает pending, обновляет чат, при отсутствии ответа в L0 добавляет его локально |
| `window.onNativeChatError` | `(callbackId, json)` | `completeChat`/`attemptPendingTurn` (сбой) | добавляет карточку ошибки (`kind`, `message`, `explanation`, `retryable`, `next_retry_at`, `attempt`) |
| `window.onNativeQueueState` | `(json)` | `pushQueueState` | перерисовывает полосу очереди и статус |
| `window.startOnboarding` | — | `onPageFinished` | показывает/скрывает оверлей по `onboarding_done` |
| `window.refreshOnboarding` | — | `onResume` | обёртка над `startOnboarding` |
| `window.openMessageById` | `(id)` | intent-экстра `message_id` (уведомление) | открывает вкладку чата, подсвечивает сообщение `.focus` на 2,6 с, прокручивает |

Собственные колбэки `window.onNative*`: ровно три (`onNativeChatResult`, `onNativeChatError`, `onNativeQueueState`).

### 3.5 Отправка сообщения: `sendMessage` → мост → очередь

1. `sendMessage()`: читает `#input`, обрезает конечные пробелы, пустое — игнор; очищает поле, `resizeInput()`, `updateSendState()`, очищает список ошибок, вызывает `submitMessage(text)`. Отправка: клик `#send` или `Enter` (без Shift) на не-сенсорном устройстве (`isTouchDevice()`).
2. `submitMessage(text)`: `id = 'm' + Date.now() + random`; `payload = {type:'message', who:'commander', text, id}`.
3. `call('appendEvent', [payload])`. Натив проверяет `type=='message'`, `who=='commander'`, непустой текст, `id` по шаблону `[A-Za-z0-9_-]{1,200}`; пишет в L0 (`FileManager.appendEvent`), ставит в `CommanderReplyQueue`, `Receipts.delivered`, `OfflineQueue.markPending`. При ошибке текст возвращается в поле и показывается карточка ошибки.
4. Оптимистично добавляет сообщение в `chatState.events`, `renderChat`.
5. `callbackId = 'cb' + …`; `call('completeChat', [callbackId, id])`. Натив проверяет id и что сообщение — от Командира в L0, затем в `chatExecutor` вызывает `ChatEngine.respond`. При успехе — `window.onNativeChatResult(callbackId, reply, null)` (и уведомление, если Activity не на экране); при сбое — `scheduleRetryIfNeeded` (WorkManager `LifeScheduler.scheduleCommanderReplyRetry` + `mainHandler.postDelayed`) и `window.onNativeChatError(callbackId, payload)`.
6. JS ставит `chatState.pending[callbackId] = {messageId, timer}` с таймаутом 90 000 мс (`expirePending` → карточка «Рури не ответила за 90 секунд», retryable).
7. Очередь: `refreshQueue()` читает `queueStatus()`; `renderQueue` показывает `#queueBar`, если `pending > 0` или есть `last_error_kind`/`last_error_text`: «в очереди: N · повтор через mm:ss · <метка ошибки> · <текст>». Таймер 1 с (`updateCountdowns`) обновляет обратный отсчёт; каждый 3-й тик при наличии pending/повторяемой ошибки — `refreshQueue()`.

Удаление: долгое нажатие 600 мс (`touchstart`/`mousedown`) или кнопка «×» → `deleteMessage(id)` → tombstone; узел удаляется без перерисовки. Копирование: кнопка «⧉» → текст из `chatState.events` (не из DOM), `navigator.clipboard.writeText`, фолбэк `copyText`; индекс пересчитывается по `data-mid`.

### 3.6 Рендеринг

| Область | Функция | Как устроено |
|---|---|---|
| Чат | `collectChatEvents` → `renderChat(animateAll, forceBottom)` | `readLastEvents('message',100)` в обратном порядке; `who` → `ruri`/`commander`; текст из `ev.text` или `item.content`; удалённые пропускаются. HTML собирается строкой, всё через `esc()`. Узел `.msg.her\|.mine[.rise]` с `data-mid` → `.bubble` + `.meta` (время, галочки, «⧉», «×»). Индикатор `.msg.her.typing` с тремя `.dot` и «Рури печатает…». Ошибки — `.sys` (`.sys-head` с меткой `kindLabel`, `.sys-text`, `.sys-note`, `.sys-foot` с countdown или кнопкой «Повторить»). Пустое состояние `.empty`. Прокрутка к низу, если пользователь был в 90 px от низа или первый рендер. Список ошибок ограничен 6 |
| Метки ошибок | `kindLabel` | `bad_key`, `no_key`, `no_credits`, `forbidden`, `rate_limited`, `provider_error`, `server_error`, `network_failed`, `network`, `offline`, `timeout`, `bad_model_path`, `model_error`, `empty_reply` → русские подписи |
| Журнал (L0) | `renderJournal` → `renderJournalList` | `select#journalFilter` + «Загрузить 100»; строки `.journal-row.journal-expand`: `.journal-time` (`dateOf`), `.badge` с типом, `.journal-text`; тап раскрывает `pre.journal-details` с полным JSON события |
| Факты (L1) | `renderFacts` | `readMemoryLayer('L1')` → массив или `{facts:[…]}`, новые сверху; `.fact` с `.fact-text` и `.fact-meta` (категория · уверенность % · дата) |
| Дневник (L2) | `renderDiary` | только записи с `kind === 'thought'` (по умолчанию `thought`), новые сверху; `.entry` → `.entry-time`, `.entry-text` |
| Выводы (INS) | `renderInsights` | сортировка по `ts`/`created_at` убыв.; статус `asserted`→«ФАКТ», `assumption`→«ПРЕДПОЛОЖЕНИЕ», `challenged`→«ОСПОРЕНО», `rejected`→«ОТВЕРГНУТО»; до 8 id-источников (по 14 символов); кнопки «Это не так» (`data-insight="challenge"`), «Отвергнуть» (только для `challenged`), «Источники»; фильтры `.btn.mini` (`data-insight="filter"`: `all`, `asserted`, `assumption`, `challenged`, `rejected`); `confidenceLine` для L2 пишет «дневниковая запись» без уверенности |
| Автобиография (L3) | `renderAutobiography`, `rebuildAutobiography` | строка или `{summary, updated_at\|last_compressed, method, source_fact_count}`; мета «Обновлено …», «локально, без модели», «фактов N»; кнопка `#rebuildAutobio` «Пересобрать» → `rebuildAutobiography()`; статус `#autobioStatus` |
| Эмоции (EMO) | `renderEmotions`, `moodFrom`, `EMOTION_NAMES` | `readMemoryLayer('EMO')` → `values` (или сам объект); каждая — `.mood-row` с `.mood-name`, `.mood-bar`/`.mood-fill` (ширина = значение 0–100), `.mood-value`. Каналы: `joy`, `affection`, `anger`, `sadness`, `anxiety`, `interest`, `boredom`, `lust`, `fatigue`, `longing` (для `boredom` и `lust` русских подписей нет). Настроение: порог 60 (`anger>60 && sadness>50` → «обиженная», `anger` → «раздражённая», `sadness` → «грустная», `longing` → «тоскующая», `anxiety` → «тревожная», `joy>60 && affection>60` → «ласковая», `interest` → «увлечённая», `boredom` → «скучающая», `lust` → «томная»; `fatigue>70` → «уставшая»; иначе «собранная») |
| Себя (SELF) | `renderSelfModel` | `identity` (`.mood-line`), список «Умею» (`known_capabilities`), «Ограничения» (`limitations`), «Фокус: …» (`current_focus`) |
| Состояние (L4) | `renderLifeState` | ключи по алфавиту → `.kv` (`.kv-k`, `.kv-v[.mono]`); объекты выводятся как JSON |
| Диагностика | `renderDiagState`, `liveDiagHtml`, `runLiveDiagnostics`, `toggleDiagLog`, `journalIndexSummary` | снимок: Сеть, Подключение, Адрес, Ключ, Нужен VPN, Очередь, Память, Копии, Последняя попытка. Живая проверка: `.verdict.ok\|.bad`, блок `.kv`, `.stages` → `.stage.ok\|.bad\|.skip` (`.stage-icon`, `.stage-name`, `.stage-ms`, `.stage-detail`), `details.tail` с хвостом журнала. Кнопка «Показать журнал» — `.log-box` с `.log-line` (новые сверху) и атрибут `data-journal` со сводкой журнала |
| Документы/изображения | `loadDocuments`, `uploadDocument`, `uploadImage`, `loadVisionStatus`, `checkVision` | файл читается `FileReader.readAsDataURL` → base64 → `saveDocument`/`describeImage`. Изображение: описание сохраняется как сообщение Командира `[изображение имя] …` через `appendEvent` + `completeChat('auto', id)`. Список `.doc-row` с `.doc-name` и кнопкой `.doc-del` «×» |
| Резервные копии | `loadBackups`, `createBackup`, `verifyBackup`, `restoreBackup` | строка «Копий: N из M · последняя: … · дата», `select#backupSelect` |
| Данные | `exportData`, `importData` | экспорт собирает `{memory/L0_raw.jsonl, memory/L1_facts.json, memory/L2_diary.json, memory/L3_summary.json, memory/L4_state.json, core/character.json}` → `exportArchive`; импорт читает файл и передаёт текст в `importArchive` |
| Переключение вкладок | `showTab` | `chat` → `refreshChat`; `memory` → `loadMemory`; `settings` → `refreshSettings` (загружает все карточки) |
| Инициализация | `init` | `bindEvents`, `resizeInput`, `updateSendState`, `refreshChat(true,true)`, `refreshQueue`, `refreshSettings`, `startOnboarding`, `setInterval` 1 с |

Состояние держится в переменных: `chatState = {tab, events, receipts, rendered, pending, errors, seen, queue, firstRender}`, `memoryState = {chip:'L0', filter:'all'}`, `INSIGHT_FILTER = 'all'`.

### 3.7 Ограничения — подтверждение по коду

| Ограничение | Подтверждение |
|---|---|
| ES5 | весь скрипт на `var` и `function`; поиск `=>` и шаблонных строк — 0 совпадений; `let`/`const`/`class` не используются; колбэки — `function(…){}` |
| Без localStorage | поиск `localStorage`, `sessionStorage`, `indexedDB` — 0 совпадений; всё состояние в JS-переменных и файлах через мост |
| Без внешних ресурсов | нет `<link>`, нет `<script src>`, нет `fetch`/`XMLHttpRequest`, нет `http(s)://` в файле; иконки — inline `<svg>`; шрифты — системные стеки |
| Без сборщика | файл не транспилирован и не минифицирован, подключается как asset как есть |
| Прочее | `alert`/`confirm`/`prompt` — системные диалоги WebView; `FileReader`, `navigator.clipboard` (с фолбэком), `matchMedia`, `setInterval` |

---

## 4. СТИЛЬ

### 4.1 Переменные `:root`

| Переменная | Значение |
|---|---|
| `--bg` | `#08090d` |
| `--bg-2` | `#0b0d13` |
| `--panel` | `#11141b` |
| `--panel-2` | `#161a23` |
| `--line` | `#232a36` |
| `--line-soft` | `#1a202a` |
| `--text` | `#eaeef6` |
| `--text-2` | `#c3cad8` |
| `--muted` | `#7b8494` |
| `--accent` | `#a78bfa` (фиолетовый) |
| `--accent-soft` | `rgba(167,139,250,.14)` |
| `--ok` | `#4ade80` |
| `--bad` | `#f87171` |
| `--warn` | `#fbbf24` |
| `--r` | `16px` |
| `--shadow` | `0 12px 30px rgba(0,0,0,.38)` |
| `--mono` | `ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace` |

Тёмная тема единственная. Фон `body`: `--bg` + радиальный градиент `radial-gradient(120% 70% at 50% -10%, rgba(124,102,240,.18), transparent 62%)`. Шрифт: `15px/1.55 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif`. Все заголовки/метки/кнопки — `--mono` с разрядкой (`letter-spacing` .1–.32em) и UPPERCASE. `prefers-reduced-motion` отключает анимации.

### 4.2 Ключевые классы

| Класс | Облик |
|---|---|
| `.app` | flex-колонка на `100dvh`, `overflow:hidden` |
| `.pane` / `.pane.on` | скрытая панель / видна с анимацией `paneIn` (fade + сдвиг 6 px, .22 s) |
| `.topbar` | фон `rgba(9,11,16,.94)`, нижняя граница `--line-soft`, отступ сверху `safe-area-inset-top` |
| `.topbar-title` | `700 13px --mono`, разрядка .22em |
| `.topbar-sub` | `11px --mono`, `--muted`, эллипсис |
| `.avatar`, `.empty-mark`, `.onboarding-avatar` | круг с градиентом `150deg #cbb8ff → #8f76f5`, тёмная буква «Р», свечение фиолетом |
| `.icon` | кнопка 38×38, радиус 12, фон `--panel-2`, граница `--line`, svg 17 px; `.style-toggle.on` — `--accent-soft` + фиолетовый текст |
| `.tabbar` / `.tab` / `.tab.on` | нижняя навигация, фон `rgba(9,11,16,.97)`; вкладка — svg 20 px + подпись `700 9.5px --mono`; активная — светлый текст, фон `rgba(167,139,250,.1)`, иконка `--accent` |
| `.queue` | полоса `rgba(124,102,240,.1)`, мигающая точка `.queue-dot`, текст `11px --mono` |
| `.feed` | прокручиваемая лента, отступы 16/14 px |
| `.msg` | колонка, `max-width:84%`; `.her` слева, `.mine` справа; `.rise` — анимация появления `.3 s` |
| `.bubble` | радиус 18 px, отступы 11/14 px, `white-space:pre-wrap`; её — фон `--panel-2`, граница `--line-soft`, срез нижнего левого угла 6 px; своя — градиент `158deg #7261ec → #4b39c9`, граница `rgba(167,139,250,.5)`, текст `#f6f4ff`, срез нижнего правого угла, тень синяя |
| `.msg.sel .bubble` | рамка `rgba(167,139,250,.7)`; `.msg.focus` — двойное свечение + `focusPulse` |
| `.meta` | строка `10px --mono` под пузырём: время, `.tick` («✓» фиолетовый, `.read` → «✓✓» `#8ee6a8`), `.copy` «⧉» (полупрозрачный), `.del` «×» (круглая кнопка, видна только у выбранного) |
| `.msg.typing .bubble` | три точки `.dot` с анимацией и подпись «Рури печатает…» |
| `.sys` | карточка ошибки: фон `rgba(248,113,113,.07)`, граница красная, заголовок `#ffb4b4`, `.countdown` жёлтый |
| `.empty` | по центру: аватар-круг и текст `--muted` |
| `.composer` | фон `--bg-2`, textarea фон `#0a0c12`, радиус 16, высота 44–132 px; фокус — фиолетовая рамка |
| `.send` | кнопка 44×44, градиент `#8571f6 → #5a45d6`, стрелка svg |
| `.btn` | `700 11px --mono` UPPERCASE, радиус 12, фон `--panel-2`, граница `--line`; `.primary` — фиолетовый градиент с белым текстом; `.ghost` — прозрачный; `.mini` — меньше; `.on` — подсветка |
| `input[type=text\|password]`, `select`, `textarea` | фон `#0a0c12`, граница `--line`, радиус 12, фокус — фиолетовая рамка + свечение |
| `.card` | фон `--panel`, граница `--line-soft`, радиус `--r`, отступ 15 px, тень `--shadow`; `.card-label` — `700 10px --mono` UPPERCASE; `.field-label` — 9.5 px; `.hint` — 13 px `--text-2` |
| `.row-actions` | обёртка кнопок с отступами 8 px |
| `.inline-status` | `12px --mono`, `--muted`; `.good` → `#9ae6b4`, `.bad` → `#ffb4b4` |
| `.chips` / `.chip` / `.chip.on` | горизонтальная прокрутка; чип — пилюля (999 px), `700 10px --mono`; активный — фиолетовая рамка и фон |
| `.journal-row`, `.journal-time`, `.badge`, `.journal-details`, `.journal-head` | строка журнала с временем и бейджем типа; детали — тёмный `<pre>` `#05070c` |
| `.fact`, `.fact-text`, `.fact-meta` | карточка факта, радиус 14 |
| `.entry`, `.entry-time`, `.entry-text` | запись дневника с разделителем |
| `.kv`, `.kv-k`, `.kv-v`, `.kv-v.mono` | двухколоночная строка «ключ 42% / значение» |
| `.mood-line`, `.mood-row`, `.mood-name`, `.mood-bar`, `.mood-fill`, `.mood-value` | эмоции: подпись 96 px, полоса высотой 8 px с градиентом `--accent → #f0abfc`, число |
| `.self-block`, `.self-title`, `.self-list` | блоки «Умею»/«Ограничения» списками |
| `.verdict.ok` / `.verdict.bad` | зелёная/красная плашка результата диагностики |
| `.stages`, `.stage`, `.stage-icon`, `.stage-name`, `.stage-ms`, `.stage-detail` | таблица стадий проверки с иконками ✔/✕/— |
| `.log-box`, `.log-line`, `.tail` | тёмный журнал (`#070810`), сворачиваемый `<details>` |
| `.doc-row`, `.doc-name`, `.doc-del` | строка документа с кнопкой удаления |
| `.placeholder` | пунктирная заглушка с текстом по центру |
| `.footnote` | серый центрированный текст `10.5px --mono` |
| `.onboarding`, `.onboarding-card`, `.onboarding-note` | полноэкранный оверлей с радиальным градиентом `#191430 → #08090d`, карточка до 360 px |

Классы, которые JS ставит в разметку, но которых **нет** в CSS: `.insight`, `.insight-head`, `.insight-status`, `.insight-meta`, `.insight-src`, `.insight-note`, `.insight-detail`, `.src-id`, `.src-none`, `.st-<status>`, `.kv-block`, `.small`, `.retry` (оформлены частично inline-стилями). Анимации: `paneIn`, `pulse`, `rise`, `focusPulse`, `dotPulse`.

---

## 5. ТЕСТЫ

### 5.1 Устройство

| Аспект | Значение |
|---|---|
| Фреймворк | JUnit 4 (`junit:junit:4.13.2`), `org.junit.Test`, `org.junit.Assert.*` |
| JSON | `org.json:json:20240303` (`JSONObject`, `JSONArray`) |
| Запуск | `gradle :app:testDebugUnitTest` (CI) |
| Android API на JVM | `testOptions.unitTests.returnDefaultValues = true` — `android.util.Log` возвращает значения по умолчанию; Android Keystore недоступен |
| Изоляция ФС | `Files.createTempDirectory("ruri-…").toFile()` + `FileManager.init(dir)` в `finally { dir.deleteRecursively() }` |
| Чтение исходников | `object RepoSources { fun text(relative: String): String }` — ищет файл по корням `""`, `"app/"`, `"../"`, `"../app/"`, читает как UTF-8; если файл не найден, возвращает `""`. Используется для утверждений о связке (`fun <метод>(` в `MainActivity.kt`, наличие `id="…"` в `index.html`, отсутствие удалённых файлов) |
| Проверка моста | `UiBridgeContractTest.uiOnlyCallsBridgeMethodsThatExist` regex'ом собирает `call('имя'` и `Ruri.имя` из `index.html` и требует, чтобы в `MainActivity.kt` было `fun <имя>(` |

### 5.2 Все тестовые файлы (`app/src/test/java/com/ruri/`, 33 файла, 10 098 строк)

| Файл | Классы | Назначение |
|---|---|---|
| `AlarmsTest.kt` | `AlarmsTest` | хранилище будильников и действие для модели без Android (без AlarmManager) |
| `BackupPolicyTest.kt` | `BackupPolicyTest` | политика скользящих резервных копий |
| `BMessageLifecycleTest.kt` | `TurnInFlightTest`, `ReplyMessageIdTest`, `CommanderPresenceOnMessageTest`, `ReceiptsAndTombstoneTest`, `TimestampNormalizationTest`, `L0FullEventFilterTest`, `DiaryDedupTest`, `L4AtomicUpdateTest`, `PerMessageReplyAssociationTest` | жизненный цикл сообщения: флаг «ход выполняется», id ответа, присутствие Командира, квитанции и tombstone, нормализация времени, фильтр событий L0, дедуп дневника, атомарное обновление L4, связь ответа с сообщением |
| `CommanderPresenceRegressionTest.kt` | `CommanderPresenceRegressionTest` | регрессия отметки присутствия Командира |
| `CommanderReplyQueueTest.kt` | `CommanderReplyQueueTest` | очередь ответов Командиру |
| `DiaryCadenceTest.kt` | `DiaryCadenceTest` | каденция записей дневника |
| `DiaryThoughtOnlyTest.kt` | `DiaryThoughtOnlyTest` | в дневник попадают только мысли |
| `DocumentResultLimitTest.kt` | `DocumentResultLimitTest` | документ получает лимит 18 000 символов, а не общий 9 000; длинная страница не режется; автоматическое чтение целиком укладывается в бюджет документа |
| `GoalsTest.kt` | `GoalsTest` | хранилище целей: добавление и журналирование, предел 20 и дедупликация, закрытие в `completed`, неоднозначный текст, цели и задачи не смешиваются |
| `EmotionEngineTest.kt` | `EmotionClampTest`, `SignedDeltaTest`, `DecayTest`, `AutonomousDriftTest`, `EmotionLineStripTest`, `MoodLabelTest`, `EmotionEpisodeTagsTest`, `InitiativeGateEmotionTest`, `LegacyEmotionMigrationTest`, `EmotionOncePerMessageTest`, `ReplyReliefOnceTest`, `FatigueResetV1Test` (все наследуют `EmotionEngineTestBase`) | движок эмоций: клэмп 0–100, знаковые дельты, затухание, дрейф, вырезание строки эмоции, метка настроения, теги эпизодов, гейт инициативы, миграция старого конфига, однократность на сообщение, снятие напряжения ответом, сброс усталости |
| `EmotionNeedsInitiativeTest.kt` | `FatigueRecovery7hTest`, `SilenceGrowth9hTest`, `SatisfyBy8MessagesTest`, `PressureThresholdTest`, `RecentConversationStopsSilenceGrowthTest`, `RecentConversationBlocksInitiativeTest`, `GuaranteeAt100Test`, `VetoAutonomyTest`, `PureAutonomyDecidesTest`, `NoReflectionTimerTest`, `DriveCheckIntervalTest`, `ScaleAnchorsInPromptTest`, `ThinkingNotFatiguingTest`, `ActiveTaskFatiguesTest`, `AuditableInitiativeRollTest`, `EmotionDeltaCrashSafetyTest` | эмоциональные потребности и инициатива: восстановление усталости за 7 ч, рост тишины, насыщение сообщениями, пороги давления, блокировка при недавнем разговоре, гарантия при 100, вето, интервалы, шкала в промпте, аудируемость броска, устойчивость к сбою дельты |
| `EventQueueTest.kt` | `EventQueueTest` | очередь событий (revision, дедупликация) |
| `FactExtractorTest.kt` | `FactExtractorTest` | извлечение фактов |
| `LifeStateRecoveryTest.kt` | `LifeStateRecoveryTest` | восстановление L4 |
| `LocalBackupManagerTest.kt` | `LocalBackupManagerTest` | локальные резервные копии |
| `MemoryConsolidatorTest.kt` | `MemoryConsolidatorTest`, `AutobiographyRebuildTest` | консолидация L3; «L3 is facts-driven now, and the Commander can force a rebuild from the interface» |
| `MemoryRetrieverTest.kt` | `MemoryRetrieverTest` | поиск по памяти |
| `NotificationDeduperTest.kt` | `NotificationDeduperTest` | дедупликация уведомлений |
| `NotificationTextExtractorTest.kt` | `NotificationTextExtractorTest` | извлечение текста уведомлений |
| `OfflineQueueTest.kt` | `OfflineQueueTest` | офлайн-очередь |
| `OutcomeDigestClaimsTest.kt` | `OutcomeDigestClaimsTest` | проверка утверждений сверяется с успешными `tool_result` текущего хода: честные чтение, просмотр и поиск не считаются выдумкой, провалившийся или отсутствующий инструмент — считается; `wake` открывает автономный ход; `build` считает инструменты предыдущего хода |
| `OwnCodeTest.kt` | `OwnCodeTest` | список и пагинация снимка исходников, отказ от path traversal и страницы за концом, честное «снимка нет», `executeTool` для списка и страницы |
| `OwnCodeAssetsTest.kt` | `OwnCodeAssetsTest` | побайтовое совпадение `assets/own_code` с 65 `.kt`, `index.html`, манифестом и тремя XML; отсутствие лишних файлов в снимке |
| `RouteMetaTest.kt` | `RouteMetaTest` | метаданные маршрута (бюджет автономии) |
| `RuriDownGradeTest.kt` | 77 классов + `object RepoSources` (см. 5.3), 5619 строк | регрессии после «даунгрейда» и все последующие fix'ы |
| `SecretRedactorTest.kt` | `SecretRedactorTest` | маскирование секретов |
| `SecretStorePublicConfigTest.kt` | `SecretStorePublicConfigTest` | публичная часть конфига без ключей |
| `StrictRefusalRegexTest.kt` | `StrictRefusalRegexTest` | регулярка отказа |
| `TasksTest.kt` | `TasksTest` | хранилище задач: добавление и журналирование, дубль, предел 20, секрет, короткий текст, повреждённый файл сохраняется, прочие ключи файла не теряются, закрытие в `completed`, порядок, поиск по тексту и неоднозначность, драйв `completion`, в восстановленном L4 нет копии задач |
| `TaskToolsTest.kt` | `TaskToolsTest` | инструменты задач и целей в `parseAction` и `ToolLoop`, исполнение `executeTool`, `origin` автономного пути, строки задач и целей в промптах чата и Thinker, отсутствие задач из L4, отвергнутые факты не попадают в промпт мысли, `taskHint` — валидный JSON с четырьмя примерами, `read_own_code` и `ownCodeHint` в обоих промптах |
| `ThinkerTest.kt` | `ThinkerTest` | автономное мышление |
| `WebSearchTest.kt` | `WebSearchTest` | `web_search` принимается парсером и проходит через `ToolLoop`; без ключа — честный отказ; ключ поиска не утекает в конфиг и открытые файлы; подсказка о поиске появляется по просьбе или при заданном ключе |
| `WriteDiaryNeverLostTest.kt` | `WriteDiaryNeverLostTest`, `ThoughtProseSurvivesTest`, `InitiativeNotLostTest`, `ChatWriteDiaryRoutedTest`, `NoThrowOnJsonOnlyTest` | запись дневника не теряется |

Инструментальных тестов (`androidTest`) нет.

### 5.3 Классы в `RuriDownGradeTest.kt` (имя + назначение; в кавычках — док-комментарий, иначе — по содержимому тестов)

| № | Класс | Назначение |
|---|---|---|
| — | `object RepoSources` | «Reads repository sources so the tests can assert wiring, not only behaviour.» |
| 1 | `RouteCanonicalConfigTest` | `Route.ensure` держит ровно один маршрут Routeway (`needs_vpn`), удаляет устаревшие ключи (`route_tasks`, `nsfw_override`, `free_only`, …), не пишет ключ открытым текстом, не трогает память |
| 2 | `RetryPolicyTest` | временные сбои повторяются через 10 000 мс, терминальные (`no_key`, `auth`, `bad_request`, `config`, `refusal`) не повторяются, состояния провайдера не терминальны, лимит попыток ≥ 500 (потом 60 000 мс), объяснения называют причину |
| 3 | `RouteSelectorClassifyTest` | классификация HTTP-ошибок: 429 → `rate_limit`/`quota`, 401 → `auth`, 402 → `no_credits`, 403 → `region`/`forbidden`, 404 → `bad_request`, 503 → `server`; таймаут/неизвестный хост |
| 4 | `TransportStageDiagnosticsTest` | проба без ключа падает до сети со стадией `KEY`; каждая стадия имеет `name`, `ms`, `ok`, `detail`; извлечение сообщения API |
| 5 | `FullMemoryGuardTest` | `hasFullMemoryContext` требует слои L0–L3 и диалог; реальный промпт не рекламирует удалённые инструменты |
| 6 | `RemovedToolsRejectedTest` | парсер отклоняет `search`, `read_url` без параметров, `list_shelf`, `read_shelf`; `recall`, `remember_fact`, `self_check` работают; `executeTool` отказывает по неизвестному действию |
| 7 | `QueueRetryCadenceTest` | очередь: временный сбой → повтор через 10 с, терминальный ждёт кнопку, ручной повтор делает голову очереди готовой немедленно |
| 8 | `DiagnosticsVerdictTest` | вердикты диагностики называют VPN, ключ, отсутствие интернета, успех; снимок несёт один маршрут, `queue`, `log_tail`, `memory` и никогда `api_key` |
| 9 | `UiBridgeContractTest` | контракт UI↔мост: три вкладки, нет удалённых функций, все колбэки определены, каждый `call(...)` существует в `MainActivity`, через generic write доступны только identity-файлы, экран не останавливает работу |
| 10 | `RemovedModulesGoneTest` | файлов `ShelfWatcher`, `SearchRouter`, `FreeModelRouter`, `Probe`, `RouterAPIMigration` нет; `UrlReader` — не поисковик; автономность (`initiativeGate`, `publishesToChat`, `pressure`) сохранена. `WebSearch.kt` снова существует как живой инструмент `web_search` (PR #101) |
| 11 | `AutonomyCadenceTest` | «Autonomy cadence: opportunities come from every wake, decisions come from emotions, and a locked screen must never stop her.» |
| 12 | `BackgroundLifetimeTest` | повторы через WorkManager (`PeriodicWorkRequestBuilder`), кнопка исключения из батареи, foreground-служба (`startForeground`, `START_STICKY`, `stopWithTask="false"`) |
| 13 | `ChatRecallAndQuotaTest` | промпт чата несёт ассоциативный recall; бюджет автономии не расходуется перепиской и не гейтит чат; диагностика работает без `/models`; self_model чистится от удалённых органов |
| 14 | `ChatStyleModesTest` | «Two speech modes share one personality. The default is a messenger conversation; scenes are opt-in. The diary is never a scene.» |
| 15 | `ModelVariantTest` | «Two variants of the same model, switchable from settings, and no pre-written lines anywhere in a prompt.» |
| 16 | `NoCannedPhrasesTest` | в сиде персонажа нет готовых фраз; промпты требуют её собственные слова; ключ `opening_exemplars` удаляется |
| 17 | `SelfChosenLengthTest` | «Length is adaptive: short by default, full when the Commander asks, scene-length in RP.» |
| 18 | `WebReadToolTest` | «Page reading: a real tool, but only when the Commander asks for it, and never for local or service addresses.» |
| 19 | `DocReaderTest` | «Documents: PDF/DOCX/ODT/text, read page by page so long files never flood one request.» |
| 20 | `VisionCapabilityTest` | «Vision: image understanding driven by a real capability probe, not by a config flag.» |
| 21 | `RouterAiProviderTest` | «Third provider: routerai.ru, with its own base URL and its own key slot.» |
| 22 | `RouterAiUiReachabilityTest` | «Regression: the routerai option existed but was unreachable in the UI for two reasons.» |
| 23 | `CloseRouterProviderTest` | «Fourth provider: closerouter.dev, same slot scheme as routerai.» |
| 24 | `ReplyLengthAndStyleTest` | «Three Commander requests: a paperclip instead of the "КАРТ" label, a token-limit dial so a scene is not cut mid-sentence, and role-play that actually describes actions.» |
| 25 | `DocumentPickerTest` | «Markdown files could not be attached: Android has no MIME type for ".md" …» |
| 26 | `ChatToolExecutionTest` | «… the chat path stripped the tool JSON without ever executing it.» |
| 27 | `TimeAwarenessTest` | «Wall clock in the prompt: she knew the battery level but not the hour.» |
| 28 | `ToolLoopRobustnessTest` | «Bugs found in the tool execution path while reviewing it after the first fix.» |
| 29 | `OfficeExtractionTest` | «DOCX reported "0 pages": the XML hardening threw on Android and the whole parse was lost.» |
| 30 | `MessageCopyTest` | «Copy button next to each message, so her answers can be shared as text.» |
| 31 | `EmotionDeltaReachableTest` | «"EMOTION_DELTA отсутствует" — the chat prompt forbade all JSON, contradicting the emotion section…» |
| 32 | `RawLogTest` | «Raw journal paging: a cursor instead of a full scan, and never a write.» |
| 33 | `MemoryWeightTest` | «Weight decides who survives a full store, and an eviction always leaves a record.» |
| 34 | `ReflectionPassTest` | «Her own reading pass is bounded and resumes from a cursor.» |
| 35 | `ProvenanceChallengeTest` | «The challenge trail: nothing is deleted, and rejected claims stay visible.» |
| 36 | `DiaryWritesTest` | «The diary was only written when she chose "think", so it looked permanently empty.» |
| 37 | `InsightsUiTest` | «Bridge and UI for the insights page.» |
| 38 | `SelfServiceAdvertisedTest` | «The self-service machinery existed but was never announced … A capability the model is not told about is not a capability.» |
| 39 | `ReflectionResultTest` | «The reflection pass discarded its own result.» |
| 40 | `RawLogDefaultsTest` | «The raw journal window filled up with bookkeeping …» |
| 41 | `FullSearchTest` | «Search must cover the whole corpus, not a fixed recent slice.» |
| 42 | `DocumentPaginationTest` | «She never asked for page N+1, so long documents were never actually read.» |
| 43 | `SelfDescriptionSearchTest` | «… she looped because her own description was not searchable at all.» |
| 44 | `ToolHopLimitTest` | «Hitting the hop limit must degrade gracefully, never replace the answer with an error.» |
| 45 | `NoMemoryThresholdsTest` | «The memory layers were almost always empty because writing was rationed by thresholds…» |
| 46 | `AppearanceTest` | «Her body: the schema exists and reaches both prompts.» |
| 47 | `CommanderMessageLookupTest` | «"Commander message not found in L0" fired on the first attempt…» |
| 48 | `AppearanceSeedTest` | «The Commander described her body in full. Two things must hold: no detail is lost, and the explicit half stays out of ordinary chat.» |
| 49 | `AppearanceTiersTest` | «Tier 1 always, tier 2 only in role-play.» |
| 50 | `AlwaysWorkingTest` | «She must work always. Each test here pins one of the ways she could stop.» |
| 51 | `BrokenFeatureRepairTest` | «Batch 2: two dead features, journal protection, no silent wipe.» |
| 52 | `JournalProtectionTest` | «The append-only journal must be unreachable by every route, including path aliases.» |
| 53 | `NoSilentMemoryWipeTest` | «A failed read must never turn into a smaller memory.» |
| 54 | `ExtractionRecoveryTest` | «Extraction must recover after one transient failure, and provenance must stay honest.» |
| 55 | `WeightRespectsStatusTest` | «Weight must reflect status, or dead claims crowd out live memory.» |
| 56 | `ReplyPathRepairTest` | «Batch 3: the ways a reply could still go wrong.» |
| 57 | `ProviderGuardTest` | «Every provider must be guarded, not just the first one that had the bug.» |
| 58 | `DocumentFailureReportTest` | «A corrupt document must say so instead of looking empty.» |
| 59 | `RoutewayKeyCardTest` | «The Routeway key must be saveable no matter which provider is selected.» |
| 60 | `ProvenanceViewTest` | «The provenance view must find recent sources.» |
| 61 | `CopyButtonTest` | «Copying must never take a neighbour's text.» |
| 62 | `MemoryMaintenanceRepairTest` | «Batch 4: the long tail of the audit.» |
| 63 | `InterfaceRepairTest` | «Batch 4: interface and lifecycle leftovers.» |
| 64 | `JournalCursorTerminationTest` | «Regression for a hang: the cursor must advance past the terminator, and must not assume one.» |
| 65 | `JournalReadScopeTest` | «She called read_raw at random and then answered two-week-old messages.» |
| 66 | `AppearanceApprovalTest` | «She proposes a change to how she looks; the Commander decides…» |
| 67 | `DiaryBudgetTest` | «Her diary thoughts were cut off mid-sentence…» |
| 68 | `SceneWritingTest` | «How a scene is written: anatomy instead of metaphor, action instead of narrated feeling, and body positions that survive…» |
| 69 | `EmotionDeltaLeakTest` | «Her mood arithmetic must never reach the Commander, and lust must answer the conversation.» |
| 70 | `ReachabilityAndContextTest` | «The follow-up request must still know what the conversation was about, the network flag must not decide … and long answers must not be cut off at 35 seconds.» |
| 71 | `MemoryDirectionTest` | «Her autobiography must be about her, her diary must not be addressed to the Commander, and the conclusions tab must show conclusions.» |
| 72 | `GyaruVoiceTest` | «Her voice is a Russian-speaking gyaru of the two-thousands, decorated with text kaomoji.» |
| 73 | `SystemClockRegistrationTest` | «Her alarm must exist in the phone's own clock app, not only as a notification from Ruri.» |
| 74 | `ClockDeferralTest` | «… a request made while Ruri is in the background is stored and delivered on the next visit.» |
| 75 | `DialogueWindowAndRecallTest` | «The dialogue window and the associative recall…» |
| 76 | `MemoryQuizTest` | «Memory v2: importance, kinds, pinning, dedupe and recency.» |
| 77 | `ReviewMergeRouteAgeTest` | «The three points the review refused to accept without changes.» (merge сохраняет детали; маршрут извлечения настраиваем; промпт называет возраст записей) |

### 5.4 Главные инварианты, которые закрепляют тесты

| Область | Инвариант |
|---|---|
| Конфиг | ровно один маршрут в `core/config.json`; ключ никогда не лежит открытым текстом; `Route.ensure` не меняет файлы памяти |
| L0 | append-only: запись через `FileManager.write` по любому псевдониму пути к `memory/L0_raw.jsonl` запрещена; чтение (`RawLog.read`, `index`) не меняет файл; курсор не убегает за конец строки; по умолчанию читаются «разговорные» типы, а не техника |
| L1/L2 | нечитаемый файл не заменяется пустым/одним фактом; отвергнутое не возрождается и не попадает в промпт; вес = свежесть × подтверждения × источник, `rejected` весит 0; вытеснение пишется в журнал (`eviction_evt`) |
| Промпт | несёт L0–L3, диалог, архитектуру, внешность (tier 2 только в РП), время; не рекламирует удалённые инструменты; не запрещает JSON, который сам предлагает (`EMOTION_DELTA`, действия) |
| Длина ответа | потолок (`ChatStyle.replyBudget`), а не приказ; слайдер Командира главнее режима; запрос и промпт используют одно число |
| Повторы | временные сбои → 10 с (после 30 попыток 60 с, до `MAX_AUTO_ATTEMPTS` ≥ 500); терминальные ждут кнопку; повторы идут через WorkManager; экран не гейтит (`if (!activityResumed) return` отсутствует) |
| Инструменты | цикл ограничен `MAX_TOOL_HOPS` (1..32); результат инструмента возвращается модели; лимит не выбрасывает собранный ответ; `read_url` — только публичные http(s) |
| Документы | без `page` читаются целиком в бюджете 17 200 символов (до 25 страниц), с `page` — одна страница (`PAGE_CHARS`); маркеры продолжения переживают обрезку, лимит 12 МБ, защита от path traversal и zip-бомб |
| UI | три вкладки; каждый вызов `call('…')` имеет `fun …(` в `MainActivity`; колбэки `onNativeChatResult`, `onNativeChatError`, `onNativeQueueState`, `startOnboarding`, `openMessageById`, `refreshOnboarding` определены; блоки провайдеров скрываются атрибутом `hidden`; кнопка копирования берёт текст из состояния |
| Безопасность | `usesCleartextTraffic` не `true`; экспорт пишется в `files/backup/exports/`; импорт без L0 отклоняется; диагностика не содержит `api_key` |
| Будильники | `<queries>` с `SET_ALARM` и пакетами часов; запрос из фона откладывается в `memory/clock_pending.json`; внутренний будильник срабатывает в любом случае |

---

## 6. ДОКУМЕНТАЦИЯ И ИСТОРИЯ

### 6.1 Что лежит в `docs/` и корне

| Файл | Объём | О чём |
|---|---|---|
| `docs/RU-R1_ARCHITECTURE_AND_ROADMAP.md` | 657 строк | Замысел и дорожная карта RU-R1: исторический статус CI, журнал реализации этапов 0–1, две главные потребности («ЖИТЬ», «ЛЮБИТЬ КОМАНДИРА»), принципы, модель драйвов, сенсоры Android (уведомления, Usage Access, Accessibility, MediaProjection, камера, голос), когнитивный цикл и Event Bus, память L0–L4 и формат факта, самообучение, интернет-исследование, самоулучшение (уровни A/B/C), инструменты, карта модулей, исследовательский трек сознания, ограничения Android/MIUI, дорожная карта этапов 0–9, критерии качества, определение готовности. Исторический документ: при расхождении верен код |
| `README.md` | 105 строк | Состояние на 21.12.2026, ревизия `a36e988`, v1.6 / versionCode 7 (artifact 4 604 118 байт, APK 4 917 137 байт, обе SHA-256), что реализовано (поиск, задачи и цели, свой код, лимиты документов), границы приватности, список Secrets подписи, предупреждение о старом keystore в истории Git, что не проверено на устройстве, ссылки на досье |
| `CHANGELOG.md` | 328 строк | Раздел 1.6 от 21.12.2026 (PR #100–#104: поиск Serper, задачи и цели, чтение своего кода, лимит документов, честность и отвергнутые факты), затем история PR #50–#68 |
| `docs/MIGRATION.md`, `docs/MIGRATION_CORE.md`, `docs/MIGRATION_UI_AND_BUILD.md` | 70 / 706 / 690 строк | Досье для переноса на другую платформу, сверенные с `a36e988` |

Других README, LICENSE, CONTRIBUTING нет.

### 6.2 Выжимка из `CHANGELOG.md` по разделам

| Раздел | Содержание |
|---|---|
| 1.6 — 21.12.2026 (PR #100–#104) | поиск Serper (`web_search`, слот ключа, карточка «ПОИСК»); задачи и цели в `memory/goals.json`, инструменты `set_task`/`complete_task`/`set_goal`/`complete_goal`; чтение собственного кода (`read_own_code`, снимок 70 файлов в APK); лимит результата документа 18 000 символов и автоматическое чтение целиком; проверка утверждений по текущему ходу; отвергнутые факты не попадают в оба промпта |
| Как обновить | скачать `ru-r1-apk` из последнего зелёного запуска Actions, установить поверх |
| 0. Самообслуживание памяти (PR #68) | собственный проход осмысления раз в ~6 ч (60 событий на чтение, 8 записей за проход); утверждение без оснований → «ПРЕДПОЛОЖЕНИЕ»; вкладка «Память → МОИ ВЫВОДЫ» со статусами ФАКТ/ПРЕДПОЛОЖЕНИЕ/ОСПОРЕНО/ОТВЕРГНУТО, кнопками «Это не так» и «Источники»; отвергнутое не удаляется; вытеснение по весу (свежесть × подтверждения × коэффициент источника, период 45 дней, событие `eviction_evt`, новое не выбрасывается); дневник пишется в обеих ветках (чат и мысль), каждая запись с основаниями; `read_raw` — постранично по курсору, только чтение |
| 0.1. Исправления (PR #63–#67) | `EMOTION_DELTA` не работал из-за запрета JSON; инструменты в чате не исполнялись («не смогла сформулировать ответ»); DOCX «0 страниц»; `.md` нельзя было выбрать; время в промпте; кнопка копирования «⧉» |
| 0.2. Ещё из этой волны (PR #56–#62) | четвёртый провайдер closerouter.dev; routerai и closerouter без предзаполненных id; ползунок длины ответа 0…8192; РП требует действий; окно истории чата 500 → 4000 строк; объяснение архитектуры; скрепка вместо «КАРТ» |
| 0. Новое 27.11: провайдеры (PR #57, #58, #59) | четыре варианта модели (таблица: два Routeway с VPN, routerai и closerouter без VPN); ключи в раздельных слотах; id модели для агрегаторов вводится вручную; рекомендация `z-ai/glm-5.3-flash`; фиксы UI routerai (inline-стиль скрывал блок навсегда, выбор схлопывался в «бесплатно»), покрыты регрессионными тестами |
| 1. Чтение страниц по ссылке (PR #52) | `read_url` по явной просьбе или ссылке; только http/https и публичные адреса (отклоняются localhost, 127.0.0.1, 192.168.x.x, 10.x.x.x, 172.16–31.x.x, 169.254.169.254, [::1], .local, .internal); SPA и бот-блоки не читаются |
| 2. Документы (PR #53) | Настройки → Документы; `.pdf`, `.docx`, `.odt`, `.txt`, `.md`; страницы ~6000 символов с маркерами «[ПРОДОЛЖЕНИЕ: page=N]» и «[КОНЕЦ ДОКУМЕНТА]»; с 1.6 без `page` документ читается автоматически целиком; без PDFBox/POI; защита от zip-бомб, лимит 12 МБ; сканы без OCR не читаются |
| 3. Изображения (PR #54) | причина старой неработоспособности — флаг `vision: true` в конфиге; теперь проба картинкой 1×1, вердикт в `memory/vision_state.json` и L0 (`vision_probe_result`); три способа дать картинку (кнопка в шапке, внутри DOCX/ODT, отдельным файлом); кнопка «ПРОВЕРИТЬ КАРТИНКИ»; модели MeroMero/SDFT Heretic RP — текстовые |
| 4. Длина ответов (PR #51) | жёсткие капы: обычный вопрос 200 токенов, «подробно» 900, РП 900, инициатива 400; список слов-триггеров (позже заменено ползунком и потолком — см. раздел 0.2 и тесты `SelfChosenLengthTest`) |
| 5. PR #50 (баги с устройства) | «Эмоции» падали (`moodFrom is not defined`); заряд батареи не передавался в промпт; тап по событию L0 раскрывает JSON; РП-переключатель не работал из-за `length_policy` |
| Что проверить на устройстве | заряд, картинки, документ, ссылка, длина ответа, ключ Serper и настоящий поиск, чтение своего кода, задачи и цели через несколько разговоров |
| Известные ограничения | поиск в интернете **реализован** в 1.6 (Serper, ключ в Настройках); нет OCR; картинки требуют мультимодальную модель; дообучение весов невозможно; полного доступа к файлам нет (можно добавить через SAF) |

---

## 7. РЕПОЗИТОРИЙ

### 7.1 Структура верхнего уровня

```
Ruri/
├── .git/                              (ветка main, HEAD a36e988)
├── .github/workflows/build.yml         единственный workflow
├── app/
│   ├── build.gradle                    модуль app
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/index.html       весь UI (HTML+CSS+JS)
│       │   ├── assets/own_code/        снимок своих исходников (70 файлов)
│       │   ├── java/com/ruri/*.kt      65 файлов исходников
│       │   └── res/xml/                backup_rules.xml, data_extraction_rules.xml, filepaths.xml
│       └── test/java/com/ruri/*.kt     33 файла unit-тестов
├── docs/                               архитектура и три досье миграции
├── build.gradle                        версии плагинов (AGP 8.6.1, Kotlin 2.1.0)
├── settings.gradle                     RU-R1, include ':app'
├── gradle.properties
├── CHANGELOG.md
└── README.md
```

Отсутствуют: Gradle wrapper (`gradlew`, `gradle/wrapper/`), `.gitignore`, `gradle/libs.versions.toml`, `res/values`, `res/drawable`, `res/mipmap` (иконки приложения), `androidTest`, ProGuard-файлы, `LICENSE`.

### 7.2 Где что лежит в `app/src/main/java/com/ruri/`

| Группа | Файлы |
|---|---|
| Оболочка и мост | `MainActivity.kt` (WebView, `Bridge`, повторы), `RuriService.kt`, `BootReceiver.kt`, `AlarmReceiver.kt`, `AlarmScheduler.kt`, `Notifier.kt`, `LifeScheduler.kt` (WorkManager) |
| Сенсоры | `DeviceSensors.kt`, `DeviceEventMonitor.kt`, `UsageAccessSensor.kt`, `NotificationMonitor.kt`, `NotificationTextExtractor.kt`, `BatteryLevel.kt`, `NetState.kt`, `NetworkDiagnostics.kt` |
| Модель и маршрут | `Route.kt`, `RouteMeta.kt`, `RouteRecovery.kt`, `RouteSelector.kt`, `Transport.kt`, `RetryPolicy.kt`, `OfflineQueue.kt`, `SecretStore.kt`, `SecretRedactor.kt` |
| Мышление | `ChatEngine.kt`, `Thinker.kt`, `ToolLoop.kt`, `ChatStyle.kt`, `Capabilities.kt`, `SceneRules.kt`, `StyleGuard.kt`, `EmotionEngine.kt`, `Diary.kt`, `DiaryCadence.kt`, `NightAudit.kt`, `OutcomeDigest.kt`, `CommanderReplyQueue.kt` |
| Память | `FileManager.kt`, `RawLog.kt`, `LifeStateEngine.kt`, `EventQueue.kt`, `FactExtractor.kt`, `MemoryPolicy.kt`, `MemoryRetriever.kt`, `MemoryRoute.kt`, `MemoryWeight.kt`, `MemoryConsolidator.kt`, `Provenance.kt`, `ReflectionPass.kt`, `ReflectionRunner.kt`, `Receipts.kt`, `Tombstone.kt` |
| Личность и внешность | `AppearanceSeed.kt`, `AppearanceChange.kt` |
| Задачи и цели | `Tasks.kt` (единственное хранилище `memory/goals.json`) |
| Инструменты | `DocReader.kt`, `UrlReader.kt`, `WebSearch.kt`, `OwnCode.kt`, `Vision.kt`, `SystemClock.kt`, `Alarms.kt`, `Diagnostics.kt` |
| Резервные копии | `BackupPolicy.kt`, `LocalBackupManager.kt` |

---

## Прочитанные файлы

Полностью:

- `app/src/main/assets/index.html` (2662 строки)
- `app/src/main/java/com/ruri/MainActivity.kt` (1102 строки)
- `app/build.gradle`, `build.gradle`, `settings.gradle`, `gradle.properties`
- `.github/workflows/build.yml`
- `app/src/main/res/xml/backup_rules.xml`, `data_extraction_rules.xml`, `filepaths.xml`
- `app/src/test/java/com/ruri/RuriDownGradeTest.kt` (5619 строк)
- `CHANGELOG.md`, `README.md`
- `docs/RU-R1_ARCHITECTURE_AND_ROADMAP.md`

По структуре (список классов и док-комментариев, без чтения тел тестов): остальные 32 файла `app/src/test/java/com/ruri/*.kt`.

Справочно: список всех файлов репозитория с размерами, `git log --oneline -15`, `git status`, текущая ветка.
