package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp

object EmotionEngine {
    private const val CONFIG = "core/emotions.json"
    private const val STATE = "memory/emotions.json"
    private const val LN2 = 0.6931471805599453
    private const val HOUR = 3600000.0

    private fun ch(min: Int, max: Int, base: Int, half: Int) = JSONObject()
        .put("min", min).put("max", max).put("base", base).put("half_life_h", half)

    private fun defaults() = JSONObject().put("schema_version", 2)
        .put("channels", JSONObject()
            // affection is attachment, not a mood: a 12-hour half-life pulled every gain back to
            // 50 within a day, so it looked frozen no matter what she reported changing.
            .put("joy", ch(0, 100, 50, 6)).put("affection", ch(0, 100, 50, 120))
            .put("anger", ch(0, 100, 10, 3)).put("sadness", ch(0, 100, 20, 8))
            .put("anxiety", ch(0, 100, 20, 4)).put("interest", ch(0, 100, 30, 2))
            // lust: floor of 30 and a short half-life, so it fades on its own in an ordinary
            // conversation and only a lewd exchange pushes it up.
            .put("boredom", ch(0, 100, 20, 1)).put("lust", ch(30, 100, 30, 2))
            .put("fatigue", ch(0, 100, 20, 4)).put("longing", ch(0, 100, 20, 6)))
        .put("drift", JSONObject()
            .put("activity_fatigue", 3).put("activity_boredom_relief", 6)
            .put("cycle_fatigue", 2).put("cycle_boredom_relief", 4)
            .put("idle_fatigue_relief_per_h", 2).put("idle_boredom_per_h", 4)
            .put("silence_longing_per_h", 5).put("silence_longing_after_h", 1.5)
            .put("fatigue_recovery_h", 7).put("silence_growth_h", 9).put("messages_to_satisfy", 8)
            .put("initiative_threshold", 30).put("initiative_gamma", 1.1).put("guarantee_at_100", true)
            .put("veto_allowed", true).put("initiative_mode", "drive_chance").put("drive_check_interval_min", 0)
            .put("initiative_cooldown_min", 10).put("activity_fatigue_message", 4).put("activity_fatigue_task", 6)
            .put("boredom_solo_relief", 4)
            .put("reply_longing_relief", 20).put("message_longing_relief", 10)
            .put("shelf_interest", 10).put("search_ok_interest", 8).put("search_ok_joy", 4)
            .put("search_fail_anger", 6).put("search_fail_anxiety", 3)
            .put("ignored_anger", 12).put("ignored_sadness", 10)
            .put("reply_anger_relief", 8).put("reply_sadness_relief", 6).put("reply_joy", 5)
            // Lust answers to the conversation only: no clock and no affection feed it.
            .put("lust_from_flirt", 18).put("lust_from_adult_topic", 25)
            .put("lust_fall_plain_message", 6).put("affection_from_close_talk", 2)
            .put("base_initiative_h", 3.5).put("base_cooldown_h", 3)
            .put("thought_threshold", 18).put("thought_gamma", 0.9).put("thought_cooldown_min", 12)
            // Diary cadence. Routine thoughts cannot be written faster than this, fatigue
            // stretches the gap, and above the pause threshold the diary rests. Without these in
            // the defaults the numbers lived only in code and could not be tuned.
            .put("diary_min_gap_min", 60).put("diary_max_gap_min", 240)
            .put("diary_pause_fatigue_at", 95)
            // An unsolicited message needs a real quiet window since the last real contact.
            .put("initiative_min_silence_min", 15))
        .put("lexicon", JSONObject()
            .put("sadness", JSONArray().put("груст").put("плохо").put("тоска").put("тяжело").put("печал"))
            .put("joy", JSONArray().put("рад").put("счаст").put("весел").put("круто").put("кайф"))
            .put("anger", JSONArray().put("зл").put("бесит").put("раздраж").put("достал"))
            .put("anxiety", JSONArray().put("тревож").put("боюсь").put("страш").put("беспоко"))
            .put("affection", JSONArray().put("люблю").put("нежн").put("обним"))
            .put("lust", JSONArray().put("хочу тебя").put("томн").put("возбужд").put("целую").put("малыш").put("пошл").put("секс").put("кис")
                .put("трахн").put("вымокл").put("мокрая").put("течёт").put("внутрь").put("глубже").put("стонала"))
            .put("longing", JSONArray().put("скучаю по тебе").put("тоскую").put("не хватает тебя").put("скучаю")))

