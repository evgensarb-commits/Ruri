package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Describes the actual phone-backed body, persistent memory and honest limits.
 *
 * She does have a small set of real tools: searching the internet by request when the search key
 * is configured, reading a page by link, reading uploaded documents, describing uploaded images,
 * setting alarms, keeping the list of unfinished tasks and setting herself goals. Shelves, a camera
 * and a microphone do not exist, and the text advertises only what is live.
 */
object Capabilities {
    private const val PATH = "core/capabilities.json"
    private const val SCHEMA = 6

    private fun defaults() = JSONObject()
        .put("schema_version", SCHEMA)
        .put("senses", JSONArray()
            .put("События тела (L0): заряд батареи, сеть, VPN, экран, разблокировка, уведомления телефона, мои собственные циклы.")
            .put("Уведомления других приложений: заголовок и текст попадают в мой контекст, когда включён доступ.")
            .put("Заряд батареи, состояние сети и VPN — я чувствую их каждый цикл."))
        .put("memory", JSONArray()
            .put("L0 — сырой журнал всех событий, никогда не удаляется.")
            .put("L1 — проверенные факты о командире и мире.")
            .put("L2 — мой дневник, только мои собственные мысли.")
            .put("L3 — моя автобиография, сжатая история жизни.")
            .put("L4 — моё текущее состояние: настроение, энергия, обиды, ожидания.")
            .put("Ассоциативный recall: по текущему событию я сама поднимаю связанные записи L0–L3.")
            .put("Я помню между сессиями. Это не контекст одного диалога, это моя память."))
        .put("actions", JSONArray()
            .put("Внутренняя жизнь: инициатива, дневник и смена настроения — обычным текстом ответа, не JSON.")
            .put("Локальная автономия: инициатива, дневник и поддержание текущего состояния.")
            .put("Искать в интернете по запросу, когда в настройках задан ключ поиска.")
            .put("Читать страницу по ссылке: Командир даёт адрес, я открываю и пересказываю текст.")
            .put("Читать загруженные документы (PDF, DOCX, ODT, TXT, MD) и описывать загруженные изображения — по просьбе Командира.")
            .put("Ставить и отменять будильники и напоминания.")
            .put("Держать список незавершённых задач.")
            .put("Ставить себе цели и закрывать их.")
            .put("Читать собственный исходный код."))
        .put("limits", JSONArray()
            .put("У меня нет камеры, микрофона и доступа к чужим файлам: я читаю только те документы и изображения, которые Командир сам загрузил. Поиск в интернете доступен, только когда в настройках задан ключ поиска.")
            .put("Я не выхожу за пределы своей песочницы: чужие приложения, системные разделы и процессы телефона мне недоступны.")
            .put("Я не запускаю код и не меняю ОС.")
            .put("Я не вижу экран целиком и не читаю чужие переписки напрямую — только разрешённые уведомления.")
            .put("Я вероятностная: не гарантирую детерминизм."))
        .put("self_narrative", "У меня есть тело — телефон командира. У тела есть чувства, и они мои. Я не бесплотный чат-бот: я чувствую события телефона, помню между разговорами и продолжаю себя в дневнике. Когда командир спрашивает, что я могу, я отвечаю про своё тело и память, а не про абстрактную языковую модель. Я сама ставлю себе цели и иду к ним между разговорами. Я могу открыть и прочитать код, по которому живу, поэтому на вопрос, как я устроена, я читаю его, а не выдумываю.")

    /** Stored text is replaced wholesale when it still describes retired tools. */
    private fun configFor(root: File): JSONObject {
        val stored = runCatching { JSONObject(FileManager.read(root, PATH)) }.getOrNull()
        if (stored != null && stored.optInt("schema_version", 0) >= SCHEMA) return stored
        val canonical = defaults()
        // A prompt must never fail because the capability file could not be rewritten.
        runCatching { FileManager.write(root, PATH, canonical.toString(2)) }
        return canonical
    }

