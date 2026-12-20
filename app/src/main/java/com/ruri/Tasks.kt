package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Durable store of the tasks the Commander (or she herself) is working through.
 *
 * `memory/goals.json` is the single source of tasks. Its seed and shape migration already live in
 * [FileManager.init] / its private shape upgrade; this object only mutates `active_tasks`,
 * `completed_tasks` and `updated_at`, and never drops the files' other keys. L4 used to carry a
 * second copy of the same list; that copy is gone, so there is one answer to "what is still open".
 *
 * Every stored change also reaches L0 through [FileManager.appendEvent], so a task can be recalled
 * later like every other thing that happened. A damaged store is preserved, never replaced.
 *
 * Everything here is pure file work: tests and the tool layer can use it without Android.
 */
object Tasks {
    const val PATH = "memory/goals.json"
    const val MAX_ACTIVE = 20
    const val MAX_TEXT = 200

    private const val MIN_TEXT = 3
    private const val ID_PREFIX = "task-"
    private const val ID_LENGTH = 12

    private const val DAMAGED =
        "Хранилище задач повреждено; исходная копия сохранена в backup. Ничего не меняю."
    private const val NOT_FOUND = "Не нашла такую задачу."

    /** One stored open task. [origin] is "chat" or "thinker". */
    data class Task(val id: String, val text: String, val createdAt: Long, val origin: String)

    /** Outcome of a store operation, with the wording she can repeat to the Commander. */
    data class Result(val ok: Boolean, val message: String, val id: String? = null)

    /** Open tasks, newest first. A missing or damaged store yields an empty list. */
    fun active(root: File): List<Task> {
        val stored = readStore(root) ?: return emptyList()
        val rows = stored.optJSONArray("active_tasks") ?: return emptyList()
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
    ): Result {
        val clean = text.trim()
        if (clean.length < MIN_TEXT || clean.length > MAX_TEXT) {
            return Result(false, "Задача не сохранена: текст должен быть от $MIN_TEXT до $MAX_TEXT символов.")
        }
        val safeText = SecretRedactor.redactText(clean)
        if (safeText.contains(SecretRedactor.PLACEHOLDER)) {
            return Result(false, "Задача не сохранена: текст содержит секрет.")
        }

        val stored = readStore(root) ?: return Result(false, DAMAGED)
        val activeTasks = stored.optJSONArray("active_tasks")
            ?: JSONArray().also { stored.put("active_tasks", it) }

        val key = normalize(safeText)
        for (i in 0 until activeTasks.length()) {
            val existing = activeTasks.optJSONObject(i) ?: continue
            if (normalize(existing.optString("text")) != key) continue
            return Result(false, "Такая задача уже есть (id ${existing.optString("id")}).")
        }

        if (activeTasks.length() >= MAX_ACTIVE) {
            return Result(false, "Не могу добавить: уже $MAX_ACTIVE активных задач. Сначала закрой лишние.")
        }

        val id = newId()
        activeTasks.put(
            JSONObject()
                .put("id", id)
                .put("text", safeText)
                .put("created_at", now)
                .put("origin", origin)
                .put("source_event_ids", JSONArray(sourceIds))
        )
        stored.put("active_tasks", activeTasks)
        stored.put("updated_at", now)
        FileManager.write(root, PATH, stored.toString(2))
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", "task_added")
                .put("task_id", id)
                .put("text", safeText)
                .put("origin", origin)
        )
        return Result(true, "Задача добавлена: «$safeText» (id $id).", id)
    }

    /**
     * Closes one task and journals it.
     *
     * The target is an exact id first, then an exact text, then a unique substring. An ambiguous
     * substring is refused rather than guessed: closing the wrong task is worse than asking again.
     */
    fun complete(root: File, idOrText: String, now: Long = System.currentTimeMillis()): Result {
        val query = idOrText.trim()
        if (query.isBlank()) return Result(false, NOT_FOUND)
        val stored = readStore(root) ?: return Result(false, DAMAGED)
        val activeTasks = stored.optJSONArray("active_tasks") ?: JSONArray()

        val rows = ArrayList<JSONObject>(activeTasks.length())
        for (i in 0 until activeTasks.length()) {
            activeTasks.optJSONObject(i)?.let { rows.add(it) }
        }

        var chosen: JSONObject? = rows.firstOrNull { it.optString("id") == query }
        if (chosen == null) {
            val lowered = query.lowercase(Locale.ROOT)
            val exact = rows.filter { it.optString("text").trim().lowercase(Locale.ROOT) == lowered }
            if (exact.size > 1) {
                return Result(false, "$NOT_FOUND Под «$query» подходит несколько задач — уточни.")
            }
            chosen = exact.firstOrNull()
            if (chosen == null) {
                val partial = rows.filter { it.optString("text").lowercase(Locale.ROOT).contains(lowered) }
                chosen = when {
                    partial.size == 1 -> partial[0]
                    partial.size > 1 ->
                        return Result(false, "$NOT_FOUND Под «$query» подходит несколько задач — уточни.")
                    else -> return Result(false, NOT_FOUND)
                }
            }
        }
        val target = chosen ?: return Result(false, NOT_FOUND)

        val targetId = target.optString("id")
        val completed = JSONObject(target.toString()).put("completed_at", now)
        val remaining = JSONArray()
        var removed = false
        for (i in 0 until activeTasks.length()) {
            val item = activeTasks.optJSONObject(i) ?: continue
            if (!removed && item.optString("id") == targetId) {
                removed = true
                continue
            }
            remaining.put(item)
        }
        if (!removed) return Result(false, NOT_FOUND)

        val completedTasks = stored.optJSONArray("completed_tasks")
            ?: JSONArray().also { stored.put("completed_tasks", it) }
        completedTasks.put(completed)
        stored.put("active_tasks", remaining)
        stored.put("completed_tasks", completedTasks)
        stored.put("updated_at", now)
        FileManager.write(root, PATH, stored.toString(2))
        FileManager.appendEvent(
            root,
            JSONObject()
                .put("type", "task_completed")
                .put("task_id", targetId)
                .put("text", completed.optString("text"))
        )
        return Result(true, "Задача закрыта: «${completed.optString("text")}» (id $targetId).", targetId)
    }

    /** The open tasks as prompt-ready bullet lines, newest first; "" when there are none. */
    fun promptLines(root: File, limit: Int = 10): String {
        if (limit <= 0) return ""
        return active(root).take(limit).joinToString("\n") { "- ${it.text}" }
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

    private fun newId(): String =
        ID_PREFIX + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH)
}
