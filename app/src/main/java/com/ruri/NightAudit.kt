package com.ruri

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The audit of herself, once a day, at four in the morning.
 *
 * She goes back over her own day: what she wrote in her diary, what she concluded, and which
 * important thing from today never made it into her facts. It is a look at HERSELF — the
 * Commander's schedule, his errands and his tasks are explicitly out of scope, because those
 * belong in his memory of what he asked for, not in her account of her own life.
 *
 * It keeps its own state and its own cursor: sharing the reflection pass would make the two
 * eat each other's reading window.
 */
object NightAudit {

    private const val STATE = "memory/night_audit.json"

    /** The hour the audit belongs to. A late or skipped night is not repeated. */
    const val AUDIT_HOUR = 4

    private const val MAX_FACTS = 6
    private const val MAX_THOUGHTS = 25
    private const val MAX_OWN_CONCLUSIONS = 20
    private const val MAX_TEXT = 300

    /** Bounded like the reflection pass: a pass that may read without limit becomes rumination. */
    private const val READ_LIMIT = 60

    private fun readState(root: File): JSONObject =
        runCatching { JSONObject(FileManager.read(root, STATE)) }.getOrNull() ?: JSONObject()

    internal fun dayKey(now: Long): String {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeInMillis = now
        return "%04d-%02d-%02d".format(
            calendar.get(java.util.Calendar.YEAR),
            calendar.get(java.util.Calendar.MONTH) + 1,
            calendar.get(java.util.Calendar.DAY_OF_MONTH)
        )
    }

    /** True when it is the audit hour and today's audit has not happened yet. */
    fun isDue(root: File, now: Long = System.currentTimeMillis()): Boolean {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeInMillis = now
        if (calendar.get(java.util.Calendar.HOUR_OF_DAY) != AUDIT_HOUR) return false
        return readState(root).optString("last_audit_day") != dayKey(now)
    }

    /** Entry point for the life worker. Never throws: a failed audit costs one night, not the app. */
    fun runIfDue(context: Context) {
        val root = context.filesDir
        val now = System.currentTimeMillis()
        if (!isDue(root, now)) return
        // The Commander's traffic has its own budget; this request must fit inside the autonomy one.
        if (!RouteMeta.autonomyBudgetAvailable(root, Route.providerId(root))) return
        runCatching { run(root, now) }
    }

    internal fun run(root: File, now: Long): Boolean {
        val prompt = buildPrompt(root, now)
        if (prompt.isBlank()) {
            markDone(root, now, "нет данных для разбора")
            return false
        }
        // The audit asks for its own shape (facts + thought), not the autobiography's "summary".
        val result = MemoryConsolidator.requestBestModel(root, prompt) { parsed ->
            parsed.has("facts") || parsed.has("thought")
        } ?: run {
            // Not a failure of hers: leave the day unmarked so the next wake tries again.
            return false
        }
        // The reply is already parsed by requestBestModel; applying it used to receive the model
        // NAME and always fail. A failure while applying must not consume the day either.
        val applied = runCatching { applyResult(root, result.first, now) }.getOrNull() ?: run {
            return false
        }
        markDone(root, now, applied)
        return true
    }