    @Synchronized
    fun ensure(root: File) {
        if (!FileManager.exists(root, CONFIG)) FileManager.write(root, CONFIG, defaults().toString(2))
        val cfg = config(root); val def = defaults()
        val dc = def.optJSONObject("channels"); val cc = cfg.optJSONObject("channels") ?: JSONObject().also { cfg.put("channels", it) }
        // Remove retired channels before merging defaults; otherwise legacy configs would keep
        // recreating hurt/calm in every state snapshot after the value migration below.
        cc.remove("hurt")
        cc.remove("calm")
        // desire became lust. Without this the numbers stayed under the old key while the new
        // channel started from its base, which is exactly how a value looks frozen.
        if (cc.has("desire") && !cc.has("lust")) {
            cc.put("lust", cc.optJSONObject("desire"))
            cc.remove("desire")
        }
        for (k in dc.keys()) if (!cc.has(k)) cc.put(k, dc.get(k))
        val st = readState(root); val v = st.optJSONObject("values") ?: JSONObject()
        if (v.has("hurt")) { val h = v.optDouble("hurt", 0.0)
            v.put("anger", v.optDouble("anger", 0.0) + h / 2); v.put("sadness", v.optDouble("sadness", 0.0) + h / 2); v.remove("hurt") }
        v.remove("calm")
        if (v.has("desire") && !v.has("lust")) {
            v.put("lust", v.optDouble("desire", 30.0))
            v.remove("desire")
        }
        for (k in cc.keys()) if (!v.has(k)) v.put(k, cc.optJSONObject(k).optDouble("base", 50.0))
        if (!cfg.optBoolean("fatigue_reset_v1", false)) {
            v.put("fatigue", 50.0)
            cfg.put("fatigue_reset_v1", true)
        }
        val dd = def.optJSONObject("drift"); val cd = cfg.optJSONObject("drift") ?: JSONObject().also { cfg.put("drift", it) }
        for (k in dd.keys()) if (!cd.has(k)) cd.put(k, dd.get(k))
        val dl = def.optJSONObject("lexicon"); val cl = cfg.optJSONObject("lexicon") ?: JSONObject().also { cfg.put("lexicon", it) }
        for (k in dl.keys()) { val arr = cl.optJSONArray(k) ?: JSONArray().also { cl.put(k, it) }; val da = dl.optJSONArray(k)
            for (i in 0 until da.length()) { val w = da.optString(i); var found = false
                for (j in 0 until arr.length()) if (arr.optString(j) == w) found = true
                if (!found) arr.put(w) } }
        if (cl.has("desire") && !cl.has("lust")) {
            cl.put("lust", cl.optJSONArray("desire"))
            cl.remove("desire")
        }
        cfg.put("schema_version", 2)
        FileManager.write(root, CONFIG, cfg.toString(2))
        val now = System.currentTimeMillis()
        val lastTick = st.optLong("last_tick_at", 0L).takeIf { it > 0L } ?: now
        writeState(root, v, now, lastTick, st.optLong("last_cycle_at", 0L))
    }

    private fun config(root: File) = runCatching { JSONObject(FileManager.read(root, CONFIG)) }.getOrElse { defaults() }
    private fun channels(root: File): Map<String, JSONObject> {
        val o = config(root).optJSONObject("channels") ?: JSONObject(); val m = LinkedHashMap<String, JSONObject>()
        for (k in o.keys()) m[k] = o.optJSONObject(k) ?: JSONObject(); return m
    }
    fun drift(root: File): JSONObject = config(root).optJSONObject("drift") ?: JSONObject()

