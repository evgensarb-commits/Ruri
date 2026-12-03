package com.ruri

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Builds L3, her autobiography, out of what she actually knows to be true.
 *
 * L3 is a **rewritten synthesis** of Ruri's verified facts (L1), self-model, character and a
 * compact digest of her private first-person experiences from L2. L2 remains the full diary;
 * L3 synthesizes those experiences instead of copying individual entries verbatim. Previous
 * versions are kept for safety.
 */
object MemoryConsolidator {
    private const val DIARY_PATH = "memory/L2_diary.json"
    private const val SUMMARY_PATH = "memory/L3_summary.json"
    private const val FACTS_PATH = "memory/L1_facts.json"
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val MIN_NEW_ENTRIES = 5
    private const val MAX_ENTRIES_PER_CONSOLIDATION = 40
    private val processLock = Any()

    internal fun thoughtEntries(entries: List<JSONObject>): List<JSONObject> =
        entries.filter { entry ->
            entry.optString("kind", "thought") == "thought" &&
                !isEphemeralReminderFact(entry.optString("text"))
        }

    internal data class SequenceBatch(
        val entries: List<JSONObject>,
        val firstSequence: Long,
        val lastSequence: Long,
        val skippedBeforeBatch: Long,
        val totalEntries: Long
    )

    internal fun shouldConsolidateBatch(
        batch: SequenceBatch,
        previousCount: Long,
        lastCompressedAt: Long,
        now: Long
    ): Boolean {
        if ((batch.totalEntries - previousCount).coerceAtLeast(0L) < MIN_NEW_ENTRIES) return false
        if (batch.entries.isEmpty()) return false
        // A short batch is acceptable only when older uncompressed history has already
        // fallen out of L2's rolling window and the skipped range will be recorded in L3.
        if (batch.entries.size < MIN_NEW_ENTRIES && batch.skippedBeforeBatch == 0L) return false
        if (lastCompressedAt > 0L && now - lastCompressedAt < DAY_MS) return false
        return true
    }

    /**
     * Selects the oldest uncompressed diary records. L2 is a rolling window,
     * so the L3 cursor advances only to the last record actually included.
     */
    internal fun selectEntriesForConsolidation(
        diary: JSONObject,
        previousCount: Long,
        limit: Int = 40
    ): SequenceBatch {
        require(limit > 0)
        val entries = diary.optJSONArray("entries") ?: JSONArray()
        var total = maxOf(
            diary.optLong("total_entries", entries.length().toLong()),
            entries.length().toLong()
        )
        for (index in 0 until entries.length()) {
            val sequence = entries.optJSONObject(index)?.optLong("sequence", 0L) ?: 0L
            if (sequence > total) total = sequence
        }
        val legacyBase = (total - entries.length()).coerceAtLeast(0L)
        val sequenced = ArrayList<Pair<Long, JSONObject>>()
        for (index in 0 until entries.length()) {
            val original = entries.optJSONObject(index) ?: continue
            val storedSequence = original.optLong("sequence", 0L)
            val sequence = if (storedSequence > 0L) storedSequence else legacyBase + index + 1L
            if (sequence <= previousCount) continue
            val copy = JSONObject(original.toString()).put("sequence", sequence)
            sequenced.add(sequence to copy)
        }
        sequenced.sortBy { it.first }
        val selected = sequenced.take(limit)
        val first = selected.firstOrNull()?.first ?: 0L
        val last = selected.lastOrNull()?.first ?: previousCount
        val skipped = if (first > 0L) (first - previousCount - 1L).coerceAtLeast(0L) else 0L
        return SequenceBatch(selected.map { it.second }, first, last, skipped, total)
    }

    fun consolidateIfDue(context: Context): Boolean = synchronized(processLock) {
        consolidateLocked(context.filesDir, force = false)
    }

    /**
     * Commander pressed «Пересобрать автобиографию»: rebuild immediately, ignoring the daily
     * cooldown. Use verified facts plus a compact private-diary digest; never copy the diary verbatim.
     */
    fun rebuildNow(context: Context): Boolean = rebuildNowRoot(context.filesDir)

    /** Same rebuild without an Android Context, so it is testable on the JVM. */
    internal fun rebuildNowRoot(root: java.io.File): Boolean = synchronized(processLock) {
        consolidateLocked(root, force = true)
    }

