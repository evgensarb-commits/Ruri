package com.ruri

import org.json.JSONObject

/**
 * The rules that decide what a fact is worth and where it belongs.
 *
 * Three things were being lost. A fact carried no weight, so a passing remark and a promise were
 * stored the same way and ranked the same way. Facts had no kind, so her own feelings could be
 * filed as facts about the Commander. And deduplication compared normalized strings exactly, so the
 * same claim written two slightly different ways became two facts.
 */
object MemoryPolicy {

    /** 1 = trivia, 5 = promise, decision, preference, a name, a date. */
    const val MIN_IMPORTANCE = 1
    const val MAX_IMPORTANCE = 5

    /** At or above this a fact is pinned into every prompt, whatever the conversation is about. */
    const val PINNED_AT = 4

    /** Pinned facts are the exception, not the roadmap: five is already a lot of prompt. */
    const val MAX_PINNED = 5

    /** Same claim written differently: this much token overlap means update, not insert. */
    const val DEDUPE_OVERLAP = 0.8

    const val KIND_COMMANDER = "commander"
    const val KIND_WORLD = "world"
    const val KIND_RELATIONSHIP = "relationship"
    const val KIND_PROMISE = "promise"

    private val KINDS = setOf(KIND_COMMANDER, KIND_WORLD, KIND_RELATIONSHIP, KIND_PROMISE)

    /** Words that carry no meaning for comparing two facts. */
    private val stopWords = setOf(
        "и", "в", "во", "не", "что", "он", "на", "я", "с", "со", "как", "а", "то", "все", "она",
        "так", "его", "но", "да", "ты", "к", "у", "же", "вы", "за", "бы", "по", "только", "ее",
        "мне", "было", "вот", "от", "меня", "еще", "нет", "о", "из", "ему", "теперь", "когда",
        "даже", "ну", "вдруг", "ли", "если", "уже", "или", "ни", "быть", "был", "него", "до",
        "вас", "нибудь", "опять", "уж", "вам", "ведь", "там", "потом", "себя", "ничего", "ей",
        "может", "они", "тут", "где", "есть", "надо", "ней", "для", "мы", "тебя", "их", "чем",
        "была", "сам", "чтоб", "без", "будто", "чего", "раз", "тоже", "себе", "под", "будет",
        "ж", "тогда", "кто", "этот", "того", "потому", "этого", "какой", "совсем", "ним", "здесь",
        "этом", "один", "почти", "мой", "тем", "чтобы", "нее", "были", "куда", "зачем", "всех",
        "никогда", "можно", "при", "наконец", "два", "об", "другой", "хоть", "после", "над",
        "больше", "тот", "через", "эти", "нас", "про", "всего", "них", "какая", "много", "разве",
        "три", "эту", "моя", "впрочем", "хорошо", "свою", "этой", "перед", "иногда", "лучше",
        "чуть", "том", "нельзя", "такой", "им", "более", "всегда", "конечно", "всю", "между",
        "это", "очень"
    )

