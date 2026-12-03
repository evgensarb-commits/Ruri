package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Durable store of the alarms and daily reminders Ru-R1 sets for the Commander.
 *
 * Shape of `memory/alarms.json`:
 * `{"alarms":[{"id","at","label","kind","state","created_at"}]}`. For `once` the `at` is an
 * epoch-millisecond number, for `daily` it is the wall-clock string "HH:MM".
 *
 * Storage alone is not enough: a firing alarm has to be findable in her own memory later, so
 * every stored change also reaches L0 through [FileManager.appendEvent]. A firing alarm writes
 * both an `alarm_fired` record and a `message` record — [MemoryRetriever] only collects
 * `message` and `phone_notification` events, so an `alarm_fired` line by itself would be
 * invisible to her when she tries to remember what woke the Commander.
 *
 * Everything here is pure file work: tests and the tool layer can use it without Android.
 */
object Alarms {
    const val PATH = "memory/alarms.json"
    const val KIND_ONCE = "once"
    const val KIND_DAILY = "daily"
    const val STATE_ACTIVE = "active"
    const val STATE_DONE = "done"
    const val STATE_CANCELLED = "cancelled"

    /** How many alarms may wait at the same time. */
    const val MAX_ACTIVE = 20
    const val MAX_LABEL = 80

    /** Furthest moment a one-shot alarm may point at. */
    const val MAX_AHEAD_MS = 365L * 24L * 60L * 60L * 1000L

    /**
     * How late a moment may be and still count as "now".
     *
     * A little tolerance accepts the second a request needs to travel from her reply to the
     * store. Anything older is a moment that was missed while the phone was off, and ringing for
     * it hours later would be a false alarm.
     */
    const val MISSED_GRACE_MS = 60_000L

    private const val DEFAULT_LABEL = "будильник"

    /** One stored alarm. [at] is used by `once`, [time] by `daily`. */
    data class Alarm(
        val id: String,
        val kind: String,
        val at: Long,
        val time: String,
        val label: String,
        val state: String,
        val createdAt: Long
    )

    /** Outcome of a store operation, with the wording she can repeat to the Commander. */
    data class SetResult(val ok: Boolean, val message: String, val alarm: Alarm? = null)

    /** A free-form `at` resolved against a concrete moment. */
    data class AtRequest(val kind: String, val at: Long, val time: String, val whenText: String)

    fun readAll(root: File): JSONArray {
        val raw = FileManager.read(root, PATH)
        if (raw.isBlank()) return JSONArray()
        val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: return JSONArray()
        return parsed.optJSONArray("alarms") ?: JSONArray()
    }

    fun list(root: File): List<Alarm> {
        val stored = readAll(root)
        val out = ArrayList<Alarm>(stored.length())
        for (i in 0 until stored.length()) {
            stored.optJSONObject(i)?.let { out.add(fromJson(it)) }
        }
        return out
    }

    fun active(root: File): List<Alarm> = list(root).filter { it.state == STATE_ACTIVE }

    fun activeCount(root: File): Int = active(root).size

    fun find(root: File, id: String): Alarm? {
        if (id.isBlank()) return null
        return list(root).firstOrNull { it.id == id }
    }

    /**
     * Resolves what the Commander called an alarm into a stored id.
     *
     * The model usually still has the id from the confirmation line, but across a restarted
     * conversation it may only remember "будильник в 7:30". An id match always wins; a label or
     * a time is accepted only when it identifies exactly one active alarm.
     */
    fun resolveId(root: File, raw: String, now: Long = System.currentTimeMillis()): String? {
        val query = raw.trim()
        if (query.isBlank()) return null
        if (find(root, query) != null) return query
        val candidates = active(root)
        candidates.firstOrNull { it.label.equals(query, ignoreCase = true) }?.let { return it.id }
        val lowered = query.lowercase(Locale.US)
        val byTime = candidates.filter { alarm ->
            val moment = if (alarm.kind == KIND_DAILY) alarm.time else describeWhen(alarm.at, now)
            moment.isNotBlank() && moment.lowercase(Locale.US).contains(lowered)
        }
        return byTime.singleOrNull()?.id
    }

