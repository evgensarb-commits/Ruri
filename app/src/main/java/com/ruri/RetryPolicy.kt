package com.ruri

/**
 * Decides how a failed request is treated.
 *
 * Transient transport failures retry every [AUTO_RETRY_DELAY_MS]. Provider-side quota, balance
 * and access denials remain in the durable queue and are retried more slowly: those conditions
 * can change without an app restart. Only missing/invalid credentials or malformed requests
 * require a manual correction.
 */
object RetryPolicy {
    /** Automatic retry cadence for transient failures. */
    const val AUTO_RETRY_DELAY_MS = 10_000L

    /** Provider/account conditions are retried too, but slowly to avoid hammering the gateway. */
    const val PROVIDER_ACCESS_RETRY_DELAY_MS = 5L * 60L * 1000L
    const val PROVIDER_QUOTA_RETRY_DELAY_MS = 15L * 60L * 1000L

    /** Compatibility sentinel; automatic retry has no attempt cap. */
    const val MAX_AUTO_ATTEMPTS = Int.MAX_VALUE

    /** Failures where another attempt cannot succeed until a human changes something. */
    private val terminalKinds = setOf(
        "no_key",      // no API key in settings
        "auth",        // HTTP 401 — provider rejected the key
        "bad_request", // HTTP 4xx — request/config is wrong (incl. 404 unknown model)
        "config",      // local configuration problem
        "refusal"      // the model declined on its own
    )

    fun isTerminal(kind: String): Boolean = kind in terminalKinds

    fun isRetryable(kind: String): Boolean = !isTerminal(kind)

    /** Persisted delay before the next automatic attempt; 0 means "only by button". */
    fun autoDelayMs(kind: String, attempt: Int = 1): Long = when {
        isTerminal(kind) -> 0L
        kind == "no_credits" || kind == "quota" -> PROVIDER_QUOTA_RETRY_DELAY_MS
        kind == "forbidden" || kind == "region" -> PROVIDER_ACCESS_RETRY_DELAY_MS
        else -> AUTO_RETRY_DELAY_MS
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
                "Фактический запрос к провайдеру не прошёл из-за сети. Проверю соединение и повторю автоматически через 10 секунд."
            "no_vpn" ->
                "Провайдер сообщил о проблеме доступа через VPN. Повторю запрос автоматически через 10 секунд; при постоянной ошибке проверь VPN-туннель."
            "auth" ->
                "Провайдер отклонил ключ (HTTP 401). Ключ неверный или отозван — проверь его у провайдера и сохрани заново."
            "no_credits" ->
                "Провайдер сообщил, что баланс исчерпан (HTTP 402). Запрос останется в очереди; проверю доступ снова автоматически через 15 минут."
            "quota" ->
                "Провайдер сообщил об исчерпанном лимите. Запрос останется в очереди; проверю снова автоматически через 15 минут."
            "forbidden" ->
                "Провайдер временно запретил доступ (HTTP 403). Это ответ самого провайдера, а не локальная проверка сети; повторю автоматически через 5 минут.$tail"
            "region" ->
                "Провайдер отклонил доступ из-за региона (HTTP ${httpStatus ?: 403}). Запрос останется в очереди; проверю снова автоматически через 5 минут.$tail"
            "bad_request" ->
                "Провайдер отклонил запрос (HTTP ${httpStatus ?: 400}). Обычно это неверная модель или адрес в настройках.$tail"
            "rate_limit" ->
                "Слишком много запросов подряд (HTTP 429). Повторю автоматически через 10 секунд."
            "server" ->
                "Сбой на стороне провайдера (HTTP ${httpStatus ?: "5xx"}). Повторю автоматически через 10 секунд.$tail"
            "timeout" ->
                "Сервер не ответил за отведённое время. Повторю автоматически через 10 секунд.$tail"
            "network" ->
                "Сетевая ошибка при соединении. Повторю автоматически через 10 секунд.$tail"
            "empty_response" ->
                "Провайдер вернул пустой ответ. Повторю автоматически через 10 секунд."
            "bad_response" ->
                "Ответ провайдера не удалось разобрать. Повторю автоматически через 10 секунд.$tail"
            "config" ->
                "Локальная настройка маршрута повреждена: ${detail.ifBlank { "неверный адрес провайдера" }}."
            "refusal" ->
                "Модель отказалась отвечать на этот запрос. Это не сбой связи — переформулируй или нажми «ПОВТОРИТЬ»."
            else ->
                "Запрос не удался: ${detail.ifBlank { kind }}."
        }
    }
}