    private fun readState(root: File) = runCatching { JSONObject(FileManager.read(root, STATE)) }.getOrElse { JSONObject() }
    fun readValues(root: File): JSONObject {
        val v = readState(root).optJSONObject("values"); if (v != null) return v
        val out = JSONObject(); for ((n, c) in channels(root)) out.put(n, c.optDouble("base", 50.0)); return out
    }
    private fun writeState(root: File, v: JSONObject, now: Long, tick: Long, cycle: Long) {
        val state = readState(root)
        state.put("values", v).put("updated_at", now)
            .put("last_tick_at", tick).put("last_cycle_at", cycle)
        FileManager.write(root, STATE, state.toString(2))
    }
    private fun clamp(x: Double, c: JSONObject) = x.coerceIn(c.optDouble("min", 0.0), c.optDouble("max", 100.0))
    fun snapshot(root: File) = JSONObject(readValues(root).toString())

    @Synchronized
    fun applyDelta(root: File, delta: JSONObject, source: String): JSONObject =
        applyDeltaInternal(root, delta, source, null)

    @Synchronized
    private fun applyDeltaOnce(root: File, delta: JSONObject, source: String, messageId: String): JSONObject =
        applyDeltaInternal(root, delta, source, messageId.takeIf { it.isNotBlank() })

    private fun applyDeltaInternal(root: File, delta: JSONObject, source: String, messageId: String?): JSONObject {
        val now = System.currentTimeMillis()
        val state = readState(root)
        val processed = state.optJSONArray("processed_message_deltas") ?: JSONArray()
        val dedupeKey = messageId?.let { "$source:$it" }
        if (dedupeKey != null && (0 until processed.length()).any { processed.optString(it) == dedupeKey }) {
            val current = state.optJSONObject("values") ?: readValues(root)
            return JSONObject().put("before", current).put("delta", JSONObject())
                .put("after", current).put("mood", moodLabel(current)).put("duplicate", true)
        }
        val before = state.optJSONObject("values")?.let { JSONObject(it.toString()) } ?: readValues(root)
        val after = JSONObject()
        val applied = JSONObject()
        for ((name, channel) in channels(root)) {
            val current = before.optDouble(name, channel.optDouble("base", 50.0))
            val amount = delta.optDouble(name, 0.0)
            val next = if (amount.isFinite() && amount != 0.0) clamp(current + amount, channel) else current
            after.put(name, next)
            if (amount.isFinite() && amount != 0.0) applied.put(name, amount)
        }
        state.put("values", after).put("updated_at", now)
            .put("last_tick_at", state.optLong("last_tick_at", now))
            .put("last_cycle_at", state.optLong("last_cycle_at", 0L))
        if (dedupeKey != null) {
            processed.put(dedupeKey)
            while (processed.length() > 2000) processed.remove(0)
            state.put("processed_message_deltas", processed)
        }
        FileManager.write(root, STATE, state.toString(2))
        val mood = moodLabel(after)
        if (applied.length() > 0) FileManager.appendEvent(root, JSONObject()
            .put("type", "emotion_delta").put("source", source).put("delta", applied)
            .put("after", after).put("mood", mood).put("ts", now))
        return JSONObject().put("before", before).put("delta", applied).put("after", after).put("mood", mood)
    }

    @Synchronized
    fun decay(root: File, now: Long) {
        val st = readState(root); val dtH = (now - st.optLong("updated_at", now)) / HOUR; if (dtH <= 0) return
        val v = readValues(root); val out = JSONObject()
        for ((n, c) in channels(root)) {
            val b = c.optDouble("base", 50.0)
            if (n == "fatigue" || n == "boredom" || n == "longing") {
                out.put(n, v.optDouble(n, b))
                continue
            }
            val h = c.optDouble("half_life_h", 6.0).coerceAtLeast(0.1)
            out.put(n, clamp(b + (v.optDouble(n, b) - b) * exp(-LN2 * dtH / h), c)) }
        writeState(root, out, now, st.optLong("last_tick_at", now), st.optLong("last_cycle_at", 0L))
    }

