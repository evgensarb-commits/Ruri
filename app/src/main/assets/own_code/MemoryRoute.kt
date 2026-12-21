package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Which model route does the background extraction run on.
 *
 * By default nothing changes: `models[0]`, the same route every other background task uses. The
 * point is the switch. Fact extraction is a small JSON job — a few hundred tokens out — and paying
 * the chat model's rate for it was one of the reasons a single turn cost thousands of tokens. A
 * cheap instruct route usually follows a strict schema better than a role-play-tuned one as well.
 *
 * Set `extraction_route` in `core/config.json` to a route id (or to a model name) and extraction
 * moves there alone. Anything unrecognised falls back to the first route, so a typo degrades to
 * today's behaviour instead of stopping memory.
 */
object MemoryRoute {

    const val CONFIG_KEY = "extraction_route"

    /** The route extraction should use, given the parsed runtime config. */
    internal fun pick(config: JSONObject): JSONObject? {
        val models = config.optJSONArray("models") ?: JSONArray()
        if (models.length() == 0) return null
        val wanted = config.optString(CONFIG_KEY).trim()
        if (wanted.isBlank()) return models.optJSONObject(0)

        for (i in 0 until models.length()) {
            val model = models.optJSONObject(i) ?: continue
            if (model.optString("id").equals(wanted, ignoreCase = true) ||
                model.optString("name").equals(wanted, ignoreCase = true)
            ) return model
        }
        // A route that no longer exists must not stop extraction: fall back, and let the caller see
        // which one was actually used.
        return models.optJSONObject(0)
    }

    /** Route id that extraction will actually use, for the journal. */
    internal fun describe(config: JSONObject): String {
        val model = pick(config) ?: return "none"
        return model.optString("id").ifBlank { model.optString("name", "models[0]") }
    }

    /** Reads the runtime config and answers for the real app. */
    fun routeId(root: File): String = runCatching {
        describe(JSONObject(SecretStore.readRuntimeConfig(root)))
    }.getOrDefault("none")
}
