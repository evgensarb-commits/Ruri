# Рури (RU-R1) — досье ядра для миграции

Источник: `C:\Users\user\Documents\deepseek-harness\default-workspace\Ruri`, ветка `main`, ревизия `a36e988` (merge PR #104), пакет `com.ruri`, Kotlin/JVM 17, `minSdk 26`, `targetSdk 34`, `versionName 1.6`, `versionCode 7` (`app/build.gradle`), 21 декабря 2026 года. Всё ниже — из кода на этой ревизии; ссылки вида `File.kt:123` указывают на строку, но при любом расхождении верен код. Если чего-то в коде нет — написано «нет».

Корень данных (`root`) = `context.filesDir` (приватная директория приложения). Все пути в коде относительные: `core/…`, `memory/…`, `backup/…`, `documents/…`.

---

## 1. КАРТА ФАЙЛОВ (`app/src/main/java/com/ruri/`, 65 файлов, 16 104 строки)

| Файл | Строк | Ответственность | Читает | Пишет |
|---|---:|---|---|---|
| ChatEngine.kt | 1696 | Шлюз модели: один ход, сборка промпта, исполнение инструментов, сохранение ответа | core/character.json, core/priorities.json, core/constitution.json, core/config.json (через Route), memory/L0_raw.jsonl, L1_facts, L2_diary, L3_summary, L4_state, self_model, goals | L0_raw (appendEvent), L1_facts (remember_fact), L2_diary (через Diary), L4_state (updateL4State), route_badges.jsonl, commander_reply_queue.json, receipts.json, route_meta.json (RouteMeta), network_diagnostics.jsonl |
| MainActivity.kt | 1102 | WebView-хост и JS-мост `window.Ruri`; foreground-сервис; ретраи в процессе | через Bridge.read — любой файл, кроме core/secrets.enc.json | core/character.json, core/appearance.json, core/scene_rules.json (`write`), L0_raw (appendEvent), L4_state (onboarding_done), tombstones.json, receipts.json, appearance_proposals.json, appearance.json, config.json, backup/exports/, L3_summary (rebuild) |
| FileManager.kt | 689 | Файловый ввод-вывод: атомарная запись, append-only L0, хвосты, байт-курсор L0, инициализация всех seed-файлов, обновления L4 | всё | core/* (seed), memory/* (seed), L0_raw (append/replaceFromArchive), L4_state |
| Thinker.kt | 650 | Автономный цикл: гейты, промпт дневника/инициативы, запрос к модели, запись мысли или сообщения в чат | L4_state, L0_raw, config.json, character, priorities, constitution, drives, self_model, goals, L1, L2, L3 | L0_raw, L2_diary (Diary.append), L4_state, emotions.json (через EmotionEngine), route_meta.json, backup/L4_state_corrupt_*.json |
| ChatStyle.kt | 651 | Секции стиля/режима, бюджет токенов, условия показа подсказок инструментов | config.json, appearance.json, scene_rules.json, L1, L2 | config.json (`roleplay_mode`, `reply_token_limit`) |
| EmotionEngine.kt | 604 | Каналы, дельты, распад, гейты инициативы/мысли, парсинг EMOTION_DELTA | core/emotions.json, memory/emotions.json, L4_state | core/emotions.json, memory/emotions.json, L4_state (маркеры), L0_raw |
| MemoryConsolidator.kt | 538 | Пересборка автобиографии L3 из L1 + self_model + характер (+ последние мысли) | L1, L2, L3, self_model, character, config.json | L3_summary, L0_raw, backup/*_corrupt_*.json, backup/*_invalid_shape_*.json, route_meta.json |
| FactExtractor.kt | 524 | Инкрементальное извлечение фактов из переписки в L1 | L4_state, fact_extraction_pending.json, L0_raw, L1, config.json | fact_extraction_pending.json, L1_facts, L4_state, L0_raw, backup/*_corrupt_*.json, route_meta.json |
| Alarms.kt | 487 | Хранилище будильников и парсинг времени (без Android) | memory/alarms.json | memory/alarms.json, L0_raw |
| DocReader.kt | 426 | Извлечение текста из PDF/DOCX/ODT/TXT/MD, пагинация | documents/* | documents/* |
| LifeStateEngine.kt | 399 | Локальный жизненный цикл: курсор L0 → L4, потребности, драйвы, self_model, аудит памяти | L4_state, L0_raw, core/drives.json, goals.json, self_model.json | L4_state, core/drives.json, memory/self_model.json, backup/*.corrupt_*.json |
| Transport.kt | 401 | HTTPS `POST /chat/completions` и `GET /models` с поэтапной диагностикой | — (сеть) | — |
| MemoryRetriever.kt | 390 | Локальный ассоциативный поиск (лексический) по L0/L1/L2/character/appearance/self_model | L0_raw, L1, L2, character, appearance, self_model, tombstones.json, core/emotions.json (lexicon) | — |
| Route.kt | 354 | Выбор провайдера (4 варианта), модель, base_url, ключ | config.json (публичный и runtime) | config.json (через SecretStore.saveRuntimeConfig), secrets (через SecretStore.setModelKey) |
| Tasks.kt | 346 | Единое хранилище задач и целей: добавление, закрытие, пределы, журналирование в L0, сохранение повреждённого файла | memory/goals.json | memory/goals.json, L0_raw (task_added/task_completed/goal_added/goal_completed), backup/goals_corrupt_*.json |
| AlarmScheduler.kt | 321 | Планировщик будильников: AlarmManager → WorkManager fallback | L0_raw (read в rescheduleAll) | L0_raw (alarm_set) |
| RawLog.kt | 299 | Read-only окно по L0 с байтовым курсором, индекс, проверка существования id | L0_raw | — |
| SecretStore.kt | 318 | AES-GCM (Android Keystore) хранилище API-ключей; инъекция ключей в runtime-config | config.json, core/secrets.enc.json | core/secrets.enc.json, config.json |
| AppearanceChange.kt | 292 | Предложения об изменении внешности и решения Командира | appearance_proposals.json, core/appearance.json | appearance_proposals.json, core/appearance.json, L0_raw |
| CommanderReplyQueue.kt | 285 | Долговечная очередь ответов на сообщения Командира | commander_reply_queue.json, L4_state, L0_raw, receipts.json, tombstones.json | commander_reply_queue.json, backup/commander_reply_queue_corrupt_*.json |
| RouteMeta.kt | 266 | Телеметрия маршрута: серии, счётчики дня, токены, бюджет автономии | memory/route_meta.json, config.json | memory/route_meta.json |
| LocalBackupManager.kt | 258 | ZIP-снапшоты с manifest/sha256, верификация, восстановление | core/, memory/, shelf/, research/, skills/, proposals/ | backup/automatic/ruri_auto_*.zip |
| SystemClock.kt | 252 | Регистрация будильника в системных «Часах», отложенные запросы | memory/clock_pending.json | memory/clock_pending.json, L0_raw |
| LifeScheduler.kt | 241 | WorkManager: периодический воркер, событийный воркер, ретраи; `RuriLifeWorker` | L0_raw, L4_state (в воркере) | memory/pending_events.json (через EventQueue) |
| ReflectionPass.kt | 228 | Ограниченный проход рефлексии по журналу с записью кандидатов в L1 | reflection_state.json, L0_raw, L1 | reflection_state.json, L1_facts, L0_raw, backup/unreadable_* |
| NightAudit.kt | 216 | Ночной разбор себя (час 04): факты о себе + вывод в дневник | night_audit.json, L2, L1, L3, L0_raw | night_audit.json, L1 (через ReflectionPass), L2 (через Diary), L0_raw |
| MemoryPolicy.kt | 207 | Правила фактов: важность, pinned, дедуп по overlap, kind, слияние текстов | — | — |
| Diagnostics.kt | 207 | Снимок/живая диагностика подключения, лог | network_diagnostics.jsonl, L0_raw, L1, L4_state | network_diagnostics.jsonl |
| UrlReader.kt | 188 | Безопасное чтение публичной страницы (SSRF-защита, лимиты) | — (сеть) | — |
| ToolLoop.kt | 193 | Протокол действий: `stripActions`, `runToolLoop`, `unwrapDiaryReply`, `proseCandidate` | — | L0_raw (tool_call/tool_result), emotions.json (onActiveTask) |
| Vision.kt | 184 | Проба и описание изображений через провайдера | memory/vision_state.json | memory/vision_state.json, L0_raw |
| MemoryWeight.kt | 161 | Вес записи, вытеснение из L1/L2 с аудитом | — | L0_raw (eviction_evt) |
| OutcomeDigest.kt | 181 | Сводка предыдущего хода и проверка «выдуманных» утверждений о возможностях | L0_raw, L4_state | L4_state (pending_correction), L0_raw (claim_mismatch) |
| Capabilities.kt | 161 | Описание «тела» и границ; заполняет known_capabilities/limitations в self_model | core/capabilities.json, self_model.json | core/capabilities.json, memory/self_model.json |
| RetryPolicy.kt | 132 | Классификация отказов, задержки, тексты | — | — |
| BackupPolicy.kt | 129 | Rolling-снапшот (JSON) и чекпоинт L4 | core/*, memory/*, L4_state | backup/rolling_meta.json, backup/checkpoints/L4_state.json, backup/rolling/ruri-*.json |
| Notifier.kt | 125 | Android-уведомления: мысли и будильники | — | — |
| ReflectionRunner.kt | 121 | Запуск ReflectionPass с моделью | config.json, L4_state, L0_raw | L4_state (last_reflection_at), L1 (через ReflectionPass) |
| Provenance.kt | 117 | Статусы, проверка источников по L0, challenge/reject | L1, L2, L0_raw (existingIds) | L1, L2, L0_raw |
| EventQueue.kt | 113 | Долговечная очередь причин пробуждения (коалесценция) | memory/pending_events.json | memory/pending_events.json, backup/pending_events_corrupt_*.json |
| WebSearch.kt | 110 | Веб-поиск через Serper: запрос `POST https://google.serper.dev/search`, разбор `organic`, лимиты | — (сеть) | — |
| SceneRules.kt | 108 | Правила сцены для ролевого режима + seed | core/scene_rules.json | — (seed пишет FileManager) |
| NetState.kt | 108 | Android: online/vpn-флаги, колбэк сети | — | — |
| DeviceEventMonitor.kt | 104 | Android-события (экран, заряд, время) → L0 | — | L0_raw, pending_events.json |
| Diary.kt | 100 | Единственный писатель L2 (kind=thought) | L2_diary, L4_state, config.json | L2_diary, L0_raw (diary_linked), backup/unreadable_* |
| RuriService.kt | 98 | Foreground Service (specialUse) | — | pending_events.json (через Thinker.wake) |
| SecretRedactor.kt | 94 | Маскировка секретов в тексте и JSON | — | — |
| OwnCode.kt | 87 | Снимок собственных исходников в APK: копирование при старте, список, страницы по 6000 символов | assets/own_code (APK), own_code/ (private storage) | own_code/ (перезапись при старте) |
| RouteSelector.kt | 83 | Классификация HTTP-ошибок, `isAdultTopic`, `looksLikeRefusalOrDisclaimer`; enum `Task` | L0_raw (latestCommanderText) | — |
| DeviceSensors.kt | 73 | `timeContext()` (чистая) + Android-снимок в L4.device | — | — |
| NotificationTextExtractor.kt | 72 | Извлечение текста из Bundle уведомления | — | — |
| NotificationMonitor.kt | 72 | NotificationListenerService → L0 `phone_notification` | — | L0_raw, pending_events.json |
| AppearanceSeed.kt | 65 | Seed внешности (константа) + `isBlank` | — | — |
| AlarmReceiver.kt | 53 | BroadcastReceiver срабатывания будильника | — | L0_raw (через Alarms.fire) |
| DiaryCadence.kt | 52 | Темп дневника (усталость → пауза) | L2_diary, emotions.json | — |
| MemoryRoute.kt | 51 | Выбор маршрута для извлечения фактов (`extraction_route`) | config.json (runtime) | — |
| RouteRecovery.kt | 51 | Чистые политики/контракты UI (OnboardingFlow, BrainUiContract) | — | — |
| StyleGuard.kt | 45 | Детект зацикленного начала реплик; срез жестов из старой истории | L0_raw | — |
| UsageAccessSensor.kt | 41 | Android: доступ к usage stats, foreground package | — | — |
| NetworkDiagnostics.kt | 36 | JSONL-лог сетевых попыток (≤200) | network_diagnostics.jsonl | network_diagnostics.jsonl |
| Tombstone.kt | 34 | Идентификаторы удалённых сообщений | tombstones.json | tombstones.json, L0_raw (message_deleted) |
| OfflineQueue.kt | 34 | Флаг `pending_reply` в L4 | L4_state | L4_state |
| BootReceiver.kt | 32 | BOOT_COMPLETED → планировщик, будильники, сервис | — | pending_events.json |
| Receipts.kt | 32 | Квитанции доставки/чтения/ответа | receipts.json | receipts.json |
| BatteryLevel.kt | 17 | Процент заряда | — | — |

Не-Kotlin ресурсы: `AndroidManifest.xml`, `assets/index.html` (весь UI — один HTML в WebView), `res/xml/{backup_rules,data_extraction_rules,filepaths}.xml`. `SharedPreferences` в коде **нет** — всё состояние в JSON-файлах.

---

## 2. ПАМЯТЬ

### 2.1 Общие правила файлового слоя (FileManager.kt)

- Все обычные файлы пишутся атомарно: temp → `fsync` → `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` (`FileManager.kt:661-679`).
- **L0 (`memory/L0_raw.jsonl`) — append-only**: `FileManager.write` бросает `IllegalArgumentException("L0 is append-only; use appendEvent or explicit archive restore")`, если canonical path совпадает с L0 (`FileManager.kt:466-471`). Заменить L0 можно только `replaceL0FromArchive` (`FileManager.kt:578-596`), который проверяет дубликаты id.
- `appendEvent` (`FileManager.kt:547-576`): добавляет `id` (`evt-<uuid>` если нет), `ts` и `timestamp` (оба, равные), `source` (`"app"` по умолчанию), `privacy` (`"local"`), `schema_version: 1`; секреты маскируются `SecretRedactor.redactEvent`; запись под `l0Lock` с `fd.sync()`; если файл не заканчивается `\n` — добавляет разделитель.
- `readLastLines(root, path, maxLines, maxBytes=2 МБ)` (`FileManager.kt:264-309`): читает хвост файла, отбрасывает неполную первую строку, кэш для `.jsonl` по size+mtime (≤24 записи).
- `readL0Batch(root, offset, maxRecords=2000, maxBytes=4 МБ, maxLineBytes=1 МБ)` (`FileManager.kt:355-445`): читает целые записи с байт-offset; если offset не на границе `\n` — сдвигается к следующей `\n`; незавершённая последняя строка не читается (`incompleteTail`).
- `write` для `core/config.json` требует пустой `api_key` во всех `models[]` (`FileManager.kt:472-482`).
- `write` для `memory/L4_state.json` сохраняет из существующего файла ключи `last_emotion_msg_id`, `last_reply_emotion_msg_id`, если во входящем объекте их нет (`FileManager.kt:485-496`).
- `updateL4State` (`FileManager.kt:509-523`) — атомарный read-modify-write под блокировкой; при битом JSON бросает исключение, ничего не перезаписывая.
- `safe()` (`FileManager.kt:683-688`) — защита от path traversal.

### 2.2 Каталог файлов данных

| Путь | Формат | Кто пишет | Кто читает |
|---|---|---|---|
| `memory/L0_raw.jsonl` | JSONL | FileManager.appendEvent (все); replaceL0FromArchive (restore/import) | почти все |
| `memory/L1_facts.json` | JSON | FactExtractor, ChatEngine.rememberFact, ReflectionPass.store, Provenance (challenge/reject) | ChatEngine, Thinker, MemoryConsolidator, MemoryRetriever, NightAudit, ChatStyle, Capabilities/MainActivity (listInsights) |
| `memory/L2_diary.json` | JSON | Diary.append, Provenance | ChatEngine, Thinker, MemoryConsolidator, MemoryRetriever, NightAudit, DiaryCadence, ChatStyle |
| `memory/L3_summary.json` | JSON | MemoryConsolidator | ChatEngine, Thinker, NightAudit, MainActivity |
| `memory/L4_state.json` | JSON | FileManager.updateL4State (ChatEngine, Thinker, LifeStateEngine, FactExtractor, OfflineQueue, OutcomeDigest, ReflectionRunner, MainActivity), FileManager.write (LifeStateEngine), updateL4EmotionMarker | почти все |
| `memory/emotions.json` | JSON | EmotionEngine | EmotionEngine, DiaryCadence, MainActivity |
| `core/emotions.json` | JSON | EmotionEngine.ensure | EmotionEngine, MemoryRetriever |
| `memory/self_model.json` | JSON | FileManager.init (seed), Capabilities.ensure, LifeStateEngine.updateSelfModel | ChatEngine, Thinker, MemoryConsolidator, MemoryRetriever, Capabilities |
| `memory/goals.json` | JSON | FileManager.init (seed), upgradeGoalShape, `Tasks.add`/`addGoal`/`complete`/`completeGoal` (инструменты `set_task`, `complete_task`, `set_goal`, `complete_goal`) | ChatEngine, Thinker (строки целей и задач в промпте), Tasks, LifeStateEngine (драйв `completion`), FileManager (восстановление) |
| `core/appearance.json` | JSON | FileManager.init (seed), AppearanceChange.approve/revert, MainActivity.write | ChatStyle, MemoryRetriever, AppearanceChange |
| `core/character.json` | JSON | FileManager.init (seed), stripCannedExamples, MainActivity.write | ChatEngine, Thinker, MemoryConsolidator, MemoryRetriever, LifeStateEngine (audit) |
| `core/scene_rules.json` | JSON | FileManager.init (seed), MainActivity.write | SceneRules.directive (через ChatStyle.roleplayDirective) |
| `core/priorities.json` | JSON | FileManager.init | ChatEngine, Thinker |
| `core/constitution.json` | JSON | FileManager.init | ChatEngine, Thinker, LifeStateEngine (audit) |
| `core/drives.json` | JSON | FileManager.init, LifeStateEngine.updateDrives | Thinker, LifeStateEngine |
| `core/permissions.json` | JSON | FileManager.init | только LifeStateEngine.auditMemory (в промпт не попадает) |
| `core/capabilities.json` | JSON | Capabilities (schema_version 2) | Capabilities.bodySection |
| `core/config.json` | JSON | FileManager.init, SecretStore.saveRuntimeConfig, ChatStyle, Route | Route, ChatStyle, Diary, Thinker, MemoryRoute, SecretStore |
| `core/secrets.enc.json` | JSON (шифр) | SecretStore | SecretStore; в Bridge.read всегда `""`; исключён из бэкапов |
| `memory/alarms.json` | JSON | Alarms | Alarms, AlarmScheduler, AlarmReceiver |
| `memory/appearance_proposals.json` | JSON | AppearanceChange | AppearanceChange, MainActivity |
| `memory/commander_reply_queue.json` | JSON | CommanderReplyQueue | CommanderReplyQueue, LifeScheduler, ChatEngine, Diagnostics |
| `memory/pending_events.json` | JSON | EventQueue | EventQueue, LifeScheduler |
| `memory/fact_extraction_pending.json` | JSON | FactExtractor | FactExtractor |
| `memory/reflection_state.json` | JSON | ReflectionPass | ReflectionPass, ReflectionRunner |
| `memory/night_audit.json` | JSON | NightAudit.markDone | NightAudit |
| `memory/route_meta.json` | JSON | RouteMeta | RouteMeta, LifeScheduler |
| `memory/tombstones.json` | JSON | Tombstone | Tombstone, ChatEngine, Thinker, MemoryRetriever, CommanderReplyQueue |
| `memory/receipts.json` | JSON | Receipts | Receipts, CommanderReplyQueue, MainActivity |
| `memory/vision_state.json` | JSON | Vision | Vision, MainActivity |
| `memory/clock_pending.json` | JSON | SystemClock | SystemClock |
| `memory/route_badges.jsonl` | JSONL (≤5000) | ChatEngine.appendFinalReplyInternal | никто в Kotlin (только для UI/экспорта) |
| `memory/network_diagnostics.jsonl` | JSONL (≤200) | NetworkDiagnostics.record | Diagnostics |
| `backup/rolling_meta.json`, `backup/rolling/ruri-<ms>.json` (≤5), `backup/checkpoints/L4_state.json` | JSON | BackupPolicy | BackupPolicy |
| `backup/automatic/ruri_auto_<YYYYMMDD_HHmmss>_<ms>.zip` (≤14, с `manifest.json` sha256) | ZIP | LocalBackupManager | LocalBackupManager |
| `backup/*_corrupt_*.json`, `*_invalid_shape_*.json`, `unreadable_*.json` | JSON | LifeStateEngine, FactExtractor, MemoryConsolidator, Diary, ReflectionPass, Thinker, CommanderReplyQueue, EventQueue | — (только для восстановления) |
| `documents/<name>` | бинарарный | DocReader.store | DocReader, Vision |
| `own_code/<name>` | копия файлов снимка | OwnCode.sync при старте (из `assets/own_code`) | OwnCode.list/read, `read_own_code` |

### 2.3 Схемы (из кода записи)

#### L0 — событие (`FileManager.appendEvent`, `FileManager.kt:547-576`)
Конверт: `id`, `type`, `ts` (= `timestamp`), `source`, `privacy`, `schema_version: 1` + полезная нагрузка. Важнейшие типы:

| type | Специфичные поля | Где пишется |
|---|---|---|
| `message` | `who` (`commander`\|`ruri`), `text`, `source` (`commander`\|`agent`); у ответа Рури: `reply_to`, `route`, `emotion_before`, `emotion_delta`, `emotion_after`, `mood_label`; у инициативы: `route`, `source_urls?`; у будильника: `alarm_id`, `kind`, `label` | MainActivity.appendEvent (только commander), ChatEngine.appendFinalReplyInternal, Thinker.appendChatMessage, Alarms.fire |
| `tool_call` | `action`, `params` | ChatEngine.runToolRequests, ToolLoop.runToolLoop |
| `tool_result` | `action`, `ok`, `text` | там же |
| `wake` | `reason`, `battery`, `hours_since_commander` | Thinker.runCycle (`Thinker.kt:158`) |
| `emotion_delta` | `source`, `delta`, `after`, `mood` | EmotionEngine.applyDeltaInternal |
| `emotion_delta_unreadable` | `source` (`chat`\|`autonomous`) | ChatEngine, Thinker |
| `initiative_gate_evaluated` | `pressure`, `threshold`, `cooldown_sec`, `chance`, `roll`, `passed` | EmotionEngine.initiativeGate |
| `thought_gate_evaluated` | `pressure`, `threshold`, `intensity`, `roll`, `passed` (всегда `true`) | EmotionEngine.thoughtGate |
| `initiative_ignored` | `ignored_count` (в `data`) | Thinker (обёртка: `source: cognition`, `data{}`) |
| `initiative_vetoed`, `thought_lost`, `model_error`, `model_route_rejected`, `model_request_budget_exhausted`, `thinker_error`, `wake_enqueue_error` | `data{…}` | Thinker.appendEvent (`Thinker.kt:609-618`) |
| `fact_write_refused` | `source: thinker` | Thinker (`Thinker.kt:277`) |
| `diary_linked` | `entry_id`, `source_event_ids` | Diary.append |
| `eviction_evt` | `store`, `evicted_id`, `weight`, `bytes`, `replaced_by` | MemoryWeight |
| `facts_extracted` | `batch_id`, `added`, `updated`, `commander_messages`, `model` | FactExtractor |
| `memory_consolidated` | `method`, `model`, `fact_count`, `manual` | MemoryConsolidator |
| `claim_challenged` / `claim_rejected` | `store`, `claim_id`, `status`, `reason` | Provenance |
| `claim_mismatch` | `snippet`, `mismatch_count` | OutcomeDigest |
| `nsfw_refusal` | `route`, `snippet` | ChatEngine, Thinker |
| `phone_notification` | `notification_key`, `notification_id`, `package`, `title`, `text` | NotificationMonitor |
| `phone_notification_removed` | `notification_key`, `notification_id`, `package` | NotificationMonitor |
| `screen_on`, `screen_off`, `device_unlockled`, `power_connected`, `power_disconnected`, `system_time_changed`, `timezone_changed`, `battery_low`, `battery_okay`, `storage_low`, `storage_okay`, `battery_state_changed` | `source: android_system`, `data{percent, charging}` (только battery) | DeviceEventMonitor |
| `alarm_set` | `alarm_id`, `kind`, `label`, `at`, + `exact`, `scheduled`, `trigger_at`, `via` | Alarms.add (exact=false, scheduled=false, exact_note=armed_later), AlarmScheduler.logSchedule |
| `alarm_fired`, `alarm_cancelled`, `boot_alarm_skipped` | `alarm_id`, `kind`, `label`, `at` (+`missed_by_ms`) | Alarms |
| `alarm_system_clock`, `alarm_clock_deferred`, `alarm_clock_added`, `alarm_clock_dropped` | `alarm_id`, `at`, `ok`, `silent`, `detail` / `label`, `hour`, `minute` | SystemClock |
| `appearance_proposed`, `appearance_changed`, `appearance_rejected` | `proposal_id`, `field`, `value`/`from`/`to`, `status` | AppearanceChange |
| `self_description_changed` | `path`, `changed_keys[]` | MainActivity.write |
| `message_deleted` | `target_id` | Tombstone.add |
| `vision_probe_result` | `capable`, `reason` | Vision |
| `night_audit` | `note` | NightAudit.markDone |
| `shelf_file_ingested` | — | **производителя нет** (читатель — LifeStateEngine:90) |

#### L1 — факт (`memory/L1_facts.json`)
Файл: `{ "facts": [...], "updated_at": ms, "last_extraction_batch_id"?: "facts:<start>:<end>:<cmdId>" }`. Запись:

| Поле | automatic_extraction (FactExtractor.kt:277-297) | self_reported (ChatEngine.rememberFact 1479-1490) | reflection (ReflectionPass.store 157-168) |
|---|---|---|---|
| `id` | `fact-<uuid>` | `self-<hex(hash)>` | `refl-<uuid>` |
| `text` | ≤300, redacted | ≤300, redacted | ≤300, redacted |
| `category` | из модели, ≤40 (`preference\|project\|goal\|habit\|personal_context\|commander_task\|other`) | `self_reported` | из модели, ≤40 |
| `importance` | 1..5 | — | — |
| `kind` | `commander\|world\|relationship\|promise` (MemoryPolicy.kindOf) | — | — |
| `confidence` | 0.82..1.0 | override или 0.25 (нет источников) / 0.7 | override или 0.25 / 0.6 |
| `explicit` | bool | — | — |
| `source_event_ids` | проверенные id L0 (только commander) | проверенные id | проверенные id |
| `origin` | `automatic_extraction` | `assumption` (нет источников) / `self_reported` | `assumption` / `reflection` |
| `status` | `asserted` / `assumption` (Provenance.statusFor) | то же | то же |
| `confirmations` | 0 / 1 | 0 / 1 | 0 / 1 |
| `sensitivity` | `normal`\|`personal_context` | — | — |
| `created_at`, `updated_at`, `last_confirmed_at` | ms | ms | ms |
| `source_model` | имя модели | — | — |

Дополнительно при оспаривании: `status: challenged`, `challenged_at`, `challenge_reason` (≤300); при отклонении: `status: rejected`, `rejected_at`, `reject_reason` (Provenance.kt:53-108). Лимит: `FACT_CAP = 500` (ReflectionPass.kt:227), вытеснение по весу (MemoryWeight).

#### L2 — дневник (`memory/L2_diary.json`)
Файл: `{ "entries": [...], "total_entries": n, "updated_at": ms }`. Запись (Diary.kt:70-79): `id` (uuid), `sequence` (int), `ts`, `text`, `trigger`, `kind` (`thought`; `said` — только если `config.diary_mirror_said=true`, по умолчанию `false`), `source_event_ids[]`, `origin: "diary"`, `status`, `confirmations`, опционально `emotion_before`, `emotion_delta`, `emotion_after`, `mood_label`; при challenge/reject — как в L1. `CAPACITY = 500` (Diary.kt:99).

#### L3 — автобиография (`memory/L3_summary.json`)
Запись (MemoryConsolidator.kt:240-258): `schema_version: 3`, `summary` (≤9000), `sections` (из модели: `who_i_am`, `how_i_change`, `what_i_feel`, `what_i_concluded[]`, `what_i_learned[]`, `important_events[]`), `last_compressed`, `source_fact_count` (всего фактов), `used_fact_count`, `total_facts`, `source_fact_ids[]`, `method` (`semantic_llm` | `local_facts_only`), `model`, `previous_versions[{saved_at, entry_count, summary, method}]` (≤10), `rebuilt_manually`, `last_compressed_entry_count` (legacy), `total_diary_entries` (legacy). Seed: `{ "summary": "", "last_compressed": 0 }`.

#### L4 — состояние (`memory/L4_state.json`)
Seed (FileManager.kt:215-232): `schema_version: 1`, `mood`, `energy: 7`, `bond: 0.5`, `needs{live, love_commander}`, `waiting_for_reply`, `ignored_count`, `offended_until`, `last_seen_commander`, `last_thought`, `active_goals[]`, `active_tasks[]`, `current_focus`, `onboarding_done`.
Поля, добавляемые в рантайме (по писателям):

| Поле | Писатель |
|---|---|
| `last_emotion_msg_id`, `last_reply_emotion_msg_id` | EmotionEngine (через updateL4EmotionMarker) |
| `turn_in_flight`, `turn_in_flight_at` | ChatEngine.setTurnInFlight (858-861) |
| `last_thought_turn`, `initiative_sent_at`, `last_initiative` | Thinker (367-372) |
| `pending_reply`, `pending_reply_marked_at`, `pending_reply_cleared_at` | OfflineQueue |
| `last_fact_extraction_attempt_at`, `last_extraction_failed`, `last_fact_extraction_ts`, `last_fact_extraction_event_id`, `last_fact_extraction_offset`, `last_fact_extraction_batch_id`, `last_fact_extraction_model` | FactExtractor (314-323, 345-350) |
| `last_processed_event_offset`, `last_processed_event_id`, `last_processed_event_ts`, `pending_life_batch{batch_id,start_offset,end_offset,record_count,event_count,malformed_count,event_types,battery_percent,processed_at,last_event_id,last_event_ts}`, `recent_activity{processed_event_count,processed_record_count,malformed_l0_lines,event_types,last_event_at,cursor_start_offset,cursor_end_offset,updated_at}`, `l0_backlog`, `last_local_cycle`, `last_local_reason`, `last_quiet_hours`, `cursor_recovered_at`, `cursor_recovery_reason`, `device{time_unix_ms,local_time,timezone,screen_interactive,charging,network_transport,network_validated,usage_access_granted,foreground_app_package,privacy,battery_percent,available_storage_bytes,sampled_at}`, `memory_health{checked_at,checked_json_files,invalid_json_files,l0_event_count,l0_malformed_lines,healthy}`, `last_memory_audit`, `last_commander_message_event_id` | LifeStateEngine.processLocked |
| `pending_correction{message, claims[], recorded_at}` | OutcomeDigest.verifyClaims (удаляется clearPresentedCorrection) |
| `last_reflection_at` | ReflectionRunner (53) |
| `schema_version: 2`, `state_recovered_at`, `state_recovery_reason` | LifeStateEngine.recoverStateFromHistory (при битом L4) |

#### `memory/emotions.json`
Запись (EmotionEngine.kt:124-129, 161-168): `{ "values": {<канал>: double}, "updated_at": ms, "last_tick_at": ms, "last_cycle_at": ms, "processed_message_deltas": ["<source>:<msgId>", …] (≤2000) }`.

#### `core/emotions.json`
Запись (EmotionEngine.ensure): `{ "schema_version": 2, "channels": {<имя>: {min, max, base, half_life_h}}, "drift": {…}, "lexicon": {<канал>: [строки]}, "fatigue_reset_v1": true }`.

#### `memory/self_model.json`
Seed (FileManager.kt:188-199): `schema_version: 1`, `identity`, `project`, `primary_needs[]`, `known_capabilities[]`, `limitations[]`, `current_focus`, `updated_at`. Добавляет LifeStateEngine.updateSelfModel (188-207): `current_state{mood, energy, needs, last_seen_commander, waiting_for_reply, ignored_count, last_processed_event_offset}`, `last_local_cycle_at`, `last_local_reason`, `updated_at`. Capabilities.ensure перезаписывает `known_capabilities` (стартовые токены `chat, local_memory, diary, emotions, initiative` + компактные строки) и `limitations` (без маркеров удалённых «органов»).

#### `memory/goals.json`
`{ "schema_version": 2, "active": [], "completed": [], "active_tasks": [], "completed_tasks": [], "updated_at": 0 }`. Единственный источник задач и целей (Tasks.kt:27-31, 59-85, 321-327). Задачи: `active_tasks`/`completed_tasks`, id `task-…`, текст 3..200, до 20 активных. Цели: `active`/`completed`, id `goal-…`, текст 3..400, до 20 активных. Элемент: `{ id, text, created_at, origin, source_event_ids[] }`; при закрытии добавляется `completed_at` и запись переезжает в completed-массив. Каждое изменение журналируется в L0 (`task_added`, `task_completed`, `goal_added`, `goal_completed`). Повреждённый файл копируется в `backup/goals_corrupt_<ts>.json` и не перезаписывается. В L4 второй копии нет: в seed остались пустые ключи `active_goals`/`active_tasks`, но их никто не читает и не обновляет.

#### `core/appearance.json`
Seed (AppearanceSeed.kt:37-64): `schema_version: 3`, текстовые поля `description, height, figure, build, skin, face, hair, eyes, clothing, accessories, mannerisms, voice, legs, bust, waist, hips, pubic, intimate, underarms`, `updated_at`, `history[]`, `seed`, `lora{path, trigger, style}`. AppearanceChange.approve/revert пишут поле и добавляют в `history` запись `{ts, field, from, to, reason, origin?, proposal_id, source_event_ids?}` (AppearanceChange.kt:194-204, 267-275).

#### `core/character.json`
Seed (FileManager.kt:129-151): `name`, `designation`, `persona`, `continuity_rules`, `speech_rules`, `character_voice_v2: true`, `length_policy`, `emotions`, `regulators[]`, `banned_phrases[]`. Промпт также читает `traits` (объект, ChatEngine.kt:567) — в seed его нет. При init удаляются `opening_exemplars`, `reply_examples`, `example_replies` (FileManager.kt:643-659).

#### `core/scene_rules.json`
Seed (SceneRules.kt:67-107): `schema_version: 1`, `enabled: true`, `forbidden[]`, `required[]`, `continuity[]`, `vocabulary[]`, `length[]`, `examples[]`.

#### `memory/alarms.json`
`{ "alarms": [{ "id": "alm-<12hex>", "at": epoch-ms (once) | "HH:MM" (daily), "label" (≤80), "kind": "once"|"daily", "state": "active"|"done"|"cancelled", "created_at": ms }] }` (Alarms.kt:445-451). Лимиты: `MAX_ACTIVE = 20`, `MAX_AHEAD_MS = 365 дней`, `MISSED_GRACE_MS = 60 000`.

#### `memory/appearance_proposals.json`
`{ "entries": [{ "id": "app-<uuid>", "ts", "field", "label", "value" (≤400), "previous", "reason" (≤300), "origin": "chat", "source_event_ids[]", "status": "pending"|"approved"|"rejected", "decided_at"?, "reject_reason"?, "revert_reason"? }], "updated_at" }` (AppearanceChange.kt:121-131, 207, 233-235, 278-280). `MAX_PENDING = 5`.

#### `memory/commander_reply_queue.json`
`{ "schema_version": 1, "pending": [{ "message_id", "created_at", "attempts", "next_attempt_at", "last_error_kind", "last_attempt_at"?, "last_failed_at"?, "manual_retry": bool, "manual_retry_at"?, "last_error_text"? }], "completed": [{ "message_id", "reply_id", "answered_at" }] (≤500), "updated_at", "recovery_warning"? }` (CommanderReplyQueue.kt:30-36, 128-167, 181-182). `MAX_PENDING = 5000`.

#### `memory/pending_events.json`
`{ "schema_version": 1, "pending": [{ "id": "queue-<uuid>", "reason" (≤120), "created_at", "updated_at", "revision", "occurrences" }], "updated_at", "recovery_warning"? }` (EventQueue.kt:38-51).

#### `memory/fact_extraction_pending.json`
`{ "schema_version": 1, "initialized": true, "start_offset", "scan_offset", "transcript_messages": [полные события L0] (≤32), "commander_messages": [полные события L0] (≤32), "last_scan_at", "l0_backlog", "last_completed_at" }` (FactExtractor.kt:57-63, 327-335, 381-387).

#### `memory/reflection_state.json`
`{ "schema_version": 1, "cursor": байт-offset, "last_pass_at", "last_read_events", "last_written" }` (ReflectionPass.kt:42-54).

#### `memory/night_audit.json`
`{ "last_audit_day": "YYYY-MM-DD", "last_audit_at", "last_audit_note" (≤200), "last_audit_day_key" }` (NightAudit.kt:81-89).

#### `memory/route_meta.json`
`{ "<routeId>": { fail_streak, success_streak, day_count, day_key, last_ok, last_attempt, last_reachability_at, task_success_streaks{}, reachable, needs_vpn, ru_reachable, caps{}, scores{CHAT,WARMTH,REASON,CREATIVE,VISION,TOOLS,CODE,LONG}, successes_today, failures_today, rate_limits_today, network_errors_today, region_restrictions_today, timeouts_today, http_responses_today, http_4xx_today, http_5xx_today, last_http_status, lifetime_requests, last_failure_kind?, quota_exhausted_until?, autonomy_day_key?, autonomy_day_count?, tokens_day_key?, tokens_today? } }` (RouteMeta.kt:35-52, 140-250).

#### Прочие
- `memory/tombstones.json`: `{ "ids": [...] }`.
- `memory/receipts.json`: `{ "<id>": { delivered?, read_by_ruri?, read_by_commander?, replied_by_ruri?, commander_replied?, updated_at } }`.
- `memory/vision_state.json`: `{ supported: bool, checked_at, reason }`.
- `memory/clock_pending.json`: `{ pending: [{ label, hour, minute, daily, at, created_at }] }`.
- `memory/route_badges.jsonl`: `{ ts, route, memory: "полная память" }`.
- `memory/network_diagnostics.jsonl`: `{ timestamp, provider, model, base_url, vpn, online, result, error_kind, failure_message (≤300), explanation, stage, http_status, dns_ms, connect_tls_ms, write_ms, response_wait_ms, response_body_ms, stages[{name, ok, ms, detail}] }`.
- `core/capabilities.json`: `{ schema_version: 6, senses[], memory[], actions[], limits[], self_narrative }`.
- `core/drives.json`: `{ schema_version: 1, drives[{id, name, level, threshold, enabled, updated_at}], policy{}, last_life_batch_id, evaluated_at }`.
- `core/secrets.enc.json`: `{ version: 1, algorithm: "AES/GCM/NoPadding", iv: b64, ciphertext: b64 }` → расшифрованное `{ "<routeId>": "<key>" }`.

---

## 3. ЗАПРОС К МОДЕЛИ

### 3.1 Транспорт (`Transport.chat`, Transport.kt:52-198)
`POST {base_url}/chat/completions`, заголовки `Content-Type: application/json`, `Accept: application/json`, `Authorization: Bearer <key>`. Тело (Transport.kt:127-133):

```json
{ "model": "<id>", "messages": [...], "max_completion_tokens": N,
  "temperature": 0.9, "presence_penalty": 0.6, "frequency_penalty": 0.4 }
```

Таймауты: `CONNECT_TIMEOUT_MS = 25_000`, `READ_TIMEOUT_MS = 600_000`, `PROBE_READ_TIMEOUT_MS = 20_000` (Transport.kt:17-30). Стадии диагностики: `KEY, CONFIG, DNS, CONNECT, WRITE, HTTP, READ, PARSE, UNEXPECTED`. Пустой `model` или ключ → отказ без запроса.

Другие параметры у других задач: Thinker.requestModel — те же + `seed` (Thinker.kt:508-515); MemoryConsolidator — `temperature 0.2, max_tokens 1400`, один `user` (MemoryConsolidator.kt:418-422); FactExtractor — `temperature 0.1, max_tokens 1200` (FactExtractor.kt:448-452); ReflectionRunner — `Transport.chat(maxTokens=900)` (ReflectionRunner.kt:89-95); Vision — `Transport.chat(maxTokens=40|700)`, `content` — массив `{type: text|image_url}`.

### 3.2 `ChatEngine.buildMessages` — точный порядок (ChatEngine.kt:494-694)

**Чтение данных (521-528):** `core/character.json`, `core/priorities.json`, `core/constitution.json`, `memory/L4_state.json`, `memory/self_model.json`, `memory/L1_facts.json`(`facts`), `memory/L2_diary.json`(`entries`), `memory/L3_summary.json`(`summary`.take(4000)). Задачи и цели читаются через `Tasks.goalLines` / `Tasks.promptLines` из `memory/goals.json`, а не из L4.

**Подготовка фрагментов (510-549):**
- `factContext` (510-522): последние **8** фактов; `status == "rejected"` пропускаются (515); формат `- <agePrefix(created_at|updated_at)><text.take(200)>`.
- `diaryContext` (523-532): последние **3** записи; пропускаются tombstoned; `- <agePrefix(ts)><text.take(300)>`.
- `bodyEventContext` (533-542): хвост L0 1200 строк / 1 МБ; типы, кроме `message`, `tool_call`, `tool_result`, пустого; `- <type>: <text|reason>.take(260)`; последние **6** в хронологическом порядке.
- `commanderText` (546-549): последнее сообщение `who=commander` из хвоста L0 1000 строк.

**Системный блок — конкатенация строк в порядке кода (551-611):**

| # | Строки | Блок |
|---|---|---|
| 1 | 551-554 | `Имя: …; обозначение: … Личность: … Непрерывность: … Правила речи: …` (character) |
| 2 | 556 | `Ориентир по длине из характера (не предел): <length_policy>` |
| 3 | 557 | `Эмоции: <character.emotions>` |
| 4 | 558 | `Регуляторы характера: <regulators[]>` |
| 5 | 559 | `Вход в сообщение придумывай сама, без шаблонов и заготовок.` |
| 6 | 560 | `StyleGuard.repetitiveOpeningNote(root)` (пусто или замечание о повторе) |
| 7 | 561 | `Фразы, которые нельзя использовать: <banned_phrases>` |
| 8 | 562 | `Capabilities.bodySection(root)` — `=== ТВОЁ ТЕЛО И ЧУВСТВА ===`, `=== ТВОЯ ПАМЯТЬ ===`, `=== ТВОЯ ВНУТРЕННЯЯ ЖИЗНЬ ===`, `=== ТВОИ ЧЕСТНЫЕ ГРАНИЦЫ ===`, `self_narrative` |
| 9 | 563 | `EmotionEngine.promptSection(root)` — `=== ТВОИ ЭМОЦИИ (0-100) ===`, настроение, шкала, давление, `INITIATIVE_DECISION`, правило `EMOTION_DELTA` |
| 10 | 564 | `Не выдумывай факты, отделяй воспоминания от предположений.` |
| 11 | 565 | `Приоритеты: <priority_1>; <priority_2>` |
| 12 | 566 | `Конституция: <primary_needs[]>` |
| 13 | 567 | `Дополнительные черты: <character.traits>` |
| 14 | 568-569 | `Состояние: <mood>, энергия <energy>, фокус: <current_focus \| self_model.current_focus>` |
| 15 | 570 | `Заряд батареи телефона прямо сейчас: N%.` |
| 16 | 571 | `DeviceSensors.timeContext()` — время, часть дня, дата |
| 17 | 592 | `Активные цели:` — `Tasks.goalLines(root)` из `memory/goals.json`, иначе `- нет` |
| 18 | 593 | `Незавершённые задачи:` — `Tasks.promptLines(root)` из `memory/goals.json`, иначе `- нет` |
| 19 | 594 | `ChatStyle.architectureSection()` — `КТО ТЫ НА САМОМ ДЕЛЕ` + `КАК ТЫ УСТРОЕНА` (карта L0–L4, remember_fact, web_search, read_url, что умеет/чего нет) |
| 20 | 595 | `ChatStyle.appearanceForMode(root)` — `ТВОЯ ВНЕШНОСТЬ…` (+ `ТВОЁ ТЕЛО ПОДРОБНО…` только при `roleplay_mode`) |
| 21 | 596 | `ChatStyle.memorySelfServiceSection()` — `СВОЯ ПАМЯТЬ — ТЕБЕ РАЗРЕШЕНО…`, recall, read_raw, `appearanceChangeSection()`, challenge_claim |
| 22 | 597 | `taskHint()` — `ТВОИ ЗАДАЧИ И ЦЕЛИ`: set_task, complete_task, set_goal, complete_goal. Всегда |
| 23 | 598 | `ownCodeHint(root)` — `СВОЙ КОД`: список файлов и страница `read_own_code`. Всегда |
| 24 | 599 | `ChatStyle.pendingInsightsSection(root)` — до 5 `assumption`/`challenged` из L1+L2 (пусто, если нет) |
| 25 | 601-604 | `ChatStyle.chatDirective(root, commanderText, replyBudget)` — `РЕЖИМ ЧАТА (обычный)` + `ДЛИНА ОТВЕТА — ТВОЁ РЕШЕНИЕ…` + gyaru, либо `РЕЖИМ РОЛЕВОЙ ИГРЫ ВКЛЮЧЁН` + `SceneRules.directive` |
| 26 | 605 | `ChatStyle.webReadHint(commanderText)` — только если `wantsWebRead` |
| 27 | 606 | `ChatStyle.webSearchHint(commanderText, WebSearch.hasKey(root))` — если `wantsWebSearch` **или** задан ключ поиска |
| 28 | 607 | `ChatStyle.alarmHint(commanderText)` — только если `wantsAlarm` |
| 29 | 610 | `ChatStyle.documentHint(commanderText, listDocumentNames)` — если есть документы или `wantsDocumentRead` |
| 30 | 611-615 | `ChatStyle.imageHint(commanderText, listImageNames, vision)` — если есть изображения или `wantsImageLook` |
| 31 | 620-634 | `Ты общаешься с Командиром в чате приложения…` + исключения (действия выше, `EMOTION_DELTA`), `Ниже — ТВОЯ ДОЛГОСРОЧНАЯ ПАМЯТЬ…`, `ТВОЯ АВТОБИОГРАФИЯ (L3)`, `nowLine`, `ТВОИ ФАКТЫ (L1)`, `pinnedFactsContext`, `ТВОЙ ДНЕВНИК (L2)`, `ПОСЛЕДНИЕ СОБЫТИЯ ТВОЕГО ТЕЛА (L0)` |

**История (613-692):**
- `messages[0] = {role: "system", content: <system>}` (613).
- Хвост L0: 12000 строк / 8 МБ (614-616); в историю попадают только `type == "message"` и не в `tombstones.json` (`shouldIncludeInChatHistory`, 904-905), с непустым `text`; `role = who=="ruri" ? "assistant" : "user"` (624); временно `_ruri_event_id` (626).
- Если `commanderMessageId` не найден в окне — прямой поиск `findEventById` (хвост 20000 строк / 8 МБ, 892-902) и вставка в начало (638-652); не найден вообще → `IllegalStateException("Сообщение Командира не найдено в L0; оно осталось в очереди")` (653-655).
- **`historyWindow = 30`** (658): `drop(targetPosition).take(30).reversed()` — от целевого сообщения Командира и старее, 30 сообщений, хронологически. Пусто или последний не `user` → `IllegalStateException("Не найдено последнее сообщение командира")` (661-663).
- `EmotionEngine.onCommanderMessage(root, text, eventId)` (664-665) — **побочный эффект при сборке промпта**.
- **Второе system-сообщение** (668-675): если `MemoryRetriever.candidates(text, limit=20)` непусто → `{role:"system", content: recallAnalysisSection(count) + список}` вставляется **после** первого system и **до** истории.
- Старые ответы ассистента: если `roleplay_mode=false` — `StyleGuard.stripOlderOpening` срезает ведущий жест `*…*` у всех, кроме последних двух (676-692). `_ruri_event_id` удаляется перед отправкой (684).

Формат сообщений: только `role ∈ {system, user, assistant}` и `content: string` (в чате). Роли `tool` нет. Результаты инструментов вставляются как `role: "user"` с префиксом `РЕЗУЛЬТАТ ИНСТРУМЕНТА <name>:` или `ИНСТРУМЕНТ НЕ СРАБОТАЛ <name>:` + инструкция (ChatEngine.kt:411-415); в `ToolLoop.runToolLoop` — `role: "user"` с `[ИНСТРУМЕНТ <name>]: …` и при ошибке дополнительное `role: "system"` (ToolLoop.kt:106-111).

Перед отправкой: `providerMessagesWithFullMemory` — если `hasFullMemoryContext` (есть диалог и system содержит `ТВОЯ АВТОБИОГРАФИЯ`, а `character.json`, `L1`, `L2`, `L3` парсятся), каждое сообщение проходит `SecretRedactor.redactEvent` (ChatEngine.kt:696-742). Если неполный контекст — записывается диагностик `memory_incomplete`, запрос всё равно уходит без редактуры (169-175).

### 3.3 `leanFollowup` (ChatEngine.kt:1433-1462)
Применяется в `requestToolFollowup` к массиву сообщений перед следующим запросом (1409):
1. `messages[0]` (главный system) — всегда.
2. Все прочие `role: "system"` (включая второй system с recall).
3. Диалог (`user`/`assistant`) — **последние `keepTurns = 30`** сообщений (минимум 2).
4. Результаты инструментов — последние **6**; инструментом считается сообщение `user`, начинающееся с `[ИНСТРУМЕНТ`, `РЕЗУЛЬТАТ ИНСТРУМЕНТА` или `ИНСТРУМЕНТ НЕ СРАБОТАЛ`.

Следствие: результаты инструментов **переставляются после диалога** (порядок отличается от исходного). Это единственный пункт прежнего списка дефектов, который на `a36e988` остаётся открытым. `hasFullMemoryContext` на lean-массиве проверяется заново (1409).

### 3.4 Текущие константы

| Константа | Значение | Где |
|---|---|---|
| `historyWindow` | 30 сообщений | ChatEngine.kt:681 |
| `keepTurns` (leanFollowup) | 30 (min 2) | ChatEngine.kt:1433 |
| tool results в leanFollowup | 6 | ChatEngine.kt:1460 |
| `MAX_TOOL_HOPS` (чат) | 8 | ChatEngine.kt:19 |
| лимит хопов `ToolLoop.runToolLoop` (автономно) | 64 | ToolLoop.kt:92 |
| follow-up запросов Thinker за цикл | 8 | Thinker.kt:196 |
| `TOOL_RESULT_LIMIT` (общий лимит результата инструмента) | 9000 симв. | ChatEngine.kt:29 |
| `DOCUMENT_RESULT_LIMIT` (`read_document`) | 18 000 симв. | ChatEngine.kt:38 |
| `MAX_AUTO_PAGES` / `MAX_AUTO_CHARS` | 25 / 120 000 (в `read_document` `maxChars` переопределён на 17 200) | ChatEngine.kt:48, 51 |
| `DocReader.PAGE_CHARS` | 6000 | DocReader.kt:21 |
| бюджет `readWholeDocument` внутри `read_document` | `DOCUMENT_RESULT_LIMIT − 800 = 17 200` | ChatEngine.kt:1227 |
| `summary.take` | 4000 | ChatEngine.kt:528 |
| факты в чате / подумать (initiative / мысль) | 8 / 12 / 6 | ChatEngine.kt:531, Thinker.kt:394 |
| дневник в чате / Thinker (initiative / мысль) | 3 / 5 / 2 | ChatEngine.kt:544, Thinker.kt:405 |
| события тела в чате / Thinker (initiative / мысль) | 6 / 12 / 6 | ChatEngine.kt:562, Thinker.kt:446 |
| `MemoryRetriever.candidates` (prompt) | 20 | ChatEngine.kt:692 |
| `MemoryRetriever.SCOPE_MAX_RESULTS` | 60 | MemoryRetriever.kt:313 |
| `ChatStyle.AUTO_TOKEN_CEILING` (replyBudget по умолчанию) | 4096 | ChatStyle.kt:350 |
| `ChatStyle.MAX_TOKEN_LIMIT` (`reply_token_limit` слайдер) | 8192 (0 = авто) | ChatStyle.kt:374, 356-360 |
| `REWRITE_TOKENS` (Thinker, переписывание ролевого поста) | 400 | Thinker.kt:15 |
| `TURN_IN_FLIGHT_TTL_MS` | 10 мин | ChatEngine.kt:881 |
| `Tasks.MAX_ACTIVE` / `MAX_TEXT` (задачи) | 20 / 200 | Tasks.kt:28-29 |
| `Tasks.MAX_ACTIVE_GOALS` / `MAX_GOAL_TEXT` (цели) | 20 / 400 | Tasks.kt:30-31 |
| `OwnCode.PAGE_CHARS` | 6000 | OwnCode.kt:21 |
| `WebSearch.MAX_RESULTS` / `MAX_QUERY` | 10 / 300 | WebSearch.kt:22-23 |

---

## 4. ИНСТРУМЕНТЫ МОДЕЛИ

`ToolLoop.allowed` (ToolLoop.kt:9-13): `recall, remember_fact, self_check, read_url, web_search, read_document, look_at_image, read_raw, challenge_claim, propose_appearance, set_alarm, cancel_alarm, set_task, complete_task, set_goal, complete_goal, read_own_code`. Валидация — `ChatEngine.parseAction` (ChatEngine.kt:991-1107): принимается только голый `{…}` или fenced ```` ```json {…}``` ````; **лишние ключи → отказ**; исполнение — `executeTool` (1110-1317). Дополнительно распознаются, но не «инструменты»: `write_diary` / `diary` (ToolLoop.kt:52, 64) — текст сохраняется в дневник (раздел 6.6).

| action | Параметры (допустимые ключи) | Валидация (parseAction) | Что делает | Текст модели |
|---|---|---|---|---|
| `recall` | `query`, `scope`?, `limit`? | query 1..300; limit 1..10; scope ∈ `all, messages, facts, diary, notes, self` | `MemoryRetriever.search` (L0 читается порциями по 4000 записей / 4 MiB из файла, а не через загруженный хвост; `MAX_RECALL_RESULTS = 10`) | `НАЙДЕНО N из M совпадений (область: …)` + строки `- [kind] dd.MM.yyyy HH:mm: text≤320`; пусто → `По запросу «…» ничего не найдено в области: …` |
| `remember_fact` | `text`, `source_ids`?, `confidence`? | text 5..300 | `rememberFact` (1421-1497): redact; при секрете → `Факт не сохранён: текст содержит секрет или слишком короткий.`; источники проверяются по L0; дубль (норм. текст) → `Похожий факт уже есть в L1; подтверждений теперь N.` или `…уже был отвергнут Командиром; повторно не добавляю.`; новое → `Запомнила как факт, оснований: N.` / `Запомнила как предположение: не указаны события-основания.` | |
| `self_check` | — | — | `OutcomeDigest.build` | `=== ИТОГИ И ПРОВЕРЯЕМОСТЬ ПРЕДЫДУЩЕГО ХОДА ===…` |
| `read_raw` | `after_offset`?, `limit`?, `types`?, `from_ts`?, `to_ts`? | offset ≥0; limit 1..200 | `RawLog.read` (с offset) или `RawLog.readRecent` (без offset — **новые**); типы по умолчанию `CONVERSATIONAL_TYPES` | `ЖУРНАЛ, ПОСЛЕДНИЕ N записей.` / `ЖУРНАЛ с указанного места, N записей.` + `ЭТО ИСТОРИЯ, А НЕ ТЕКУЩИЙ РАЗГОВОР…` + строки `RawLog.describe` |
| `challenge_claim` | `store`, `claim_id`, `reason`? | store ∈ `L1`,`L2` | `Provenance.challenge` | `Утверждение <id> помечено как оспоренное. Ничего не удалено.` / `… не найдено в <store>.` |
| `propose_appearance` | `field`, `value`, `reason`?, `source_ids`? | field ∈ `ChatStyle.appearanceFields()`; value 2..400; reason ≤300 | `AppearanceChange.propose(origin="chat")` | сообщения из AppearanceChange (раздел 10) |
| `read_url` | `url` | ≤2048, `^https?://`, не denied | `UrlReader.read` | текст ≤12 000 симв. или причина отказа |
| `web_search` | `query`, `limit`? | query 1..300; limit 1..10 | `WebSearch.search` (Serper, `POST https://google.serper.dev/search`); без ключа — честный отказ | заголовки, ссылки и сниппеты (≤10 строк) + `Текст страницы целиком читается инструментом read_url по ссылке.`; пусто → `Поиск ничего не нашёл по запросу «…».` |
| `read_document` | `name`, `page`? | name 1..160; page ≥0 | с `page` — `DocReader.read` (одна страница + маркер `[ПРОДОЛЖЕНИЕ…]`/`[КОНЕЦ ДОКУМЕНТА]`); без — `readWholeDocument(maxChars=17200)` | текст + `[ДОКУМЕНТ ПРОЧИТАН ЦЕЛИКОМ: N стр.]` / `[ПРОЧИТАНО N страниц, дальше текст слишком велик…]` / `[ЧТЕНИЕ ОСТАНОВЛЕНО: …]` |
| `look_at_image` | `name` | 1..160 | `Vision.describeDetailed` (Prompt: «Опиши изображение подробно…») | описание ≤4000 или `Изображение «…» не найдено` / `…не является изображением` / причина |
| `set_alarm` | `at`, `label`?, `kind`? | at 1..120; label ≤80; kind ∈ `once`,`daily` | `Alarms.add` + `AlarmScheduler` + `SystemClock` | `Будильник поставлен: «…» — сегодня 07:30 (id alm-…)` / `Напоминание поставлено: …` + примечание о «Часах»; отказ: `Не поняла время…`, `Это время уже прошло…`, `Слишком далеко вперёд…`, `Не могу поставить: уже 20 активных…` |
| `cancel_alarm` | `id` | 1..120 | `Alarms.resolveId` (id / label / время) + `cancel` | `Будильник «…» (<id>) отменён. Запись в системных «Часах»…` / `Не нашла активный будильник «…»…` / `…уже не активен.` |
| `set_task` | `text`, `source_ids`? | text 3..200 | `Tasks.add(origin)` | `Задача добавлена: «…» (id task-…).` / `Такая задача уже есть…` / `Не могу добавить: уже 20 активных задач…` / `…текст содержит секрет.` |
| `complete_task` | `id` | id 1..200 (id, точный текст или уникальная подстрока) | `Tasks.complete` | `Задача закрыта: «…» (id task-…).` / `Не нашла такую задачу.` / неоднозначная подстрока → `…подходит несколько задач — уточни.` |
| `set_goal` | `text`, `source_ids`? | text 3..400 | `Tasks.addGoal(origin)` | `Цель добавлена: «…» (id goal-…).` / дубль, предел 20, секрет — как у задачи |
| `complete_goal` | `id` | id 1..200 | `Tasks.completeGoal` | `Цель закрыта: «…» (id goal-…).` / `Не нашла такую цель.` / неоднозначность |
| `read_own_code` | `file`?, `page`? | file 1..160 без `/`, `\`, `..`; page ≥0; без файла — список | `OwnCode.list` + `OwnCode.read` (страницы по 6000) | `МОЙ ИСХОДНЫЙ КОД. Доступные файлы (N):` + строки `имя — N строк`; страница: `МОЙ КОД, файл «…», страница N из M.` + `[ПРОДОЛЖЕНИЕ…]`/`[КОНЕЦ ФАЙЛА]` |

Каждый вызов журналируется в L0 как `tool_call` и `tool_result` (`SecretRedactor.redactEvent`, ChatEngine.kt:415-425). Результат обрезается `trimKeepingMarker`: `TOOL_RESULT_LIMIT = 9000` для всех инструментов, `DOCUMENT_RESULT_LIMIT = 18 000` для `read_document` (`resultLimitFor`), с сохранением хвостовых `[……]` маркеров (ChatEngine.kt:358-381). Исключение → `false to <message>`.

Подсказки о `read_url`/`web_search`/`read_document`/`look_at_image`/`set_alarm` попадают в system только при лексическом совпадении с сообщением Командира (`ChatStyle.wantsWebRead/wantsWebSearch/wantsDocumentRead/wantsImageLook/wantsAlarm`, ChatStyle.kt:383-538); подсказка о поиске показывается ещё и тогда, когда ключ Serper задан. `taskHint()` и `ownCodeHint()` присутствуют всегда.

---

## 5. ЭМОЦИИ (`EmotionEngine`)

### 5.1 Каналы (defaults, EmotionEngine.kt:17-27; конфиг `core/emotions.json`)
| Канал | min | max | base | half_life_h |
|---|---:|---:|---:|---:|
| joy | 0 | 100 | 50 | 6 |
| affection | 0 | 100 | 50 | 120 |
| anger | 0 | 100 | 10 | 3 |
| sadness | 0 | 100 | 20 | 8 |
| anxiety | 0 | 100 | 20 | 4 |
| interest | 0 | 100 | 30 | 2 |
| boredom | 0 | 100 | 20 | 1 |
| **lust** | **30** | 100 | **30** | 2 |
| fatigue | 0 | 100 | 20 | 4 |
| longing | 0 | 100 | 20 | 6 |

Устаревшие `hurt`, `calm` удаляются; `desire` → `lust` мигрирует; `hurt` делится поровну в anger/sadness (EmotionEngine.kt:70-89). `fatigue_reset_v1` один раз ставит fatigue=50 (90-93).

### 5.2 Распад и дрейф
- `decay` (178-190): `fatigue`, `boredom`, `longing` **не распадаются**; остальные — `base + (v − base)·exp(−ln2·Δt_h / half_life_h)`, clamp.
- `tick` (193-219): `fatigue −= min(fatigue, 100/7·Δt_h)` (`fatigue_recovery_h=7`); при тишине (от `max(lastTick, lastSeen)`) `boredom += 100/9·Δsilence_h`, `longing += 100/9·Δsilence_h` (`silence_growth_h=9`). lust от времени **не растёт** (213-214). Дельта применяется с `source="life"`.
- `onCycle` (222-227): только фиксирует `last_cycle_at`, усталости не добавляет.

### 5.3 `applyDelta` (141-175, `@Synchronized`)
1. Если задан `messageId` и ключ `"<source>:<messageId>"` уже есть в `processed_message_deltas` → ничего не применяется, возвращается `{before, delta:{}, after, mood, duplicate:true}`.
2. Для каждого канала из конфига: `amount = delta.optDouble(name, 0.0)`; если конечное и ≠0 → `next = clamp(current + amount, min, max)`, иначе `current`. Неизвестные ключи игнорируются.
3. Пишет `values`, `updated_at`; добавляет dedupe-ключ (список ≤2000); пишет `memory/emotions.json`.
4. Если что-то применено — L0 `emotion_delta {source, delta(только применённые), after, mood}`.
5. Возвращает `{before, delta, after, mood}` — этот объект затем пишется в событие `message` как `emotion_before/delta/after`, `mood_label`.

### 5.4 Формат `EMOTION_DELTA` и разбор
Промпт (promptSection, 461-463): одна строка в конце ответа `EMOTION_DELTA: {"joy":-10,"affection":+5,"lust":+15}`.
- `parseInitiativeDecision` (467-473): regex `(?m)^INITIATIVE_DECISION:\s*(write|think|veto)\s*:?\s*(.*)$` — строка вырезается, возвращается `"write|think|veto[: причина]"`.
- `parseAndStrip` (504-529): маркер `(?i)emotion[_\s-]?delta` (476), до 6 проходов; `{…}` ищется с учётом вложенных скобок и строк; маркер и JSON удаляются, проза после `}` на той же строке сохраняется; маркер без JSON — строка удаляется.
- `readDelta` (559-576): ключи lowercase; английские имена — как есть; русские синонимы → каналы (`нежность/привязанность/любовь→affection`, `похоть/желание/возбуждение/страсть→lust`, `радость→joy`, `злость/гнев/раздражение→anger`, `грусть/печаль→sadness`, `тоска→longing`, `тревога/страх→anxiety`, `интерес→interest`, `скука→boredom`, `усталость→fatigue`, 479-485). Значения: Number, либо строка (`"+5"` → 5.0). `parseLenient` чинит `:+`, `'`, висячую запятую, незакавыченные ключи (585-596).
- Если маркер был, но JSON не разобрался → L0 `emotion_delta_unreadable {source}` (ChatEngine.kt:228-235; Thinker.kt:279-281).

### 5.5 Событийные дельты (`drift`, EmotionEngine.kt:28-54)
| Триггер | Дельта |
|---|---|
| `onCommanderMessage` (247-285) | lust `+18` при совпадении с `lexicon.lust` (`lust_from_flirt`); `+25` при `isAdultTopic` (`lust_from_adult_topic`, **складываются**); если ничего пошлого — lust `−6` (`lust_fall_plain_message`); при пошлом affection `+2`; fatigue `+4` (`activity_fatigue_message`); boredom `−12.5`, longing `−12.5` (`100/messages_to_satisfy=8`). Дедуп по `L4.last_emotion_msg_id`. Метод **не** `@Synchronized` (264-285, дедлок с L4) |
| `onCommanderReply` (288-303) | anger `−8`, sadness `−6`, joy `+5`, longing `−20`; дедуп по `L4.last_reply_emotion_msg_id`; вызывается из LifeStateEngine:57 |
| `onIgnored` (305-306) | anger `+12`, sadness `+10` |
| `onShelfFile` (308) | interest `+10` (производителя событий нет) |
| `onSearchResult` (310-312) | ok: interest `+8`, joy `+4`; fail: anger `+6`, anxiety `+3` (вызовов в коде нет) |
| `onActiveTask` (230-235) | fatigue `+6`, boredom `−4` — из `ToolLoop.runToolLoop` при `hops > 0` |
| модель, чат | `applyDelta(delta, "chat")` |
| модель, автономно | `applyDelta(delta, "thought")` |

### 5.6 lust
- Минимум **30** (clamp), base 30, half-life 2 ч.
- Растёт только от сообщения Командира: лексикон (`хочу тебя, томн, возбужд, целую, малыш, пошл, секс, кис, трахн, вымокл, мокрая, течёт, внутрь, глубже, стонала`) → +18; `RouteSelector.isAdultTopic` (`nsfw, 18+, эрот, секс, порно, интим, оргазм, возбужд, эроген, генитал, член, вагин, минет, куни`) → +25.
- Падает: на **6** за каждое обычное (не пошлое) сообщение Командира; во времени не растёт и не падает (decay его не трогает).

### 5.7 Метки настроения (314-326, приоритет сверху вниз)
`обиженная` (anger>60 ∧ sadness>50) → `раздражённая` (anger>60) → `грустная` (sadness>60) → `тоскующая` (longing>60) → `тревожная` (anxiety>60) → `ласковая` (joy>60 ∧ affection>60) → `увлечённая` (interest>60) → `скучающая` (boredom>60) → `томная` (lust>60) → `уставшая` (fatigue>70) → `собранная`.

---

## 6. АВТОНОМИЯ

### 6.1 Компоненты
| Компонент | Роль |
|---|---|
| `RuriService` (Foreground Service, `specialUse`, `START_STICKY`) | держит процесс; `onStartCommand` → `LifeScheduler.ensurePeriodic` + `Thinker.wake("запуск_службы")`; `onTaskRemoved` → wake `"окно_приложения_смахнуто"`; слушатель сети → `"net_change"`, `"commander_reply_network_available"` (RuriService.kt:19-24, 62-63, 72) |
| `BootReceiver` | `BOOT_COMPLETED` → ensurePeriodic, wake `"загрузка_телефона"`, `AlarmScheduler.rescheduleAll`, старт сервиса (BootReceiver.kt:11-27) |
| `DeviceEventMonitor` (в сервисе) | Android-события → L0 + wake `"phone_<type>"` (DeviceEventMonitor.kt:99) |
| `NotificationMonitor` | уведомления → L0 `phone_notification` + wake `"phone_notification"` (NotificationMonitor.kt:48) |
| `LifeScheduler` | `ensurePeriodic`: `PeriodicWorkRequest<RuriLifeWorker>(15, MINUTES)`, unique `ru-r1-periodic-life`, `ExistingPeriodicWorkPolicy.UPDATE` (LifeScheduler.kt:32-40; комментарий в шапке говорит «30-minute», код — 15). Сетевой колбэк → wake `"online_after_offline"` при наличии pending (42-56). `scheduleCommanderReplyRetry` — one-time, delay ≥1 с, backoff EXPONENTIAL 30 с (58-67). `enqueueEvent` → `EventQueue.enqueue` + `kickEventWorker` (unique `ru-r1-event-cognition`, `APPEND_OR_REPLACE`, backoff 30 с) (69-82) |
| `RuriLifeWorker` (`Worker`) | порядок в `doWork` (LifeScheduler.kt:90-218): `FileManager.init` → `AlarmScheduler.attach` → `NetState.refresh` → **всегда** `EventQueue.enqueue("drive_check")` → `reason` = `"проверка_состояния"` или `"обработка_событий:<distinct reasons ≤300>"` → `LifeStateEngine.process` → ре-гидрация `CommanderReplyQueue` → дрен очереди ответов (`ChatEngine.respond`) → `LocalBackupManager.createIfDue` → если нет pending ответов: `FactExtractor.extractIfDue` → `MemoryConsolidator.consolidateIfDue` → `ReflectionRunner.runIfDue` → `NightAudit.runIfDue` → `BackupPolicy.checkpointState` + `maybeRolling` → если `shouldRunRemoteCognition` → `Thinker.runScheduledCycle` (ошибка → `Result.retry()`) → `EventQueue.acknowledge` → при backlog ещё `kickEventWorker` |
| `Thinker` | `wake(ctx, reason)` → `LifeScheduler.enqueueEvent` (префиксы `capability_gap:`/`unknown_term:` → `research_task:<…>`); `runScheduledCycle` — `AtomicBoolean running`, один цикл одновременно |

### 6.2 Причины пробуждения (`reason`)
`drive_check` (каждый запуск воркера), `phone_notification`, `phone_<type>` (`phone_screen_on`, `phone_battery_state_changed`, …), `запуск_службы`, `окно_приложения_смахнуто`, `загрузка_телефона`, `net_change`, `commander_reply_network_available`, `online_after_offline`, `research_task:<…>`. Внутри Thinker: `инициатива_после_тишины`, `мысль_по_эмоциям`.

### 6.3 `shouldRunRemoteCognition` (LifeScheduler.kt:228-240)
Запуск когниции только если: есть `drive_check`, **или** `phone_notification` без `removed`, **или** `research_task`/`capability_gap`; **и** `Route.hasKey`; **и** `RouteMeta.autonomyBudgetAvailable` (≤200 автономных запросов и ≤1 000 000 токенов в UTC-день; `RouteMeta.kt:121-137`). Плюс: если в очереди есть элемент с авто-ретраем (`hasAutoRetryPending`) — когниция откладывается (203-206). Интервалов «раз в N часов» для когниции **нет** — решают только гейты эмоций (комментарий 221-227).

### 6.4 Цикл Thinker (`runCycle`, Thinker.kt:90-380)
1. `readStateStrict` (битый L4 → бэкап в `backup/L4_state_corrupt_*.json` и исключение). `lastSeen = max(L4.last_seen_commander, L0)`; `EmotionEngine.tick`, `onCycle`.
2. Если `waiting_for_reply` и `initiative_sent_at` ≥ 4 ч → `ignored_count++`, `waiting_for_reply=false`, L0 `initiative_ignored`, `onIgnored` (110-117).
3. **initiativeGate** (121-127): если прошло и не `inFlight` → `reason = "инициатива_после_тишины"`, `initiative = true`.
4. `hasRealEvent` = reason содержит `phone_notification` / `commander_message` / `research_task` / `capability_gap`. Для рутинного пробуждения без инициативы — **thoughtGate** и **DiaryCadence.allows** (139-156): не прошло → `last_thought = now`, выход **без запроса к модели**; прошло → `reason = "мысль_по_эмоциям"`.
5. L0 `wake {reason, battery, hours_since_commander}`. Конфиг из `SecretStore.readRuntimeConfig`; **только `models[0]`** и только с ключом (174-194).
6. Промпт `buildPrompt` (382-492) + `user`: `Напиши сообщение Командиру обычной прозой.` / `Напиши внутреннюю мысль для дневника обычной прозой.`; `maxTokens = ChatStyle.replyBudget(root, "")`.
7. Ответ → `ToolLoop.unwrapDiaryReply`; пустой → одна повторная просьба; отказ/дисклеймер при инициативе → `model_route_rejected` (241-256).
8. `parseInitiativeDecision` → `parseAndStrip` → `applyDelta(…, "thought")`. Если в ответе есть `remember_fact` → L0 `fact_write_refused {source: thinker}` (276-278) — **Thinker факты не пишет**.
9. Мысль, похожая на ролевой пост (`ChatStyle.looksLikeRoleplayPost`) → один запрос на переписывание (`REWRITE_TOKENS=400`); не исправлено → `thought_lost {reason: roleplay_style}` (297-318).
10. Решение `effective` (322-328): `veto` (если `veto_allowed` и mode ≠ `strict_guarantee`) / `think` / `write`; без решения — `write` для initiative, `think` для `pure_autonomy`.
11. Итог: инициатива с `write` → сообщение в L0 (`who=ruri`, `source=agent`) + дубль в дневник (если не дубликат) + `waiting_for_reply=true`, `initiative_sent_at`, `last_initiative`; иначе → `Diary.append` (дедуп `isDuplicate`), `last_thought_turn`. Уведомление `Notifier.thought` только если чат не в полёте (378-379).

### 6.5 Гейты
**`initiativeGate(root, lastSeen, now, waiting, lastInitiative)`** (EmotionEngine.kt:333-363):
1. `waiting` → false.
2. Тишина от `lastSeen` < `initiative_min_silence_min = 15` мин → false.
3. `pressure = (boredom + longing)/2` < `initiative_threshold = 30` → false.
4. Cooldown: `initiative_cooldown_min = 10` × `(1 − heat·0.85)`, где `heat = (p − thr)/(100 − thr)` (369-375) → false, если не прошёл.
5. `initiative_mode`: `strict_guarantee` → `p ≥ 100`; `pure_autonomy` → true; иначе (`drive_chance`): `p ≥ 100 ∧ guarantee_at_100` → true; иначе `chance = ((p−thr)/(100−thr))^initiative_gamma(1.1)` и детерминированный `roll` (hash от now, pressure, lastSeen, lastInitiative, 422-430); `roll < chance` → true. Каждая оценка журналируется `initiative_gate_evaluated`.

**`thoughtGate`** (394-413): единственное условие — `DiaryCadence.allows(root, now, last_thought_turn)`; порог 18 и интенсивность — только телеметрия (`thought_gate_evaluated`, `passed: true`).

**`DiaryCadence.allowsAt(now, lastThoughtAt, fatigue, drift)`** (DiaryCadence.kt:14-35): `bypass` → true; `fatigue ≥ diary_pause_fatigue_at(95)` → false; пауза = при f≤50: `min + (120−min)·f/50`; при 50<f≤80: `120 + (max−120)·(f−50)/30`; иначе `max` (`diary_min_gap_min=60` в 1..240, `diary_max_gap_min=240` в min..360). `allows` берёт `max(last_thought_turn, ts последней записи thought в L2)`.

**`turnInFlight`** (ChatEngine.kt:871-878): флаг `L4.turn_in_flight` с `turn_in_flight_at`; старше 10 мин → false.

### 6.6 Действия `write_diary`/`diary`
`ToolLoop.stripActions` (47-71) извлекает `{"action":"write_diary"|"diary","text":"…"}` из ответа; в чате текст идёт в `ChatEngine.routeChatDiaryAction` → `Diary.append(trigger="chat_write_diary", kind="thought", bypassCadence=true)` (ChatEngine.kt:922-933); если после этого проза пуста, текст дневника становится ответом (`resolveChatReply`, 961-965). В Thinker — `unwrapDiaryReply` (ToolLoop.kt:128-156).

---

## 7. КОНФИГ И СЕКРЕТЫ

### 7.1 `core/config.json` (на диске)
Записывается `FileManager.init` (168-175) и `SecretStore.saveRuntimeConfig`. Ключи:

| Ключ | Значение | Где |
|---|---|---|
| `models` | **всегда ровно один элемент**: `{ id, name, base_url, model, api_key: "", needs_vpn, context_length: 131072 }` | Route.entryFor (226-240) |
| `current` | `0` | |
| `model_variant` | `free` (по умолч.) \| `paid` \| `routerai` \| `closerouter` | Route.kt:55, 81-86 |
| `paid_model_id` | по умолч. `gemma-4-31b-sdft-heretic-rp`; legacy `gemma-4-31b-it-meromero`, `gemma-4-31b-meromero-v2` отбрасываются | Route.kt:35-41, 178-183 |
| `routerai_model_id` | пусто по умолч. (задаёт Командир) | Route.kt:57, 189-190 |
| `closerouter_model_id` | пусто по умолч. | Route.kt:58, 202-203 |
| `reply_token_limit` | 0..8192; 0 = `AUTO_TOKEN_CEILING=4096` | ChatStyle.kt:353-371 |
| `roleplay_mode` | bool, по умолч. false | ChatStyle.kt:17, 24-35 |
| `diary_mirror_said` | bool, по умолч. false | Diary.kt:37 |
| `extraction_route` | id или `name` маршрута для FactExtractor; пусто/не найден → `models[0]` | MemoryRoute.kt:21-39 |
| `reset_hour_utc` (в элементе model) | 0..23, сдвиг токен-дня | RouteMeta.kt:145-153 |

Удаляются как устаревшие: `route_tasks, nsfw_override, free_only, exclusive_route, two_route_migration_v1, manual_route_order_v1, routes_v3_no_minimax, routerapi_migration_v2, routerapi_key, routerapi_base, selected_route_id, route_mode, search_key, serper_key, searxng_url` (Route.kt:61-66), а также `nsfw_*`, `vision`, `nsfw`, `free_tier` внутри model (Route.kt:327-328; SecretStore.kt:109-118).

**Runtime-config** (`SecretStore.readRuntimeConfig`, 61-76): тот же JSON, но в каждый `models[i].api_key` подставлен ключ из хранилища по `id`. Публичный вид для WebView (`readPublicRuntimeConfig`, 33-59): `api_key: ""`, `has_key: bool`.

### 7.2 Ключи (`SecretStore`, SecretStore.kt)
- Файл `core/secrets.enc.json`: `{version:1, algorithm:"AES/GCM/NoPadding", iv(b64, 12 байт), ciphertext(b64)}`; внутри JSON `{"<routeId>": "<key>"}` (269-279).
- Ключ шифрования — Android Keystore, alias `ru-r1.api-secrets.v1`, AES-GCM 128-bit tag, `setRandomizedEncryptionRequired(true)` (281-298).
- Слоты по `id` провайдера: `routeway`, `routerai`, `closerouter` (Route.secretIdFor, 289-293), плюс отдельный слот ключа веб-поиска (`WebSearch.SECRET_SLOT`, используется через `SecretStore.hasSecret`/`secretFor`/`setSecret`). `Route.setProviderKey` пишет слот, не переключая провайдера (295-305); `setApiKey` — ключ активного (278-285); `MainActivity.Bridge.setSerperKey` пишет только слот поиска и не касается конфига.
- В `core/config.json` ключ **никогда** не хранится: `FileManager.write` требует пустой `api_key` (472-482); `saveRuntimeConfig` вычищает (97-101); `migrateLegacyApiKeys` переносит старые ключи из config при init (150-174).
- `core/secrets.enc.json` исключён из бэкапов (`LocalBackupManager`, `BackupPolicy`), из `Bridge.read`, из `importArchive`.

### 7.3 Провайдеры (Route.kt:23-52)
| variant | id | base_url | needs_vpn | model |
|---|---|---|---|---|
| `free` | `routeway` | `https://api.routeway.ai/v1` | true | `gemma-4-26b-a4b-it-meromero:free` |
| `paid` | `routeway` | `https://api.routeway.ai/v1` | true | `paid_model_id` (по умолч. `gemma-4-31b-sdft-heretic-rp`) |
| `routerai` | `routerai` | `https://routerai.ru/api/v1` | false | `routerai_model_id` (обязательно, иначе `unconfiguredProvider` → отказ `config`) |
| `closerouter` | `closerouter` | `https://api.closerouter.dev/v1` | false | `closerouter_model_id` (обязательно) |

Протокол — OpenAI-совместимый `/chat/completions` (не streaming). `Route.ensure` приводит `models` к каноническому одному элементу (316-338).

---

## 8. МОСТ JS ↔ KOTLIN (`MainActivity.Bridge`, имя объекта `window.Ruri`)

| Метод | Строка | Назначение |
|---|---|---|
| `getDiagnostics()` | 333 | Снимок состояния без сети (Diagnostics.run) |
| `runDiagnostics()` | 336 | Живая проба `GET /models`, пишет в network_diagnostics.jsonl |
| `readDiagnosticsLog()` | 342 | Хвост лога (40 строк) |
| `listDocuments()` | 346 | Список файлов в `documents/` |
| `visionStatus()` | 350 | `{supported: true\|false\|"unknown", reason, line}` |
| `checkVisionSupport()` | 357 | Принудительная проба vision |
| `describeImage(name, base64)` | 373 | Описание прикреплённого изображения (Vision) |
| `saveDocument(name, base64)` | 401 | Сохранить документ в `documents/`, вернуть превью/число страниц |
| `deleteDocument(name)` | 430 | Удалить документ |
| `rebuildAutobiography()` | 440 | Принудительная пересборка L3 |
| `queueStatus()` | 457 | Статус очереди ответов |
| `roleplayMode()` | 461 | Флаг ролевого режима |
| `listAppearanceProposals()` | 468 | `{pending[], all[], fields[]}` |
| `approveAppearanceProposal(id)` | 479 | Одобрить предложение о внешности |
| `rejectAppearanceProposal(id, reason)` | 486 | Отклонить |
| `revertAppearanceChange(id)` | 493 | Откатить одобренное изменение |
| `setRoutewayKey(key)` | 507 | Сохранить ключ Routeway (независимо от активного провайдера) |
| `routewayKeyState()` | 516 | `{has_key, active}` |
| `listInsights()` | 526 | Её выводы (origin `reflection/self_reported/night_audit`) + непроверенные + записи дневника |
| `readEventsByIds(idsJson)` | 560 | События L0 по id (хвост 20000 строк / 16 МБ) |
| `challengeClaim(store, claimId, reason)` | 585 | Оспорить утверждение L1/L2 |
| `rejectClaim(store, claimId, reason)` | 593 | Отклонить (rejected) |
| `rawJournalIndex()` | 601 | Индекс L0 (счётчики по типам) |
| `copyText(text)` | 604 | В буфер обмена |
| `tokenLimit()` / `setTokenLimit(n)` / `maxTokenLimit()` | 618 / 621 / 629 | `reply_token_limit` |
| `setRoleplayMode(bool)` | 632 | Переключить режим |
| `modelVariant()` / `setModelVariant(v)` | 639 / 642 | Вариант провайдера |
| `paidModelId()` / `setPaidModelId(id)` | 652 / 716 | Модель paid |
| `routeraiModelId()` / `setRouteraiModelId(id)` / `setRouteraiKey(k)` / `routeraiKeyState()` | 656 / 659 / 670 / 679 | routerai |
| `closeRouterModelId()` / `setCloseRouterModelId(id)` / `setCloseRouterKey(k)` / `closeRouterKeyState()` | 687 / 690 / 700 / 709 | closerouter |
| `setSerperKey(key)` / `serperKeyState()` | 690 / 699 | Ключ веб-поиска Serper в отдельном зашифрованном слоте; `serperKeyState` отдаёт `{has_key}` |
| `retryPending()` | 727 | Кнопка «ПОВТОРИТЬ»: снять `manual_retry`, запустить ход |
| `completeChat(callbackId, commanderMessageId)` | 736 | Запустить ход чата; результат через `window.onNativeChatResult/Error` |
| `hasPostNotificationsPermission()` / `requestPostNotificationsPermission()` | 776 / 780 | Разрешение на уведомления |
| `read(path)` | 786 | Читать файл; `core/config.json` → публичный вид; `core/secrets.enc.json` → `""` |
| `readLastEvents(filter, limit)` | 793 | События L0 для UI (типы `message, tool_call, tool_result, wake, phone_notification, recall_deep_used, facts_extracted, nsfw_refusal, initiative_gate_evaluated, initiative_ignored, initiative_vetoed, error`) |
| `readLastLines(path, limit)` | 797 | Хвост файла (1..1000 строк) |
| `readMemoryLayer(layer)` | 801 | `L0` (последние 100), `L1`, `L2`, `L3`, `L4`, `EMO`, `SELF` |
| `readReceipts()` | 815 | receipts.json |
| `markReadByCommander(id)` | 818 | Квитанция прочтения |
| `deleteMessage(id)` / `isMessageDeleted(id)` | 824 / 833 | Tombstones |
| `quotaSummary()` | 836 | Строка «модель · статус очереди» |
| `readAutomaticBackupStatus()` / `createAutomaticBackupNow()` / `verifyAutomaticBackup(name)` / `restoreAutomaticBackup(name)` | 850 / 853 / 861 / 870 | ZIP-бэкапы |
| `write(path, content)` | 876 | Записать **только** `core/character.json`, `core/appearance.json`, `core/scene_rules.json`; снапшот перед записью; L0 `self_description_changed` |
| `markOnboardingDone()` | 914 | `L4.onboarding_done = true` |
| `readPublicRuntimeConfig()` / `saveRuntimeConfig(json)` | 922 / 928 | Конфиг без ключей / сохранение через SecretStore |
| `appendEvent(json)` | 934 | **Только** `type=message, who=commander` (id `[A-Za-z0-9_-]{1,200}`); ставит в очередь ответов, receipts, offline-флаг |
| `list(path)` / `exists(path)` | 955 / 958 | Список/наличие |
| `markCommanderSeen()` | 961 | Прочтен последний ответ Рури |
| `openNotificationAccessSettings()` | 975 | Экран доступа к уведомлениям |
| `hasUsageAccess()` / `openUsageAccessSettings()` | 983 / 1011 | Usage Access |
| `isIgnoringBatteryOptimizations()` / `requestIgnoreBatteryOptimizations()` | 987 / 993 | Battery optimization |
| `openUrl(url)` | 1019 | Открыть http(s) во внешнем приложении |
| `importArchive(json)` | 1029 | Импорт `{path: content}` из `core/`, `memory/`; обязателен `memory/L0_raw.jsonl`; снапшот до |
| `exportArchive(json)` | 1058 | Записать JSON в `backup/exports/` и отдать через FileProvider |

Kotlin → JS (`evaluateJavascript`): `window.startOnboarding()` (95), `window.openMessageById(id)` (168), `window.refreshOnboarding()` (200), `window.onNativeChatResult(callbackId|"auto", reply, null)` (274, 753), `window.onNativeChatError(id, payloadJson)` (285, 764), `window.onNativeQueueState(statusJson)` (326). В WebView разрешён только `file:///android_asset/index.html` (72-99).

---

## 9. ЧТО ЗАВИСИТ ОТ ANDROID (переписывать при переносе)

| Механизм | Где | Что делать |
|---|---|---|
| **WorkManager** (`androidx.work:work-runtime-ktx`) | LifeScheduler (`PeriodicWorkRequest`, `OneTimeWorkRequest`, `RuriLifeWorker`), AlarmScheduler (`AlarmFallbackWorker`) | Заменить на планировщик платформы (периодика 15 мин, отложенные one-time задачи, backoff 30 с) |
| **AlarmManager** (`setAlarmClock`, `setExactAndAllowWhileIdle`, `canScheduleExactAlarms`) | AlarmScheduler.kt:191-240 | Точный будильник платформы; сохранить fallback «неточность» и журналирование `exact/via` |
| **BroadcastReceiver**: `BOOT_COMPLETED`, `SCREEN_ON/OFF`, `USER_PRESENT`, `POWER_*`, `TIME_*`, `BATTERY_*`, `STORAGE_*` | BootReceiver, AlarmReceiver, DeviceEventMonitor | События загрузки/экрана/заряда/времени |
| **WebView + `@JavascriptInterface`** | MainActivity | Весь UI — `assets/index.html`; нужен эквивалент моста с теми же 61 уникальным методом и 6 обратными вызовами |
| **NotificationListenerService** | NotificationMonitor | Источник `phone_notification` (title/text/package) |
| **Foreground Service** (`foregroundServiceType=specialUse`, канал `ruri_life`) | RuriService, MainActivity.startRuriService | Фоновое присутствие |
| **Notifications** (каналы `ruri_thoughts`, `ruri_alarms`; `POST_NOTIFICATIONS`) | Notifier, MainActivity | Уведомления мысль/будильник |
| **Android Keystore + AES-GCM + `android.util.Base64`** | SecretStore | Зашифрованное хранилище ключей (схема файла `core/secrets.enc.json` может остаться) |
| **PowerManager** (`isIgnoringBatteryOptimizations`, `isDeviceIdleMode`, `isInteractive`), `BatteryManager`, `StatFs` | MainActivity, BackupPolicy, DeviceSensors, LifeStateEngine, BatteryLevel | Заряд, сон, экран, свободное место |
| **ConnectivityManager** (`NET_CAPABILITY_INTERNET`, `TRANSPORT_VPN/WIFI/CELLULAR`) | NetState, DeviceSensors, LifeScheduler | `online`, `vpn`, транспорт; колбэк «сеть появилась» |
| **UsageStatsManager / AppOpsManager** | UsageAccessSensor | `foreground_app_package` в L4.device |
| **`AlarmClock.ACTION_SET_ALARM`** | SystemClock | Регистрация в системных «Часах» |
| **FileProvider / Intent / Clipboard / Toast** | MainActivity | Экспорт архива, открытие ссылок, буфер |
| `android.util.Log` | ~20 файлов | Логгер (в JVM-тестах `returnDefaultValues = true`) |
| `Context.filesDir` как `root` | все | Корень данных |
| Разрешения в манифесте | AndroidManifest.xml:25-39 | `INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE(_SPECIAL_USE), RECEIVE_BOOT_COMPLETED, PACKAGE_USAGE_STATS, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, POST_NOTIFICATIONS, WAKE_LOCK, SCHEDULE_EXACT_ALARM, USE_EXACT_ALARM` |

Не зависят от Android (переносятся как есть): FileManager, ChatEngine (кроме `DeviceSensors.timeContext` — чистая), EmotionEngine, Thinker.buildPrompt (кроме `BatteryLevel`/`timeContext` — параметры), FactExtractor, MemoryConsolidator, ReflectionPass, NightAudit, Provenance, MemoryPolicy, MemoryWeight, MemoryRetriever, RawLog, Diary, DiaryCadence, Alarms, AppearanceChange, SceneRules, ChatStyle, Capabilities, OutcomeDigest, RetryPolicy, RouteSelector, Route, MemoryRoute, RouteMeta, CommanderReplyQueue, EventQueue, Tombstone, Receipts, OfflineQueue, SecretRedactor, StyleGuard, DocReader, UrlReader, WebSearch (`HttpURLConnection`), Transport (`HttpURLConnection`), Vision (`Base64`), LocalBackupManager, BackupPolicy (`charging/idle`), Tasks (чистая файловая работа). `OwnCode` требует `Context.assets` только в `sync`. 

---

## 10. НЕОЧЕВИДНЫЕ ПРАВИЛА (инварианты)

1. **L0 append-only.** Только `appendEvent`; `write` на L0 запрещён (`FileManager.kt:466-471`); замена — лишь `replaceL0FromArchive` с проверкой дублей id. Удаление сообщения = `tombstones.json` + L0 `message_deleted`, сама строка в L0 остаётся. Тесты: `EventQueueTest.l0AppendsEventsAndRejectsOrdinaryOverwrite`, `BMessageLifecycleTest.deletedMessagesAndDiaryEntriesAreNotRecalled`.
2. **Отклонённые факты не воскресают.** `rememberFact` → `…уже был отвергнут Командиром; повторно не добавляю` (ChatEngine.kt:1567-1569); `FactExtractor` пропускает `rejected`/`challenged` при дубле (252-253) и не обновляет `last_confirmed_at`; `ReflectionPass.store` → `false` (142); в промпт чата (`buildMessages`, фильтр `status == "rejected"`) и в промпт автономной мысли (`Thinker.buildPrompt`, тот же фильтр) rejected не попадают; оспоренные (`challenged`) остаются видимыми в `pendingInsightsSection`; `MemoryRetriever` (151) и `pinnedFacts` (66) rejected не отдают; вес rejected = 0 (MemoryWeight.kt:25).
3. **Provenance.** Каждая запись L1/L2 имеет `source_event_ids`, проверенные через `RawLog.existingIds` по L0 (`Provenance.verifiedSources`); без источников → `status: assumption`, `confirmations: 0`. `challenge` ничего не удаляет (status `challenged`), `reject` сохраняет источники как след ошибки (Provenance.kt:53-108). Факт из чата с выдуманными `source_ids` станет предположением. Тест: `FactExtractorTest.acceptsOnlyHighConfidenceFactsWithCommanderEvidence`.
4. **Факт extractor'а**: `confidence ≥ 0.82`; доказательства — только id сообщений Командира (`who=commander`) **и** существующие в L0; `explicit` → ≥1, иначе ≥2 (FactExtractor.kt:210-222); чувства Рури (`looksLikeOwnState` с kind `commander`) отбрасываются (236-237); текст с `[REDACTED_SECRET]` не сохраняется; `category: commander_task` = поручение Командира.
5. **Дедуп по overlap.** `MemoryPolicy.findDuplicateText`: точная нормализованная строка, затем `overlapRatio ≥ 0.8` (доля общих токенов от **меньшего** множества; стоп-слова и токены <3 отбрасываются). При дубле текст **сливается** (`mergeTexts`: более информативный вариант выигрывает, уникальные части дописываются через запятую, ≤300), `confidence`/`importance` — только вверх, `source_event_ids` объединяются. `rememberFact` дедупит только по нормализованной строке и увеличивает `confirmations`.
6. **Pinned facts.** `importance ≥ 4` и не rejected → кандидат в блок «ВАЖНОЕ, ЧТО ТЫ ПОМНИШЬ ВСЕГДА»; максимум 5, сортировка importance → confidence → `last_confirmed_at` (MemoryPolicy.kt:190-206). Блок идёт сразу после L1 в промпте (ChatEngine.kt:609).
7. **Thinker не пишет факты.** Любой `remember_fact` из автономного пути → L0 `fact_write_refused` и игнорируется (Thinker.kt:276-278). Факты пишут только FactExtractor, `remember_fact` из чата, ReflectionPass (и NightAudit через него).
8. **Задачи Командира не в автобиографии.** `MemoryConsolidator.isCommanderSchedule` исключает `commander_task` и факты `goal/habit/personal_context` с лексикой будильников/напоминаний (282-289); промпт L3 запрещает их явно (316-318); NightAudit — то же (164-166). L3 перезаписывается, а не дописывается; вход — до 80 фактов по весу + self_model + характер + **последние 20 мыслей** (L3 с моделью читает дневник; офлайн-сводка — только факты, 458-497); прежние версии (≤10) сохраняются. Тесты: `MemoryConsolidatorTest.*`, `forcedRebuildWritesAFactualSummaryWithoutDiaryText`.
9. **L4 — не источник задач для self_model.** `updateSelfModel` сознательно не копирует `active_goals`, `active_tasks`, `current_focus` (LifeStateEngine.kt:196-203). Тест: `LifeStateRecoveryTest.selfModelStoresLatestStateWithoutLosingIdentityOrCapabilities`.
10. **Дневник — только мысли.** `Diary.append` с `kind != thought` открасается, кроме `said` при `diary_mirror_said` (Diary.kt:37-38); `DiaryThoughtOnlyTest.spokenRepliesNeverEnterTheDiary`. Дедуп: норм. равенство, префикс 80 симв., Jaccard > 0.6 среди последних 3 (12-25). Непарсимый L2 не заменяется — бэкап + пропуск (51-62). Явная запись из чата/ночного аудита обходит темп (`bypassCadence=true`), рутинная — нет (`DiaryCadenceTest.anExplicitDiaryWriteIsNeverSwallowedByTheCadence`, `routineThoughtsAreStillPaced`).
11. **Эмоция применяется один раз на сообщение.** Маркеры `last_emotion_msg_id` / `last_reply_emotion_msg_id` в L4 + `processed_message_deltas` в emotions.json; `onCommanderMessage`/`onCommanderReply` без `@Synchronized` (дедлок с блокировкой L4, EmotionEngine.kt:237-246); `FileManager.write` L4 сохраняет маркеры (485-496). Тесты: `EmotionDeltaCrashSafetyTest`, `EmotionOncePerMessageTest`, `genericL4WritesPreserveBothEmotionDeduplicationMarkers`.
12. **Инициатива не срабатывает сразу после разговора** — минимум 15 мин тишины даже при давлении 100 (`RecentConversationBlocksInitiativeTest`); `waiting_for_reply` блокирует; игнор через 4 ч.
13. **Очередь ответов — долговечная.** Провайдерская ошибка никогда не подтверждает сообщение; только сохранённый ответ с `reply_to` (`findSavedReply`) → `markAnswered`. Новое сообщение не обгоняет старое (`queued`). Терминальные отказы (`no_key, auth, bad_request, config, refusal`) → `manual_retry=true`, ждут кнопки; остальное — авто (10 с первые 30 попыток, затем 60 с; `quota/no_credits` 900 с, `forbidden/region` 300 с; до 2000 попыток). «Предполётный» отказ `queued` не перезаписывает `last_error_kind` (ChatEngine.kt:118-129). Тесты: `CommanderReplyQueueTest.*`.
14. **Присутствие Командира фиксируется до ответа.** `updateLastSeenCommander` вызывается сразу при известном id (ChatEngine.kt:102-105), иначе жизнь «думала бы», что он молчит (`CommanderPresenceRegressionTest`). `lastSeen` берётся как max(L4, L0) (`Thinker.kt:98-101`).
15. **`turn_in_flight` устаревает** через 10 мин — убитый процесс не глушит автономию навсегда (ChatEngine.kt:864-881).
16. **Битые файлы не перезаписываются.** L4 (`updateL4State` — исключение; `Thinker.readStateStrict` — бэкап; `LifeStateEngine.recoverStateFromHistory` — бэкап + восстановление из L0 с `last_processed_event_offset = 0`), L1 (`ReflectionPass.readFactsStrict`), L2 (`Diary`), L3/L1 (`MemoryConsolidator.readJsonStrict`), pending-файлы (`FactExtractor`, `EventQueue`, `CommanderReplyQueue`). Тест: `L4AtomicUpdateTest.malformedL4IsPreservedWhenAnAtomicUpdateIsAttempted`, `LifeStateRecoveryTest.damagedL4IsBackedUpAndRebuiltFromL0WithoutSkippingHistory`.
17. **Журнал читается по байтовому курсору**, не по id: `LifeStateEngine` (`last_processed_event_offset`), `FactExtractor` (`scan_offset`), `ReflectionPass` (`cursor`), `readL0Batch`. Outbox `pending_life_batch` в L4 — write-ahead, повтор идемпотентен (`batch_id`). Незавершённая строка не потребляется (`incompleteFinalL0LineIsNotConsumedUntilItIsTerminated`).
18. **Извлечение фактов — crash-safe порядок**: сначала L1 + `last_extraction_batch_id`, затем L4-чекпоинт, затем сброс pending (FactExtractor.kt:170-175, 304-336). Кулдаун 30 мин действует **только** после неудачи (`last_extraction_failed`). Кворума нет: одного сообщения Командира достаточно (68-71).
19. **Вытеснение по весу, не по возрасту**: `weight = 0.5^(дней/45) · (1 + ln(1+confirmations)) · sourceFactor · statusFactor` (MemoryWeight.kt:46-60); каждый eviction — L0 `eviction_evt`; входящая запись никогда не вытесняется сама (83-109). Лимиты 500 (L1) и 500 (L2).
20. **Секреты маскируются до любого хранения**: `appendEvent`, записи L1/L2/L3, результаты инструментов, промпты Thinker/Consolidator (`SecretRedactor`: помеченные пароли/коды/токены/номера карт по Luhn). `remember_fact` с плейсхолдером отклоняется.
21. **Ограниченные бюджеты автономии**: ReflectionPass — 60 событий, 256 КБ, 8 записей за проход, интервал 6 ч (`last_reflection_at` в L4); NightAudit — только в час `04`, один раз в сутки, ≤6 фактов, требует бюджет автономии; Thinker — ≤8 follow-up. Курсор Reflection двигается только мимо реально прочитанного (ReflectionPass.kt:99-103).
22. **Показ инструментов условный**: `read_url`/`read_document`/`look_at_image`/`set_alarm`/`web_search` объявляются только при совпадении слов в сообщении Командира (`web_search` — ещё и при заданном ключе); `taskHint` и `ownCodeHint` присутствуют всегда. Подсказка не меняет доступность: если инструмент разрешён, он исполняется и без подсказки (`recall` — всегда; тест `WebSearchTest.recallHintDoesNotChangeAvailabilityWhenToolIsAllowed`, PR #101). `«без JSON»` имеет исключение для действий выше и `EMOTION_DELTA` (ChatEngine.kt:620-634). `parseAction` отвергает лишние ключи; `stripActions` принимает JSON и внутри прозы (и в fence), `parseAction` — только голый объект.
23. **Проверка «выдуманных способностей» сверяется с журналом** (`OutcomeDigest.verifyClaims`, вызывается после каждого ответа чата и мысли). Утверждение «поискал/нашёл в интернете», «прочитал документ/страницу», «на фото…» считается расхождением **только если в текущем ходе не было успешного `tool_result`** для `web_search` (поиск), `read_document` или `read_url` (чтение), `look_at_image` (изображение). Ход — отрезок журнала от последнего сообщения Командира или более позднего `wake` до последнего ответа Рури; пока ответа нет, ход открыт до конца журнала (`currentTurnEvents`). При расхождении — L4 `pending_correction` (показывается один раз в следующем промпте) + L0 `claim_mismatch`. Тесты: `OutcomeDigestClaimsTest`. Тексты `Capabilities`/`architectureDetail` объявляют поиск, документы и изображения живыми инструментами; `retiredOrganMarkers` = `shelf`, `полк`, `vision` (Capabilities.kt:118-120), схема 6.
24. **Внешность меняет только Командир**: `propose_appearance` → предложение (`pending`, ≤5), `approve` пишет `core/appearance.json` + `history`; отклонённое повторно не предлагается (AppearanceChange.kt:96-106). Модель не имеет инструмента записи в appearance.
25. **Будильники**: пропущенный момент не «звенит» задним числом (`MISSED_GRACE_MS = 60 000`; `boot_alarm_skipped`); сработавший пишет и `alarm_fired`, и `message` от Рури («Сработал будильник: …») — иначе он невидим для recall (Alarms.kt:216-235); `daily` остаётся активным, `once` → `done`; отмена по id / уникальной подписи / времени. Открывать «Часы» можно только по явной просьбе в этом ходе (SystemClock, `visibleAllowed`).
26. **Темп дневника — не планировщик**: его решает `DiaryCadence` (усталость ≥95 → пауза; 60→120→240 мин), рутинный пробег без права записи не стоит запроса к модели (`DiaryCadenceTest.aRoutineWakeThatCannotWriteIsNotPaidFor`).
27. **Командир не ждёт из-за обслуживания**: extraction/consolidation/reflection/audit запускаются только если нет pending-ответов (LifeScheduler.kt:175-189); автономия не тратит его дневной лимит (`autonomy_day_count` отдельно от `day_count`).
28. **Задачи и цели ведёт `Tasks.kt`.** `memory/goals.json` (схема 2) — единственный источник обоих списков; инструменты `set_task`, `complete_task`, `set_goal`, `complete_goal` добавляют и закрывают записи, каждое изменение уходит в L0 соответствующим событием. Промпт чата и промпт автономной мысли показывают строки из этого файла через `Tasks.promptLines` / `Tasks.goalLines`; в L4 второй копии нет (в seed L4 остались пустые ключи `active_goals`/`active_tasks`, которые никто не читает и не обновляет). Повреждённый файл копируется в `backup/goals_corrupt_<ts>.json` и не перезаписывается. Тесты: `TasksTest`, `GoalsTest`, `TaskToolsTest`.
29. **Комментарии в коде местами устарели**: «No tool protocol is advertised» (ChatEngine.kt:487-493) при наличии `memorySelfServiceSection`; «30-minute cadence» (LifeScheduler.kt:21) при 15 мин; `initiative_threshold` в `promptSection` печатается с fallback 40 при фактическом 30 (EmotionEngine.kt:450 vs 341).
30. **`initiativeRoll` детерминирован** (hash now ^ pressure ^ lastSeen ^ lastInitiative) — одинаковое «случайное» значение при повторной оценке с теми же входами; логируется в L0 (`AuditableInitiativeRollTest`).

---

## Прочитанные файлы

**main (все 65):** `AlarmReceiver.kt`, `AlarmScheduler.kt`, `Alarms.kt`, `AppearanceChange.kt`, `AppearanceSeed.kt`, `BackupPolicy.kt`, `BatteryLevel.kt`, `Capabilities.kt`, `ChatEngine.kt`, `ChatStyle.kt`, `CommanderReplyQueue.kt`, `DeviceEventMonitor.kt`, `DeviceSensors.kt`, `Diagnostics.kt`, `Diary.kt`, `DiaryCadence.kt`, `DocReader.kt`, `EmotionEngine.kt`, `EventQueue.kt`, `FactExtractor.kt`, `FileManager.kt`, `LifeScheduler.kt`, `LifeStateEngine.kt`, `LocalBackupManager.kt`, `MainActivity.kt`, `MemoryConsolidator.kt`, `MemoryPolicy.kt`, `MemoryRetriever.kt`, `MemoryRoute.kt`, `MemoryWeight.kt`, `NetState.kt`, `NetworkDiagnostics.kt`, `NightAudit.kt`, `NotificationMonitor.kt`, `NotificationTextExtractor.kt`, `Notifier.kt`, `OfflineQueue.kt`, `OutcomeDigest.kt`, `OwnCode.kt`, `Provenance.kt`, `RawLog.kt`, `Receipts.kt`, `ReflectionPass.kt`, `ReflectionRunner.kt`, `RetryPolicy.kt`, `Route.kt`, `RouteMeta.kt`, `RouteRecovery.kt`, `RouteSelector.kt`, `RuriService.kt`, `SceneRules.kt`, `SecretRedactor.kt`, `SecretStore.kt`, `StyleGuard.kt`, `SystemClock.kt`, `Tasks.kt`, `Thinker.kt`, `Tombstone.kt`, `ToolLoop.kt`, `Transport.kt`, `UrlReader.kt`, `UsageAccessSensor.kt`, `Vision.kt`, `WebSearch.kt`, `BootReceiver.kt`.

**test (33 файла):** `AlarmsTest.kt`, `BackupPolicyTest.kt`, `BMessageLifecycleTest.kt`, `CommanderPresenceRegressionTest.kt`, `CommanderReplyQueueTest.kt`, `DiaryCadenceTest.kt`, `DiaryThoughtOnlyTest.kt`, `DocumentResultLimitTest.kt`, `EmotionEngineTest.kt`, `EmotionNeedsInitiativeTest.kt`, `EventQueueTest.kt`, `FactExtractorTest.kt`, `GoalsTest.kt`, `LifeStateRecoveryTest.kt`, `LocalBackupManagerTest.kt`, `MemoryConsolidatorTest.kt`, `MemoryRetrieverTest.kt`, `NotificationDeduperTest.kt`, `NotificationTextExtractorTest.kt`, `OfflineQueueTest.kt`, `OutcomeDigestClaimsTest.kt`, `OwnCodeAssetsTest.kt`, `OwnCodeTest.kt`, `RouteMetaTest.kt`, `RuriDownGradeTest.kt`, `SecretRedactorTest.kt`, `SecretStorePublicConfigTest.kt`, `StrictRefusalRegexTest.kt`, `TasksTest.kt`, `TaskToolsTest.kt`, `ThinkerTest.kt`, `WebSearchTest.kt`, `WriteDiaryNeverLostTest.kt`.

**прочее:** `app/build.gradle`, `app/src/main/AndroidManifest.xml`; список ресурсов (`assets/index.html`, `assets/own_code/*`, `res/xml/*`).