    @Synchronized
    fun tick(root: File, now: Long, lastSeen: Long, lastEventAt: Long) {
        val st = readState(root)
        val lastTick = st.optLong("last_tick_at", 0L).takeIf { it > 0L } ?: now
        val dtH = ((now - lastTick) / HOUR).coerceAtLeast(0.0)
        // Silence pressure only accumulates after the latest real Commander message.
        // Keep fatigue on wall-clock time; conversation relieves
        // boredom/longing and must also stop their silence timer from running retroactively.
        val silenceStart = if (lastSeen > 0L) maxOf(lastTick, lastSeen) else lastTick
        val silenceDtH = ((now - silenceStart) / HOUR).coerceAtLeast(0.0)
        decay(root, now)
        val d = drift(root)
        val delta = JSONObject()
        if (dtH > 0) {
            val fatigue = readValues(root).optDouble("fatigue", 0.0)
            delta.put("fatigue", -minOf(fatigue, (100.0 / d.optDouble("fatigue_recovery_h", 7.0)) * dtH))
            if (silenceDtH > 0.0) {
                val growth = (100.0 / d.optDouble("silence_growth_h", 9.0)) * silenceDtH
                delta.put("boredom", growth)
                delta.put("longing", growth)
            }
            // Lust is not fed by the hour or by affection any more. It was rising on a timetable,
            // which is the opposite of what it means: it should answer the conversation.
        }
        if (delta.length() > 0) applyDelta(root, delta, "life")
        val s2 = readState(root)
        writeState(root, readValues(root), now, now, s2.optLong("last_cycle_at", 0L))
    }

    @Synchronized
    fun onCycle(root: File) {
        val st = readState(root)
        val now = System.currentTimeMillis()
        val lastTick = st.optLong("last_tick_at", 0L).takeIf { it > 0L } ?: now
        writeState(root, readValues(root), now, lastTick, now)
    }

    @Synchronized
    fun onActiveTask(root: File) {
        val d = drift(root)
        applyDelta(root, JSONObject()
            .put("fatigue", d.optDouble("activity_fatigue_task", 6.0))
            .put("boredom", -d.optDouble("boredom_solo_relief", 4.0)), "active_task")
    }

    /**
     * Deliberately NOT `@Synchronized`.
     *
     * LifeStateEngine holds the L4 file lock and calls in here, while this method reads L4 and
     * writes the emotion marker. Holding the emotion monitor across those L4 accesses acquired
     * the two locks in opposite orders in the two threads — a real deadlock: the reply never came
     * (no error at all) and the worker was killed as an ANR. The L4 touches are now outside any
     * emotion monitor, and duplicate application is still prevented by the dedupe marker in
     * [applyDeltaOnce].
     */
    fun onCommanderMessage(root: File, text: String, msgId: String = "") {
        val l4 = runCatching {
            JSONObject(FileManager.read(root, "memory/L4_state.json"))
        }.getOrElse { JSONObject() }
        if (msgId.isNotBlank() && l4.optString("last_emotion_msg_id") == msgId) return

        val d = drift(root); val q = text.lowercase(); val delta = JSONObject()
        val lex = config(root).optJSONObject("lexicon")?.optJSONArray("lust") ?: JSONArray()
        var lewd = false
        for (i in 0 until lex.length()) {
            if (q.contains(lex.optString(i).lowercase())) {
                delta.put("lust", d.optDouble("lust_from_flirt", 18.0))
                lewd = true
                break
            }
        }
        if (RouteSelector.isAdultTopic(text)) {
            // Both signals stack: a message that is plainly lewd must lift lust fast, not gently.
            delta.put("lust", delta.optDouble("lust", 0.0) + d.optDouble("lust_from_adult_topic", 25.0))
            lewd = true
        }
        if (!lewd) {
            // Nothing lewd: let it fall, so it only stays high while it is being earned.
            delta.put("lust", -d.optDouble("lust_fall_plain_message", 6.0))
        }
        if (lewd) {
            // A lewd exchange also warms her towards him.
            delta.put("affection", d.optDouble("affection_from_close_talk", 2.0))
        }
        val satisfaction = 100.0 / d.optDouble("messages_to_satisfy", 8.0)
        delta.put("fatigue", delta.optDouble("fatigue", 0.0) + d.optDouble("activity_fatigue_message", 4.0))
        delta.put("boredom", delta.optDouble("boredom", 0.0) - satisfaction)
        delta.put("longing", delta.optDouble("longing", 0.0) - satisfaction)
        if (msgId.isNotBlank()) applyDeltaOnce(root, delta, "commander_message", msgId)
        else applyDelta(root, delta, "commander_message")
        if (msgId.isNotBlank()) {
            FileManager.updateL4EmotionMarker(root, "last_emotion_msg_id", msgId)
        }
    }