    /** Reads importance from a stored or proposed fact; anything unusable becomes zero. */
    fun importanceOf(fact: JSONObject): Int {
        val raw = when (val value = fact.opt("importance")) {
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        if (!raw.isFinite()) return 0
        return raw.toInt().coerceIn(0, MAX_IMPORTANCE)
    }

    /** A fact is pinned when it is important enough and neither rejected nor challenged. */
    fun isPinnable(fact: JSONObject): Boolean {
        val status = fact.optString("status", Provenance.STATUS_ASSERTED)
        return importanceOf(fact) >= PINNED_AT &&
            status != Provenance.STATUS_REJECTED &&
            status != Provenance.STATUS_CHALLENGED
    }

    /**
     * True when this text is one of her own feelings rather than a fact about the world.
     *
     * The diary already records them as L2. A first-person sentence with feeling vocabulary is an
     * entry for the diary, not a claim about the Commander.
     */
    fun looksLikeOwnState(text: String): Boolean {
        val lowered = text.lowercase()
        // A promise or an intention is a fact even when it is written in the first person.
        if (Regex("(обеща|договор|решил|буду|сделаю)").containsMatchIn(lowered) &&
            !Regex("(мне грустно|мне тревожно|мне одиноко|мне обидно|мне тоскливо)")
                .containsMatchIn(lowered)
        ) return false
        return Regex("(я чувству|мне грустно|мне радостно|я скучаю|я боюсь|" +
            "мне тревожно|я злюсь|я устала|я влюбилась|мне одиноко|я переживаю|я волнуюсь|" +
            "мне обидно|я счастлива|мне тоскливо|я ревную)").containsMatchIn(lowered)
    }

    /** Normalizes a fact text for comparison: lowercase, alphanumerics only, single spaces. */
    fun normalizeText(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .split(" ")
        .filter { it.isNotEmpty() }
        .joinToString(" ")

    /** Content words only: short tokens and stop words carry no signal. */
    fun tokens(value: String): Set<String> = normalizeText(value)
        .split(" ")
        .filter { it.length >= 3 && it !in stopWords }
        .toSet()

    /**
     * Share of the smaller token set that both texts contain.
     *
     * Comparing against the smaller set rather than the union is deliberate: the second telling of
     * a fact usually adds words ("он работает в банке" and "он работает в банке в центре"), and a
     * union-based ratio would call those different facts.
     */
    fun overlapRatio(left: String, right: String): Double {
        val a = tokens(left)
        val b = tokens(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val shared = a.count { it in b }
        return shared.toDouble() / minOf(a.size, b.size)
    }

    /**
     * Finds the fact in [facts] that already says this, if any.
     *
     * @return the index, or -1 when the claim is new.
     */
    fun findDuplicateText(facts: org.json.JSONArray, text: String): Int {
        val exact = normalizeText(text)
        for (i in 0 until facts.length()) {
            val fact = facts.optJSONObject(i) ?: continue
            if (normalizeText(fact.optString("text")) == exact) return i
        }
        for (i in 0 until facts.length()) {
            val fact = facts.optJSONObject(i) ?: continue
            if (overlapRatio(text, fact.optString("text")) >= DEDUPE_OVERLAP) return i
        }
        return -1
    }

    /** Content words, counted: the measure of how much a fact actually says. */
    fun informationOf(text: String): Int = tokens(text).size

    /**
     * Combines an existing fact with a newly stated version of it without losing anything.
     *
     * Leaving the old text in place was safe but dropped true additions ("he likes coffee" told
     * after "he likes coffee with milk in the morning" lost the milk forever the other way round).
     * Overwriting was worse. So the merge is asymmetric on purpose:
     *  - a longer new wording wins, because it says more;
     *  - a shorter new wording never replaces the longer stored one;
     *  - when each side carries content the other lacks, the unique parts are appended instead of
     *    being chosen between.
     */
    fun mergeTexts(existing: String, incoming: String): String {
        val old = existing.trim()
        val new = incoming.trim()
        if (old.isEmpty()) return new
        if (new.isEmpty()) return old
        if (normalizeText(old) == normalizeText(new)) return old

        val oldTokens = tokens(old)
        val newTokens = tokens(new)
        if (newTokens.containsAll(oldTokens)) return new   // strictly more information
        if (oldTokens.containsAll(newTokens)) return old   // nothing new was said
        if (newTokens.size > oldTokens.size) return new

        // Each side has something the other does not: keep both, without repeating a clause.
        val unique = newTokens - oldTokens
        if (unique.isEmpty()) return old
        val addedClause = new.split(Regex("[,;:]")).map { it.trim() }
            .filter { part -> part.isNotEmpty() && tokens(part).any { it in unique } }
            .joinToString(", ")
        if (addedClause.isBlank()) return old
        val base = old.trimEnd('.', '!', '?', ' ', ',')
        return "$base, $addedClause".take(300)
    }

    /** Coerces a proposed kind; unknown values fall back to the category the extractor used. */
    fun kindOf(candidate: JSONObject): String {
        val explicit = candidate.optString("kind").trim().lowercase()
        if (explicit in KINDS) return explicit
        return when (candidate.optString("category").trim().lowercase()) {
            "commander_task" -> KIND_PROMISE
            "preference", "personal_context", "habit" -> KIND_COMMANDER
            "project", "goal" -> KIND_WORLD
            "relationship" -> KIND_RELATIONSHIP
            else -> KIND_COMMANDER
        }
    }

    /**
     * The facts that go into every prompt regardless of the topic.
     *
     * Rejected entries never qualify; among the rest the most important and most recent win, so
     * the list stays short without silently dropping what matters most.
     */
    fun pinnedFacts(facts: org.json.JSONArray, limit: Int = MAX_PINNED): List<JSONObject> {
        val candidates = ArrayList<JSONObject>()
        for (i in 0 until facts.length()) {
            val fact = facts.optJSONObject(i) ?: continue
            if (!isPinnable(fact)) continue
            val text = fact.optString("text").trim()
            if (text.isBlank() || text.contains(SecretRedactor.PLACEHOLDER)) continue
            candidates.add(fact)
        }
        return candidates
            .sortedWith(
                compareByDescending<JSONObject> { importanceOf(it) }
                    .thenByDescending { it.optDouble("confidence", 0.0) }
                    .thenByDescending { it.optLong("last_confirmed_at", it.optLong("updated_at", 0L)) }
            )
            .take(limit.coerceIn(0, MAX_PINNED))
    }
}
