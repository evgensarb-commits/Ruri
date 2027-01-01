package com.ruri

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Web search through Serper.
 *
 * The Commander supplies the page address for [UrlReader]; this tool is the other half: it
 * asks a real search engine for pages matching a query and returns titles, links and short
 * snippets. It never fetches the pages themselves, so the model still has to call `read_url`
 * before quoting or relying on a page's content.
 *
 * The key is a third-party credential and lives only in the encrypted secret store
 * ([SecretStore]) under [SECRET_SLOT]; it never appears in config files, backups or tool text.
 */
object WebSearch {
    const val ENDPOINT = "https://google.serper.dev/search"
    const val SECRET_SLOT = "serper"
    const val MAX_RESULTS = 10
    const val MAX_QUERY = 300

    /** Read timeout for one search: results answer fast, unlike a chat completion. */
    private const val READ_TIMEOUT_MS = 20_000

    /** A search response is small; anything larger is an anomaly, not a result list. */
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    private const val MAX_TITLE = 120
    private const val MAX_LINK = 500
    private const val MAX_SNIPPET = 300

    fun hasKey(root: File): Boolean = SecretStore.hasSecret(root, SECRET_SLOT)

    /** Returns (ok, text). Never throws: every failure becomes a human-readable Russian message. */
    fun search(root: File, query: String, limit: Int = 8): Pair<Boolean, String> {
        val trimmedQuery = query.trim()
        if (!hasKey(root)) {
            return false to "Поиск не настроен: ключ Serper не задан в настройках."
        }
        if (trimmedQuery.isBlank()) {
            return false to "Поиск не сработал: пустой запрос."
        }
        if (trimmedQuery.length > MAX_QUERY) {
            return false to "Поиск не сработал: запрос длиннее $MAX_QUERY символов."
        }
        // Read the key only after the cheap checks: there is no reason to decrypt the store
        // for a request that is already known to be invalid.
        val apiKey = SecretStore.secretFor(root, SECRET_SLOT).trim()
        if (apiKey.isBlank()) {
            return false to "Поиск не настроен: ключ Serper не задан в настройках."
        }
        val take = limit.coerceIn(1, MAX_RESULTS)

        var connection: HttpURLConnection? = null
        return try {
            val http = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = Transport.CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("X-API-KEY", apiKey)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            connection = http
            val body = JSONObject().put("q", trimmedQuery).put("num", take)
            http.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = http.responseCode
            if (code !in 200..299) {
                return if (code == 401 || code == 403) {
                    false to "Поиск не сработал: ключ Serper не принят (HTTP $code)."
                } else {
                    false to "Поиск не сработал: HTTP $code"
                }
            }
            val raw = http.inputStream.use { stream ->
                val bytes = readBoundedStream(stream, MAX_RESPONSE_BYTES)
                    ?: return false to "Поиск вернул слишком большой ответ."
                bytes.toString(Charsets.UTF_8)
            }
            formatResults(raw, trimmedQuery, take)
        } catch (e: Exception) {
            false to (e.message ?: "Ошибка поиска")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun formatResults(raw: String, query: String, limit: Int): Pair<Boolean, String> {
        val organic = runCatching { JSONObject(raw).optJSONArray("organic") }.getOrNull()
        if (organic == null || organic.length() == 0) {
            return false to "Поиск ничего не нашёл по запросу «$query»."
        }
        val lines = ArrayList<String>()
        for (index in 0 until organic.length()) {
            if (lines.size >= limit) break
            val item = organic.optJSONObject(index) ?: continue
            val link = item.optString("link").trim()
            // A malformed or non-web link is useless: read_url would refuse it anyway.
            if (!link.lowercase().startsWith("http://") && !link.lowercase().startsWith("https://")) continue
            val title = SecretRedactor.redactText(item.optString("title").trim().take(MAX_TITLE))
            val safeLink = SecretRedactor.redactText(link.take(MAX_LINK))
            val snippet = SecretRedactor.redactText(item.optString("snippet").trim().take(MAX_SNIPPET))
            lines.add("${lines.size + 1}. $title\n   $safeLink\n   $snippet")
        }
        if (lines.isEmpty()) {
            return false to "Поиск ничего не нашёл по запросу «$query»."
        }
        return true to (lines.joinToString("\n") +
            "\nТекст страницы целиком читается инструментом read_url по ссылке.")
    }
}

/**
 * Reads at most [maxBytes] from [input]; returns null the moment the stream would exceed it.
 *
 * Chunked on purpose: a provider or search engine that streams an endless body must not be able
 * to exhaust memory before the limit is discovered. Shared by web search and the chat transport.
 */
internal fun readBoundedStream(input: java.io.InputStream, maxBytes: Int): ByteArray? {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() + count > maxBytes) return null
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
