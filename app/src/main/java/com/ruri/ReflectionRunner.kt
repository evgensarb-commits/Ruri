package com.ruri

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Runs [ReflectionPass] against a real model.
 *
 * The separation matters: the pass enforces the budget and the provenance rule, this object only
 * supplies meaning. That way a future model change cannot quietly remove the limits.
 */
object ReflectionRunner {

    private const val STATE_KEY = "last_reflection_at"
    private const val COMPLETED_DAY_KEY = "last_reflection_day"
    private const val ATTEMPT_KEY = "last_reflection_attempt_at"
    private const val AUDIT_HOUR = 4
    private const val RETRY_GAP_MS = 10L * 60L * 1000L
    private const val MAX_PASSES_PER_WAKE = 8

    internal fun auditDayKey(now: Long): String {
        val calendar = java.util.Calendar.getInstance().apply { timeInMillis = now }
        return "%04d-%03d".format(
            java.util.Locale.ROOT,
            calendar.get(java.util.Calendar.YEAR),
            calendar.get(java.util.Calendar.DAY_OF_YEAR)
        )
    }

    internal fun isNightAuditDue(
        now: Long,
        lastCompletedDay: String,
        lastAttemptAt: Long,
        hasBacklog: Boolean
    ): Boolean {
        if (!hasBacklog) return false
        val calendar = java.util.Calendar.getInstance().apply { timeInMillis = now }
        if (calendar.get(java.util.Calendar.HOUR_OF_DAY) < AUDIT_HOUR) return false
        if (lastCompletedDay == auditDayKey(now)) return false
        if (lastAttemptAt > 0L && now - lastAttemptAt < RETRY_GAP_MS) return false
        return true
    }

    /** A single nightly audit window opens at 04:00 local time and stays open until caught up. */
    fun isDue(root: java.io.File, now: Long = System.currentTimeMillis()): Boolean {
        val state = runCatching {
            JSONObject(FileManager.read(root, "memory/L4_state.json"))
        }.getOrElse { JSONObject() }
        return isNightAuditDue(
            now = now,
            lastCompletedDay = state.optString(COMPLETED_DAY_KEY),
            lastAttemptAt = state.optLong(ATTEMPT_KEY, 0L),
            hasBacklog = ReflectionPass.cursor(root) < RawLog.sizeBytes(root)
        )
    }

    fun runIfDue(context: Context) {
        val root = context.filesDir
        if (!isDue(root)) return
        // One wake can make several bounded passes so the full journal accumulated since the
        // previous night is audited, not just the first 60 events. A provider failure leaves the
        // cursor unchanged and stops this batch; the next scheduled wake retries it.
        repeat(MAX_PASSES_PER_WAKE) {
            val before = ReflectionPass.cursor(root)
            val result = run(context, root) ?: return
            val after = ReflectionPass.cursor(root)
            if (after <= before || after >= RawLog.sizeBytes(root)) return
            if (result.readEvents == 0) return
        }
    }

    /**
     * One bounded pass. Returns null when local model configuration is unavailable. A provider
     * failure is represented by ReflectionPass without advancing the durable cursor.
     */
    fun run(context: Context, root: java.io.File): ReflectionPass.PassResult? {
        val config = runCatching { JSONObject(SecretStore.readRuntimeConfig(root)) }.getOrNull()
            ?: return null
        val models = config.optJSONArray("models") ?: return null
        val apiKey = Route.apiKey(root)
        if (apiKey.isBlank() || models.length() == 0) return null

        val result = ReflectionPass.run(root) { window ->
            val prompt = buildPrompt(window)
            val raw = request(root, apiKey, prompt)
                ?: throw IllegalStateException("reflection provider request failed")
            parseCandidates(raw)
        }
        runCatching {
            val now = System.currentTimeMillis()
            val cursor = ReflectionPass.cursor(root)
            val caughtUp = cursor >= RawLog.sizeBytes(root)
            FileManager.updateL4State(root) { state ->
                state.put(STATE_KEY, now).put(ATTEMPT_KEY, now)
                if (caughtUp) state.put(COMPLETED_DAY_KEY, auditDayKey(now))
            }
        }
        return result
    }

    private fun buildPrompt(window: List<RawLog.Entry>): String {
        val journal = StringBuilder()
        for (entry in window) journal.append(RawLog.describe(entry, 260)).append('\n')
        return """
            Ты читаешь свой собственный сырой журнал и выводишь из него устойчивые утверждения.

            ЖУРНАЛ (это факты о том, что произошло):
            $journal

            ЗАДАЧА. Это полный ежедневный аудит моей жизни. Найди устойчивые факты обо мне,
            собственных переживаниях, изменениях характера, интересах, целях и опыте; отдельно —
            важные устойчивые договорённости и контекст отношений с Командиром. Не своди всё к
            профилю Командира. Не записывай разовые просьбы разбудить, напомнить, расписания и
            короткие TODO как долговременные факты: они остаются событиями/напоминаниями, не
            становятся чертами личности или биографией. Не пересказывай журнал и не выдумывай.

            ФОРМАТ. Верни ровно JSON-объект, без текста вокруг:
            {"candidates":[{"text":"...","category":"...","source_ids":["id1","id2"],"confidence":0.7}]}

            ПРАВИЛА, НАРУШАТЬ НЕЛЬЗЯ:
            - В source_ids указывай ТОЛЬКО идентификаторы из журнала выше, те записи, на которых
              реально основано утверждение. Придуманный идентификатор будет отброшен, и вывод
              сохранится как предположение, а не как факт.
            - Если оснований нет — не возвращай кандидата вообще.
            - Одно утверждение — одна мысль, до 300 символов.
            - Уже известное повторно не выводи: дубли будут схлопнуты.
            - За один проход верни не более 8 кандидатов: сначала самые важные и устойчивые.
        """.trimIndent()
    }

    private fun request(root: java.io.File, apiKey: String, prompt: String): String? {
        val messages = JSONArray().put(
            JSONObject().put("role", "user").put("content", prompt)
        )
        return when (val result = Transport.chat(
            messages = messages,
            apiKey = apiKey,
            maxTokens = 900,
            modelId = Route.model(root),
            baseUrl = Route.baseUrl(root)
        )) {
            is Transport.Result.Success -> result.reply
            is Transport.Result.Failure -> {
                Log.w("Ruri", "Reflection model call failed: ${result.kind}")
                null
            }
        }
    }

    /** Accepts a fenced or bare object; anything unparsable yields no candidates rather than noise. */
    internal fun parseCandidates(raw: String): List<JSONObject> {
        val trimmed = raw.trim()
        val fenced = Regex("(?is)```(?:json)?\\s*(\\{.*\\})\\s*```").find(trimmed)
        val jsonText = fenced?.groupValues?.get(1)
            ?: trimmed.takeIf { it.startsWith("{") && it.endsWith("}") }
            ?: return emptyList()
        val parsed = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val array = parsed.optJSONArray("candidates") ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("text").trim().length < 5) continue
            out.add(item)
        }
        return out
    }
}