    /** Not `@Synchronized`: see [onCommanderMessage] — same L4 ordering rule. */
    fun onCommanderReply(root: File, msgId: String = "") {
        val l4 = runCatching {
            JSONObject(FileManager.read(root, "memory/L4_state.json"))
        }.getOrElse { JSONObject() }
        if (msgId.isNotBlank() && l4.optString("last_reply_emotion_msg_id") == msgId) return

        val d = drift(root)
        val delta = JSONObject().put("anger", -d.optDouble("reply_anger_relief", 8.0))
            .put("sadness", -d.optDouble("reply_sadness_relief", 6.0)).put("joy", d.optDouble("reply_joy", 5.0))
            .put("longing", -d.optDouble("reply_longing_relief", 20.0))
        if (msgId.isNotBlank()) applyDeltaOnce(root, delta, "commander_reply", msgId)
        else applyDelta(root, delta, "commander_reply")
        if (msgId.isNotBlank()) {
            FileManager.updateL4EmotionMarker(root, "last_reply_emotion_msg_id", msgId)
        }
    }

    fun onIgnored(root: File) { val d = drift(root)
        applyDelta(root, JSONObject().put("anger", d.optDouble("ignored_anger", 12.0)).put("sadness", d.optDouble("ignored_sadness", 10.0)), "ignored") }

    fun onShelfFile(root: File) = applyDelta(root, JSONObject().put("interest", drift(root).optDouble("shelf_interest", 10.0)), "shelf")

    fun onSearchResult(root: File, ok: Boolean) { val d = drift(root)
        applyDelta(root, if (ok) JSONObject().put("interest", d.optDouble("search_ok_interest", 8.0)).put("joy", d.optDouble("search_ok_joy", 4.0))
        else JSONObject().put("anger", d.optDouble("search_fail_anger", 6.0)).put("anxiety", d.optDouble("search_fail_anxiety", 3.0)), "search") }

    fun moodLabel(v: JSONObject): String = when {
        v.optDouble("anger", 0.0) > 60 && v.optDouble("sadness", 0.0) > 50 -> "обиженная"
        v.optDouble("anger", 0.0) > 60 -> "раздражённая"
        v.optDouble("sadness", 0.0) > 60 -> "грустная"
        v.optDouble("longing", 0.0) > 60 -> "тоскующая"
        v.optDouble("anxiety", 0.0) > 60 -> "тревожная"
        v.optDouble("joy", 0.0) > 60 && v.optDouble("affection", 0.0) > 60 -> "ласковая"
        v.optDouble("interest", 0.0) > 60 -> "увлечённая"
        v.optDouble("boredom", 0.0) > 60 -> "скучающая"
        v.optDouble("lust", 0.0) > 60 -> "томная"
        v.optDouble("fatigue", 0.0) > 70 -> "уставшая"
        else -> "собранная"
    }

    fun pressure(root: File): Double {
        val v = readValues(root)
        return (v.optDouble("boredom", 0.0) + v.optDouble("longing", 0.0)) / 2.0
    }

    fun initiativeGate(root: File, lastSeen: Long, now: Long, waiting: Boolean, lastInitiative: Long): Boolean {
        if (waiting) return false
        val d = drift(root)
        // A high leftover pressure must not trigger an unsolicited message immediately after
        // a conversation. Require a real quiet window independently of the emotional roll.
        val minimumSilenceMs = d.optLong("initiative_min_silence_min", 15L).coerceAtLeast(0L) * 60_000L
        if (lastSeen > 0L && (now - lastSeen).coerceAtLeast(0L) < minimumSilenceMs) return false
        val p = pressure(root)
        val threshold = d.optDouble("initiative_threshold", 30.0)
        if (p < threshold) return false
        val cooldown = initiativeCooldownMs(d, p, threshold)
        if (lastInitiative > 0L && now - lastInitiative < cooldown) return false
        val mode = d.optString("initiative_mode", "drive_chance")
        if (mode == "strict_guarantee") return p >= 100.0
        if (mode == "pure_autonomy") return true
        if (p >= 100.0 && d.optBoolean("guarantee_at_100", true)) return true
        val chance = Math.pow(((p - threshold) / (100.0 - threshold)).coerceIn(0.0, 1.0),
            d.optDouble("initiative_gamma", 1.1))
        val roll = initiativeRoll(now, p, lastSeen, lastInitiative)
        val passed = roll < chance
        FileManager.appendEvent(root, JSONObject()
            .put("type", "initiative_gate_evaluated")
            .put("pressure", p)
            .put("threshold", threshold)
            .put("cooldown_sec", cooldown / 1000L)
            .put("chance", chance)
            .put("roll", roll)
            .put("passed", passed)
            .put("ts", now))
        return passed
    }