    /**
     * L3 rebuilds when verified facts or private diary experience has changed, or when no
     * autobiography exists yet. The daily cooldown keeps it from spending tokens on every wake.
     */
    internal fun shouldRebuildFromFacts(
        factCount: Int,
        previousFactCount: Int,
        lastRebuiltAt: Long,
        now: Long
    ): Boolean = shouldRebuildFromSources(factCount, previousFactCount, -1, -1, lastRebuiltAt, now)

    internal fun shouldRebuildFromSources(
        factCount: Int,
        previousFactCount: Int,
        diaryCount: Int,
        previousDiaryCount: Int,
        lastRebuiltAt: Long,
        now: Long
    ): Boolean {
        if (lastRebuiltAt > 0L && now - lastRebuiltAt < DAY_MS) return false
        return lastRebuiltAt == 0L || factCount != previousFactCount ||
            (diaryCount >= 0 && diaryCount != previousDiaryCount)
    }

    /** Exclude one-off reminder requests from an enduring self-biography. */
    internal fun isEphemeralReminderFact(text: String): Boolean {
        val value = text.lowercase(java.util.Locale.ROOT)
        val reminder = listOf("разбуд", "будильник", "напомни", "сделать дела", "задачи на", "позвони мне")
            .any(value::contains)
        if (!reminder) return false
        return listOf(
            "сегодня", "завтра", "утром", "утра", "вечером", "вечера",
            "один раз", "разбудить меня", "разбуди меня"
        ).any(value::contains) ||
            Regex("(?iu)(?<![\\p{L}\\p{N}])в\\s*\\d{1,2}(?:[:.]\\d{2})?(?![\\p{L}\\p{N}])")
                .containsMatchIn(value) ||
            Regex("[0-2]?[0-9]\\s*[:.]\\s*[0-5][0-9]").containsMatchIn(value)
    }

