package com.ruri

import org.json.JSONObject
import java.io.File

object Receipts {
    private const val PATH = "memory/receipts.json"
    private val lock = Any()

    /**
     * Loads the receipt store. A parse failure is corruption, not an empty store: the raw file
     * is copied to `backup/receipts_corrupt_<ts>.json` before the store is reset, so the
     * Commander's dedup history is never silently destroyed. A blank or missing file is simply
     * the first run and needs no backup.
     */
    private fun all(root: File): JSONObject {
        val raw = FileManager.read(root, PATH)
        if (raw.isBlank()) return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            preserveCorrupt(root, raw)
            JSONObject()
        }
    }

    private fun preserveCorrupt(root: File, raw: String) {
        try {
            val directory = File(root, "backup")
            if (!directory.exists() && !directory.mkdirs()) return
            val stamp = System.currentTimeMillis()
            var target = File(directory, "receipts_corrupt_$stamp.json")
            var suffix = 1
            while (target.exists()) {
                target = File(directory, "receipts_corrupt_${stamp}_${suffix++}.json")
            }
            target.writeText(raw, Charsets.UTF_8)
        } catch (_: Exception) {
            // Best effort: losing the backup must not stop the receipt write.
        }
    }

    fun mark(root: File, id: String, field: String, v: Boolean) {
        if (id.isBlank()) return
        synchronized(lock) {
            val a = all(root)
            val r = a.optJSONObject(id) ?: JSONObject()
            r.put(field, v)
            r.put("updated_at", System.currentTimeMillis())
            a.put(id, r)
            FileManager.write(root, PATH, a.toString(2))
        }
    }

    fun delivered(root: File, id: String) = mark(root, id, "delivered", true)
    fun readByRuri(root: File, id: String) = mark(root, id, "read_by_ruri", true)
    fun readByCommander(root: File, id: String) = mark(root, id, "read_by_commander", true)
    fun repliedByRuri(root: File, id: String) = mark(root, id, "replied_by_ruri", true)
    fun commanderReplied(root: File, id: String) = mark(root, id, "commander_replied", true)

    fun export(root: File): String = synchronized(lock) { all(root).toString() }
}
