package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Native model gateway. The WebView never sends provider requests directly, and there is
 * exactly one provider: Routeway's Gemma MeroMero (see [Route]).
 *
 * A turn makes a single attempt. When it fails, the delay until the next attempt is
 * persisted by [CommanderReplyQueue] — ten seconds for transient failures, no automatic
 * retry at all for terminal ones, which wait for the «ПОВТОРИТЬ» button in the chat.
 */
object ChatEngine {
    const val OFFLINE_REPLY = "Связи нет. Отвечу, когда она вернётся."

    /** Bound on tool round-trips in one turn: a confused model must not loop forever. */
    private const val MAX_TOOL_HOPS = 8

    /**
     * Tool output injected back into the context, in characters, for every tool except
     * `read_document` (which uses [DOCUMENT_RESULT_LIMIT]).
     *
     * Must stay above DocReader.PAGE_CHARS. It used to be 4000 against a 6000-character page, so
     * every document page was cut and its trailing "[ПРОДОЛЖЕНИЕ: page=N]" marker was cut with
     * it. She could not see that a next page existed, so she never asked for one.
     */
    private const val TOOL_RESULT_LIMIT = 9000

    /**
     * Tool output limit for `read_document`, in characters.
     *
     * A document page is 6000 characters, so the shared 9000-character limit delivered only
     * about one and a half pages, and a long file reached her cut mid-text. Documents alone get
     * this larger budget; the automatic whole-document read below is capped to fit inside it.
     */
    internal const val DOCUMENT_RESULT_LIMIT = 18_000

    /**
     * A long document is walked in one go, up to this many pages.
     *
     * Paired with the character budget below: 25 pages × 6000 chars would be 150k, so the
     * character cap is what actually stops a runaway file. Keeping these two consistent matters
     * — an earlier pair (40 pages against 24k chars) silently cut documents at four pages while
     * claiming a much larger limit.
     */
    private const val MAX_AUTO_PAGES = 25

    /** Total characters of document text handed over in one turn (~30 pages of prose). */
    private const val MAX_AUTO_CHARS = 120_000

    @Volatile private var lastFinalMessageId: String? = null
    private val responseLock = Any()

    internal class ModelRequestFailure(
        message: String,
        val retryAfterMs: Long = 0L,
        val failureKind: String = "provider"
    ) : IllegalStateException(message)

    fun respond(root: File, commanderMessageId: String? = null, batteryPercent: Int = 50): String = synchronized(responseLock) {
        lastFinalMessageId = null
        var queueHead = CommanderReplyQueue.firstPending(root)
        while (queueHead != null) {
            val headId = queueHead.optString("message_id")
            if (Tombstone.isDeleted(root, headId)) {
                CommanderReplyQueue.markDeleted(root, headId)
                queueHead = CommanderReplyQueue.firstPending(root)
                continue
            }
            val saved = findSavedReply(root, headId)
            if (saved != null) {
                CommanderReplyQueue.markAnswered(root, headId, saved.first)
                updateLastSeenCommander(root, headId)
                OfflineQueue.clear(root)
                queueHead = CommanderReplyQueue.firstPending(root)
                continue
            }
            break
        }
        val requestedId = commanderMessageId?.takeIf { it.isNotBlank() }
        if (queueHead != null) {
            val headId = queueHead.optString("message_id")
            if (requestedId != null && requestedId != headId) {
                val delay = CommanderReplyQueue.nextDelayMs(root) ?: 1_000L
                throw ModelRequestFailure(
                    "Перед этим сообщением в очереди есть более раннее сообщение Командира",
                    delay.coerceAtLeast(1_000L),
                    "queued"
                )
            }
            val kind = queueHead.optString("last_error_kind", "queued")
            if (queueHead.optBoolean("manual_retry", false)) {
                throw ModelRequestFailure(
                    RetryPolicy.explain(kind),
                    0L,
                    kind.ifBlank { "queued" }
                )
            }
            val delay = queueHead.optLong("next_attempt_at", 0L) - System.currentTimeMillis()
            if (delay > 0L) {
                throw ModelRequestFailure(
                    "Повторная попытка запланирована через ${(delay / 1000L).coerceAtLeast(1L)} с",
                    delay,
                    kind.ifBlank { "queued" }
                )
            }
        }
        val targetId = queueHead?.optString("message_id")?.takeIf { it.isNotBlank() }
            ?: requestedId ?: latestCommanderMessageId(root)
        if (!targetId.isNullOrBlank()) {
            // Mark presence as soon as the incoming message is known, not after model success.
            // The life worker and autonomous Thinker may run before this reply is persisted.
            updateLastSeenCommander(root, targetId)
            findSavedReply(root, targetId)?.let { (id, text) ->
                lastFinalMessageId = id
                CommanderReplyQueue.markAnswered(root, targetId, id)
                updateLastSeenCommander(root, targetId)
                OfflineQueue.clear(root)
                return@synchronized text
            }
            CommanderReplyQueue.recordAttempt(root, targetId)
        }
        setTurnInFlight(root, true)
        try {
            return@synchronized respondInternal(root, targetId, batteryPercent)
        } catch (e: Exception) {
            // A pre-flight "not due yet" is not a provider failure. Recording it rewrote
            // last_error_kind with the label "queued" and pushed next_attempt_at forward, so
            // merely reopening the app replaced the real error and delayed the retry.
            val failure = e as? ModelRequestFailure
            if (failure?.failureKind == "queued") throw e
            if (!targetId.isNullOrBlank()) {
                val retryAfter = (e as? ModelRequestFailure)?.retryAfterMs ?: 0L
                val kind = (e as? ModelRequestFailure)?.failureKind ?: "unexpected"
                CommanderReplyQueue.recordFailure(root, targetId, kind, retryAfter)
                OfflineQueue.markPending(root, targetId)
            }
            throw e
        } finally {
            setTurnInFlight(root, false)
            // A stale question would make the next turn use the previous budget and directive.
            turnCommanderText = null
        }
    }

    // ---------------------------------------------------------------- one turn

    private fun respondInternal(root: File, commanderMessageId: String?, batteryPercent: Int): String {
        val apiKey = Route.apiKey(root)
        if (apiKey.isBlank()) {
            val detail = "ключ Routeway не задан"
            recordDiagnostic(root, "no_key", null, detail, JSONArray())
            OfflineQueue.markPending(root)
            throw ModelRequestFailure(RetryPolicy.explain("no_key"), 0L, "no_key")
        }
        Route.unconfiguredProvider(root)?.let { provider ->
            // Ascertainable problem, not a transient one: explain it instead of sending a request
            // the provider would reject with an unclear 400/404.
            val detail = "$provider выбран, но модель не задана"
            recordDiagnostic(root, "config", null, detail, JSONArray())
            throw ModelRequestFailure(
                "Выбран $provider, но идентификатор модели не задан. " +
                    "Открой «Настройки» → «Модель» и вставь точный id из каталога $provider.",
                0L,
                "config"
            )
        }
        // The Android network flag is a hint, not a verdict. It says the active network claims
        // the INTERNET capability — under a VPN, or during a tunnel handover, that claim is
        // routinely absent while the internet works fine. Refusing to send the request on that
        // basis is what produced "нет сети" with a live connection, and it was terminal, so nothing
        // ever retried. The request itself now decides: it either connects or it does not.

        // Resolve once, while the id is known, so every later reader in this turn agrees.
        turnCommanderText = commanderTextFor(root, commanderMessageId)
        val messages = buildMessages(root, commanderMessageId, batteryPercent)
        if (!hasFullMemoryContext(messages, root)) {
            // A damaged or empty memory layer is worth recording, but it must never be the reason
            // the Commander gets no answer: she can still reply from what the prompt does carry.
            recordDiagnostic(root, "memory_incomplete", null,
                "в контексте нет обязательных слоёв L0-L3", JSONArray())
        }
        val safeMessages = providerMessagesWithFullMemory(messages) ?: messages

        // The newest Commander message decides the answer length. Read it here, in the
        // request path, so the budget is available before the call.
        val commanderText = FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 1000)
            .asReversed().asSequence().mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" }
            ?.optString("text").orEmpty()

