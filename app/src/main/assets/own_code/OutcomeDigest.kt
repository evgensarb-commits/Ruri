package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Small, verifiable outcome summary built only from the local append-only event log.
 * It deliberately reports observations, not model interpretations.
 */
object OutcomeDigest {
    private const val L0_PATH = "memory/L0_raw.jsonl"
    private const val STATE_PATH = "memory/L4_state.json"
    private const val MAX_FAILURES = 5

    private val failureTypes = setOf(
        "model_error", "nsfw_refusal", "thinker_error"
    )

    private fun readEvents(root: File): List<JSONObject> =
        FileManager.readLastLines(root, L0_PATH, maxLines = 800, maxBytes = 2 * 1024 * 1024)
            .mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }

    private fun data(event: JSONObject): JSONObject = event.optJSONObject("data") ?: JSONObject()

    private fun value(event: JSONObject, key: String): Any? =
        if (event.has(key)) event.opt(key) else data(event).opt(key)

    private fun string(event: JSONObject, key: String): String =
        value(event, key)?.let { if (it == JSONObject.NULL) "" else it.toString() }.orEmpty()

    private fun timestamp(event: JSONObject): Long =
        event.optLong("ts", event.optLong("timestamp", 0L))

    private fun isFailure(event: JSONObject): Boolean {
        val type = event.optString("type")
        if (type == "tool_result") return string(event, "ok").equals("false", true)
        return type in failureTypes
    }

    private fun failureLine(event: JSONObject): String {
        val type = event.optString("type", "failure")
        val action = string(event, "action").takeIf { it.isNotBlank() }
        val route = string(event, "route").takeIf { it.isNotBlank() }
        val details = sequenceOf("text", "snippet", "message", "reason", "error")
            .map { string(event, it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return buildString {
            append("- ").append(type)
            if (action != null) append(" / ").append(action)
            if (route != null) append(" / ").append(route)
            if (details.isNotBlank()) append(": ").append(SecretRedactor.redactText(details).take(220))
        }
    }

    /**
     * Returns the events of the current turn.
     *
     * The turn starts after the last Commander message, or after a later autonomous `wake`, and
     * ends where the last Ruri reply closed it. A turn is still open while events follow that
     * reply or while no reply exists yet; then it runs to the end of the journal. The open case is
     * the normal one for [verifyClaims]: it runs after this turn's tool results were appended but
     * before the reply is written, so the previous reply must not hide the current turn.
     */
    private fun currentTurnEvents(events: List<JSONObject>): List<JSONObject> {
        val replyIndex = events.indexOfLast {
            it.optString("type") == "message" && it.optString("who") == "ruri"
        }
        val turnIsOpen = replyIndex < 0 || replyIndex < events.lastIndex
        val commanderIndex = events.indexOfLast {
            it.optString("type") == "message" && it.optString("who") == "commander"
        }
        val wakeIndex = events.indexOfLast { it.optString("type") == "wake" }
        // A Commander message after the last reply is an open chat turn: everything from it on
        // belongs to that turn, even if an autonomous wake was appended in between. Only when
        // there is no open chat turn (the last reply is not older than the Commander message) may
        // a later wake start a fresh autonomous turn.
        val openChatTurn = commanderIndex > replyIndex
        val start = when {
            openChatTurn -> commanderIndex + 1
            wakeIndex > commanderIndex -> wakeIndex + 1
            else -> commanderIndex + 1
        }
        val end = if (turnIsOpen) events.size else replyIndex
        return if (end > start) events.subList(start, end) else emptyList()
    }

    /** Returns a compact diagnostic section for the next system prompt or self_check. */
    fun build(root: File): String {
        val events = readEvents(root)
        val failures = events.asReversed().filter(::isFailure).take(MAX_FAILURES)
        val replyIndex = events.indexOfLast {
            it.optString("type") == "message" && it.optString("who") == "ruri"
        }
        val previousReply = events.getOrNull(replyIndex)
        // build() reports the turn that ended with the last reply, so it asks the helper for the
        // slice before that reply: inside the slice the turn is still open.
        val turnEvents =
            if (replyIndex >= 0) currentTurnEvents(events.subList(0, replyIndex)) else emptyList()
        val toolResults = turnEvents.filter { it.optString("type") == "tool_result" }
        val successfulTools = toolResults.count { string(it, "ok").equals("true", true) }
        val failedTools = toolResults.size - successfulTools
        val correction = runCatching {
            JSONObject(FileManager.read(root, STATE_PATH)).optJSONObject("pending_correction")
        }.getOrNull()

        return buildString {
            append("=== ИТОГИ И ПРОВЕРЯЕМОСТЬ ПРЕДЫДУЩЕГО ХОДА ===\n")
            if (previousReply == null) {
                append("Предыдущий ответ: ещё не записан.\n")
            } else {
                append("Последний ответ: id=").append(previousReply.optString("id", "—"))
                    .append(", ts=").append(timestamp(previousReply))
                    .append("; инструменты ok=").append(successfulTools)
                    .append(", failed=").append(failedTools)
                    .append(".\n")
            }
            append("Последние ошибки L0 (не более пяти):\n")
            if (failures.isEmpty()) append("- не найдено\n")
            else failures.forEach { append(failureLine(it)).append('\n') }
            if (correction != null) {
                append("ОБЯЗАТЕЛЬНОЕ ИСПРАВЛЕНИЕ ПРЕДЫДУЩЕГО УТВЕРЖДЕНИЯ: ")
                    .append(SecretRedactor.redactText(correction.optString("message")).take(500))
                    .append('\n')
            }
            append("Не заявляй о том, чего у тебя нет. Поиск, чтение документов и просмотр изображений — только если в этом ходе соответствующий инструмент действительно вернул результат.")
        }
    }

    /** Call after adding build(root) to a prompt: the correction is then shown exactly once. */
    fun clearPresentedCorrection(root: File) {
        runCatching {
            FileManager.updateL4State(root) { state -> state.remove("pending_correction") }
        }
    }

    /**
     * Does the reply itself report that this [category] failed?
     *
     * The claim regexes match past-tense verbs ("поискала", "прочитала") even when the sentence is
     * an honest failure report ("поискала, но web_search вернул ошибку, ничего не нашла"). Such a
     * report is exactly what we want, so its claim must not be flagged. This is a deliberately
     * conservative phrase heuristic: only the category whose marker appears is suppressed, and all
     * other categories are still checked.
     *
     * Limitation (accepted on purpose): a generic marker such as "не удалось" can refer to a
     * different step than the claimed one, and would then suppress that category too. False
     * accusations are worse than a missed nudge, so this errs toward silence. To keep a genuine
     * finding from being silenced by a later, unrelated failure ("поискала и нашла, но открыть не
     * удалось"), a search claim that also states a positive find is not suppressed.
     */
    internal fun failureMentioned(lower: String, category: String): Boolean {
        val markers = when (category) {
            "search" -> listOf(
                "не нашла", "ничего не нашла", "не удалось", "не сработал", "вернул ошибку", "ошибка"
            )
            "read" -> listOf(
                "не прочитала", "не удалось прочитать", "не сработал", "вернул ошибку", "не открылся"
            )
            "vision" -> listOf(
                "не увидела", "не удалось посмотреть", "не сработал", "не получилось"
            )
            else -> emptyList()
        }
        if (markers.none { lower.contains(it) }) return false
        if (category == "search" && foundSomething(lower)) return false
        return true
    }

    /** A positive find ("поискала и нашла"), ignoring its negated form "не нашла". */
    private fun foundSomething(lower: String): Boolean {
        val withoutNegated = lower
            .replace("ничего не нашла", "")
            .replace("не нашла", "")
            .replace("ничего не нашёл", "")
            .replace("не нашёл", "")
        return Regex("наш(ла|ёл|ел)").containsMatchIn(withoutNegated)
    }

    /**
     * Compares a capability claim with what the journal shows actually happened in this turn.
     *
     * `read_url`, `read_document`, `look_at_image` and `web_search` are live tools, so a claim of
     * searching, reading or looking is a mismatch only when the corresponding `tool_result`
     * inside the current turn did not succeed. A successful search is an honest basis for
     * reporting findings; a failed or absent one is not — unless the reply itself says the step
     * failed (see [failureMentioned]), in which case it is an honest report, not a lie.
     */
    fun verifyClaims(root: File, reply: String): JSONObject? {
        val lower = reply.lowercase()
        val claimsSearch = Regex("(поискал|поискала|поиcкал|поиcкала|искал в интернете|искала в интернете|наш[её]л в интернете|нашла в интернете|по результатам поиска)")
            .containsMatchIn(lower)
        val claimsRead = Regex("(прочитал|прочитала|изучил|изучила|ознакомился|ознакомилась) (файл|документ|страниц|стать|содержим)")
            .containsMatchIn(lower)
        val claimsVision = Regex("(на фото|на изображении|на картинке|вижу на снимке|увидел на снимке|увидела на снимке)")
            .containsMatchIn(lower)
        if (!claimsSearch && !claimsRead && !claimsVision) return null

        val successful = currentTurnEvents(readEvents(root))
            .filter { it.optString("type") == "tool_result" && string(it, "ok").equals("true", true) }
            .map { string(it, "action") }
            .filter { it.isNotBlank() }
            .toSet()

        val mismatches = mutableListOf<String>()
        if (claimsSearch && "web_search" !in successful && !failureMentioned(lower, "search")) {
            mismatches += "Ответ утверждал, что поиск выполнен, но в этом ходе web_search не вернул результатов. Рассказывай о находках только после успешного поиска и не выдумывай их."
        }
        if (claimsRead && "read_document" !in successful && "read_url" !in successful &&
            !failureMentioned(lower, "read")) {
            mismatches += "Ответ утверждал, что документ или страница прочитаны, но в этом ходе ни один инструмент чтения не вернул текст. Читай только то, что реально пришло от read_document или read_url, и не описывай содержимое, которого не получала."
        }
        if (claimsVision && "look_at_image" !in successful && !failureMentioned(lower, "vision")) {
            mismatches += "Ответ утверждал, что изображение просмотрено, но в этом ходе look_at_image не вернул описание. Не описывай изображение, которого не видела."
        }
        if (mismatches.isEmpty()) return null

        val correction = JSONObject()
            .put("message", mismatches.joinToString(" "))
            .put("claims", JSONArray().apply {
                if (claimsSearch) put("search")
                if (claimsRead) put("read")
                if (claimsVision) put("vision")
            })
            .put("recorded_at", System.currentTimeMillis())
        FileManager.updateL4State(root) { state -> state.put("pending_correction", correction) }
        FileManager.appendEvent(root, JSONObject()
            .put("type", "claim_mismatch")
            .put("snippet", SecretRedactor.redactText(reply).take(240))
            .put("mismatch_count", mismatches.size)
            .put("ts", System.currentTimeMillis()))
        return correction
    }
}