    /**
     * The pause after her last initiative is emotional, not a scheduler: the more boredom
     * and longing she feels, the shorter it becomes. At full pressure it nearly disappears.
     */
    internal fun initiativeCooldownMs(drift: JSONObject, pressure: Double, threshold: Double): Double {
        val baseMinutes = drift.optDouble("initiative_cooldown_min", 10.0).coerceAtLeast(1.0)
        val span = (100.0 - threshold).coerceAtLeast(1.0)
        val heat = ((pressure - threshold) / span).coerceIn(0.0, 1.0)
        val factor = 1.0 - heat * 0.85
        return baseMinutes * factor * 60_000.0
    }

    /**
     * A thought turn has its own, softer gate than an initiative.
     *
     * Writing an entry to her diary needs less pressure than addressing the Commander, so
     * she keeps an inner life while she is not yet ready to message him. Both gates are
     * driven purely by emotion: no interval decides anything.
     */
    /**
     * Whether a thought turn may happen.
     *
     * The diary is her thinking log — the trace of a thought process, like a model's reasoning
     * trace. It used to be gated on emotional pressure (threshold 18 of 100) plus a long
     * cooldown, so a calm stretch produced no entries and the diary stayed empty for weeks.
     *
     * Pressure now shapes *what* she writes, never *whether* she writes. Only a short anti-spam
     * window remains: two entries minutes apart would be the same thought counted twice.
     */
    fun thoughtGate(root: File, now: Long, lastThoughtTurn: Long): Boolean {
        val d = drift(root)
        val p = pressure(root)
        val threshold = d.optDouble("thought_threshold", 18.0)
        if (!DiaryCadence.allows(root, now, lastThoughtTurn)) return false
        val span = (100.0 - threshold).coerceAtLeast(1.0)
        // Telemetry only: how strongly she was moved, not whether she may write.
        val intensity = Math.pow(((p - threshold) / span).coerceIn(0.0, 1.0),
            d.optDouble("thought_gamma", 0.9))
        val roll = initiativeRoll(now, p, lastThoughtTurn, 0L)
        FileManager.appendEvent(root, JSONObject()
            .put("type", "thought_gate_evaluated")
            .put("pressure", p)
            .put("threshold", threshold)
            .put("intensity", intensity)
            .put("roll", roll)
            .put("passed", true)
            .put("ts", now))
        return true
    }

    internal fun thoughtCooldownMs(drift: JSONObject, pressure: Double, threshold: Double): Double {
        val baseMinutes = drift.optDouble("thought_cooldown_min", 12.0).coerceAtLeast(1.0)
        val span = (100.0 - threshold).coerceAtLeast(1.0)
        val heat = ((pressure - threshold) / span).coerceIn(0.0, 1.0)
        return baseMinutes * (1.0 - heat * 0.9) * 60_000.0
    }

    internal fun initiativeRoll(now: Long, pressure: Double, lastSeen: Long, lastInitiative: Long): Double {
        var value = now xor pressure.toBits() xor
            (lastSeen * -7046029254386353131L) xor
            (lastInitiative * -4658895280553007687L)
        value = (value xor (value ushr 30)) * -4658895280553007687L
        value = (value xor (value ushr 27)) * -7723592293110705685L
        value = value xor (value ushr 31)
        return (value ushr 11).toDouble() / 9007199254740992.0
    }