    /**
     * Stores one alarm and journals the request.
     *
     * [at] is what the model said: a `Long` epoch moment for a one-shot alarm, or a string such
     * as "07:30", "завтра 07:30", "2026-12-05T07:30" or "через 15 минут". For a daily reminder
     * only a wall-clock time makes sense, so a full date-time contributes just its HH:MM.
     */
    fun add(root: File, at: Any?, label: String, kind: String, now: Long = System.currentTimeMillis()): SetResult {
        val normalizedKind = normalizeKind(kind)
        val request = when (normalizedKind) {
            KIND_DAILY -> dailyRequest(at)
                ?: return SetResult(false, "Не поняла время «$at»: для ежедневного напоминания нужно время вида 07:30.")
            else -> onceRequest(at, now)
                ?: return SetResult(false, notUnderstood(at))
        }
        return add(root, request, label, now)
    }

    /** Stores one alarm from an already resolved moment. */
    fun add(root: File, request: AtRequest, label: String, now: Long = System.currentTimeMillis()): SetResult {
        val kind = normalizeKind(request.kind)
        val cleanLabel = cleanLabel(label)
        if (kind == KIND_ONCE) {
            if (request.at <= 0L) return SetResult(false, notUnderstood(request.at))
            if (request.at < now - MISSED_GRACE_MS) {
                return SetResult(false, "Это время уже прошло: ${describeWhen(request.at, now)}. Назови другое.")
            }
            if (request.at > now + MAX_AHEAD_MS) {
                return SetResult(false, "Слишком далеко вперёд: больше 365 дней я будильники не ставлю.")
            }
        } else if (parseTimeOfDay(request.time) == null) {
            return SetResult(false, "Не поняла ежедневное время «${request.time}».")
        }

        val stored = readAll(root)
        var activeStored = 0
        for (i in 0 until stored.length()) {
            if (stored.optJSONObject(i)?.optString("state") == STATE_ACTIVE) activeStored++
        }
        if (activeStored >= MAX_ACTIVE) {
            return SetResult(false, "Не могу поставить: уже $MAX_ACTIVE активных будильников. Сначала отмени лишние.")
        }

        val alarm = Alarm(
            id = newId(),
            kind = kind,
            at = if (kind == KIND_ONCE) request.at else 0L,
            time = if (kind == KIND_DAILY) parseTimeOfDay(request.time).orEmpty() else "",
            label = cleanLabel,
            state = STATE_ACTIVE,
            createdAt = now
        )
        stored.put(toJson(alarm))
        write(root, stored)
        // The store records the request itself. Whether an exact alarm was actually armed is
        // written by AlarmScheduler once Android has answered, so a refused permission leaves
        // both facts: the alarm exists, and it is not exact.
        FileManager.appendEvent(root, event("alarm_set", alarm, now)
            .put("exact", false)
            .put("scheduled", false)
            .put("exact_note", "armed_later"))
        return SetResult(true, confirmation(alarm, now), alarm)
    }

    /** Closes a one-shot alarm; a daily reminder stays active for its next occurrence. */
    fun complete(root: File, id: String, now: Long = System.currentTimeMillis()): Boolean {
        if (id.isBlank()) return false
        val stored = readAll(root)
        var changed = false
        for (i in 0 until stored.length()) {
            val item = stored.optJSONObject(i) ?: continue
            if (item.optString("id") != id) continue
            if (item.optString("kind", KIND_ONCE) == KIND_DAILY) continue
            if (item.optString("state") == STATE_DONE) continue
            item.put("state", STATE_DONE)
            changed = true
        }
        if (changed) write(root, stored)
        return changed
    }

