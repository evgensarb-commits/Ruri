package com.ruri

import org.json.JSONObject
import java.io.File

object Receipts {
    private const val PATH = "memory/receipts.json"
    private val lock = Any()

    private fun all(root: File): JSONObject =
        runCatching { JSONObject(FileManager.read(root, PATH)) }.getOrElse { JSONObject() }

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

    /**
     * Marks a batch of messages in one read/modify/write transaction. The chat used to cross
     * the WebView bridge and rewrite receipts.json once per visible Ruri message on every refresh.
     */
    fun readByCommanderMany(root: File, ids: Collection<String>) {
        val unique = ids.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (unique.isEmpty()) return
        synchronized(lock) {
            val a = all(root)
            val now = System.currentTimeMillis()
            var changed = false
            for (id in unique) {
                val r = a.optJSONObject(id) ?: JSONObject()
                if (!r.optBoolean("read_by_commander", false)) {
                    r.put("read_by_commander", true).put("updated_at", now)
                    a.put(id, r)
                    changed = true
                }
            }
            if (changed) FileManager.write(root, PATH, a.toString(2))
        }
    }

    fun delivered(root: File, id: String) = mark(root, id, "delivered", true)
    fun readByRuri(root: File, id: String) = mark(root, id, "read_by_ruri", true)
    fun readByCommander(root: File, id: String) = mark(root, id, "read_by_commander", true)
    fun repliedByRuri(root: File, id: String) = mark(root, id, "replied_by_ruri", true)
    fun commanderReplied(root: File, id: String) = mark(root, id, "commander_replied", true)

    fun export(root: File): String = synchronized(lock) { all(root).toString() }
}