    fun promptSection(root: File): String {
        val v = readValues(root)
        // English channel names only. Russian labels meant she sometimes wrote the delta
        // with a Russian key, which no channel could match, and her change vanished.
        val sb = StringBuilder("=== ТВОИ ЭМОЦИИ (0-100) ===\n")
        for (k in v.keys()) sb.append("• ").append(k).append(": ").append(v.optDouble(k).toInt()).append("\n")
        sb.append("Настроение: ").append(moodLabel(v)).append("\n")
        sb.append("ШКАЛА. 0=нет, 50=умеренно, 100=предел. Что значит каждый канал: " +
            "joy — ровно, тепло, ликую; anger — спокойна, раздражена, в ярости; " +
            "sadness — ровно, грустно, убита; anxiety — спокойна, тревожно, паника; " +
            "affection — безразличие, тепло, привязана до боли; " +
            "interest — безразлично, любопытно, захвачена; " +
            "boredom — занята, скучно, невыносимо; " +
            "fatigue — бодра, устала, вымотана; " +
            "longing — не скучаю, скучаю, места себе не нахожу; " +
            "lust — минимум 30, влечёт, страсть.\n")
        sb.append("Имена каналов — английские, ровно как выше. lust — похоть: минимум 30, в обычном разговоре затухает сам, растёт только от пошлых тем и растёт быстро. affection — привязанность: долгая величина, сама к 50 не возвращается.\n")
        val d = drift(root)
        sb.append("Давление скуки+тоски: ").append(pressure(root).toInt()).append("/100. Порог инициативы: ").append(d.optDouble("initiative_threshold", 40.0).toInt()).append(".\n")
        sb.append("Когда решаешь писать командиру или подумать, можешь добавить строку INITIATIVE_DECISION: write|think|veto: причина. veto = отложить по своей причине (автономия).\n")
        // The "no mandatory gesture" rule below is right for chat and wrong for a scene, where the
        // gesture is the content. Say which mode is in force instead of leaving the two to fight.
        sb.append("Эмоции влияют на тон и выбор слов. anger+sadness→суше и короче; boredom, longing и affection→чаще инициируй; interest→исследуй; fatigue→короче и реже.\n")
        if (ChatStyle.roleplayEnabled(root)) {
            sb.append("СЕЙЧАС ИДЁТ СЦЕНА: числа выше — внутренние. Они задают, что ты делаешь и " +
                "насколько резко, но описывать надо действие и тело, а не собственное состояние.\n")
        } else {
            sb.append("Это обычная переписка: обязательной ремарки-жеста в начале сообщения не нужно.\n")
        }
                sb.append("ХОЧЕШЬ ИЗМЕНИТЬ ЭМОЦИИ — в самом конце ответа одна строка, и только так:\n")
        sb.append("EMOTION_DELTA: {\"joy\":-10,\"affection\":+5,\"lust\":+15}\n")
        sb.append("Английские имена каналов из списка выше, целые числа, знак можно ставить, фигурные скобки на той же строке, ничего после. Эта строка НЕ показывается Командиру. Если написать её иначе, она попадёт в текст сообщения.\n")
        return sb.toString()
    }

    fun parseInitiativeDecision(reply: String): Pair<String, String> {
        val match = Regex("(?m)^INITIATIVE_DECISION:\\s*(write|think|veto)\\s*:?\\s*(.*)$").find(reply)
            ?: return reply to ""
        val detail = match.groupValues[2].trim()
        return reply.replace(match.value, "").trim() to
            (match.groupValues[1] + if (detail.isNotBlank()) ": $detail" else "")
    }

    /** Matches the marker however it is spelled or dressed up. */
    private val deltaMarker = Regex("(?i)emotion[_\\s-]?delta")

    /** Russian channel names mapped onto the real ones. */
    private val deltaSynonyms = mapOf(
        "нежность" to "affection", "привязанность" to "affection", "любовь" to "affection",
        "похоть" to "lust", "желание" to "lust", "возбуждение" to "lust", "страсть" to "lust",
        "радость" to "joy", "злость" to "anger", "гнев" to "anger", "раздражение" to "anger",
        "грусть" to "sadness", "печаль" to "sadness", "тоска" to "longing", "тревога" to "anxiety",
        "страх" to "anxiety", "интерес" to "interest", "скука" to "boredom", "усталость" to "fatigue"
    )

    /** The real channel names, so a synonym can be mapped without re-reading the config. */
    private val deltaChannels = setOf(
        "joy", "affection", "anger", "sadness", "anxiety", "interest",
        "boredom", "lust", "fatigue", "longing"
    )