    fun cancel(root: File, id: String, now: Long = System.currentTimeMillis()): Boolean {
        if (id.isBlank()) return false
        val stored = readAll(root)
        var target: Alarm? = null
        for (i in 0 until stored.length()) {
            val item = stored.optJSONObject(i) ?: continue
            if (item.optString("id") != id) continue
            if (item.optString("state") != STATE_ACTIVE) continue
            item.put("state", STATE_CANCELLED)
            target = fromJson(item)
        }
        val cancelled = target ?: return false
        // The record stays: she remembers that an alarm existed and was called off, and the
        // journal shows the same fact once.
        write(root, stored)
        FileManager.appendEvent(root, event("alarm_cancelled", cancelled, now))
        return true
    }

    /**
     * Marks an alarm as fired: journal record, the memory line she can find again, and the
     * state change that closes a one-shot alarm.
     */
    fun fire(root: File, alarm: Alarm, now: Long = System.currentTimeMillis()): Alarm? {
        val stored = find(root, alarm.id) ?: return null
        if (stored.state != STATE_ACTIVE) return null
        FileManager.appendEvent(root, event("alarm_fired", stored, now).put("trigger_at", now))
        FileManager.appendEvent(root, JSONObject()
            .put("type", "message")
            .put("ts", now)
            .put("source", "agent")
            .put("who", "ruri")
            .put("text", memoryLine(stored))
            .put("alarm_id", stored.id)
            .put("kind", stored.kind)
            .put("label", stored.label))
        if (stored.kind == KIND_ONCE) complete(root, stored.id, now)
        return find(root, stored.id)
    }

    /** The line a firing alarm leaves in her own memory. */
    fun memoryLine(alarm: Alarm): String = "Сработал будильник: ${cleanLabel(alarm.label)}"

    /** A moment that passed while the phone was off and may not be replayed as a fresh alarm. */
    fun missedOccurrence(alarm: Alarm, now: Long): Long? = when (alarm.kind) {
        KIND_ONCE -> alarm.at.takeIf { it > 0L && it < now - MISSED_GRACE_MS }
        KIND_DAILY -> triggerOnDay(alarm.time, now).takeIf { it > 0L && it < now - MISSED_GRACE_MS }
        else -> null
    }

    fun recordBootSkip(root: File, alarm: Alarm, now: Long, missedByMs: Long) {
        FileManager.appendEvent(root, event("boot_alarm_skipped", alarm, now)
            .put("missed_by_ms", missedByMs)
            .put("reason", "moment_passed_while_off"))
    }

    /** Alarms whose moment has arrived and which have not been closed yet. */
    fun due(root: File, now: Long = System.currentTimeMillis()): List<Alarm> =
        active(root).filter { isDue(it, now) }

    /** True once the alarm's own moment has been reached. */
    fun isDue(alarm: Alarm, now: Long): Boolean = when (alarm.kind) {
        KIND_ONCE -> alarm.at > 0L && alarm.at <= now
        KIND_DAILY -> triggerOnDay(alarm.time, now).let { it > 0L && it <= now }
        else -> false
    }

    fun nextTriggerMs(alarm: Alarm, now: Long = System.currentTimeMillis()): Long = when (alarm.kind) {
        KIND_DAILY -> nextDailyTriggerMs(alarm.time, now)
        KIND_ONCE -> alarm.at.takeIf { it > 0L } ?: 0L
        else -> 0L
    }

    /** The moment of `time` on the day `now` falls on. */
    fun triggerOnDay(time: String, now: Long): Long = dayTriggerMs(time, now, 0)

    /** The next moment of `time`: today if it is still ahead, otherwise tomorrow. */
    fun nextDailyTriggerMs(time: String, now: Long): Long {
        if (parseTimeOfDay(time) == null) return 0L
        val today = dayTriggerMs(time, now, 0)
        return if (today > now) today else dayTriggerMs(time, now, 1)
    }

    /** "07:30" or "7:30" in, "07:30" out; null when it is not a wall-clock time. */
    fun parseTimeOfDay(raw: String): String? {
        val match = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(raw.trim()) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return String.format(Locale.US, "%02d:%02d", hour, minute)
    }