        val result = Transport.chat(
            safeMessages, apiKey, ChatStyle.replyBudget(root, commanderText),
            Route.model(root), Route.baseUrl(root)
        )
        when (result) {
            is Transport.Result.Success -> {
                recordDiagnostic(root, "ok", result.httpStatus, "", result.stages)
                runCatching { RouteMeta.recordAttempt(root, Route.providerId(root)) }
                runCatching { RouteMeta.recordHttpStatus(root, Route.providerId(root), result.httpStatus) }
                return finishTurn(root, result.reply, commanderMessageId, batteryPercent)
            }

            is Transport.Result.Failure -> {
                var kind = result.kind
                var detail = result.detail
                // A transient network failure stays transient even when the route needs a VPN.
                // Reclassifying it as terminal "no VPN" from the Android flag turned a momentary
                // hiccup into a message parked forever, and it also silently stopped the ten-second
                // retry. The provider answer alone decides whether the route is reachable.
                recordDiagnostic(root, kind, result.httpStatus, detail, result.stages)
                runCatching { RouteMeta.recordAttempt(root, Route.providerId(root)) }
                if (result.httpStatus != null) {
                    runCatching { RouteMeta.recordHttpStatus(root, Route.providerId(root), result.httpStatus!!) }
                }
                runCatching { RouteMeta.recordFailure(root, Route.providerId(root), kind, Task.CHAT) }
                OfflineQueue.markPending(root)
                throw ModelRequestFailure(
                    RetryPolicy.explain(kind, result.httpStatus, detail),
                    if (RetryPolicy.isRetryable(kind)) RetryPolicy.AUTO_RETRY_DELAY_MS else 0L,
                    kind
                )
            }
        }
    }

    /** Cleans the raw provider answer and stores it as Ruri's chat message. */
    private fun finishTurn(
        root: File,
        rawReply: String,
        commanderMessageId: String?,
        batteryPercent: Int = 50
    ): String {
        val (replyWithoutDecision, _) = EmotionEngine.parseInitiativeDecision(rawReply)
        val (withoutEmotion, emotionDelta) = EmotionEngine.parseAndStrip(replyWithoutDecision)
        if (emotionDelta == null && EmotionEngine.hadDeltaMarker(replyWithoutDecision)) {
            // The line is gone from the visible answer either way, but the numbers were lost.
            // Record it, so a format she cannot write is visible instead of silently ignored.
            FileManager.appendEvent(root, JSONObject()
                .put("type", "emotion_delta_unreadable")
                .put("source", "chat")
                .put("ts", System.currentTimeMillis()))
        }
        val emotion = if (emotionDelta != null) EmotionEngine.applyDelta(root, emotionDelta, "chat") else null

        // A tool request must be executed, not published. Previously the chat path only stripped
        // the JSON, so the tool call vanished and the answer became "(не смогла сформулировать
        // ответ)" — she silently lost the ability to read documents, pages and images.
        val (cleanReply, diaryTexts, toolRequests) = ToolLoop.stripActions(withoutEmotion)
        diaryTexts.forEach { routeChatDiaryAction(root, it, emotion) }

        val resolved = if (toolRequests.isNotEmpty()) {
            runToolRequests(root, withoutEmotion, toolRequests, emotion, commanderMessageId, batteryPercent)
        } else {
            resolveChatReply(cleanReply, diaryTexts.firstOrNull().orEmpty())
        }

        val reply = resolved
        if (recordAdultRefusal(
                root = root,
                routeId = Route.providerId(root),
                task = Task.CHAT,
                commanderText = currentCommanderText(root),
                reply = reply,
                diagnostic = JSONObject()
            )
        ) {
            throw ModelRequestFailure(RetryPolicy.explain("refusal"), 0L, "refusal")
        }

        runCatching { RouteMeta.recordSuccess(root, Route.providerId(root), Task.CHAT) }
        runCatching { OutcomeDigest.verifyClaims(root, reply) }
        val savedId = appendFinalReply(root, reply, emotion, null, Route.modelLabel(root), commanderMessageId)
        runCatching { BackupPolicy.checkpointState(root) }
        runCatching { OfflineQueue.clear(root) }
        lastFinalMessageId = savedId
        return reply
    }

    /**
     * Executes the tools she asked for, feeds the results back, and returns the final prose.
     *
     * Each round trip is bounded: a broken model could otherwise ask for tool after tool and
     * never answer. If the follow-up produces another tool request the loop continues, but the
     * hop count keeps it finite.
     */
    /** Test-only seam: exercises the remember-fact rules without a provider call. */
    internal fun rememberFactForTest(root: File, text: String): String = rememberFact(root, text)

    /**
     * Reads the rest of a document automatically.
     *
     * Paging existed, but only as an instruction: she had to notice the marker and ask for the
     * next page herself, and in practice she never did. Waiting for a model to remember a
     * protocol is a fragile design when the app already knows what page comes next. This walks
     * the document to the end, within one budget, and hands her the complete text once.
     *
     * Returns the joined text plus how many pages were read.
     */
    internal fun readWholeDocument(
        root: File,
        name: String,
        startPage: Int = 0,
        maxPages: Int = MAX_AUTO_PAGES,
        maxChars: Int = MAX_AUTO_CHARS
    ): Pair<String, Int> {
        val builder = StringBuilder()
        var page = startPage.coerceAtLeast(0)
        var read = 0
        var lastNote = ""
        // Distinguish "ran out of document" from "ran out of budget": only the second may be
        // reported as incomplete, otherwise a fully read file looks truncated.
        var reachedEnd = false
        var hitBudget = false
        while (read < maxPages) {
            if (builder.length >= maxChars) { hitBudget = true; break }
            val (ok, text) = DocReader.read(root, name, page)
            if (!ok) {
                if (read == 0) return text to 0
                lastNote = "\n[ЧТЕНИЕ ОСТАНОВЛЕНО: $text]"
                break
            }
            read++
            // Drop the per-page header and the trailing marker; the caller reports progress.
            val withoutHeader = if (text.contains('\n')) text.substringAfter('\n') else text
            val body = withoutHeader
                .substringBefore("\n[ПРОДОЛЖЕНИЕ")
                .substringBefore("\n[КОНЕЦ ДОКУМЕНТА]")
            builder.append(body.trim()).append("\n\n")
            val next = Regex("\\[ПРОДОЛЖЕНИЕ:.*?page=(\\d+)\\]").find(text)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (next == null || next <= page) { reachedEnd = true; break }
            page = next
        }
        if (!reachedEnd && !hitBudget) hitBudget = read >= maxPages
        val more = when {
            lastNote.isNotBlank() -> lastNote
            hitBudget && !reachedEnd ->
                "\n[ПРОЧИТАНО $read страниц, дальше текст слишком велик для одного ответа. " +
                    "Спроси конкретное место или открой следующую страницу через read_document page=$page.]"
            else -> "\n[ДОКУМЕНТ ПРОЧИТАН ЦЕЛИКОМ: $read стр.]"
        }
        return (builder.toString().trimEnd() + more) to read
    }

    /**
     * Truncates a tool result without losing what tells her there is more.
     *
     * Two things must survive any cut: the paging marker (`[ПРОДОЛЖЕНИЕ: ... page=N]`,
     * `[КОНЕЦ ДОКУМЕНТА]`, the raw-journal cursor) and an honest note that the middle was
     * dropped. Silently cutting text made her believe a partial page was the whole document.
     *
     * The default is the shared limit; callers pass [resultLimitFor] so a document result gets
     * its larger budget and every other action keeps [TOOL_RESULT_LIMIT].
     */
    internal fun trimKeepingMarker(text: String, limit: Int = TOOL_RESULT_LIMIT): String {
        if (text.length <= limit) return text
        // Preserve every trailing bracket line: that is where continuation lives.
        val tailLines = ArrayList<String>()
        val lines = text.lines()
        for (line in lines.asReversed()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) break
            tailLines.add(0, trimmed)
        }
        // Also keep the "next offset" sentence the raw journal emits on its first line.
        val headNote = lines.firstOrNull { it.contains("после_смещения") || it.contains("Следующий") }
            ?.take(200)
        val tail = if (tailLines.isEmpty()) "" else "\n" + tailLines.joinToString("\n")
        val head = if (headNote.isNullOrBlank()) "" else headNote + "\n"
        val reserved = head.length + tail.length + 80
        val room = (limit - reserved).coerceAtLeast(200)
        val body = text.take(room)
        val dropped = text.length - body.length
        return head + body +
            "\n[ТЕКСТ ОБРЕЗАН: пропущено $dropped символов из ${text.length}. " +
            "Это не весь ответ инструмента; если нужен остаток — запроси следующую страницу.]" +
            tail
    }

    /** The delivery budget for one tool action: documents get more room than everything else. */
    internal fun resultLimitFor(action: String): Int =
        if (action == "read_document") DOCUMENT_RESULT_LIMIT else TOOL_RESULT_LIMIT

    private fun runToolRequests(
        root: File,
        initialReply: String,
        requests: List<JSONObject>,
        emotion: JSONObject?,
        commanderMessageId: String?,
        batteryPercent: Int = 50
    ): String {
        val messages = buildMessages(root, commanderMessageId, batteryPercent)
        var current = initialReply
        var hops = 0
        // The model often answers with prose plus a JSON block. parseAction() only accepts a
        // bare object, so relying on it alone would drop the request it already made. The queue
        // from stripActions() is the source of truth for the first hop.
        var queued: List<JSONObject> = requests
        // A rejected action earns one explicit explanation and one retry, not a silent placeholder.
        // A model that still cannot fix it falls through to the ordinary reply path.
        var rejectionFeedbackSent = false
        while (hops < MAX_TOOL_HOPS) {
            // On every hop, not just the first: `parseAction` accepts only a bare object, so a
            // model that answers with prose plus a JSON block had its request dropped from hop 2
            // onward and was never even told the request was ignored.
            val fromProse = ToolLoop.stripActions(current).third
            // A request the parser refuses is still a request: keep the raw candidates so the
            // model can be told exactly what was wrong instead of silently receiving prose.
            val queuedValid = if (hops == 0) queued.firstOrNull {
                ChatEngine.parseAction(it.toString()) != null
            } else null
            val proseValid = fromProse.firstOrNull { ChatEngine.parseAction(it.toString()) != null }
            val action = queuedValid ?: proseValid ?: parseAction(current)
            if (action == null) {
                // There was a recognised tool request, but none of them validates. Tell the model
                // concretely why and ask for one corrected attempt; the flag keeps this from
                // costing more than one extra request.
                val rejected = (if (hops == 0) queued.firstOrNull() else null)
                    ?: fromProse.firstOrNull()
                if (rejected != null && !rejectionFeedbackSent) {
                    rejectionFeedbackSent = true
                    val rejectedName = rejected.optString("action")
                    messages.put(JSONObject().put("role", "user").put("content",
                        "ИНСТРУМЕНТ НЕ ПРИНЯТ $rejectedName: ${invalidActionReason(rejected)}. " +
                            "Исправь параметры и верни действие ещё раз, или ответь обычной прозой."))
                    queued = emptyList()
                    current = requestToolFollowup(
                        model = JSONObject().put("api_key", Route.apiKey(root)),
                        messages = messages,
                        root = root,
                        routeId = Route.providerId(root),
                        task = Task.CHAT,
                        maxTokens = ChatStyle.replyBudget(root, currentCommanderText(root))
                    ) ?: break
                    hops++
                    continue
                }
                break
            }
            val name = action.optString("action")
            val params = JSONObject(action.toString())
            params.remove("action")

            FileManager.appendEvent(root, SecretRedactor.redactEvent(
                JSONObject().put("type", "tool_call").put("action", name).put("params", params)
            ))
            val result = executeTool(root, name, params)
            val safeText = trimKeepingMarker(
                SecretRedactor.redactText(result.second), resultLimitFor(name)
            )
            FileManager.appendEvent(root, SecretRedactor.redactEvent(
                JSONObject().put("type", "tool_result").put("action", name)
                    .put("ok", result.first).put("text", safeText)
            ))

            // Saying a failure plainly matters: an empty result read as success makes her
            // invent content that the tool never returned.
            val status = if (result.first) "РЕЗУЛЬТАТ ИНСТРУМЕНТА" else "ИНСТРУМЕНТ НЕ СРАБОТАЛ"
            messages.put(JSONObject().put("role", "user")
                .put("content", "$status $name:\n$safeText\n\n" +
                    "Ответь обычной прозой по существу. Если инструмент не сработал — скажи " +
                    "об этом честно и не выдумывай содержимое. Не возвращай JSON, если не нужен " +
                    "ещё один инструмент."))
            queued = emptyList()
            current = requestToolFollowup(
                model = JSONObject().put("api_key", Route.apiKey(root)),
                messages = messages,
                root = root,
                routeId = Route.providerId(root),
                task = Task.CHAT,
                maxTokens = ChatStyle.replyBudget(root, currentCommanderText(root))
            ) ?: break
            hops++
        }
        // A hop limit reached on a usable answer is not a failure: she may have answered on the
        // last round trip. Returning the limit error here would throw away a good reply.
        val (cleaned, diaryAgain, leftover) = ToolLoop.stripActions(current)
        diaryAgain.forEach { routeChatDiaryAction(root, it, emotion) }
        if (leftover.isNotEmpty() && hops >= MAX_TOOL_HOPS) {
            // Returning a bare error threw away everything she had already gathered. Ask the
            // model once more, this time with an explicit instruction to answer from what it
            // has: partial truth is worth far more to the Commander than a system message.
            val closing = runCatching {
                val finalMessages = JSONArray(messages.toString())
                finalMessages.put(JSONObject().put("role", "user").put("content",
                    "ЛИМИТ ДЕЙСТВИЙ ИСЧЕРПАН: больше инструментов вызвать нельзя. " +
                    "Ответь сейчас, обычной прозой, используя то, что уже собрано выше. " +
                    "Если чего-то не хватило — прямо скажи, что именно осталось непроверенным. " +
                    "Не возвращай JSON."
                ))
                requestToolFollowup(
                    model = JSONObject().put("api_key", Route.apiKey(root)),
                    messages = finalMessages,
                    root = root,
                    routeId = Route.providerId(root),
                    task = Task.CHAT,
                    maxTokens = ChatStyle.replyBudget(root, currentCommanderText(root))
                )
            }.getOrNull()
            val salvaged = closing?.let { ToolLoop.stripActions(it).first.trim() }.orEmpty()
            if (salvaged.isNotBlank()) return salvaged
        }
        return resolveChatReply(cleaned, diaryAgain.firstOrNull().orEmpty())
    }

    /**
     * The Commander's current question.
     *
     * A fixed one-thousand-line window silently failed on a busy journal, and the consequences
     * were worse than a wrong length: the refusal check received an empty string (so a refusal
     * could be published as a normal answer) and the detailed-answer directive was never issued.
     * Resolved once per turn and then reused, so tool hops do not rescan the journal.
     */
    @Volatile private var turnCommanderText: String? = null

    private fun currentCommanderText(root: File): String =
        turnCommanderText ?: commanderTextFor(root, null).also { turnCommanderText = it }

    internal fun commanderTextFor(root: File, messageId: String?): String {
        if (!messageId.isNullOrBlank()) {
            findEventById(root, messageId)?.let { return it.optString("text") }
        }
        return newestCommanderEvent(root)?.optString("text").orEmpty()
    }

    /** Newest Commander message, found by scanning a tail large enough for a busy journal. */
    internal fun newestCommanderEvent(root: File): JSONObject? =
        FileManager.readLastLines(
            root, "memory/L0_raw.jsonl", maxLines = 12000, maxBytes = 8 * 1024 * 1024
        ).asReversed().asSequence().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" }

    // ---------------------------------------------------------------- context

    /**
     * Builds the provider context: identity, emotions and the four memory layers.
     *
     * The tool protocol is advertised through the [ChatStyle] sections added to the system prompt
     * and through [taskHint] below. Every action named there has a live executor: page reading
     * (`read_url`), documents (`read_document`), images (`look_at_image`), alarms (`set_alarm`,
     * `cancel_alarm`), the task list (`set_task`, `complete_task`) and her goals (`set_goal`,
     * `complete_goal`), her own source code (`read_own_code`), plus her own memory tools.
     */
    internal fun buildMessages(
        root: File,
        commanderMessageId: String?,
        batteryPercent: Int = 50,
        now: Long = System.currentTimeMillis()
    ): JSONArray {
        val character = readJson(root, "core/character.json")
        val priorities = readJson(root, "core/priorities.json")
        val constitution = readJson(root, "core/constitution.json")
        val state = readJson(root, "memory/L4_state.json")
        val selfModel = readJson(root, "memory/self_model.json")
        val facts = readJson(root, "memory/L1_facts.json").optJSONArray("facts") ?: JSONArray()
        val diary = readJson(root, "memory/L2_diary.json").optJSONArray("entries") ?: JSONArray()
        val summary = readJson(root, "memory/L3_summary.json").optString("summary").take(4000)

        val factContext = StringBuilder()
        for (index in maxOf(0, facts.length() - 8) until facts.length()) {
            val fact = facts.optJSONObject(index) ?: continue
            // A rejected claim was deleted on purpose; feeding it back here would resurrect it in
            // every prompt without any of the provenance rules that keep it dead.
            if (fact.optString("status", "asserted") == "rejected") continue
            val value = fact.optString("text").trim()
            if (value.isNotBlank()) {
                factContext.append("- ")
                    .append(agePrefix(fact.optLong("created_at", fact.optLong("updated_at", 0L)), now))
                    .append(value.take(200)).append("\n")
            }
        }
        val diaryContext = StringBuilder()
        for (index in maxOf(0, diary.length() - 3) until diary.length()) {
            val entry = diary.optJSONObject(index) ?: continue
            if (entry.optString("id").isNotBlank() && Tombstone.isDeleted(root, entry.optString("id"))) continue
            val value = entry.optString("text").trim()
            if (value.isNotBlank()) {
                diaryContext.append("- ").append(agePrefix(entry.optLong("ts", 0L), now))
                    .append(value.take(300)).append("\n")
            }
        }
        val bodyEventContext = FileManager.readLastLines(
            root, "memory/L0_raw.jsonl", maxLines = 1200, maxBytes = 1024 * 1024
        ).asReversed().mapNotNull { line ->
            runCatching {
                val event = JSONObject(line)
                val type = event.optString("type")
                if (type.isBlank() || type == "message" || type == "tool_call" || type == "tool_result") null
                else "- $type: " + (event.optString("text").ifBlank { event.optString("reason") }).take(260)
            }.getOrNull()
        }.take(6).asReversed().joinToString("\n")
        val bannedPhrases = character.optJSONArray("banned_phrases") ?: JSONArray()
        // The newest Commander message decides the answer mode: short by default, detailed
        // when explicitly requested, role-play when the switch is on.
        val commanderText = FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 1000)
            .asReversed().asSequence().mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" }
            ?.optString("text").orEmpty()

        val system = "Имя: ${character.optString("name")}; обозначение: ${character.optString("designation")}. " +
            "Личность: ${character.optString("persona")}. " +
            "Непрерывность: ${character.optString("continuity_rules")}. " +
            "Правила речи: ${character.optString("speech_rules")}. " +
            // Framed as a preference: the directive above gives her the real rule.
            "Ориентир по длине из характера (не предел): ${character.optString("length_policy")}. " +
            "Эмоции: ${character.optString("emotions")}. " +
            "Регуляторы характера: ${character.optJSONArray("regulators") ?: JSONArray()}. " +
            "Вход в сообщение придумывай сама, без шаблонов и заготовок. " +
            StyleGuard.repetitiveOpeningNote(root) + " " +
            "Фразы, которые нельзя использовать: ${bannedPhrases}. " +
            Capabilities.bodySection(root) + " " +
            EmotionEngine.promptSection(root) + " " +
            "Не выдумывай факты, отделяй воспоминания от предположений. " +
            "Приоритеты: ${priorities.optString("priority_1", "Жить")}; ${priorities.optString("priority_2", "Любить Командира")}. " +
            "Конституция: ${constitution.optJSONArray("primary_needs") ?: JSONArray()}. " +
            "Дополнительные черты: ${character.optJSONObject("traits") ?: JSONObject()}. " +
            "Состояние: ${state.optString("mood", "собранная")}, энергия ${state.optInt("energy", 5)}, фокус: " +
            "${state.optString("current_focus", selfModel.optString("current_focus"))}. " +
            "Заряд батареи телефона прямо сейчас: $batteryPercent%. " +
            DeviceSensors.timeContext() + " " +
            "Активные цели:\n" + (Tasks.goalLines(root).ifBlank { "- нет\n" }) +
            "Незавершённые задачи:\n" + (Tasks.promptLines(root).ifBlank { "- нет\n" }) +
            ChatStyle.architectureSection() +
            ChatStyle.appearanceForMode(root) +
            ChatStyle.memorySelfServiceSection() +
            taskHint() +
            ownCodeHint(root) +
            ChatStyle.pendingInsightsSection(root) +
            // The ceiling goes into the prompt so she knows her room and decides the length.
            ChatStyle.chatDirective(
                root, commanderText,
                ChatStyle.replyBudget(root, commanderText)
            ) +
            ChatStyle.webReadHint(commanderText) +
            ChatStyle.webSearchHint(commanderText, WebSearch.hasKey(root)) +
            ChatStyle.alarmHint(commanderText) +
            // Only documents here: images are advertised separately, and mixing them meant a
            // markdown file could be listed as a document while an image was not.
            ChatStyle.documentHint(commanderText, DocReader.listDocumentNames(root)) +
            ChatStyle.imageHint(
                commanderText,
                DocReader.listImageNames(root),
                Vision.supportState(root) != false
            ) +
            // "без JSON" used to be absolute, which forbade the EMOTION_DELTA line the emotion
            // section above explicitly allows. The model obeyed the newer, stronger rule and
            // stopped reporting feelings — so the diary of emotions never moved. The exception
            // is now stated instead of left to be guessed.
            "Ты общаешься с Командиром в чате приложения. Отвечай обычной прозой, без " +
            "служебных блоков и без посторонних JSON-объектов. " +
            // Named generically on purpose: a hardcoded list would advertise read_url or
            // read_document even on a turn where nothing offered them, which is its own lie.
            "ИСКЛЮЧЕНИЯ, и только они: действия, перечисленные выше в этом сообщении " +
            "(их может и не быть — вызывай только те, что там есть), и служебная строка " +
            "EMOTION_DELTA в конце, если она нужна. " +
            "Всё остальное — прозой, и служебные строки Командиру не показываются. " +
            "Ниже — ТВОЯ ДОЛГОСРОЧНАЯ ПАМЯТЬ. Это не контекст одного диалога; ты помнишь между сессиями.\n" +
            "ТВОЯ АВТОБИОГРАФИЯ (L3):\n$summary\n" +
            nowLine(now) +
            "ТВОИ ФАКТЫ (L1):\n$factContext\n" +
            pinnedFactsContext(root) +
            "ТВОЙ ДНЕВНИК (L2):\n$diaryContext\n" +
            "ПОСЛЕДНИЕ СОБЫТИЯ ТВОЕГО ТЕЛА (L0):\n$bodyEventContext"

        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        val lines = FileManager.readLastLines(
            root, "memory/L0_raw.jsonl", maxLines = 12000, maxBytes = 8 * 1024 * 1024
        )
        // Mutable: a message found by direct lookup is prepended below.
        val newestFirstHistory = lines.asReversed().mapNotNull { line ->
            try {
                val event = JSONObject(line)
                if (!shouldIncludeInChatHistory(root, event)) return@mapNotNull null
                val text = event.optString("text").trim()
                if (text.isBlank()) return@mapNotNull null
                val role = if (event.optString("who") == "ruri") "assistant" else "user"
                JSONObject().put("role", role).put("content", text)
                    .put("_ruri_event_id", event.optString("id"))
            } catch (_: Exception) { null }
        }.toMutableList()
        var targetPosition = if (commanderMessageId.isNullOrBlank()) 0
            else newestFirstHistory.indexOfFirst { it.optString("_ruri_event_id") == commanderMessageId }

        // The window above is a fixed number of lines, but L0 also records tool traffic, wakes
        // and emotion arithmetic. A message sent seconds ago can therefore already sit outside
        // the window while the reply queue still references it — which produced "Сообщение
        // Командира не найдено в L0" on the first attempt and a successful retry once the next
        // write pushed it back into view. Read the tail directly from the file instead of giving
        // up: an identified message that exists must be used.
        if (targetPosition < 0 && !commanderMessageId.isNullOrBlank()) {
            val direct = findEventById(root, commanderMessageId)
            if (direct != null) {
                val text = direct.optString("text").trim()
                if (text.isNotBlank()) {
                    // Put it at the front: it is the newest thing we know about, and the history
                    // that follows is older by construction.
                    newestFirstHistory.add(0, JSONObject()
                        .put("role", "user")
                        .put("content", text)
                        .put("_ruri_event_id", direct.optString("id")))
                    targetPosition = 0
                }
            }
        }
        if (!commanderMessageId.isNullOrBlank() && targetPosition < 0) {
            throw IllegalStateException("Сообщение Командира не найдено в L0; оно осталось в очереди")
        }
        // Thirty messages in both modes. Fifteen turned out not to be enough for her to hold a
        // long conversation: a busy afternoon fills the window before the topic comes back.
        val historyWindow = 30
        val history = (if (targetPosition >= 0) newestFirstHistory.drop(targetPosition) else newestFirstHistory)
            .take(historyWindow).reversed()
        if (history.isEmpty() || history.last().optString("role") != "user") {
            throw IllegalStateException("Не найдено последнее сообщение командира")
        }
        EmotionEngine.onCommanderMessage(root, history.last().optString("content"),
            history.last().optString("_ruri_event_id"))
        // Associative recall is local and free: it runs on the device and only adds context.
        // Capabilities promises it, so the chat prompt must actually carry it.
        val candidates = runCatching {
            MemoryRetriever.candidates(root, history.last().optString("content"), limit = 20)
        }.getOrDefault(emptyList())
        if (candidates.isNotEmpty()) {
            val listed = candidates.joinToString("\n") { MemoryRetriever.describeCandidate(it) }
            messages.put(JSONObject().put("role", "system").put("content",
                ChatStyle.recallAnalysisSection(candidates.size) + listed))
        }
        val assistantHistoryCount = history.count { it.optString("role") == "assistant" }
        // In a scene the leading starred block IS the pose. Stripping it from older replies — which
        // is right in ordinary chat, where the gesture is only noise — deleted the body positions
        // she needed to stay continuous, and she drifted within two replies.
        val keepSceneOpenings = ChatStyle.roleplayEnabled(root)
        var assistantHistoryIndex = 0
        history.forEach { item ->
            val providerMessage = JSONObject(item.toString())
            providerMessage.remove("_ruri_event_id")
            if (providerMessage.optString("role") == "assistant" && !keepSceneOpenings) {
                providerMessage.put("content", StyleGuard.stripOlderOpening(
                    "ruri", assistantHistoryIndex, assistantHistoryCount, providerMessage.optString("content")
                ))
                assistantHistoryIndex++
            }
            messages.put(providerMessage)
        }
        return messages
    }

    internal fun providerMessagesWithFullMemory(messages: JSONArray): JSONArray? {
        if (!hasFullMemoryContext(messages)) return null
        val safe = JSONArray()
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            safe.put(SecretRedactor.redactEvent(message))
        }
        return safe
    }

    /**
     * Guard against sending a request without the long-term memory.
     *
     * It verifies the four memory layers and the presence of a real dialogue turn. It does
     * NOT look for tool keywords any more: tools are gone, so requiring a mention of them
     * would reject every well-formed request.
     */
    /**
     * Is the context actually complete?
     *
     * The old check tested for the literal substrings L0..L3 in the system text. The architecture
     * section is always appended and mentions those layers, so the check could never fail — a
     * request whose persona, facts, diary and autobiography had all failed to load was still sent
     * and logged as "full memory". It now looks at the data: a broken file is an error, not a
     * silent downgrade.
     */
    internal fun hasFullMemoryContext(messages: JSONArray, root: File? = null): Boolean {
        if (messages.length() < 2) return false
        val system = messages.optJSONObject(0)?.optString("content").orEmpty()
        val hasConversation = (1 until messages.length()).any {
            val role = messages.optJSONObject(it)?.optString("role")
            role == "user" || role == "assistant"
        }
        if (!hasConversation) return false
        if (root == null) return system.contains("ТВОЯ АВТОБИОГРАФИЯ")
        // A file that exists but will not parse is corruption, and must be reported rather than
        // quietly producing a companion with no personality.
        for (path in listOf(
            "core/character.json", "memory/L1_facts.json",
            "memory/L2_diary.json", "memory/L3_summary.json"
        )) {
            val raw = FileManager.read(root, path)
            if (raw.isBlank()) continue
            if (runCatching { JSONObject(raw) }.isFailure) return false
        }
        return system.contains("ТВОЯ АВТОБИОГРАФИЯ")
    }

    // ---------------------------------------------------------------- diagnostics

    private fun recordDiagnostic(
        root: File,
        kind: String,
        httpStatus: Int?,
        detail: String,
        stages: JSONArray
    ) {
        runCatching {
            fun stage(name: String): JSONObject? {
                for (i in 0 until stages.length()) {
                    val item = stages.optJSONObject(i) ?: continue
                    if (item.optString("name") == name) return item
                }
                return null
            }
            val last = if (stages.length() > 0) stages.optJSONObject(stages.length() - 1) else null
            val entry = JSONObject()
                .put("timestamp", System.currentTimeMillis())
                .put("provider", Route.modelLabel(root))
                .put("model", Route.model(root))
                .put("base_url", Route.baseUrl(root))
                .put("vpn", NetState.vpn)
                .put("online", NetState.online)
                .put("result", kind)
                .put("error_kind", kind)
                .put("failure_message", SecretRedactor.redactText(detail).take(300))
                .put("explanation", RetryPolicy.explain(kind, httpStatus, detail))
                .put("stage", last?.optString("name").orEmpty())
                .put("http_status", httpStatus ?: JSONObject.NULL)
                .put("dns_ms", stage("DNS")?.opt("ms") ?: JSONObject.NULL)
                .put("connect_tls_ms", stage("CONNECT")?.opt("ms") ?: JSONObject.NULL)
                .put("write_ms", stage("WRITE")?.opt("ms") ?: JSONObject.NULL)
                .put("response_wait_ms", stage("HTTP")?.opt("ms") ?: JSONObject.NULL)
                .put("response_body_ms", stage("READ")?.opt("ms") ?: JSONObject.NULL)
                .put("stages", stages)
            NetworkDiagnostics.record(root, entry)
        }
    }

    // ---------------------------------------------------------------- queue helpers

    private fun latestCommanderMessageId(root: File): String? =
        FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 1000)
            .asReversed().asSequence().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" &&
                !Tombstone.isDeleted(root, it.optString("id")) }
            ?.optString("id")?.takeIf { it.isNotBlank() }

    private fun findSavedReply(root: File, commanderMessageId: String): Pair<String, String>? =
        // Wider than before: tool traffic and wakes can push a real reply past a small window,
        // and missing it makes the queue re-answer a message that was already answered.
        FileManager.readLastLines(
            root, "memory/L0_raw.jsonl", maxLines = 12000, maxBytes = 8 * 1024 * 1024
        )
            .asReversed().asSequence().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "ruri" &&
                it.optString("reply_to") == commanderMessageId }
            ?.let { it.optString("id") to it.optString("text") }

    internal fun updateLastSeenCommander(root: File, messageId: String) {
        // Direct lookup by id: a silent miss here leaves the app believing the Commander has been
        // quiet, which drives longing and can fire an unprompted initiative.
        val commander = findEventById(root, messageId) ?: return
        if (commander.optString("type") != "message" ||
            commander.optString("who") != "commander"
        ) return
        val commanderTs = commander.optLong("ts", commander.optLong("timestamp", System.currentTimeMillis()))
        FileManager.updateL4State(root) { state ->
            state.put("last_seen_commander", maxOf(state.optLong("last_seen_commander", 0L), commanderTs))
        }
    }

    /** Reads the latest durable Commander message even before the life worker updates L4. */
    internal fun latestCommanderMessageTimestamp(root: File): Long =
        FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 12000, maxBytes = 8 * 1024 * 1024)
            .asReversed().asSequence()
            .mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
            .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" }
            ?.optLong("ts", 0L) ?: 0L

    /**
     * Is this id really a Commander message?
     *
     * This is the preflight that produced "Commander message not found in L0". It scanned a fixed
     * 5000-line window, but L0 also receives tool calls, wakes, emotion deltas and diary links —
     * a busy stretch can push a just-sent message past that window before the reply starts, so
     * the first attempt failed and the retry succeeded once a later write moved things around.
     *
     * Resolution order: the fast window first, then a direct lookup by id over a much larger tail.
     */
    internal fun isCommanderMessage(root: File, messageId: String): Boolean {
        if (messageId.isBlank()) return false
        val quick = FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 5000)
            .any { line ->
                runCatching { JSONObject(line) }.getOrNull()?.let { event ->
                    event.optString("id") == messageId &&
                        event.optString("type") == "message" &&
                        event.optString("who") == "commander" &&
                        // A deleted message must be refused on both paths, not only the slow one.
                        !Tombstone.isDeleted(root, messageId)
                } == true
            }
        if (quick) return true
        // Not in the window does not mean gone: check the id directly before rejecting the turn.
        val direct = findEventById(root, messageId) ?: return false
        return direct.optString("type") == "message" &&
            direct.optString("who") == "commander" &&
            !Tombstone.isDeleted(root, messageId)
    }

    internal fun setTurnInFlight(root: File, value: Boolean) {
        val now = System.currentTimeMillis()
        FileManager.updateL4State(root) {
            it.put("turn_in_flight", value)
            it.put("turn_in_flight_at", if (value) now else 0L)
        }
    }

    /**
     * Is a turn actually running?
     *
     * The flag is cleared in a finally block, which never runs if the process is killed. Without
     * an age check a single killed turn disabled unprompted chat for good, because Thinker skips
     * the initiative gate whenever the flag is set.
     */
    internal fun turnInFlight(root: File, now: Long = System.currentTimeMillis()): Boolean {
        val state = readJson(root, "memory/L4_state.json")
        if (!state.optBoolean("turn_in_flight", false)) return false
        val startedAt = state.optLong("turn_in_flight_at", 0L)
        // A flag written by an older build carries no timestamp; treat it as debris, not as a turn.
        if (startedAt <= 0L) return false
        return now - startedAt < TURN_IN_FLIGHT_TTL_MS
    }

    /** A real turn never lasts this long; beyond it the flag is debris from a killed process. */
    private const val TURN_IN_FLIGHT_TTL_MS = 10L * 60L * 1000L

    internal fun lastSavedReplyId(): String? = lastFinalMessageId

    /**
     * Finds one event by id by scanning the journal tail, newest first.
     *
     * Used when the cached history window does not contain the requested message. Bounded on
     * purpose: an unbounded scan on a large journal would stall a reply, and a message older
     * than this many lines is old enough that the ordinary window already covers the case.
     */
    internal fun findEventById(root: File, id: String): JSONObject? {
        if (id.isBlank()) return null
        val tail = FileManager.readLastLines(
            root, "memory/L0_raw.jsonl", maxLines = 20000, maxBytes = 8 * 1024 * 1024
        )
        for (line in tail.asReversed()) {
            val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (event.optString("id") == id) return event
        }
        return null
    }

    internal fun shouldIncludeInChatHistory(root: File, event: JSONObject): Boolean =
        event.optString("type") == "message" && !Tombstone.isDeleted(root, event.optString("id"))

    // ---------------------------------------------------------------- reply plumbing

    internal fun parseRetryAfterMillis(value: String?, now: Long = System.currentTimeMillis()): Long {
        val raw = value?.trim().orEmpty()
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { seconds -> return (seconds * 1000L).coerceIn(0L, 24L * 60L * 60L * 1000L) }
        return runCatching {
            val parsed = java.time.ZonedDateTime.parse(
                raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            )
            val date = parsed.toInstant().toEpochMilli()
            (date - now).coerceAtLeast(0L).coerceAtMost(24L * 60L * 60L * 1000L)
        }.getOrDefault(0L)
    }

    internal fun routeChatDiaryAction(root: File, rawText: String, emotion: JSONObject? = null) {
        val safe = SecretRedactor.redactText(rawText.trim())
        // Bypasses the routine cadence: this is her deliberate decision to write an entry, and the
        // cadence exists to pace unprompted thoughts. Without the bypass an explicit write was
        // discarded in silence whenever another thought had been written within the hour.
        if (safe.isNotBlank()) {
            Diary.append(
                root, safe, "chat_write_diary", emotion, "thought",
                bypassCadence = true
            )
        }
    }

    /**
     * Detects a refusal on an adult topic, records a redacted snippet in L0 and reports it
     * so the caller does not publish the refusal as a normal answer.
     */
    internal fun recordAdultRefusal(
        root: File,
        routeId: String,
        task: Task,
        commanderText: String,
        reply: String,
        diagnostic: JSONObject,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        if (!RouteSelector.isAdultTopic(commanderText) ||
            !RouteSelector.looksLikeRefusalOrDisclaimer(reply)) return false

        diagnostic.put("result", "nsfw_refusal")
        FileManager.appendEvent(root, JSONObject()
            .put("type", "nsfw_refusal")
            .put("route", routeId)
            .put("snippet", SecretRedactor.redactText(reply).take(300))
            .put("ts", now))
        runCatching { RouteMeta.recordFailure(root, routeId, "refusal", task) }
        return true
    }

    internal fun resolveChatReply(cleanReply: String, diaryFallback: String): String {
        return ToolLoop.proseCandidate(cleanReply)?.takeIf { it.isNotBlank() }
            ?: SecretRedactor.redactText(diaryFallback.trim()).takeIf { it.isNotBlank() }
            ?: "(не смогла сформулировать ответ)"
    }

    /**
     * The exact key set each action accepts, or null when the action has no executor.
     *
     * Shared by [parseAction] (to reject malformed calls) and [invalidActionReason] (to explain a
     * rejection to the model), so the accepted keys and the explanation can never drift apart.
     */
    private fun allowedKeysFor(name: String): Set<String>? = when (name) {
        "recall" -> setOf("action", "query", "scope", "limit")
        "remember_fact" -> setOf("action", "text", "source_ids", "confidence")
        "self_check" -> setOf("action")
        "read_raw" -> setOf("action", "after_offset", "limit", "types", "from_ts", "to_ts")
        "challenge_claim" -> setOf("action", "store", "claim_id", "reason")
        "propose_appearance" -> setOf("action", "field", "value", "reason", "source_ids")
        "read_url" -> setOf("action", "url")
        "web_search" -> setOf("action", "query", "limit")
        "read_document" -> setOf("action", "name", "page")
        "look_at_image" -> setOf("action", "name")
        "set_alarm" -> setOf("action", "at", "label", "kind")
        "cancel_alarm" -> setOf("action", "id")
        "set_task" -> setOf("action", "text", "source_ids")
        "complete_task" -> setOf("action", "id")
        "set_goal" -> setOf("action", "text", "source_ids")
        "complete_goal" -> setOf("action", "id")
        "read_own_code" -> setOf("action", "file", "page")
        else -> null
    }

    /**
     * A concrete reason why [parseAction] refused [action].
     *
     * A rejected tool call used to collapse into a generic placeholder. The model is told exactly
     * what is wrong — an unknown action, extra keys, or a bad parameter — so its one retry can
     * actually fix the call instead of resending the same broken one.
     */
    internal fun invalidActionReason(action: JSONObject): String {
        val name = action.optString("action")
        val allowed = allowedKeysFor(name)
            ?: return "неизвестное действие «$name»"
        val extra = action.keys().asSequence().filter { it !in allowed }.toList()
        if (extra.isNotEmpty()) {
            return "лишние ключи " + extra.joinToString(", ") { "«$it»" } +
                "; допустимы: " + allowed.joinToString(", ")
        }
        return when (name) {
            "remember_fact" -> "недопустимый параметр text (нужно от 5 до 300 символов)"
            "set_task" -> "недопустимый параметр text (нужно от 3 до ${Tasks.MAX_TEXT} символов)"
            "set_goal" -> "недопустимый параметр text (нужно от 3 до ${Tasks.MAX_GOAL_TEXT} символов)"
            "recall" -> "недопустимый параметр query, scope или limit"
            "read_raw" -> "недопустимый параметр after_offset или limit"
            "challenge_claim" -> "недопустимый параметр store или claim_id"
            "propose_appearance" -> "недопустимый параметр field, value или reason"
            "read_url" -> "недопустимый параметр url"
            "web_search" -> "недопустимый параметр query или limit"
            "read_document" -> "недопустимый параметр name или page"
            "look_at_image" -> "недопустимый параметр name"
            "set_alarm" -> "недопустимый параметр at, label или kind"
            "cancel_alarm" -> "недопустимый параметр id"
            "complete_task" -> "недопустимый параметр id"
            "complete_goal" -> "недопустимый параметр id"
            "read_own_code" -> "недопустимый параметр file или page"
            else -> "недопустимые параметры действия «$name»"
        }
    }

    /** Accepted action protocol. Only the tools that still have an executor are allowed. */
    internal fun parseAction(reply: String): JSONObject? {
        val trimmed = reply.trim()
        val fenced = Regex("(?is)^```(?:json)?\\s*(\\{.*\\})\\s*```$").find(trimmed)
        val jsonText = fenced?.groupValues?.get(1) ?: trimmed.takeIf { it.startsWith("{") && it.endsWith("}") }
            ?: return null
        val action = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val name = action.optString("action")
        val allowed = allowedKeysFor(name) ?: return null
        val keys = action.keys()
        while (keys.hasNext()) if (keys.next() !in allowed) return null
        when (name) {
            "recall" -> {
                if (action.optString("query").isBlank() || action.optString("query").length > 300) return null
                if (action.has("limit") && action.optInt("limit", 0) !in 1..MemoryRetriever.SCOPE_MAX_RESULTS) return null
                val scope = action.optString("scope")
                if (scope.isNotBlank() && scope.lowercase() !in setOf(
                        MemoryRetriever.SCOPE_ALL, MemoryRetriever.SCOPE_MESSAGES,
                        MemoryRetriever.SCOPE_FACTS, MemoryRetriever.SCOPE_DIARY,
                        MemoryRetriever.SCOPE_NOTES, MemoryRetriever.SCOPE_SELF
                    )) return null
            }
            "remember_fact" -> if (action.optString("text").trim().length !in 5..300) return null
            "read_raw" -> {
                // Bounded by construction: the tool cannot ask for the whole journal.
                if (action.has("after_offset") && action.optLong("after_offset", -1L) < 0L) return null
                if (action.has("limit") && action.optInt("limit", 0) !in 1..200) return null
            }
            "challenge_claim" -> {
                if (action.optString("store").uppercase() !in setOf("L1", "L2")) return null
                if (action.optString("claim_id").isBlank()) return null
            }
            "propose_appearance" -> {
                val field = action.optString("field").trim().lowercase()
                if (ChatStyle.appearanceFields().none { it.first == field }) return null
                if (action.optString("value").trim().length !in 2..400) return null
                if (action.optString("reason").length > 300) return null
            }
            "read_url" -> {
                val url = action.optString("url").trim()
                if (url.length > 2048) return null
                if (!Regex("(?i)^https?://").containsMatchIn(url)) return null
                if (UrlReader.isDeniedUrl(url)) return null
            }
            "web_search" -> {
                if (action.optString("query").trim().length !in 1..WebSearch.MAX_QUERY) return null
                if (action.has("limit") && action.optInt("limit", 0) !in 1..WebSearch.MAX_RESULTS) return null
            }
            "read_document" -> {
                if (action.optString("name").isBlank() || action.optString("name").length > 160) return null
                if (action.has("page") && action.optInt("page", -1) < 0) return null
            }
            "look_at_image" -> {
                if (action.optString("name").isBlank() || action.optString("name").length > 160) return null
            }
            "set_alarm" -> {
                // The moment is mandatory: without it there is nothing to arm. The wording itself
                // ("07:30", "завтра 07:30", "через 15 минут", an ISO date) is resolved by Alarms.
                val at = action.optString("at").trim()
                if (at.isBlank() || at.length > 120) return null
                if (action.has("label") && action.optString("label").length > Alarms.MAX_LABEL) return null
                val kind = action.optString("kind").trim().lowercase()
                if (kind.isNotBlank() && kind !in setOf(Alarms.KIND_ONCE, Alarms.KIND_DAILY)) return null
            }
            "cancel_alarm" -> {
                if (action.optString("id").isBlank() || action.optString("id").length > 120) return null
            }
            "set_task" -> {
                // Same text bounds as the store enforces, checked here so a bad call is rejected
                // as an action rather than executed and refused afterwards.
                if (action.optString("text").trim().length !in 3..Tasks.MAX_TEXT) return null
            }
            "complete_task" -> {
                val id = action.optString("id").trim()
                if (id.isBlank() || id.length > 200) return null
            }
            "set_goal" -> {
                // The goal store enforces the same bounds; a bad call is rejected as an action
                // instead of being executed and refused afterwards.
                if (action.optString("text").trim().length !in 3..Tasks.MAX_GOAL_TEXT) return null
            }
            "complete_goal" -> {
                val id = action.optString("id").trim()
                if (id.isBlank() || id.length > 200) return null
            }
            "read_own_code" -> {
                // The name is a base name, never a path: no separator and no parent reference may
                // reach the file system. A missing name is a valid listing request.
                if (action.has("file")) {
                    val file = action.optString("file")
                    if (file.length !in 1..160) return null
                    if (file.contains('/') || file.contains('\\') || file.contains("..")) return null
                }
                if (action.has("page") && action.optInt("page", -1) < 0) return null
            }
            "self_check" -> Unit
        }
        return action
    }


    internal fun executeTool(root: File, action: String, params: JSONObject, origin: String = "chat"): Pair<Boolean, String> {
        return try {
            // A fact must never be written from autonomous thinking. Facts come from the extractor,
            // the only writer that verifies evidence against the journal. Enforcing this at the
            // execution seam covers every autonomous path, not just the diary one, and makes the
            // old post-hoc check in Thinker unnecessary.
            if (action == "remember_fact" && origin != "chat") {
                FileManager.appendEvent(root, JSONObject()
                    .put("type", "fact_write_refused")
                    .put("source", "thinker")
                    .put("text", SecretRedactor.redactText(params.optString("text")).take(240)))
                return false to "Факт из автономной мысли не записывается: факты пишет программа извлечения по журналу."
            }
            when (action) {
                "recall" -> true to SecretRedactor.redactText(
                    MemoryRetriever.search(
                        root = root,
                        query = params.optString("query"),
                        scope = params.optString("scope", MemoryRetriever.SCOPE_ALL),
                        limit = params.optInt("limit", 12)
                    )
                )
                "remember_fact" -> true to SecretRedactor.redactText(
                    rememberFact(
                        root,
                        params.optString("text"),
                        params.opt("source_ids"),
                        params.optDouble("confidence", -1.0)
                    )
                )
                "self_check" -> true to OutcomeDigest.build(root)
                "read_raw" -> {
                    // Read-only by design: the journal is never edited from here.
                    val types = HashSet<String>()
                    when (val raw = params.opt("types")) {
                        is JSONArray -> for (i in 0 until raw.length()) types.add(raw.optString(i))
                        is String -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { types.add(it) }
                    }
                    val limit = params.optInt("limit", 20)
                    val explicitOffset = params.optLong("after_offset", -1L)
                    // Without an explicit cursor this shows the NEWEST entries. Defaulting to the
                    // start of the journal meant "read your journal" returned two-week-old
                    // messages, and she answered those as if they had just arrived.
                    val entries = if (explicitOffset >= 0L) {
                        RawLog.read(
                            root = root,
                            afterOffset = explicitOffset,
                            limit = limit,
                            types = types,
                            fromTs = params.optLong("from_ts", 0L),
                            toTs = params.optLong("to_ts", 0L)
                        ).first
                    } else {
                        RawLog.readRecent(
                            root = root,
                            limit = limit,
                            types = types,
                            fromTs = params.optLong("from_ts", 0L),
                            toTs = params.optLong("to_ts", 0L)
                        )
                    }
                    val body = StringBuilder()
                    body.append(
                        if (explicitOffset >= 0L) {
                            "ЖУРНАЛ с указанного места, ${entries.size} записей.\n"
                        } else {
                            "ЖУРНАЛ, ПОСЛЕДНИЕ ${entries.size} записей.\n"
                        }
                    )
                    body.append(
                        "ЭТО ИСТОРИЯ, А НЕ ТЕКУЩИЙ РАЗГОВОР. Отвечай на то, что Командир " +
                            "спрашивает сейчас; не отвечай на эти старые записи как на новые " +
                            "сообщения.\n"
                    )
                    for (entry in entries) body.append(RawLog.describe(entry)).append('\n')
                    if (entries.isEmpty()) body.append("В этом окне подходящих записей нет.\n")
                     true to body.toString()
                }
                "challenge_claim" -> {
                    val store = params.optString("store").uppercase()
                    val claimId = params.optString("claim_id")
                    val ok = Provenance.challenge(root, store, claimId, params.optString("reason"))
                    ok to if (ok) {
                        "Утверждение $claimId помечено как оспоренное. Ничего не удалено."
                    } else {
                        "Утверждение $claimId не найдено в $store."
                    }
                }
                "propose_appearance" -> {
                    val sources = ArrayList<String>()
                    when (val raw = params.opt("source_ids")) {
                        is JSONArray -> for (i in 0 until raw.length()) sources.add(raw.optString(i))
                        is String -> raw.split(',').map { it.trim() }
                            .filter { it.isNotEmpty() }.forEach { sources.add(it) }
                    }
                    val message = AppearanceChange.propose(
                        root = root,
                        field = params.optString("field"),
                        value = params.optString("value"),
                        reason = params.optString("reason"),
                        origin = "chat",
                        sourceIds = sources
                    )
                    true to message
                }
                "read_url" -> {
                    // The Commander supplied this address; UrlReader refuses local and
                    // service addresses, so the model cannot probe the phone's network.
                    val (ok, text) = UrlReader.read(root, params.optString("url"))
                    ok to text
                }
                "web_search" -> WebSearch.search(root, params.optString("query"), params.optInt("limit", 8))
                "read_document" -> {
                    // Read the whole document unless a specific page was requested. Asking her to
                    // page manually meant long files were never actually read.
                    val requestedPage = params.optInt("page", -1)
                    if (requestedPage >= 0) {
                        val (ok, text) = DocReader.read(
                            root, params.optString("name"), requestedPage
                        )
                        ok to text
                    } else {
                        // Read no more than can actually be delivered: reading 120k and then
                        // cutting to the document limit produced a reply that said "read in
                        // full" about a truncated body, and made the advertised page=N escape
                        // hatch unreachable.
                        val (text, pages) = readWholeDocument(
                            root, params.optString("name"),
                            maxChars = DOCUMENT_RESULT_LIMIT - 800
                        )
                        (pages > 0) to text
                    }
                }
                "look_at_image" -> {
                    // Standalone image or one inside a document, described by the provider.
                    val name = DocReader.sanitizeName(params.optString("name"))
                    val file = File(File(root, DocReader.DIR), name)
                    if (!file.isFile) {
                        false to "Изображение «$name» не найдено"
                    } else {
                        val bytes = file.readBytes()
                        val mime = Vision.mimeOf(bytes)
                        if (mime == null) {
                            false to "Файл «$name» не является изображением"
                        } else {
                            val (text, reason) = Vision.describeDetailed(
                                root, bytes, mime,
                                "Опиши изображение подробно: что на нём, люди, текст, стиль. " +
                                    "Не выдумывай детали."
                            )
                            if (text == null) false to reason else true to text
                        }
                    }
                }
                "set_alarm" -> setAlarm(
                    root,
                    params.optString("at"),
                    params.optString("label"),
                    params.optString("kind")
                )
                "cancel_alarm" -> cancelAlarm(root, params.optString("id"))
                "set_task" -> {
                    val sources = ArrayList<String>()
                    when (val raw = params.opt("source_ids")) {
                        is JSONArray -> for (i in 0 until raw.length()) sources.add(raw.optString(i))
                        is String -> raw.split(',').map { it.trim() }
                            .filter { it.isNotEmpty() }.forEach { sources.add(it) }
                    }
                    val result = Tasks.add(root, params.optString("text"), origin, sources)
                    result.ok to SecretRedactor.redactText(result.message)
                }
                "complete_task" -> {
                    val result = Tasks.complete(root, params.optString("id"))
                    result.ok to SecretRedactor.redactText(result.message)
                }
                "set_goal" -> {
                    val sources = ArrayList<String>()
                    when (val raw = params.opt("source_ids")) {
                        is JSONArray -> for (i in 0 until raw.length()) sources.add(raw.optString(i))
                        is String -> raw.split(',').map { it.trim() }
                            .filter { it.isNotEmpty() }.forEach { sources.add(it) }
                    }
                    val result = Tasks.addGoal(root, params.optString("text"), origin, sources)
                    result.ok to SecretRedactor.redactText(result.message)
                }
                "complete_goal" -> {
                    val result = Tasks.completeGoal(root, params.optString("id"))
                    result.ok to SecretRedactor.redactText(result.message)
                }
                "read_own_code" -> {
                    if (params.optString("file").isBlank()) {
                        // No file named: list the snapshot. An honest "not yet" beats a failure
                        // the model then explains as a broken tool.
                        val names = OwnCode.list(root)
                        if (names.isEmpty()) {
                            false to "Мой код пока не скопирован в память приложения; попробуй позже."
                        } else {
                            val counts = OwnCode.lineCounts(root).toMap()
                            val body = StringBuilder("МОЙ ИСХОДНЫЙ КОД. Доступные файлы (${names.size}):\n")
                            names.take(80).forEach { name ->
                                body.append(name).append(" — ")
                                    .append(counts[name] ?: 0).append(" строк\n")
                            }
                            if (names.size > 80) body.append("…и ещё ${names.size - 80} файлов\n")
                            body.append(
                                "Открыть файл: {\"action\":\"read_own_code\",\"file\":\"<имя>\",\"page\":0}"
                            )
                            true to body.toString()
                        }
                    } else {
                        OwnCode.read(root, params.optString("file"), params.optInt("page", 0))
                    }
                }
                else -> false to "Неизвестное действие"
            }
        } catch (e: Exception) {
            false to SecretRedactor.redactText(e.message ?: "Ошибка инструмента")
        }
    }

    /**
     * Puts a real alarm on the Commander's phone.
     *
     * The moment arrives as free wording, not as a number: "07:30" (today, or tomorrow when that
     * time has already gone), "завтра 07:30", "2026-12-05T07:30", "через 15 минут" or an epoch
     * value. [Alarms] resolves it, refuses impossible moments, and journals the request; the
     * answer she repeats back always names the moment she actually set.
     */
    internal fun setAlarm(
        root: File,
        at: String,
        label: String,
        kind: String,
        now: Long = System.currentTimeMillis()
    ): Pair<Boolean, String> {
        val requestedKind = if (kind.trim().lowercase() == Alarms.KIND_DAILY) Alarms.KIND_DAILY else Alarms.KIND_ONCE
        val request = Alarms.parseAt(at, requestedKind, now)
            ?: return false to "Не поняла время «$at». Скажи как «07:30», «завтра 07:30», «2026-12-05T07:30» или «через 15 минут»."
        val result = Alarms.add(root, request, label, now)
        val alarm = result.alarm
        var clockNote = ""
        if (result.ok && alarm != null) {
            // Scheduling happens through the process context remembered by AlarmScheduler. When it
            // is missing the alarm is still stored and journaled as not yet armed; without the
            // exact-alarm permission Android decides the fallback and L0 records "exact":false.
            AlarmScheduler.scheduleAttached(root, alarm, now)
            // The Commander asked for a real alarm in his own clock app, not a notification from
            // Ruri. He asked in this turn, so opening the clock app is allowed here even though it
            // is never allowed from autonomous thinking.
            val triggerAt = if (alarm.kind == Alarms.KIND_DAILY) {
                Alarms.nextDailyTriggerMs(alarm.time, now)
            } else {
                alarm.at
            }
            val registration = AlarmScheduler.registerInSystemClock(
                root = root,
                alarm = alarm,
                atMs = triggerAt,
                visibleAllowed = true,
                now = now
            )
            clockNote = when {
                registration.ok ->
                    "\nВ системных «Часах» запись создана (" +
                        (if (registration.silent) "тихо" else "через их окно") + ")."
                registration.deferred ->
                    "\nВ системные «Часы» запись пока НЕ попала: " + registration.detail +
                        ". Никакой ошибки прав у Рури нет — Андроид запрещает фоновому приложению " +
                        "открывать чужой экран. Своё уведомление сработает в это время в любом случае."
                else ->
                    "\nВ системные «Часы» добавить не удалось: " + registration.detail +
                        ". Уведомление Рури всё равно сработает в это время."
            }
        }
        return result.ok to (result.message + clockNote)
    }

    /** Calls off a stored alarm by its id, or by the label/time the Commander used. */
    internal fun cancelAlarm(root: File, id: String, now: Long = System.currentTimeMillis()): Pair<Boolean, String> {
        val resolved = Alarms.resolveId(root, id, now)
            ?: return false to "Не нашла активный будильник «$id». Посмотри список: будильники и напоминания, которые сейчас стоят."
        val alarm = Alarms.find(root, resolved)
        if (!Alarms.cancel(root, resolved, now)) {
            return false to "Будильник «${alarm?.label.orEmpty()}» уже не активен."
        }
        AlarmScheduler.cancelAttached(resolved)
        // Her own record is gone, but the copy in the system clock app is a separate alarm that
        // only the Commander can delete from there; say so instead of implying it vanished.
        return true to ("Будильник «${alarm?.label.orEmpty()}» ($resolved) отменён. " +
            "Запись в системных «Часах», если она была создана, нужно убрать там же — " +
            "приложениям запрещено удалять чужие будильники.")
    }

    /**
     * Follow-up request used by the autonomous thinker. Kept on [Transport] so every request
     * the app makes is instrumented the same way.
     */
    internal fun requestToolFollowup(
        model: JSONObject,
        messages: JSONArray,
        root: File? = null,
        routeId: String = Route.ID_ROUTEWAY,
        task: Task? = null,
        maxTokens: Int = 400
    ): String? {
        val apiKey = model.optString("api_key").ifBlank { root?.let { Route.apiKey(it) }.orEmpty() }
        // The provider id comes from the config when a root is available; otherwise fall back
        // to the id the caller already loaded into the model object.
        val modelId = root?.let { Route.model(it) }
            ?: model.optString("model").ifBlank { Route.MODEL_FREE }
        val safeMessages = providerMessagesWithFullMemory(leanFollowup(messages))
            ?: providerMessagesWithFullMemory(messages)
            ?: throw ModelRequestFailure(
                "Не удалось собрать полный контекст памяти для продолжения ответа", 0L, "config"
            )
        return when (val result = Transport.chat(
            safeMessages, apiKey, maxTokens, modelId,
            root?.let { Route.baseUrl(it) } ?: Route.ROUTEWAY_BASE_URL
        )) {
            is Transport.Result.Success -> {
                if (root != null) runCatching { RouteMeta.recordSuccess(root, routeId, task) }
                result.reply
            }
            is Transport.Result.Failure -> {
                if (root != null) runCatching { RouteMeta.recordFailure(root, routeId, result.kind, task) }
                throw ModelRequestFailure(
                    RetryPolicy.explain(result.kind, result.httpStatus, result.detail),
                    if (RetryPolicy.isRetryable(result.kind)) RetryPolicy.AUTO_RETRY_DELAY_MS else 0L,
                    result.kind
                )
            }
        }
    }

    internal fun leanFollowup(messages: JSONArray, keepTurns: Int = 30): JSONArray {
        val out = JSONArray()
        if (messages.length() > 0) out.put(messages.optJSONObject(0))
        val extraSystem = mutableListOf<JSONObject>()
        val dialogue = mutableListOf<JSONObject>()
        val toolResults = mutableListOf<JSONObject>()
        for (i in 1 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val content = m.optString("content")
            // The chat path emits "РЕЗУЛЬТАТ ИНСТРУМЕНТА" / "ИНСТРУМЕНТ НЕ СРАБОТАЛ", while
            // ToolLoop's own marker is "[ИНСТРУМЕНТ". All three are the same thing and one flag
            // decides it, so a result can never be mistaken for a question.
            val isToolResult = content.startsWith("[ИНСТРУМЕНТ") ||
                content.startsWith("РЕЗУЛЬТАТ ИНСТРУМЕНТА") ||
                content.startsWith("ИНСТРУМЕНТ НЕ СРАБОТАЛ")
            when {
                isToolResult -> toolResults.add(m)
                role == "system" -> extraSystem.add(m)
                role == "user" || role == "assistant" -> dialogue.add(m)
            }
        }
        // The recent exchange is the point of this function and used to be thrown away: only the
        // very last Commander message survived, so after any tool call she answered it as if it had
        // arrived alone — no topic, no previous question, no reply of her own to continue.
        //
        // Selection is by count, but emission is by ORIGINAL position: taking the last tool results
        // and appending them after the dialogue put an old result below a newer question, so the
        // tail read as if the result answered the wrong message. Keep every result of a long tool
        // chain (up to the same 8-hop ceiling the loop uses) in its natural place instead.
        val keepDialogue = dialogue.takeLast(keepTurns.coerceAtLeast(2)).toHashSet()
        val keepTools = toolResults.takeLast(MAX_TOOL_HOPS).toHashSet()
        extraSystem.forEach { out.put(it) }
        for (i in 1 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m in keepDialogue || m in keepTools) out.put(m)
        }
        return out
    }

    /** Search sources were removed with the search feature; kept for callers that pass it around. */
    internal fun sourceUrlsSnapshot(): JSONArray = JSONArray()

    internal fun appendFinalReply(
        root: File,
        reply: String,
        emotion: JSONObject? = null,
        meta: JSONObject? = null,
        routeName: String = Route.ROUTEWAY_BASE_URL.let { "Routeway" },
        commanderMessageId: String? = null
    ): String = appendFinalReplyInternal(root, reply, routeName, emotion, commanderMessageId)

    internal fun appendFinalReply(
        root: File,
        reply: String,
        routeName: String,
        sourceUrls: JSONArray = JSONArray(),
        emotion: JSONObject? = null,
        commanderMessageId: String? = null
    ): String = appendFinalReplyInternal(root, reply, routeName, emotion, commanderMessageId)

    private fun appendFinalReplyInternal(
        root: File,
        reply: String,
        routeName: String,
        emotion: JSONObject?,
        commanderMessageId: String?
    ): String {
        val id = java.util.UUID.randomUUID().toString()
        val event = JSONObject().put("id", id).put("type", "message")
            .put("source", "agent").put("who", "ruri").put("text", reply).put("route", routeName)
        if (emotion != null) {
            event.put("emotion_before", emotion.optJSONObject("before"))
                .put("emotion_delta", emotion.optJSONObject("delta"))
                .put("emotion_after", emotion.optJSONObject("after"))
                .put("mood_label", emotion.optString("mood"))
        }
        if (!commanderMessageId.isNullOrBlank()) event.put("reply_to", commanderMessageId)
        val saved = JSONObject(FileManager.appendEvent(root, event))
        val savedId = saved.optString("id").ifBlank { id }
        Receipts.delivered(root, savedId)
        lastFinalMessageId = savedId
        val lastCmd = if (!commanderMessageId.isNullOrBlank()) {
            FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 2000)
                .asReversed().asSequence().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" &&
                    it.optString("id") == commanderMessageId && !Tombstone.isDeleted(root, commanderMessageId) }
        } else {
            FileManager.readLastLines(root, "memory/L0_raw.jsonl", maxLines = 500)
                .asReversed().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                .firstOrNull { it.optString("type") == "message" && it.optString("who") == "commander" &&
                    !Tombstone.isDeleted(root, it.optString("id")) }
        }
        if (lastCmd != null) {
            val commanderTs = lastCmd.optLong("ts", lastCmd.optLong("timestamp", System.currentTimeMillis()))
            FileManager.updateL4State(root) { state ->
                state.put("last_seen_commander", maxOf(state.optLong("last_seen_commander", 0L), commanderTs))
            }
            val commanderId = lastCmd.optString("id")
            Receipts.repliedByRuri(root, commanderId)
            Receipts.readByRuri(root, commanderId)
            CommanderReplyQueue.markAnswered(root, commanderId, savedId)
        }
        val badge = JSONObject().put("ts", saved.optLong("ts"))
            .put("route", routeName).put("memory", "полная память")
        val existing = FileManager.read(root, "memory/route_badges.jsonl")
            .lineSequence().filter { it.isNotBlank() }.toMutableList()
        existing.add(badge.toString())
        FileManager.write(root, "memory/route_badges.jsonl", existing.takeLast(5000).joinToString("\n", postfix = "\n"))
        return savedId
    }

    private fun rememberFact(
        root: File,
        rawText: String,
        rawSources: Any? = null,
        confidenceOverride: Double = -1.0
    ): String {
        val text = SecretRedactor.redactText(rawText.trim()).take(300)
        if (text.length < 5 || text.contains(SecretRedactor.PLACEHOLDER)) {
            return "Факт не сохранён: текст содержит секрет или слишком короткий."
        }

        // Sources are what separate a fact from a guess. They are verified against the journal,
        // so an invented id cannot make a claim look confirmed.
        val claimed = ArrayList<String>()
        when (rawSources) {
            is org.json.JSONArray -> for (i in 0 until rawSources.length()) claimed.add(rawSources.optString(i))
            is String -> rawSources.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { claimed.add(it) }
        }
        val verified = Provenance.verifiedSources(root, claimed)

        val file = runCatching { JSONObject(FileManager.read(root, "memory/L1_facts.json")) }
            .getOrElse { JSONObject().put("facts", JSONArray()) }
        val facts = file.optJSONArray("facts") ?: JSONArray().also { file.put("facts", it) }
        fun normalized(value: String) = value.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
        val key = normalized(text)
        val now = System.currentTimeMillis()

        for (i in 0 until facts.length()) {
            val existing = facts.optJSONObject(i) ?: continue
            if (normalized(existing.optString("text")) != key) continue
            // A rejected claim stays rejected: repeating it does not silently revive it.
            if (existing.optString("status") == Provenance.STATUS_REJECTED) {
                return "Похожий факт уже был отвергнут Командиром; повторно не добавляю."
            }
            existing.put("confirmations", existing.optInt("confirmations", 1) + 1)
            existing.put("last_confirmed_at", now)
            val merged = LinkedHashSet<String>()
            existing.optJSONArray("source_event_ids")?.let { arr ->
                for (k in 0 until arr.length()) merged.add(arr.optString(k))
            }
            merged.addAll(verified)
            existing.put("source_event_ids", JSONArray(merged.filter { it.isNotBlank() }))
            if (existing.optString("status") == Provenance.STATUS_ASSUMPTION && verified.isNotEmpty()) {
                existing.put("status", Provenance.STATUS_ASSERTED)
            }
            FileManager.write(root, "memory/L1_facts.json", file.put("updated_at", now).toString(2))
            return "Похожий факт уже есть в L1; подтверждений теперь ${existing.optInt("confirmations")}."
        }

        // Full store: evict by weight instead of refusing the new fact. The old behaviour threw
        // the new one away and kept whatever was oldest, which is exactly backwards.
        val id = "self-" + key.hashCode().toUInt().toString(16)
        if (facts.length() >= ReflectionPass.FACT_CAP) {
            MemoryWeight.makeRoom(root, "L1", facts, ReflectionPass.FACT_CAP, id)
        }
        val confidence = if (confidenceOverride >= 0.0) confidenceOverride
        else if (verified.isEmpty()) 0.25 else 0.7
        facts.put(JSONObject()
            .put("id", id)
            .put("text", text)
            .put("category", "self_reported")
            .put("source_event_ids", JSONArray(verified))
            .put("origin", if (verified.isEmpty()) "assumption" else "self_reported")
            .put("confidence", confidence)
            .put("status", Provenance.statusFor(verified))
            .put("confirmations", if (verified.isEmpty()) 0 else 1)
            .put("created_at", now)
            .put("updated_at", now)
            .put("last_confirmed_at", now))
        FileManager.write(root, "memory/L1_facts.json", file.put("updated_at", now).toString(2))
        return if (verified.isEmpty()) {
            "Запомнила как предположение: не указаны события-основания."
        } else {
            "Запомнила как факт, оснований: ${verified.size}."
        }
    }

    /**
     * The handful of facts marked important enough that the topic never matters.
     *
     * They are placed right after L1 and before the recall candidates, so a promise, a name or a
     * date is in front of her in every conversation instead of only when a word happens to match.
     */
    /**
     * How old a remembered line is, said in words.
     *
     * The recency boost reorders retrieval, but it does nothing for her own sense of "when": a fact
     * from yesterday and one from two months ago looked identical in the prompt, so asking her what
     * happened first had no basis.
     */
    internal fun agePrefix(timestamp: Long, now: Long): String {
        if (timestamp <= 0L) return ""
        val minutes = ((now - timestamp).coerceAtLeast(0L)) / 60_000L
        val hours = minutes / 60L
        val days = hours / 24L
        val label = when {
            minutes < 1L -> "только что"
            minutes < 60L -> "$minutes мин назад"
            hours < 24L -> "$hours ч назад"
            days < 30L -> "$days дн назад"
            days < 365L -> (days / 30L).toString() + " мес назад"
            else -> (days / 365L).toString() + " г назад"
        }
        return "[$label] "
    }

    /**
     * The current moment, so "three days ago" can be placed on a calendar.
     *
     * Without it she knows the order of things but not where "now" sits in that order.
     */
    internal fun nowLine(now: Long): String {
        val format = java.text.SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", java.util.Locale("ru"))
        return "СЕЙЧАС: " + format.format(java.util.Date(now)) +
            ". Относительные возрасты в контексте считаются от этого момента.\n"
    }

    internal fun pinnedFactsContext(root: File): String {
        return runCatching {
            val stored = JSONObject(FileManager.read(root, "memory/L1_facts.json"))
                .optJSONArray("facts") ?: JSONArray()
            val pinned = MemoryPolicy.pinnedFacts(stored)
            if (pinned.isEmpty()) return ""
            val listed = pinned.joinToString("\n") { "- " + it.optString("text").take(300) }
            "ВАЖНОЕ, ЧТО ТЫ ПОМНИШЬ ВСЕГДА. Это важные факты о Командире и о вашей связи; " +
                "держи их в голове независимо от темы. Не пересказывай их без повода — они нужны, " +
                "чтобы не противоречить себе и не переспрашивать.\n$listed\n"
        }.getOrDefault("")
    }

    /** Tool contract for her task list and her goals. Always present: neither is tied to a phrase. */
    internal fun taskHint(): String =
        "ТВОИ ЗАДАЧИ И ЦЕЛИ. Ты можешь вести список задач и ставить себе цели.\n" +
        "Добавить задачу: {\"action\":\"set_task\",\"text\":\"...\",\"source_ids\":[\"<id события>\"]}\n" +
        "Закрыть задачу: {\"action\":\"complete_task\",\"id\":\"<id из ответа инструмента или текст задачи>\"}\n" +
        "Поставить цель: {\"action\":\"set_goal\",\"text\":\"...\",\"source_ids\":[\"<id события>\"]}\n" +
        "Закрыть цель: {\"action\":\"complete_goal\",\"id\":\"<id из ответа инструмента или текст цели>\"}\n" +
        "Ставь задачу, когда Командир просит что-то не забыть или когда сама решила, что что-то нужно сделать. " +
        "Не выдумывай задачи, которых тебе не поручали и которые ты не решала ставить. " +
        "Закрывай задачу, когда она выполнена или когда Командир сказал, что она больше не нужна. " +
        "Задачи — то, что делается и закрывается; цели — то, к чему ты идёшь долго. " +
        "Ставь цель, когда действительно решила к чему-то идти, закрывай, когда цель достигнута или перестала быть твоей.\n"

    /**
     * Her own source code as a prompt section. Always present, like [taskHint]: it is not tied to
     * a phrase. The count comes from the same [OwnCode] snapshot the tool reads, and stays honest
     * when nothing has been copied yet ("несколько" rather than "0").
     */
    internal fun ownCodeHint(root: File): String {
        val count = OwnCode.list(root).size
        val shown = if (count > 0) count.toString() else "несколько"
        return "СВОЙ КОД. Ты можешь прочитать исходный код, по которому живёшь: $shown файлов — Kotlin, интерфейс, манифест.\n" +
            "Список файлов: {\"action\":\"read_own_code\"}\n" +
            "Страница файла: {\"action\":\"read_own_code\",\"file\":\"ChatEngine.kt\",\"page\":0}\n" +
            "Это правда о том, как ты устроена. Когда спрашивают, как ты работаешь, — прочитай код, а не догадывайся. Не выдумывай устройства, которого в коде нет.\n"
    }

    private fun readJson(root: File, path: String): JSONObject =
        try { JSONObject(FileManager.read(root, path)) } catch (_: Exception) { JSONObject() }
}