    /** True when the reply carried the marker at all, whatever came of reading it. */
    fun hadDeltaMarker(reply: String): Boolean = deltaMarker.containsMatchIn(reply)

    /**
     * Splits the mood line off a reply and reads the numbers out of it.
     *
     * The old version accepted exactly `EMOTION_DELTA: {...}` at the start of a line and nothing
     * else. A model that put the JSON on the next line, wrapped the marker in bold or backticks, or
     * left a word after the brace kept the whole line: the Commander read her mood arithmetic as
     * prose while the numbers were discarded. Both symptoms had this single cause.
     */
    fun parseAndStrip(reply: String): Pair<String, JSONObject?> {
        var text = reply
        var delta: JSONObject? = null
        var pass = 0
        while (pass++ < 6) {
            val marker = deltaMarker.find(text) ?: break
            val lineStart = text.lastIndexOf('\n', marker.range.first).let { if (it < 0) 0 else it + 1 }
            val open = text.indexOf('{', marker.range.last + 1)
            val close = if (open >= 0) matchingBrace(text, open) else -1
            val lineEnd = text.indexOf('\n', marker.range.first).let { if (it < 0) text.length else it }
            if (open < 0 || close < 0) {
                // The marker without readable numbers: remove the line so it cannot reach him.
                text = text.removeRange(lineStart, (lineEnd + 1).coerceAtMost(text.length))
                continue
            }
            if (delta == null) delta = readDelta(text.substring(open, close + 1))
            // Prose the model wrote after the numbers on the same line is his to keep. When the
            // JSON sat on a later line the brace is past the line end, and slicing would throw.
            val tail = if (close < lineEnd) text.substring(close + 1, lineEnd).trim() else ""
            text = text.removeRange(lineStart, close + 1)
            if (tail.isNotEmpty()) {
                text = text.substring(0, lineStart) + tail + " " + text.substring(lineStart)
            }
        }
        return text.trim().replace(Regex("\n{3,}"), "\n\n") to delta
    }

    /** Index of the brace closing the object opened at [open], ignoring braces inside strings. */
    private fun matchingBrace(text: String, open: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in open until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
        }
        return -1
    }

    /**
     * Reads the numbers, repairing the shapes models actually produce.
     *
     * An explicit plus sign is the common case: `{"affection":+5}` is not valid JSON, and the old
     * parser threw the whole delta away for it.
     */
    internal fun readDelta(raw: String): JSONObject? {
        val parsed = parseLenient(raw) ?: return null
        val out = JSONObject()
        for (key in parsed.keys()) {
            val name = key.trim().lowercase()
            val target = when {
                deltaChannels.contains(name) -> name
                deltaSynonyms.containsKey(name) -> deltaSynonyms.getValue(name)
                else -> name
            }
            // org.json accepts "affection":+5 but stores the value as the STRING "+5", and
            // optDouble on a String returns the default. So an explicit plus sign — the most
            // natural way to write an increase — silently became zero, which is exactly why
            // affection never moved no matter what she reported changing.
            out.put(target, numberValue(parsed.opt(key)))
        }
        return out
    }

    /** Reads a channel value whether the model wrote a number, a string or an explicit plus. */
    private fun numberValue(value: Any?): Double = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().removePrefix("+").toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    private fun parseLenient(raw: String): JSONObject? {
        runCatching { return JSONObject(raw) }
        val fixed = raw
            .replace(Regex(":\\s*\\+"), ": ")
            .replace('\'', '"')
            .replace(Regex(",\\s*}"), "}")
            .replace(Regex("([{,]\\s*)([A-Za-z_][A-Za-z0-9_]*)\\s*:")) { m ->
                m.groupValues[1] + '"' + m.groupValues[2] + '"' + ":"
            }
        runCatching { return JSONObject(fixed) }
        return null
    }

    fun queryEmotions(root: File, query: String): Set<String> {
        val lex = config(root).optJSONObject("lexicon") ?: JSONObject(); val q = query.lowercase(); val out = LinkedHashSet<String>()
        for (k in lex.keys()) { val a = lex.optJSONArray(k) ?: JSONArray()
            for (i in 0 until a.length()) if (q.contains(a.optString(i).lowercase())) { out.add(k); break } }
        return out
    }
}
