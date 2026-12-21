package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Durable store of the tasks the Commander (or she herself) is working through and of the goals
 * she has set herself.
 *
 * `memory/goals.json` is the single source of both lists. Its seed and shape migration already
 * live in [FileManager.init] / its private shape upgrade; this object only mutates
 * `active_tasks`, `completed_tasks`, `active`, `completed` and `updated_at`, and never drops the
 * file's other keys. L4 used to carry a second copy of the same list; that copy is gone, so there
 * is one answer to "what is still open". Tasks are things that get done and closed; goals are
 * long-term aspirations she works towards between conversations.
 *
 * Every stored change also reaches L0 through [FileManager.appendEvent], so a task or a goal can
 * be recalled later like every other thing that happened. A damaged store is preserved, never
 * replaced.
 *
 * Everything here is pure file work: tests and the tool layer can use it without Android.
 */
object Tasks {
    const val PATH = "memory/goals.json"
    const val MAX_ACTIVE = 20
    const val MAX_TEXT = 200
    const val MAX_ACTIVE_GOALS = 20
    const val MAX_GOAL_TEXT = 400

    private const val MIN_TEXT = 3
    private const val ID_LENGTH = 12

    private const val DAMAGED =
        "Хранилище задач повреждено; исходная копия сохранена в backup. Ничего не меняю."

    /**
     * Everything that differs between the task list and the goal list.
     *
     * [add] / [addGoal] and [complete] / [completeGoal] are one implementation driven by this
     * descriptor: array names, id prefix, event names, limits and the wording of the answers.
     */
    private data class StoreSpec(
        val activeKey: String,
        val completedKey: String,
        val idPrefix: String,
        val idField: String,
        val addedEvent: String,
        val completedEvent: String,
        val maxActive: Int,
        val maxText: Int,
        val noun: String,
        val nounCapitalized: String,
        val nounPluralGenitive: String
    )

    private val TASK_STORE = StoreSpec(
        activeKey = "active_tasks",
        completedKey = "completed_tasks",
        idPrefix = "task-",
        idField = "task_id",
        addedEvent = "task_added",
        completedEvent = "task_completed",
        maxActive = MAX_ACTIVE,
        maxText = MAX_TEXT,
        noun = "задача",
        nounCapitalized = "Задача",
        nounPluralGenitive = "задач"
    )

    private val GOAL_STORE = StoreSpec(
        activeKey = "active",
        completedKey = "completed",
        idPrefix = "goal-",
        idField = "goal_id",
        addedEvent = "goal_added",
        completedEvent = "goal_completed",
        maxActive = MAX_ACTIVE_GOALS,
        maxText = MAX_GOAL_TEXT,
        noun = "цель",
        nounCapitalized = "Цель",
        nounPluralGenitive = "целей"
    )

    /** One stored open task or goal. [origin] is "chat" or "thinker". */
    data class Task(val id: String, val text: String, val createdAt: Long, val origin: String)

    /** Outcome of a store operation, with the wording she can repeat to the Commander. */
    data class Result(val ok: Boolean, val message: String, val id: String? = null)

    /** Open tasks, newest first. A missing or damaged store yields an empty list. */
    fun active(root: File): List<Task> = activeIn(root, TASK_STORE)

    /** Open goals, newest first. A missing or damaged store yields an empty list. */
    fun activeGoals(root: File): List<Task> = activeIn(root, GOAL_STORE)

