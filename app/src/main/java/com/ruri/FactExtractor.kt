package com.ruri

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Incremental fact extraction. A durable message window and L0 byte cursor are
 * checkpointed locally, so process death or a temporarily unavailable model
 * does not force a full-history scan or discard accumulated context.
 */
object FactExtractor {
    private const val STATE_PATH = "memory/L4_state.json"
    private const val FACTS_PATH = "memory/L1_facts.json"
    private const val PENDING_PATH = "memory/fact_extraction_pending.json"
    private const val MAX_WINDOW_MESSAGES = 32
    private const val RETRY_COOLDOWN_MS = 30L * 60L * 1000L
    private val processLock = Any()

    internal data class ApplyResult(val added: Int, val updated: Int)

    fun extractIfDue(context: Context): Int = synchronized(processLock) {
        extractLocked(context)
    }

    private fun extractLocked(context: Context): Int {
        val root = context.filesDir
        val state = readStateStrict(root)
        val now = System.currentTimeMillis()
        // The cooldown exists to avoid hammering a failing provider, not to ration normal work.
        // It only applies while a previous attempt actually failed; a healthy run may proceed.
        val lastAttemptFailed = state.optBoolean("last_extraction_failed", false)
        if (lastAttemptFailed &&
            now - state.optLong("last_fact_extraction_attempt_at", 0L) < RETRY_COOLDOWN_MS
        ) return 0

        val pending = readOrInitializePending(root, state)
        val scanOffset = pending.optLong("scan_offset", 0L).coerceAtLeast(0L)
        // Page the journal instead of swallowing a whole L0 batch. Only the messages that fit in
        // the durable window are consumed, and the cursor advances only past them. A batch larger
        // than MAX_WINDOW_MESSAGES used to be trimmed to its last 32 messages while the offset
        // still jumped to the batch end, so every earlier message was never extracted at all.
        val window = scanMessageWindow(root, pending, scanOffset)
        val transcript = window.transcript
        val commanderMessages = window.commanderMessages

        pending.put("initialized", true)
        pending.put("scan_offset", window.nextScanOffset)
        pending.put("transcript_messages", transcript)
        pending.put("commander_messages", commanderMessages)
        pending.put("last_scan_at", now)
        pending.put("l0_backlog", window.hasMore)
        FileManager.write(root, PENDING_PATH, pending.toString(2))

        val commanderIds = (0 until commanderMessages.length()).mapNotNull { index ->
            commanderMessages.optJSONObject(index)?.optString("id")?.takeIf { it.isNotBlank() }
        }.toSet()
        // No quorum. Waiting for three Commander messages meant a single remark — often the only
        // one in a day — produced no fact at all. The Commander accepts the token cost; what he
        // cannot accept is a companion who forgets what he just said.
        if (commanderIds.isEmpty()) return 0

        val latestCommander = commanderMessages.optJSONObject(commanderMessages.length() - 1)
            ?: return 0
        val batchId = "facts:${pending.optLong("start_offset", 0L)}:${window.nextScanOffset}:${latestCommander.optString("id")}"

        val factsRaw = FileManager.read(root, FACTS_PATH)
        val factsFile = try {
            if (factsRaw.isBlank()) throw IllegalStateException("L1 file is empty")
            JSONObject(factsRaw)
        } catch (e: Exception) {
            preserveCorrupt(root, FACTS_PATH, factsRaw)
            recordAttempt(root, state, now)
            Log.w("Ruri", "Automatic fact extraction stopped: L1 is malformed and was preserved", e)
            return 0
        }
        val facts = factsFile.optJSONArray("facts") ?: run {
            preserveCorrupt(root, FACTS_PATH, factsRaw)
            recordAttempt(root, state, now)
            Log.w("Ruri", "Automatic fact extraction stopped: L1 has no facts array; original was preserved")
            return 0
        }

        // L1 may have committed just before process death. Finish the matching cursor checkpoint.
        if (factsFile.optString("last_extraction_batch_id") == batchId) {
            finishSuccessfulBatch(root, state, pending, latestCommander, window.nextScanOffset, batchId, "", now)
            return 0
        }

        val transcriptWindow = JSONArray()
        for (index in 0 until transcript.length()) {
            val event = transcript.optJSONObject(index) ?: continue
            transcriptWindow.put(
                JSONObject()
                    .put("event_id", event.optString("id"))
                    .put("speaker", event.optString("who"))
                    .put("text", SecretRedactor.redactText(event.optString("text")).take(1400))
            )
        }

        val config = try {
            JSONObject(SecretStore.readRuntimeConfig(root))
        } catch (e: Exception) {
            Log.w("Ruri", "Fact extraction skipped: model config unavailable", e)
            recordAttempt(root, state, now)
            return 0
        }
        val models = config.optJSONArray("models") ?: JSONArray()
        // The extraction route is configurable (core/config.json -> extraction_route) and defaults
        // to models[0], so behaviour is unchanged unless a cheap route is set for it. Fact extraction
        // is a small JSON job; paying the chat model's rate for it was part of why a turn cost so
        // many tokens, and a role-play-tuned model follows a strict schema worse than instruct does.
        val chosen = MemoryRoute.pick(config)
        val order: List<Int> =
            if (chosen == null) emptyList()
            else (0 until models.length())
                .filter { models.optJSONObject(it) === chosen }
                .ifEmpty { listOf(0) }
        // The model sees what is already known, so the cheapest dedupe is the one it does itself.
        val knownFacts = runCatching {
            val stored = JSONObject(FileManager.read(root, "memory/L1_facts.json")).optJSONArray("facts")
                ?: JSONArray()
            (0 until stored.length())
                .mapNotNull { stored.optJSONObject(it) }
                .takeLast(40)
                .joinToString("\n") { "- " + it.optString("text").take(140) }
        }.getOrDefault("")
        val prompt = buildPrompt(transcriptWindow, knownFacts.ifBlank { "— пока пусто" })
        var parsed: JSONObject? = null
        var usedModel = ""
        for (index in order) {
            val model = models.optJSONObject(index) ?: continue
            // Fact extraction requires personal transcript context; never send it to minimal-context routes.
            val key = model.optString("api_key")
            if (key.isBlank()) continue
            val routeId = model.optString("id").ifBlank { model.optString("name", "route_$index") }
            runCatching { RouteMeta.recordAttempt(root, routeId) }
            val response = request(model, prompt, root, routeId)
            if (response.isNullOrBlank()) continue
            parsed = parseJson(response)
            if (parsed != null) {
                runCatching { RouteMeta.recordSuccess(root, routeId, Task.REASON) }
                usedModel = model.optString("name", model.optString("id", "model"))
                break
            } else {
                runCatching { RouteMeta.recordFailure(root, routeId, "other", Task.REASON) }
            }
        }

        if (parsed == null) {
            recordAttempt(root, state, now, failed = true)
            return 0
        }

        val candidates = parsed.optJSONArray("facts") ?: JSONArray()
        val applied = applyCandidates(facts, candidates, commanderIds, usedModel, now, root)
        val added = applied.added
        val updated = applied.updated

        factsFile.put("facts", facts)
        factsFile.put("last_extraction_batch_id", batchId)
        factsFile.put("updated_at", now)
        FileManager.write(root, FACTS_PATH, factsFile.toString(2))

        finishSuccessfulBatch(root, state, pending, latestCommander, window.nextScanOffset, batchId, usedModel, now)
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", "facts_extracted")
                .put("source", "memory")
                .put("batch_id", batchId)
                .put("added", added)
                .put("updated", updated)
                .put("commander_messages", commanderMessages.length())
                .put("model", usedModel)
                .put("privacy", "local")
        )
        return added + updated
    }

    /**
     * Applies model proposals only when they cite real Commander event IDs.
     * This is deterministic and deliberately separate from networking for unit tests.
     */
    internal fun applyCandidates(
        facts: JSONArray,
        candidates: JSONArray,
        commanderIds: Set<String>,
        sourceModel: String,
        now: Long,
        root: java.io.File? = null
    ): ApplyResult {
        var added = 0
        var updated = 0
        for (index in 0 until candidates.length()) {
            val candidate = candidates.optJSONObject(index) ?: continue
            val text = SecretRedactor.redactText(candidate.optString("text").trim()).take(300)
            if (text.length < 5 || text.contains(SecretRedactor.PLACEHOLDER)) continue

            val confidence = candidate.optDouble("confidence", 0.0)
            if (!confidence.isFinite() || confidence < 0.82 || confidence > 1.0) continue

            val evidence = candidate.optJSONArray("evidence_event_ids") ?: JSONArray()
            val validEvidence = JSONArray()
            val seenEvidence = HashSet<String>()
            for (evidenceIndex in 0 until evidence.length()) {
                val id = evidence.optString(evidenceIndex)
                if (id in commanderIds && seenEvidence.add(id)) validEvidence.put(id)
            }
            val explicit = candidate.optBoolean("explicit", false)
            if (validEvidence.length() == 0) continue
            if (!explicit && validEvidence.length() < 2) continue

            // Verify against the journal itself. This path used to trust ids taken from the
            // retained in-memory window, so after an L0 restore a fact could cite events that no
            // longer exist — provenance that proves nothing, in the one writer that skipped it.
            val cited = ArrayList<String>()
            for (evidenceIndex in 0 until validEvidence.length()) {
                cited.add(validEvidence.optString(evidenceIndex))
            }
            val verified = if (root != null) Provenance.verifiedSources(root, cited) else cited
            if (verified.isEmpty()) continue

            // Her own feelings belong in the diary. Filing them as facts about the Commander is how
            // the fact store kept filling with things that were never facts.
            val kind = MemoryPolicy.kindOf(candidate)
            if (kind == MemoryPolicy.KIND_COMMANDER && MemoryPolicy.looksLikeOwnState(text)) continue
            val importance = candidate.optInt("importance", 0).coerceIn(
                MemoryPolicy.MIN_IMPORTANCE, MemoryPolicy.MAX_IMPORTANCE
            )

            // Exact text first, then token overlap: the same claim written differently is the same
            // claim, and two copies of it made the store look richer than it was.
            var existing: JSONObject? = null
            val duplicateIndex = MemoryPolicy.findDuplicateText(facts, text)
            if (duplicateIndex >= 0) existing = facts.optJSONObject(duplicateIndex)

            if (existing != null) {
                // Re-deriving a claim the Commander rejected must not make it fresher: weight
                // rises with `last_confirmed_at`, so refreshing it would let dead claims evict
                // live memory.
                val existingStatus = existing.optString("status", "asserted")
                if (existingStatus == "rejected" || existingStatus == "challenged") continue
                existing.put("confidence", maxOf(existing.optDouble("confidence", 0.0), confidence))
                existing.put("updated_at", now)
                existing.put("last_confirmed_at", now)
                existing.put("explicit", existing.optBoolean("explicit", false) || explicit)
                existing.put("source_event_ids", mergeIds(existing.optJSONArray("source_event_ids"), JSONArray(verified)))
                if (existing.optString("source_model").isBlank()) existing.put("source_model", sourceModel)
                // The text is merged, not replaced: two tellings of one fact usually each carry a
                // detail the other lacks, and choosing between them silently deletes information.
                existing.put("text", MemoryPolicy.mergeTexts(existing.optString("text"), text))
                // A stronger reading of the same fact keeps its new weight; a weaker one never
                // demotes what is already known.
                existing.put("importance", maxOf(MemoryPolicy.importanceOf(existing), importance))
                if (existing.optString("kind").isBlank()) existing.put("kind", kind)
                updated++
            } else {
                // A full store no longer silently drops the new claim: the weakest entry goes.
                // The root is needed so the eviction can be journaled.
                if (facts.length() >= ReflectionPass.FACT_CAP && root != null) {
                    MemoryWeight.makeRoom(
                        root, "L1", facts, ReflectionPass.FACT_CAP,
                        "pending-" + UUID.randomUUID().toString()
                    )
                }
                facts.put(
                    JSONObject()
                        .put("id", "fact-" + UUID.randomUUID().toString())
                        .put("text", text)
                        .put("category", candidate.optString("category", "general").take(40))
                        .put("importance", importance)
                        .put("kind", kind)
                        .put("confidence", confidence)
                        .put("explicit", explicit)
                        .put("source_event_ids", JSONArray(verified))
                        .put("origin", "automatic_extraction")
                        // Every other writer records provenance status; without it these facts were
                        // indistinguishable from confirmed ones to any consumer filtering on it.
                        .put("status", Provenance.statusFor(verified))
                        .put("confirmations", if (verified.isEmpty()) 0 else 1)
                        .put("sensitivity", candidate.optString("sensitivity", "personal_context").take(40))
                        .put("created_at", now)
                        .put("updated_at", now)
                        .put("last_confirmed_at", now)
                        .put("source_model", sourceModel)
                )
                added++
            }
        }
        return ApplyResult(added, updated)
    }

    private fun finishSuccessfulBatch(
        root: File,
        state: JSONObject,
        pending: JSONObject,
        latestCommander: JSONObject,
        scanOffset: Long,
        batchId: String,
        model: String,
        now: Long
    ) {
        FileManager.updateL4State(root) { latest ->
            latest.put("last_fact_extraction_attempt_at", now)
                // Clear the failure flag: the cooldown is meant for a broken provider, and
                // without this one transient error throttled extraction for good.
                .put("last_extraction_failed", false)
                .put("last_fact_extraction_ts", latestCommander.optLong("timestamp", latestCommander.optLong("ts", now)))
                .put("last_fact_extraction_event_id", latestCommander.optString("id"))
                .put("last_fact_extraction_offset", scanOffset)
                .put("last_fact_extraction_batch_id", batchId)
                .put("last_fact_extraction_model", model)
        }

        // The pending transcript is reset only after L1 and L4 checkpoints are committed.
        val reset = JSONObject()
            .put("schema_version", 1)
            .put("initialized", true)
            .put("start_offset", scanOffset)
            .put("scan_offset", scanOffset)
            .put("transcript_messages", JSONArray())
            .put("commander_messages", JSONArray())
            .put("last_completed_at", now)
        FileManager.write(root, PENDING_PATH, reset.toString(2))
    }

    /**
     * Records an attempt and whether it failed.
     *
     * The cooldown is meant for a broken provider, not for normal traffic, so the failure flag is
     * what makes the cooldown conditional. A successful run clears it and the next Commander
     * message is processed immediately.
     */
    private fun recordAttempt(root: File, state: JSONObject, now: Long, failed: Boolean = false) {
        FileManager.updateL4State(root) { latest ->
            latest.put("last_fact_extraction_attempt_at", now)
            latest.put("last_extraction_failed", failed)
        }
    }

    private fun readOrInitializePending(root: File, state: JSONObject): JSONObject {
        val raw = FileManager.read(root, PENDING_PATH)
        var pending = if (raw.isBlank()) JSONObject() else try {
            JSONObject(raw)
        } catch (e: Exception) {
            preserveCorrupt(root, PENDING_PATH, raw)
            JSONObject()
        }

        val initialized = pending.optBoolean("initialized", false)
        val structureValid = !initialized ||
            (pending.optJSONArray("transcript_messages") != null &&
                pending.optJSONArray("commander_messages") != null &&
                pending.optLong("scan_offset", -1L) >= 0L &&
                pending.optLong("start_offset", -1L) >= 0L)
        val l0Length = File(root, "memory/L0_raw.jsonl").length()
        val cursorValid = !initialized || pending.optLong("scan_offset", 0L) <= l0Length
        if (!structureValid || !cursorValid) {
            if (raw.isNotBlank()) preserveCorrupt(root, PENDING_PATH, raw)
            pending = JSONObject()
        }

        if (!pending.optBoolean("initialized", false)) {
            val savedOffset = state.optLong("last_fact_extraction_offset", -1L)
            val oldId = state.optString("last_fact_extraction_event_id")
            val migratedOffset = if (savedOffset >= 0L && savedOffset <= l0Length) savedOffset
                else if (oldId.isNotBlank()) FileManager.findL0EventEndOffset(root, oldId) ?: 0L
                else 0L
            val offset = migratedOffset.coerceIn(0L, l0Length)
            pending.put("schema_version", 1)
            pending.put("initialized", true)
            pending.put("start_offset", offset)
            pending.put("scan_offset", offset)
            pending.put("transcript_messages", JSONArray())
            pending.put("commander_messages", JSONArray())
            FileManager.write(root, PENDING_PATH, pending.toString(2))
        }
        return pending
    }

    private fun buildPrompt(transcript: JSONArray, knownFacts: String = ""): String = """
        Ты извлекаешь факты из переписки для Рури — искусственной личности, которая живёт на телефоне Командира.
        Это разбор памяти, а не разговор: ценность результата в том, что действительно пригодится в будущем.

        ЧТО ХРАНИТЬ (только это):
        - устойчивые предпочтения: что Командир любит и не любит, как хочет, чтобы с ним говорили;
        - имена: его, его близких, домашних животных, проектов, мест;
        - даты и сроки: дни рождения, дедлайны, «с такого-то числа», годовщины;
        - обещания и договорённости: кто что кому сказал и когда сделает;
        - решения: что решили и как;
        - отношение к Командиру: как связаны, что изменилось между ними.

        ЧТО НЕ ХРАНИТЬ:
        - приветствия и болтовню без содержания («привет», «как дела», «понял»);
        - то, что уже есть в списке известных фактов ниже — по смыслу, даже если слова другие;
        - её собственные сиюминутные эмоции и мысли. Это дневник, а не факты. Строка
          «я скучаю» или «мне тревожно» в факты о Командире не попадает никогда.

        Учитывай как доказательства только реплики со speaker="commander"; ответы assistant — контекст.
        Не выводи предположения из одного случайного сообщения. Пароли, коды, токены, ключи и номера
        карт не извлекай никогда.
        Для каждого факта укажи точные event_id исходных реплик Командира.

        У каждого факта три обязательных свойства:
        - importance: 1-5. 1 = мелочь, которая забудется; 2 = бытовая деталь; 3 = полезно знать;
          4 = важно и всплывёт; 5 = обещание, решение, ключевое предпочтение, имя или дата.
        - kind: commander (о Командире), world (о мире, событиях, местах), relationship
          (об отношениях с Командиром), promise (обещание или договорённость).
          Чувства самой Рури сюда не относятся — это не факты.
        - text: одно короткое утверждение своими словами, без воды.

        Верни только корректный JSON без markdown:
        {"facts":[{"text":"...","importance":3,"kind":"commander","category":"preference|project|goal|habit|personal_context|commander_task|other","confidence":0.0,"explicit":true,"sensitivity":"normal|personal_context","evidence_event_ids":["evt-..."]}]}
        Если хранить нечего, верни {"facts":[]}.

        Уже известные факты (не повторяй их):
        $knownFacts

        Переписка:
        $transcript
    """.trimIndent()

    private fun request(model: JSONObject, prompt: String, root: File, routeId: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            val baseUrl = model.optString("base_url").trimEnd('/')
            require(baseUrl.startsWith("https://", ignoreCase = true)) { "Provider endpoint must use HTTPS" }
            connection = (URL(baseUrl + "/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = Transport.CONNECT_TIMEOUT_MS
                readTimeout = Transport.READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                val key = model.optString("api_key")
                if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer " + key)
            }
            val body = JSONObject()
                .put("model", model.optString("model"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                .put("temperature", 0.1)
                .put("max_tokens", 1200)
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            RouteMeta.recordHttpStatus(root, routeId, status)
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                RouteMeta.recordFailure(root, routeId, RouteSelector.classify(status, null, raw), Task.REASON)
                return null
            }
            JSONObject(raw).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            RouteMeta.recordFailure(root, routeId, RouteSelector.classify(null, e), Task.REASON)
            Log.w("Ruri", "Fact extraction provider request failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseJson(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }

    private fun readStateStrict(root: File): JSONObject {
        val raw = FileManager.read(root, STATE_PATH)
        return try { JSONObject(raw) } catch (e: Exception) {
            preserveCorrupt(root, STATE_PATH, raw)
            throw IllegalStateException("L4 state is invalid; source file was preserved", e)
        }
    }

    private fun mergeIds(old: JSONArray?, next: JSONArray): JSONArray {
        val result = JSONArray()
        val seen = HashSet<String>()
        old?.let {
            for (index in 0 until it.length()) {
                val value = it.optString(index)
                if (value.isNotBlank() && seen.add(value)) result.put(value)
            }
        }
        for (index in 0 until next.length()) {
            val value = next.optString(index)
            if (value.isNotBlank() && seen.add(value)) result.put(value)
        }
        return result
    }

    private fun trimTail(array: JSONArray, limit: Int) {
        while (array.length() > limit) array.remove(0)
    }

    /** The durable message window produced by one scan of the journal. */
    internal data class WindowScan(
        val transcript: JSONArray,
        val commanderMessages: JSONArray,
        val nextScanOffset: Long,
        val hasMore: Boolean
    )

    /**
     * Reads at most one durable window of messages from L0 starting at [scanOffset].
     *
     * The cursor advances only past events that were actually consumed. When the window fills, the
     * rest of the batch is left for the next run instead of being skipped, which is what keeps a
     * large batch from losing every message before the last [MAX_WINDOW_MESSAGES].
     */
    internal fun scanMessageWindow(root: File, pending: JSONObject, scanOffset: Long): WindowScan {
        val batch = FileManager.readL0Batch(root, scanOffset)
        val transcript = pending.optJSONArray("transcript_messages") ?: JSONArray()
        val commander = pending.optJSONArray("commander_messages") ?: JSONArray()
        var nextOffset = scanOffset
        for (event in batch.events) {
            val isMessage = event.optString("type") == "message" &&
                event.optString("text").isNotBlank() &&
                event.optString("id").isNotBlank()
            // A full window means stop *before* this message: it is not consumed, so it is retried.
            if (isMessage && transcript.length() >= MAX_WINDOW_MESSAGES) break
            if (isMessage) {
                transcript.put(JSONObject(event.toString()))
                if (event.optString("who") == "commander") commander.put(JSONObject(event.toString()))
            }
            val end = batch.eventEndOffsets[event.optString("id")]
            if (end != null) nextOffset = end
        }
        trimTail(transcript, MAX_WINDOW_MESSAGES)
        trimTail(commander, MAX_WINDOW_MESSAGES)
        return WindowScan(
            transcript = transcript,
            commanderMessages = commander,
            nextScanOffset = nextOffset,
            hasMore = batch.hasMore || nextOffset < batch.nextOffset
        )
    }

    private fun preserveCorrupt(root: File, path: String, raw: String) {
        if (raw.isBlank()) return
        try {
            val safeName = path.replace('/', '_').replace('\\', '_')
            val backup = File(root, "backup/${safeName}_corrupt_${System.currentTimeMillis()}.json")
            backup.parentFile?.mkdirs()
            if (!backup.exists()) backup.writeText(raw, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w("Ruri", "Could not preserve corrupt file $path", e)
        }
    }

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
}