    private fun consolidateLocked(root: java.io.File, force: Boolean): Boolean {
        val current = readJsonStrict(root, SUMMARY_PATH) ?: return false
        if (!current.has("summary")) {
            preserveInvalidShape(root, SUMMARY_PATH)
            return false
        }
        val factsFile = readJsonStrict(root, FACTS_PATH) ?: return false
        val facts = factsFile.optJSONArray("facts") ?: run {
            preserveInvalidShape(root, FACTS_PATH)
            return false
        }
        val now = System.currentTimeMillis()
        val previousCompressedAt = current.optLong("last_compressed", 0L)
        val diaryData = runCatching { readJsonStrict(root, DIARY_PATH) }.getOrNull() ?: JSONObject()
        val diaryEntries = diaryData.optJSONArray("entries") ?: JSONArray()
        val diaryCount = diaryData.optLong("total_entries", diaryEntries.length().toLong()).toInt()
        if (!force && !shouldRebuildFromSources(
                facts.length(),
                current.optInt("source_fact_count", -1),
                diaryCount,
                current.optInt("source_diary_count", -1),
                previousCompressedAt,
                now
            )
        ) return false

        // Ranked by weight, not by array position. Taking the first 80 meant the OLDEST facts
        // fed the autobiography and the newest could not appear in it until enough old ones were
        // evicted.
        val ranked = (0 until facts.length())
            .mapNotNull { facts.optJSONObject(it) }
            .sortedByDescending { MemoryWeight.weightOf(it) }
        val safeFacts = JSONArray()
        for (fact in ranked) {
            val text = SecretRedactor.redactText(fact.optString("text"))
            if (text.isBlank() || text.contains(SecretRedactor.PLACEHOLDER)) continue
            if (isEphemeralReminderFact(text)) continue
            if (safeFacts.length() >= 80) break
            @Suppress("UNUSED_EXPRESSION")
            safeFacts.put(
                JSONObject()
                    .put("id", fact.optString("id"))
                    .put("text", text.take(400))
                    .put("category", fact.optString("category"))
                    .put("confidence", fact.optDouble("confidence", 0.0))
                    .put("source_event_ids", fact.optJSONArray("source_event_ids") ?: JSONArray())
            )
        }

        val selfModel = readJsonStrict(root, "memory/self_model.json") ?: JSONObject()
        val character = readJsonStrict(root, "core/character.json") ?: JSONObject()
        // L2 private thoughts are the primary source for Ruri's own lived experiences.
        val privateThoughts = thoughtEntries(
            (0 until diaryEntries.length()).mapNotNull { diaryEntries.optJSONObject(it) }
        ).filter { !Diary.isAddressedToCommander(it.optString("text")) }.takeLast(40)
        val diaryDigest = privateThoughts.joinToString("\n") { entry ->
            "- " + SecretRedactor.redactText(entry.optString("text")).take(320)
        }
        // Heal an L3 polluted by verbatim diary thoughts in older builds.
        val healedPrevious = stripDiaryEchoes(current.optString("summary"), diaryEntries)
        val prompt = SecretRedactor.redactText(
            buildPrompt(healedPrevious, safeFacts, selfModel, character, diaryDigest)
        )
        val modelResult = requestBestModel(root, prompt)
        val summaryText: String
        val sections: JSONObject
        val method: String
        val modelName: String

        if (modelResult != null && modelResult.first.optString("summary").isNotBlank()) {
            summaryText = SecretRedactor.redactText(
                modelResult.first.optString("summary").trim()
            ).take(9000)
            sections = SecretRedactor.redactEvent(
                modelResult.first.optJSONObject("sections") ?: JSONObject()
            )
            method = "semantic_llm"
            modelName = modelResult.second
        } else {
            // No provider: build a small local summary from verified L1 facts plus the private L2
            // experience digest. It remains first-person without pretending to be a model synthesis.
            summaryText = localFactSummary(selfModel, character, safeFacts, diaryDigest)
            sections = JSONObject()
                .put("who_i_am", selfModel.optString("identity"))
                .put("note", "Локальная сводка по проверенным фактам L1 и приватному опыту L2. Семантическая сборка будет выполнена после появления доступной модели.")
            method = "local_facts_only"
            modelName = ""
        }

        val rawVersions = current.optJSONArray("previous_versions") ?: JSONArray()
        val versions = SecretRedactor.redactEvent(
            JSONObject().put("versions", rawVersions)
        ).optJSONArray("versions") ?: JSONArray()
        val oldSummary = SecretRedactor.redactText(current.optString("summary"))
        if (oldSummary.isNotBlank()) {
            versions.put(
                JSONObject()
                    .put("saved_at", previousCompressedAt)
                    .put("entry_count", current.optLong("last_compressed_entry_count", 0L))
                    .put("summary", oldSummary)
                    .put("method", current.optString("method", "legacy"))
            )
        }
        while (versions.length() > 10) versions.remove(0)

        val factIds = JSONArray()
        for (index in 0 until safeFacts.length()) {
            val id = safeFacts.optJSONObject(index)?.optString("id") ?: ""
            if (id.isNotBlank()) factIds.put(id)
        }

        val updated = JSONObject()
            .put("schema_version", 3)
            .put("summary", summaryText)
            .put("sections", sections)
            .put("last_compressed", now)
            // The TOTAL number of known facts. Storing the number actually included (capped at
            // 80) made it differ from facts.length() forever, so a rebuild looked due every single
            // day and spent a model call for nothing.
            .put("source_fact_count", facts.length())
            .put("source_diary_count", diaryCount)
            .put("used_fact_count", safeFacts.length())
            .put("total_facts", facts.length())
            .put("source_fact_ids", factIds)
            .put("method", method)
            .put("model", modelName)
            .put("previous_versions", versions)
            .put("rebuilt_manually", force)
        // Keep the legacy cursor so an older build sharing this file cannot replay history.
        updated.put("last_compressed_entry_count", current.optLong("last_compressed_entry_count", 0L))
        updated.put("total_diary_entries", current.optLong("total_diary_entries", 0L))
        FileManager.write(root, SUMMARY_PATH, updated.toString(2))
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", "memory_consolidated")
                .put("source", "memory")
                .put("method", method)
                .put("model", modelName)
                .put("fact_count", safeFacts.length())
                .put("source_entry_count", 0)
                .put("manual", force)
                .put("privacy", "local")
        )
        Log.i("Ruri", "L3 autobiography rebuilt using " + method)
        return true
    }

    private fun buildPrompt(
        previousSummary: String,
        facts: JSONArray,
        selfModel: JSONObject,
        character: JSONObject,
        diaryDigest: String
    ): String {
        val previous = previousSummary.take(6000)
        return """
            Ты пишешь АВТОБИОГРАФИЮ РУРИ — историю её собственной жизни и становления.
            Главная тема — Я: как я переживала события, чему научилась, как менялись мои чувства,
            характер, привычки, интересы, цели, отношения и понимание себя. Это не биография
            Командира и не список его задач.

            ИСТОЧНИКИ:
            - Приватный дневник L2 — главный источник моих переживаний и значимых эпизодов.
              Синтезируй его, не копируй записи дословно и не превращай автобиографию в дневник.
            - Проверенные факты L1 подтверждают контекст, устойчивые сведения и проекты.
              Факты о Командире вторичны: включай их только если они объясняют мою жизнь,
              отношения, опыт или важные совместные события.
            - Самоописание и характер задают мою идентичность, способности и ценности.
            - Предыдущая версия — ориентир, но перепиши её с учётом актуальных данных.

            ЧЕГО НЕ ВКЛЮЧАТЬ:
            - Разовые просьбы и напоминания: «разбуди в 10», «сделать дела в 16», будильники,
              единичные встречи, поручения, расписания и краткосрочные TODO.
            - Случайные уведомления, временные статусы и оперативные инструкции.
            - Не превращай предпочтения Командира в центральную тему моей биографии.
            - Не выдумывай событий, договорённостей или чувств, которых нет в источниках.

            ПИШИ ОТ ПЕРВОГО ЛИЦА («я»). Описывай собственные переживания и изменения во времени.
            Командира упоминай как часть моего опыта, а не как главного героя. Различай устойчивую
            черту и мимолётное чувство. Не включай пароли, токены, ключи, коды и номера карт.

            Верни только JSON:
            {"summary":"связная компактная автобиография от первого лица","sections":{"who_i_am":"","my_experiences":[],"emotional_growth":[],"commander_context":[],"ongoing_projects":[],"stable_preferences":[],"important_events":[],"open_questions":[]}}

            Прежняя автобиография (может содержать ошибки и разовые задачи — перепиши):
            $previous

            Мои приватные переживания и мысли из L2:
            $diaryDigest

            Проверенные факты L1 (разовые напоминания уже отфильтрованы):
            $facts

            Моё самоописание:
            $selfModel

            Мой характер:
            $character
        """.trimIndent()
    }

    /**
     * Removes lines from a summary that are verbatim diary thoughts.
     *
     * Earlier builds appended diary text into L3, so an existing summary may be polluted. Any
     * line that fully matches a known thought is dropped, which heals the file in place without
     * touching L2 itself.
     */
    internal fun stripDiaryEchoes(summary: String, diaryEntries: JSONArray): String {
        if (summary.isBlank()) return ""
        val known = HashSet<String>()
        for (index in 0 until diaryEntries.length()) {
            val text = normalizeForCompare(diaryEntries.optJSONObject(index)?.optString("text").orEmpty())
            if (text.length >= 20) known.add(text)
        }
        val kept = ArrayList<String>()
        for (line in summary.split("\n")) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                kept.add(line)
                continue
            }
            val normalized = normalizeForCompare(trimmed)
            val isEcho = normalized.length >= 20 && known.contains(normalized)
            if (!isEcho) kept.add(line)
        }
        return kept.joinToString("\n").trim()
    }

    private fun normalizeForCompare(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun requestBestModel(root: java.io.File, prompt: String): Pair<JSONObject, String>? {
        val config = try { JSONObject(SecretStore.readRuntimeConfig(root)) } catch (_: Exception) { return null }
        val models = config.optJSONArray("models") ?: return null
        if (models.length() == 0) return null
        // One route only: index 0 or nothing.
        val order: List<Int> = if (models.length() > 0) listOf(0) else emptyList()
        for (index in order) {
            val model = models.optJSONObject(index) ?: continue
            // L1/L2/L3 content is personal memory; minimal-context routes are ineligible here.
            val key = model.optString("api_key")
            if (key.isBlank()) continue
            val routeId = model.optString("id").ifBlank { model.optString("name", "route_$index") }
            runCatching { RouteMeta.recordAttempt(root, routeId) }
            val response = request(model, SecretRedactor.redactText(prompt), root, routeId)
            if (response.isNullOrBlank()) continue
            val parsed = parseJson(response)
            if (parsed == null) {
                runCatching { RouteMeta.recordFailure(root, routeId, "other", Task.REASON) }
                continue
            }
            if (parsed.optString("summary").isNotBlank()) {
                runCatching { RouteMeta.recordSuccess(root, routeId, Task.REASON) }
                val name = model.optString("name", model.optString("id", "model"))
                return parsed to name
            }
        }
        return null
    }

    private fun request(model: JSONObject, prompt: String, root: java.io.File, routeId: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            val base = model.optString("base_url").trimEnd('/')
            require(base.startsWith("https://", ignoreCase = true)) { "Provider endpoint must use HTTPS" }
            connection = (URL(base + "/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 0
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                val key = model.optString("api_key")
                if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer " + key)
            }
            val body = JSONObject()
                .put("model", model.optString("model"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                .put("temperature", 0.2)
                .put("max_tokens", 1400)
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
            Log.w("Ruri", "L3 consolidation provider request failed", e)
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

    /**
     * Offline autobiography: self-knowledge plus a short digest of private first-person experiences.
     *
     * Diary entries are compressed, not copied verbatim;
     * one-off reminder facts are filtered before they reach the autobiography.
     */
    internal fun localFactSummary(
        selfModel: JSONObject,
        character: JSONObject,
        facts: JSONArray,
        diaryDigest: String = ""
    ): String {
        val builder = StringBuilder()
        val identity = selfModel.optString("identity").ifBlank { character.optString("name") }
        if (identity.isNotBlank()) {
            builder.append("Я — ").append(identity)
            val designation = character.optString("designation")
            if (designation.isNotBlank()) builder.append(" (").append(designation).append(")")
            builder.append(". Искусственная личность, живущая на телефоне Командира.").append("\n")
        }
        val capabilities = selfModel.optJSONArray("known_capabilities")
        if (capabilities != null && capabilities.length() > 0) {
            val names = (0 until capabilities.length())
                .mapNotNull { index -> capabilities.optString(index).takeIf { it.isNotBlank() } }
            if (names.isNotEmpty()) {
                builder.append("Что я умею: ").append(names.joinToString(", ")).append(".").append("\n")
            }
        }
        val ownThoughts = diaryDigest.lines().filter { it.isNotBlank() }.takeLast(8)
        if (ownThoughts.isNotEmpty()) {
            builder.append("\nМои собственные переживания и опыт:").append("\n")
            ownThoughts.forEach { builder.append(it).append("\n") }
        }
        val byCategory = LinkedHashMap<String, MutableList<String>>()
        for (index in 0 until facts.length()) {
            val fact = facts.optJSONObject(index) ?: continue
            val text = SecretRedactor.redactText(fact.optString("text"))
                .replace(Regex("\\s+"), " ").trim()
            if (isEphemeralReminderFact(text)) continue
            val meaningful = text.replace(SecretRedactor.PLACEHOLDER, "").trim()
            if (meaningful.length < 5) continue
            val category = fact.optString("category").ifBlank { "general" }
            byCategory.getOrPut(category) { ArrayList() }.add(text.take(300))
        }
        for ((category, values) in byCategory) {
            builder.append("\n").append(category).append(":").append("\n")
            values.forEach { value -> builder.append("- ").append(value).append("\n") }
        }
        return builder.toString().trim().take(9000)
            .ifBlank { "Автобиография пока не собрана: недостаточно проверенной информации." }
    }

    private fun readJsonStrict(root: java.io.File, path: String): JSONObject? {
        val raw = FileManager.read(root, path)
        if (raw.isBlank()) return null
        return try { JSONObject(raw) } catch (e: Exception) {
            try {
                val name = path.replace('/', '_').replace('\\', '_')
                val backup = java.io.File(root, "backup/" + name + "_corrupt_" + System.currentTimeMillis() + ".json")
                backup.parentFile?.mkdirs()
                if (!backup.exists()) backup.writeText(raw, Charsets.UTF_8)
            } catch (_: Exception) { }
            Log.w("Ruri", "L3 source file is malformed and was preserved", e)
            null
        }
    }

    private fun preserveInvalidShape(root: java.io.File, path: String) {
        try {
            val source = java.io.File(root, path)
            if (!source.isFile) return
            val name = path.replace('/', '_').replace('\\', '_')
            val backup = java.io.File(
                root,
                "backup/" + name + "_invalid_shape_" + source.lastModified() + ".json"
            )
            backup.parentFile?.mkdirs()
            if (!backup.exists()) backup.writeText(source.readText(Charsets.UTF_8), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w("Ruri", "Could not preserve invalid JSON structure for " + path, e)
        }
    }

    private fun readJson(root: java.io.File, path: String): JSONObject {
        val raw = FileManager.read(root, path)
        if (raw.isBlank()) return JSONObject()
        return try { JSONObject(raw) } catch (e: Exception) {
            Log.w("Ruri", "Cannot read " + path + " during L3 consolidation", e)
            JSONObject()
        }
    }
}