    private fun activeIn(root: File, spec: StoreSpec): List<Task> {
        val stored = readStore(root) ?: return emptyList()
        val rows = stored.optJSONArray(spec.activeKey) ?: return emptyList()
        val out = ArrayList<Task>(rows.length())
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val text = item.optString("text").trim()
            if (text.isBlank()) continue
            out.add(
                Task(
                    id = item.optString("id"),
                    text = text,
                    createdAt = item.optLong("created_at", 0L),
                    origin = item.optString("origin").ifBlank { "chat" }
                )
            )
        }
        return out.sortedByDescending { it.createdAt }
    }

    /**
     * Stores one task and journals the request.
     *
     * The text is trimmed, bounded by [MAX_TEXT], redacted and deduplicated against the open
     * tasks. Secrets are refused instead of stored, exactly like `ChatEngine.rememberFact`.
     */
    fun add(
        root: File,
        text: String,
        origin: String,
        sourceIds: List<String> = emptyList(),
        now: Long = System.currentTimeMillis()
    ): Result = addTo(root, text, origin, sourceIds, now, TASK_STORE)

    /**
     * Stores one goal and journals it.
     *
     * Same rules as [add]: trimmed, bounded by [MAX_GOAL_TEXT], redacted, deduplicated against the
     * open goals and capped at [MAX_ACTIVE_GOALS]. A goal is a long-term aspiration, not a chore.
     */
    fun addGoal(
        root: File,
        text: String,
        origin: String,
        sourceIds: List<String> = emptyList(),
        now: Long = System.currentTimeMillis()
    ): Result = addTo(root, text, origin, sourceIds, now, GOAL_STORE)

    private fun addTo(
        root: File,
        text: String,
        origin: String,
        sourceIds: List<String>,
        now: Long,
        spec: StoreSpec
    ): Result {
        val clean = text.trim()
        if (clean.length < MIN_TEXT || clean.length > spec.maxText) {
            return Result(
                false,
                "${spec.nounCapitalized} не сохранена: текст должен быть от $MIN_TEXT до ${spec.maxText} символов."
            )
        }
        val safeText = SecretRedactor.redactText(clean)
        if (safeText.contains(SecretRedactor.PLACEHOLDER)) {
            return Result(false, "${spec.nounCapitalized} не сохранена: текст содержит секрет.")
        }

        val stored = readStore(root) ?: return Result(false, DAMAGED)
        val active = stored.optJSONArray(spec.activeKey)
            ?: JSONArray().also { stored.put(spec.activeKey, it) }

        val key = normalize(safeText)
        for (i in 0 until active.length()) {
            val existing = active.optJSONObject(i) ?: continue
            if (normalize(existing.optString("text")) != key) continue
            return Result(false, "Такая ${spec.noun} уже есть (id ${existing.optString("id")}).")
        }

        if (active.length() >= spec.maxActive) {
            return Result(
                false,
                "Не могу добавить: уже ${spec.maxActive} активных ${spec.nounPluralGenitive}. Сначала закрой лишние."
            )
        }

        val id = newId(spec.idPrefix)
        active.put(
            JSONObject()
                .put("id", id)
                .put("text", safeText)
                .put("created_at", now)
                .put("origin", origin)
                .put("source_event_ids", JSONArray(sourceIds))
        )
        stored.put(spec.activeKey, active)
        stored.put("updated_at", now)
        FileManager.write(root, PATH, stored.toString(2))
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", spec.addedEvent)
                .put(spec.idField, id)
                .put("text", safeText)
                .put("origin", origin)
        )
        return Result(true, "${spec.nounCapitalized} добавлена: «$safeText» (id $id).", id)
    }

    /**
     * Closes one task and journals it.
     *
     * The target is an exact id first, then an exact text, then a unique substring. An ambiguous
     * substring is refused rather than guessed: closing the wrong task is worse than asking again.
     */
    fun complete(root: File, idOrText: String, now: Long = System.currentTimeMillis()): Result =
        completeIn(root, idOrText, now, TASK_STORE)

    /** Closes one goal; the same target resolution and ambiguity refusal as [complete]. */
    fun completeGoal(root: File, idOrText: String, now: Long = System.currentTimeMillis()): Result =
        completeIn(root, idOrText, now, GOAL_STORE)

    private fun completeIn(root: File, idOrText: String, now: Long, spec: StoreSpec): Result {
        val notFound = "Не нашла такую ${spec.noun}."
        val ambiguous = "$notFound Под «${idOrText.trim()}» подходит несколько ${spec.nounPluralGenitive} — уточни."
        val query = idOrText.trim()
        if (query.isBlank()) return Result(false, notFound)
        val stored = readStore(root) ?: return Result(false, DAMAGED)
        val active = stored.optJSONArray(spec.activeKey) ?: JSONArray()

        val rows = ArrayList<JSONObject>(active.length())
        for (i in 0 until active.length()) {
            active.optJSONObject(i)?.let { rows.add(it) }
        }

        var chosen: JSONObject? = rows.firstOrNull { it.optString("id") == query }
        if (chosen == null) {
            val lowered = query.lowercase(Locale.ROOT)
            val exact = rows.filter { it.optString("text").trim().lowercase(Locale.ROOT) == lowered }
            if (exact.size > 1) return Result(false, ambiguous)
            chosen = exact.firstOrNull()
            if (chosen == null) {
                val partial = rows.filter { it.optString("text").lowercase(Locale.ROOT).contains(lowered) }
                chosen = when {
                    partial.size == 1 -> partial[0]
                    partial.size > 1 -> return Result(false, ambiguous)
                    else -> return Result(false, notFound)
                }
            }
        }
        val target = chosen ?: return Result(false, notFound)

        val targetId = target.optString("id")
        val completed = JSONObject(target.toString()).put("completed_at", now)
        val remaining = JSONArray()
        var removed = false
        for (i in 0 until active.length()) {
            val item = active.optJSONObject(i) ?: continue
            if (!removed && item.optString("id") == targetId) {
                removed = true
                continue
            }
            remaining.put(item)
        }
        if (!removed) return Result(false, notFound)

        val completedRows = stored.optJSONArray(spec.completedKey)
            ?: JSONArray().also { stored.put(spec.completedKey, it) }
        completedRows.put(completed)
        stored.put(spec.activeKey, remaining)
        stored.put(spec.completedKey, completedRows)
        stored.put("updated_at", now)
        FileManager.write(root, PATH, stored.toString(2))
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", spec.completedEvent)
                .put(spec.idField, targetId)
                .put("text", completed.optString("text"))
        )
        return Result(
            true,
            "${spec.nounCapitalized} закрыта: «${completed.optString("text")}» (id $targetId).",
            targetId
        )
    }

    /** The open tasks as prompt-ready bullet lines, newest first; "" when there are none. */
    fun promptLines(root: File, limit: Int = 10): String {
        if (limit <= 0) return ""
        return active(root).take(limit).joinToString("\n") { "- ${it.text}" }
    }

    /**
     * The open goals as prompt-ready bullet lines, newest first; "" when there are none.
     *
     * Every line keeps its trailing newline so the block can be concatenated directly before the
     * next prompt section without gluing the last goal to it.
     */
    fun goalLines(root: File, limit: Int = 10): String {
        if (limit <= 0) return ""
        return activeGoals(root).take(limit).joinToString("") { "- ${it.text}\n" }
    }

    /**
     * Reads the goal store; null means the file exists but is damaged.
     *
     * A missing or blank file is treated as an empty store, because [FileManager.init] seeds it
     * and the store tolerates an installation that has not run init yet. A damaged file is copied
     * to `backup/goals_corrupt_<timestamp>.json` and left exactly as it is.
     */
    private fun readStore(root: File): JSONObject? {
        val raw = FileManager.read(root, PATH)
        if (raw.isBlank()) return seed()
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            preserveCorruptFile(root, raw)
            null
        }
    }

    private fun seed(): JSONObject = JSONObject()
        .put("schema_version", 2)
        .put("active", JSONArray())
        .put("completed", JSONArray())
        .put("active_tasks", JSONArray())
        .put("completed_tasks", JSONArray())
        .put("updated_at", 0L)

    /** Mirrors `LifeStateEngine.preserveCorruptFile`: the first copy of a damaged file wins. */
    private fun preserveCorruptFile(root: File, raw: String) {
        if (raw.isBlank()) return
        try {
            val backup = File(root, "backup/goals_corrupt_" + System.currentTimeMillis() + ".json")
            backup.parentFile?.mkdirs()
            if (!backup.exists()) backup.writeText(raw, Charsets.UTF_8)
        } catch (_: Exception) {
            // A backup that cannot be written must not turn into permission to replace the file.
        }
    }

    private fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun newId(prefix: String): String =
        prefix + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH)
}
