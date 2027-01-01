package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1–P3 fixes from the prompt/tool audit.
 *
 * Each test pins the defect that was fixed, so the old behaviour cannot quietly return.
 */
class PromptToolFixesTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-fixes-$prefix").toFile().also { FileManager.init(it) }

    private fun facts(root: File): JSONArray =
        runCatching { JSONObject(FileManager.read(root, "memory/L1_facts.json")) }
            .getOrNull()?.optJSONArray("facts") ?: JSONArray()

    private fun journal(root: File): String = FileManager.read(root, "memory/L0_raw.jsonl")

    // ---------------------------------------------------------------- P1a

    @Test
    fun autonomousRememberFactIsRefused() {
        val root = root("refuse-fact")
        try {
            val (ok, message) = ChatEngine.executeTool(
                root, "remember_fact",
                JSONObject().put("text", "Командир любит зелёный чай"),
                origin = "thinker"
            )
            assertFalse("an autonomous fact write must be refused", ok)
            assertTrue("the refusal is explained: $message",
                message.contains("Факт из автономной мысли не записывается"))
            assertEquals("L1 must be untouched", 0, facts(root).length())
            assertTrue("the refusal must be journaled", journal(root).contains("fact_write_refused"))
            assertTrue("with the autonomous source", journal(root).contains("\"source\":\"thinker\""))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chatRememberFactStillWrites() {
        val root = root("chat-fact")
        try {
            val (ok, _) = ChatEngine.executeTool(
                root, "remember_fact",
                JSONObject().put("text", "Командир любит зелёный чай"),
                origin = "chat"
            )
            assertTrue("the chat path is unchanged", ok)
            assertEquals("the fact is stored from chat", 1, facts(root).length())
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- P1b

    @Test
    fun exhaustedFollowupAfterAToolReturnsEmptyNotTheErrorLiteral() {
        val root = root("tool-exhausted")
        try {
            val result = ToolLoop.runToolLoop(
                root,
                """{"action":"recall","query":"test"}""",
                JSONArray(),
                performTool = { _, _ -> true to "found" },
                requestNext = { null }
            )
            assertEquals("an exhausted follow-up must yield an empty thought, not an error literal", "",
                result)
            assertFalse("the publishable error literal must not leak",
                result.contains("Не удалось получить ответ после выполнения инструмента"))
        } finally {
            root.deleteRecursively()
        }
    }
}
