package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Tombstone {
    private const val PATH = "memory/tombstones.json"
    private val lock = Any()

    /**
     * Loads the tombstone store, preserving any unreadable file first. Missing `ids` is treated
     * as corruption (the shape the rest of the app relies on), so the raw file is copied to
     * `backup/tombstones_corrupt_<ts>.json` before the store is replaced. A blank or missing
     * file is a fresh install and needs no backup.
     */
    private fun load(root: File): JSONObject? {
        val raw = FileManager.read(root, PATH)
        if (raw.isBlank()) return null
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        if (parsed == null || parsed.optJSONArray("ids") == null) {
            preserveCorrupt(root, raw)
            return null
        }
        return parsed
    }

    private fun preserveCorrupt(root: File, raw: String) {
        try {
            val directory = File(root, "backup")
            if (!directory.exists() && !directory.mkdirs()) return
            val stamp = System.currentTimeMillis()
            var target = File(directory, "tombstones_corrupt_$stamp.json")
            var suffix = 1
            while (target.exists()) {
                target = File(directory, "tombstones_corrupt_${stamp}_${suffix++}.json")
            }
            target.writeText(raw, Charsets.UTF_8)
        } catch (_: Exception) {
            // Best effort: losing the backup must not stop the tombstone write.
        }
    }

    fun ids(root: File): Set<String> = synchronized(lock) {
        val j = load(root) ?: return@synchronized emptySet()
        val a = j.optJSONArray("ids") ?: JSONArray()
        (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toSet()
    }

    fun add(root: File, id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            val j = load(root) ?: JSONObject()
            val a = j.optJSONArray("ids") ?: JSONArray().also { j.put("ids", it) }
            if ((0 until a.length()).any { a.optString(it) == id }) return
            a.put(id)
            FileManager.write(root, PATH, j.toString(2))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message_deleted")
                .put("target_id", id)
                .put("ts", System.currentTimeMillis()))
        }
    }

    fun isDeleted(root: File, id: String): Boolean = id.isNotBlank() && id in ids(root)
}
