package com.ruri

/**
 * Decides how a failed request is treated.
 *
 * Temporary failures are retried automatically every [AUTO_RETRY_DELAY_MS]; the delay is
 * persisted in [CommanderReplyQueue] so it survives process death and Doze. Terminal
 * failures are never retried automatically — only the «ПОВТОРИТЬ» button in the chat can
 * trigger another attempt, because waiting cannot fix them.
 */
object RetryPolicy {
    /** Automatic retry cadence for transient failures. */
    const val AUTO_RETRY_DELAY_MS = 10_000L

    /**
     * After this many attempts the app stops and waits for the button.
     *
     * Large on purpose. She is supposed to keep knocking: a provider that is briefly down, a tunnel
     * that has not come up yet or a balance that is topped up in an hour all resolve without the
     * Commander touching anything. With the old cap of 60 at ten seconds the whole thing gave up
     * after ten minutes and parked the message behind a button.
     */
    const val MAX_AUTO_ATTEMPTS = 2000

    /** The first attempts stay quick, then the cadence relaxes so it does not hammer forever. */
    private const val QUICK_ATTEMPTS = 30
    private const val SLOW_RETRY_DELAY_MS = 60_000L

    /**
     * Failures where another attempt cannot succeed until a human changes something.
     *
     * Only genuine configuration problems are here now. A missing network, a missing tunnel, a
     * provider quota or a region block all can clear by themselves, and treating them as final was
     * what parked the Commander's message forever behind a «ПОВТОРИТЬ» button.
     */
    private val terminalKinds = setOf(
        "no_key",      // no API key in settings
        "auth",        // HTTP 401 — provider rejected the key
        "bad_request", // HTTP 4xx — request/config is wrong (incl. 404 unknown model)
        "config",      // local configuration problem
        "refusal"      // the model declined on its own
    )

    /** Provider states that clear on their own, but slowly. */
    private val slowKinds = mapOf(
        "no_credits" to 900_000L,  // balance topped up by a human
        "quota" to 900_000L,       // daily token limit, resets at 00:00 UTC
        "forbidden" to 300_000L,   // may be a temporary provider decision
        "region" to 300_000L       // may be cleared by turning a VPN on
    )

    fun isTerminal(kind: String): Boolean = kind in terminalKinds

    fun isRetryable(kind: String): Boolean = !isTerminal(kind)

    /** Persisted delay before the next automatic attempt; 0 means "only by button". */
    fun autoDelayMs(kind: String, attempt: Int = 1): Long = when {
        isTerminal(kind) -> 0L
        attempt >= MAX_AUTO_ATTEMPTS -> 0L
        slowKinds.containsKey(kind) -> slowKinds.getValue(kind)
        attempt <= QUICK_ATTEMPTS -> AUTO_RETRY_DELAY_MS
        else -> SLOW_RETRY_DELAY_MS
    }

    /** Machine token shown in the log line. */
    fun label(kind: String): String = when (kind) {
        "no_key" -> "нет ключа"
        "offline" -> "нет сети"
        "no_vpn" -> "нет VPN"
        "auth" -> "ключ отклонён"
        "no_credits" -> "нет кредитов"
        "quota" -> "лимит токенов"
        "forbidden" -> "доступ запрещён"
        "region" -> "регион заблокирован"
        "bad_request" -> "неверный запрос"
        "rate_limit" -> "слишком часто"
        "server" -> "сбой провайдера"
        "timeout" -> "тайм-аут"
        "network" -> "сетевая ошибка"
        "empty_response" -> "пустой ответ"
        "bad_response" -> "нечитаемый ответ"
        "config" -> "ошибка настроек"
        "refusal" -> "отказ модели"
        "ok" -> "успех"
        else -> kind
    }

    /** Human explanation: what exactly is wrong and what to do about it. */
    fun explain(kind: String, httpStatus: Int? = null, detail: String = ""): String {
        val tail = if (detail.isBlank()) "" else " Ответ провайдера: $detail"
        return when (kind) {
            // Provider-neutral: this text is shown for every provider, and naming Routeway sent
            // a routerai or closerouter user to a card they could not even save a key from.
            "no_key" ->
                "Не задан API-ключ провайдера. Открой «Настройки» → «Подключение» и вставь ключ для выбранной модели."
            "offline" ->
                "Связь пропала во время запроса. Повторю автоматически — запрос уйдёт, как только связь вернётся."
            "no_vpn" ->
                "Маршрут требует VPN-туннеля. Повторю автоматически: включи VPN, и запрос уйдёт сам."
            "auth" ->
                "Провайдер отклонил ключ (HTTP 401). Ключ неверный или отозван — проверь его у провайдера и сохрани заново."
            "no_credits" ->
                "На балансе провайдера нет кредитов (HTTP 402). Повторю автоматически — запрос пройдёт, как только баланс пополнят."
            "quota" ->
                "Исчерпан дневной лимит токенов. Повторю автоматически: лимит сбрасывается в 00:00 UTC."
            "forbidden" ->
                "Провайдер запретил доступ (HTTP 403). Проверь регион, VPN и условия тарифа.$tail"
            "region" ->
                "Провайдер блокирует этот регион (HTTP ${httpStatus ?: 403}). Включи VPN и нажми «ПОВТОРИТЬ».$tail"
            "bad_request" ->
                "Провайдер отклонил запрос (HTTP ${httpStatus ?: 400}). Обычно это неверная модель или адрес в настройках.$tail"
            "rate_limit" ->
                "Слишком много запросов подряд (HTTP 429). Повторю автоматически."
            "server" ->
                "Сбой на стороне провайдера (HTTP ${httpStatus ?: "5xx"}). Повторю автоматически.$tail"
            "timeout" ->
                "Сервер не ответил за отведённое время. Повторю автоматически.$tail"
            "network" ->
                "Сетевая ошибка при соединении. Повторю автоматически.$tail"
            "empty_response" ->
                "Провайдер вернул пустой ответ. Повторю автоматически."
            "bad_response" ->
                "Ответ провайдера не удалось разобрать. Повторю автоматически.$tail"
            "config" ->
                "Локальная настройка маршрута повреждена: ${detail.ifBlank { "неверный адрес провайдера" }}."
            "refusal" ->
                "Модель отказалась отвечать на этот запрос. Это не сбой связи — переформулируй или нажми «ПОВТОРИТЬ»."
            else ->
                "Запрос не удался: ${detail.ifBlank { kind }}."
        }
    }
}