    /** Resolves the free-form wording of a moment, or null when it cannot be understood. */
    fun parseAt(raw: String, kind: String = KIND_ONCE, now: Long = System.currentTimeMillis()): AtRequest? {
        val text = raw.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ")
        if (text.isBlank()) return null
        if (normalizeKind(kind) == KIND_DAILY) {
            val time = dailyTimeOf(text) ?: return null
            return AtRequest(KIND_DAILY, 0L, time, "ежедневно в $time")
        }
        relativeMs(text, now)?.let { return onceRequest(it, now) }
        absoluteMs(text, now)?.let { return onceRequest(it, now) }
        epochMs(text)?.let { return onceRequest(it, now) }
        return null
    }

    /** "сегодня 07:30", "завтра 07:30", "05.12.2026 07:30" or "ежедневно в 07:30". */
    fun describeWhen(atMs: Long, now: Long): String {
        if (atMs <= 0L) return "время не задано"
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val clock = SimpleDateFormat("HH:mm", Locale.US)
        return when (day.format(Date(atMs))) {
            day.format(Date(now)) -> "сегодня " + clock.format(Date(atMs))
            day.format(Date(now + 24L * 60L * 60L * 1000L)) -> "завтра " + clock.format(Date(atMs))
            else -> SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(atMs))
        }
    }

    fun describeAlarm(alarm: Alarm, now: Long = System.currentTimeMillis()): String =
        if (alarm.kind == KIND_DAILY) "ежедневно в ${alarm.time}" else describeWhen(alarm.at, now)

    private fun confirmation(alarm: Alarm, now: Long): String {
        val tail = "(id ${alarm.id})"
        return if (alarm.kind == KIND_DAILY) {
            "Напоминание поставлено: «${alarm.label}» — ежедневно в ${alarm.time} $tail"
        } else {
            "Будильник поставлен: «${alarm.label}» — ${describeWhen(alarm.at, now)} $tail"
        }
    }

    private fun notUnderstood(at: Any?): String =
        "Не поняла время «$at». Скажи как «07:30», «завтра 07:30», «2026-12-05T07:30» или «через 15 минут»."

    private fun cleanLabel(label: String): String =
        label.trim().take(MAX_LABEL).ifBlank { DEFAULT_LABEL }

    private fun normalizeKind(kind: String): String =
        if (kind.trim().lowercase(Locale.US) == KIND_DAILY) KIND_DAILY else KIND_ONCE

    private fun onceRequest(at: Long, now: Long): AtRequest? {
        if (at <= 0L) return null
        return AtRequest(KIND_ONCE, at, "", describeWhen(at, now))
    }

    private fun onceRequest(at: Any?, now: Long): AtRequest? = when (at) {
        is Number -> onceRequest(at.toLong(), now)
        is String -> parseAt(at, KIND_ONCE, now)
        else -> null
    }

    private fun dailyRequest(at: Any?): AtRequest? {
        val text = when (at) {
            is Number -> return null
            is String -> at
            else -> return null
        }
        val time = dailyTimeOf(text.trim().lowercase(Locale.US)) ?: return null
        return AtRequest(KIND_DAILY, 0L, time, "ежедневно в $time")
    }

    private fun dailyTimeOf(text: String): String? {
        parseTimeOfDay(text)?.let { return it }
        val cleaned = text
            .removePrefix("ежедневно")
            .removePrefix("каждый день")
            .removePrefix("в ")
            .trim()
        parseTimeOfDay(cleaned)?.let { return it }
        for (pattern in DATE_TIME_PATTERNS) {
            val ms = parseWith(pattern, text) ?: continue
            return SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))
        }
        return null
    }

    private fun relativeMs(text: String, now: Long): Long? {
        val match = Regex("^через\\s+(\\d{1,4})\\s+(\\S+)$").matchEntire(text) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        val unit = match.groupValues[2]
        val step = when {
            unit.startsWith("мин") -> 60_000L
            unit.startsWith("час") || unit == "ч" -> 3_600_000L
            unit.startsWith("д") || unit.startsWith("сут") -> 86_400_000L
            else -> return null
        }
        return now + amount * step
    }

    private fun absoluteMs(text: String, now: Long): Long? {
        val named = when {
            text.startsWith("сегодня ") -> 0
            text.startsWith("завтра ") -> 1
            else -> -1
        }
        val clockText = if (named >= 0) text.substringAfter(' ').removePrefix("в ").trim() else text.removePrefix("в ").trim()
        val time = parseTimeOfDay(clockText)
        if (time != null) {
            return when (named) {
                // A named day is honoured as named; the store rejects it if it has already passed.
                0 -> triggerOnDay(time, now)
                1 -> dayTriggerMs(time, now, 1)
                // A bare clock time means today, or tomorrow when today's moment has gone.
                else -> {
                    val today = triggerOnDay(time, now)
                    if (today > now) today else dayTriggerMs(time, now, 1)
                }
            }
        }
        for (pattern in DATE_TIME_PATTERNS) parseWith(pattern, text)?.let { return it }
        return null
    }

    /**
     * Accepted absolute shapes.
     *
     * Both `T` and `t` are listed: the caller lower-cases the phrase before matching keywords, so
     * an ISO timestamp arrives as "2026-12-05t07:30" and the quoted uppercase literal never matched.
     */
    private val DATE_TIME_PATTERNS = listOf(
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd't'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm",
        "yyyy-MM-dd't'HH:mm",
        "yyyy-MM-dd HH:mm",
        "dd.MM.yyyy HH:mm"
    )

    private fun parseWith(pattern: String, text: String): Long? = runCatching {
        val format = SimpleDateFormat(pattern, Locale.US)
        format.isLenient = false
        format.parse(text)?.time
    }.getOrNull()

    private fun epochMs(text: String): Long? =
        text.takeIf { it.matches(Regex("\\d{12,14}")) }?.toLongOrNull()?.takeIf { it > 0L }

    private fun dayTriggerMs(time: String, now: Long, shiftDays: Int): Long {
        val normalized = parseTimeOfDay(time) ?: return 0L
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = now
        calendar.set(Calendar.HOUR_OF_DAY, normalized.substring(0, 2).toInt())
        calendar.set(Calendar.MINUTE, normalized.substring(3, 5).toInt())
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        if (shiftDays != 0) calendar.add(Calendar.DAY_OF_YEAR, shiftDays)
        return calendar.timeInMillis
    }

    private fun toJson(alarm: Alarm): JSONObject = JSONObject()
        .put("id", alarm.id)
        .put("at", if (alarm.kind == KIND_DAILY) alarm.time else alarm.at)
        .put("label", alarm.label)
        .put("kind", alarm.kind)
        .put("state", alarm.state)
        .put("created_at", alarm.createdAt)

    private fun fromJson(item: JSONObject): Alarm {
        val kind = normalizeKind(item.optString("kind", KIND_ONCE))
        val rawAt = item.opt("at")
        return Alarm(
            id = item.optString("id"),
            kind = kind,
            at = if (kind == KIND_ONCE) numericAt(rawAt) else 0L,
            time = if (kind == KIND_DAILY) parseTimeOfDay(rawAt?.toString().orEmpty()).orEmpty() else "",
            label = cleanLabel(item.optString("label")),
            state = item.optString("state").ifBlank { STATE_ACTIVE },
            createdAt = item.optLong("created_at", 0L)
        )
    }

    private fun numericAt(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun event(type: String, alarm: Alarm, now: Long): JSONObject = JSONObject()
        .put("type", type)
        .put("ts", now)
        .put("source", "alarms")
        .put("alarm_id", alarm.id)
        .put("kind", alarm.kind)
        .put("label", alarm.label)
        .put("at", if (alarm.kind == KIND_DAILY) alarm.time else alarm.at)

    private fun write(root: File, stored: JSONArray) {
        FileManager.write(root, PATH, JSONObject().put("alarms", stored).toString(2))
    }

    private fun newId(): String = "alm-" + UUID.randomUUID().toString().replace("-", "").take(12)
}