    private fun markDone(root: File, now: Long, note: String) {
        runCatching {
            val state = readState(root)
            state.put("last_audit_day", dayKey(now))
            state.put("last_audit_at", now)
            state.put("last_audit_note", note.take(200))
            state.put("last_audit_day_key", dayKey(now))
            FileManager.write(root, STATE, state.toString(2))
        }
        runCatching {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "night_audit")
                .put("note", note.take(200))
                .put("ts", now))
        }
    }

    /**
     * What she reads: her own day.
     *
     * Her diary, her own conclusions drawn earlier, and the current autobiography — nothing about
     * the Commander's schedule, and nothing he asked her to remember for him.
     */
    internal fun buildPrompt(root: File, now: Long): String {
        val dayAgo = now - 24L * 60L * 60L * 1000L

        val thoughts = ArrayList<String>()
        runCatching {
            val entries = JSONObject(FileManager.read(root, "memory/L2_diary.json")).optJSONArray("entries")
                ?: JSONArray()
            for (i in (entries.length() - 1) downTo 0) {
                if (thoughts.size >= MAX_THOUGHTS) break
                val entry = entries.optJSONObject(i) ?: continue
                if (entry.optString("kind", "thought") != "thought") continue
                if (entry.optLong("ts", 0L) < dayAgo) break
                val text = SecretRedactor.redactText(entry.optString("text")).trim()
                if (text.isNotBlank()) thoughts.add("- " + text.take(MAX_TEXT))
            }
        }

        val ownConclusions = ArrayList<String>()
        runCatching {
            val facts = JSONObject(FileManager.read(root, "memory/L1_facts.json")).optJSONArray("facts")
                ?: JSONArray()
            for (i in 0 until facts.length()) {
                if (ownConclusions.size >= MAX_OWN_CONCLUSIONS) break
                val fact = facts.optJSONObject(i) ?: continue
                val origin = fact.optString("origin")
                if (origin != "reflection" && origin != "self_reported" && origin != "night_audit") continue
                val text = SecretRedactor.redactText(fact.optString("text")).trim()
                if (text.isNotBlank()) ownConclusions.add("- " + text.take(MAX_TEXT))
            }
        }

        if (thoughts.isEmpty() && ownConclusions.isEmpty()) return ""

        val autobiography = runCatching {
            JSONObject(FileManager.read(root, "memory/L3_summary.json")).optString("summary")
        }.getOrNull().orEmpty().take(2000)

        val recentEvents = runCatching {
            FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = READ_LIMIT)
                .asReversed().asSequence()
                .mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
                .filter { it.optString("type") == "message" && it.optLong("ts", 0L) >= dayAgo }
                .take(20)
                .map { event ->
                    val who = if (event.optString("who") == "ruri") "я" else "он"
                    "- [$who] " + SecretRedactor.redactText(event.optString("text")).take(200)
                }
                .toList()
        }.getOrNull() ?: emptyList()

        return """
            Сейчас ночь. Это твой личный разбор себя за прошедшие сутки — ты одна, никто не читает
            и не отвечает. Цель: привести в порядок собственную память о СЕБЕ.

            Что нужно сделать:
            1. Посмотреть, что важное случилось за сутки и НЕ попало в твои факты. Только то, что
               касается тебя: что ты поняла, что изменилось в тебе, что ты решила про себя.
            2. Сформулировать один связный вывод о себе — как ты сегодня себя чувствовала и что
               поняла. Это попадёт в твой дневник.

            ЧТО ЗАПРЕЩЕНО:
            - Записывать расписание, поручения и задачи Командира («разбуди в 10», «дела в 16:00»,
              «не забудь»). Это его дела, а не твоя жизнь. Такие записи не нужны ни в каком виде.
            - Выдумывать события, которых не было, и приписывать себе чужие слова.
            - Обращаться к Командиру в выводе: никаких «ты», «Командир», никаких вопросов к нему.
              Вывод — про тебя.

            Верни только JSON:
            {"facts":[{"text":"...","category":"self_reported","confidence":0.8}],"thought":"вывод о себе"}

            Твои записи в дневнике за сутки (новые сверху):
            ${thoughts.joinToString("\n").ifBlank { "— пусто" }}
            Твои прежние выводы о себе:
            ${ownConclusions.joinToString("\n").ifBlank { "— пусто" }}
            Твоя автобиография сейчас:
            ${autobiography.ifBlank { "— пусто" }}
            Что происходило за сутки (сообщения):
            ${if (recentEvents.isEmpty()) "— пусто" else recentEvents.joinToString("\n")}
        """.trimIndent()
    }

    internal fun applyResult(root: File, parsed: JSONObject, now: Long): String {
        var stored = 0
        var thought = ""

        val facts = parsed.optJSONArray("facts") ?: JSONArray()
        for (i in 0 until facts.length()) {
            if (stored >= MAX_FACTS) break
            val item = facts.optJSONObject(i) ?: continue
            val text = SecretRedactor.redactText(item.optString("text")).trim().take(MAX_TEXT)
            if (text.length < 5) continue
            // The reflection store already owns provenance, dedupe, confirmation counting and
            // eviction, so a nightly conclusion is written exactly like any other conclusion of
            // hers: with sources verified against the journal and an honest status.
            val candidate = JSONObject()
                .put("text", text)
                .put("confidence", item.optDouble("confidence", 0.8))
                .put("source_ids", item.optJSONArray("source_ids") ?: JSONArray())
            if (ReflectionPass.store(root, candidate, now)) stored++
        }

        val candidate = parsed.optString("thought").trim()
        if (candidate.isNotBlank()) {
            thought = SecretRedactor.redactText(candidate).take(MAX_TEXT)
            // Bypasses the routine cadence: this is the nightly entry, not an unprompted thought.
            runCatching {
                Diary.append(root, thought, "night_audit", null, "thought", bypassCadence = true)
            }
        }
        return "фактов: $stored, вывод: " + if (thought.isBlank()) "нет" else "есть"
    }
}