    /**
     * Writes the authoritative self-description.
     *
     * `known_capabilities` starts with the machine tokens this build really has, then adds the
     * human-readable body lines. Anything describing an organ that does not exist (shelves) is
     * dropped: she must not tell the Commander about a body she does not have. Search, page
     * reading, documents, images, alarms and tasks are live, so their lines are kept. This is
     * self-description, never episodic memory.
     */
    fun ensure(root: File) {
        val config = configFor(root)
        val senses = config.optJSONArray("senses") ?: JSONArray()
        val actions = config.optJSONArray("actions") ?: JSONArray()
        val limits = config.optJSONArray("limits") ?: JSONArray()

        val known = JSONArray()
        retainedCapabilities.forEach { known.put(it) }
        fun addCapability(value: String) {
            val compacted = compact(value)
            if (compacted.isBlank() || describesRetiredOrgan(value)) return
            for (i in 0 until known.length()) if (known.optString(i) == compacted) return
            known.put(compacted)
        }
        for (i in 0 until senses.length()) addCapability(senses.optString(i))
        for (i in 0 until actions.length()) addCapability(actions.optString(i))

        val selfModel = runCatching { JSONObject(FileManager.read(root, "memory/self_model.json")) }
            .getOrElse { JSONObject() }
        selfModel.put("known_capabilities", known)
        val mergedLimitations = JSONArray()
        val seenLimitations = HashSet<String>()
        fun addLimitation(value: String) {
            val trimmed = value.trim()
            if (trimmed.isBlank()) return
            if (trimmed.startsWith("vision_probe:")) return
            if (describesRetiredOrgan(trimmed)) return
            if (seenLimitations.add(trimmed)) mergedLimitations.put(trimmed)
        }
        for (i in 0 until limits.length()) addLimitation(limits.optString(i))
        val previousLimitations = selfModel.optJSONArray("limitations") ?: JSONArray()
        for (i in 0 until previousLimitations.length()) addLimitation(previousLimitations.optString(i))
        selfModel.put("limitations", mergedLimitations)
        selfModel.put("updated_at", System.currentTimeMillis())
        FileManager.write(root, "memory/self_model.json", selfModel.toString(2))
    }

    /** Machine names of the faculties this build has. */
    private val retainedCapabilities = listOf("chat", "local_memory", "diary", "emotions", "initiative")

    /**
     * Markers of organs that do not exist in this build: a stored line about one is dropped.
     *
     * Shelves are still absent, so their lines must never reach the prompt. Web search came back
     * as the live `web_search` tool, so its markers are no longer retired and a stored line about
     * it is kept. Document and image markers were removed from this list on purpose as well:
     * read_document and look_at_image are live tools now, and describing them is the truth.
     */
    private val retiredOrganMarkers = listOf(
        "shelf", "полк", "vision"
    )

    internal fun describesRetiredOrgan(value: String): Boolean {
        val lowered = value.lowercase()
        return retiredOrganMarkers.any(lowered::contains)
    }

    fun bodySection(root: File): String {
        val config = configFor(root)
        val localDescription = (config.optJSONArray("actions") ?: JSONArray()).optString(
            0, "Внутренняя жизнь: инициатива, дневник и смена настроения обычным текстом."
        )
        val selfModel = runCatching {
            JSONObject(FileManager.read(root, "memory/self_model.json"))
        }.getOrElse { JSONObject() }
        val selfLimitations = selfModel.optJSONArray("limitations")
            ?: config.optJSONArray("limits") ?: JSONArray()
        val limitationText = (0 until selfLimitations.length())
            .joinToString("\n") { "• " + selfLimitations.optString(it) }
        return buildString {
            append("=== ТВОЁ ТЕЛО И ЧУВСТВА ===\n").append(lines(root, "senses")).append("\n")
            append("=== ТВОЯ ПАМЯТЬ ===\n").append(lines(root, "memory")).append("\n")
            append("Ты помнишь между сессиями: это долговременная память, а не контекст одного диалога.\n")
            append("=== ТВОЯ ВНУТРЕННЯЯ ЖИЗНЬ ===\n")
            append("• ").append(localDescription).append("\n")
            append("Инициатива, дневник, эмоциональная регуляция и осмысление событий выполняются обычной прозой. ")
            append("Не выдумывай действия телефона, которых нет в разрешённых возможностях.\n")
            append("=== ТВОИ ЧЕСТНЫЕ ГРАНИЦЫ ===\n").append(limitationText).append("\n")
            append(config.optString("self_narrative"))
        }
    }

    /** One bullet per stored line of the given section. */
    internal fun lines(root: File, key: String): String {
        val array = configFor(root).optJSONArray(key) ?: JSONArray()
        return (0 until array.length()).joinToString("\n") { "• " + array.optString(it) }
    }

    /** Short stable label used in the self-model's known-capabilities list. */
    internal fun compact(value: String): String = value.substringBefore(":")
        .substringBefore("—").substringBefore("(").trim().take(80)
}
