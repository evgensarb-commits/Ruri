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

    // ---------------------------------------------------------------- P2a

    @Test
    fun invalidActionReasonNamesAnExtraKey() {
        val action = JSONObject()
            .put("action", "set_task")
            .put("text", "Позвонить маме")
            .put("bogus_key", 1)
        val reason = ChatEngine.invalidActionReason(action)
        assertTrue("the offending key must be named: $reason", reason.contains("bogus_key"))
        assertTrue("and it must say they are extra: $reason", reason.contains("лишние"))
    }

    @Test
    fun invalidActionReasonNamesTheBadParameter() {
        val action = JSONObject().put("action", "set_task").put("text", "ab")
        val reason = ChatEngine.invalidActionReason(action)
        assertTrue("the text parameter must be named: $reason", reason.contains("text"))
        assertTrue("and described as a parameter problem: $reason", reason.contains("параметр"))
    }

    @Test
    fun invalidActionReasonNamesAnUnknownAction() {
        val reason = ChatEngine.invalidActionReason(JSONObject().put("action", "frobnicate"))
        assertTrue("the unknown action must be named: $reason", reason.contains("frobnicate"))
    }

    // ---------------------------------------------------------------- P2b

    @Test
    fun honestSearchFailureReportIsNotAMismatch() {
        val root = root("honest-search")
        try {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "commander").put("text", "Найди свежие новости"))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_result").put("action", "web_search").put("ok", false)
                .put("text", "Поиск не сработал: HTTP 503"))

            val result = OutcomeDigest.verifyClaims(root,
                "Я поискала в интернете, но web_search вернул ошибку, ничего не нашла")

            assertNull("an honest failure report must not be flagged", result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun honestReadFailureReportIsNotAMismatch() {
        val root = root("honest-read")
        try {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "commander").put("text", "Прочитай документ"))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_result").put("action", "read_document").put("ok", false)
                .put("text", "Не удалось открыть файл"))

            val result = OutcomeDigest.verifyClaims(root,
                "Я прочитала документ, но read_document не сработал, не удалось прочитать")

            assertNull("an honest read failure must not be flagged", result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aSearchClaimWithoutTheToolIsStillFlagged() {
        val root = root("false-search")
        try {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "commander").put("text", "Что нового?"))
            // No web_search result in this turn, and the reply claims success (no failure phrase).
            val result = OutcomeDigest.verifyClaims(root, "Я поискала в интернете и нашла статью.")
            assertNotNull("an unsupported success claim must still be flagged", result)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- P2c

    @Test
    fun wakeAfterCommanderDoesNotHideTheChatTurnsToolResults() {
        val root = root("wake-after-commander")
        try {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "commander").put("text", "Прочитай документ"))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_result").put("action", "read_document").put("ok", true)
                .put("text", "текст документа"))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "wake").put("reason", "мысль_по_эмоциям"))

            val result = OutcomeDigest.verifyClaims(root, "прочитала документ")

            assertNull("the open chat turn must include its tool result despite the later wake", result)
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- P3a

    @Test
    fun leanFollowupKeepsAllToolResultsInOriginalOrder() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "СИСТЕМА"))
        // 40 dialogue turns; 7 tool results interleaved early and one after dialogue 35, so later
        // dialogue originally followed the last tool result.
        for (i in 0 until 40) {
            messages.put(JSONObject().put("role", "user").put("content", "диалог $i"))
            if (i < 7) messages.put(JSONObject().put("role", "user")
                .put("content", "РЕЗУЛЬТАТ ИНСТРУМЕНТА tool$i:\nok"))
            if (i == 35) messages.put(JSONObject().put("role", "user")
                .put("content", "РЕЗУЛЬТАТ ИНСТРУМЕНТА tool7:\nok"))
        }

        val lean = ChatEngine.leanFollowup(messages)
        val contents = (0 until lean.length()).map { lean.getJSONObject(it).optString("content") }

        assertEquals("exactly the last 30 dialogue turns survive", 30,
            contents.count { it.startsWith("диалог ") })
        val tools = contents.filter { it.startsWith("РЕЗУЛЬТАТ ИНСТРУМЕНТА") }
        assertEquals("all eight tool results are kept", 8, tools.size)
        val order = tools.map { Regex("tool(\\d)").find(it)!!.groupValues[1].toInt() }
        assertEquals("tool results keep their original relative order", (0..7).toList(), order)
        val lastToolAt = contents.indexOfFirst { it.contains("tool7") }
        val dialogue36At = contents.indexOfFirst { it.startsWith("диалог 36") }
        assertTrue("the last tool result must not be moved after dialogue that followed it: $contents",
            lastToolAt in 0 until dialogue36At)
    }

    // ---------------------------------------------------------------- P3b

    @Test
    fun proposalFromThinkerKeepsItsOrigin() {
        val root = root("proposal-origin")
        try {
            val field = ChatStyle.appearanceFields().first().first
            val (ok, _) = ChatEngine.executeTool(
                root, "propose_appearance",
                JSONObject().put("field", field).put("value", "длинные волосы")
                    .put("reason", "проверка происхождения"),
                origin = "thinker"
            )
            assertTrue(ok)
            val pending = AppearanceChange.pending(root)
            assertEquals("the proposal keeps its origin", "thinker",
                pending.getJSONObject(0).optString("origin"))
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- P3c

    @Test
    fun theRecallPromptDoesNotPromiseAnUntrueCount() {
        val section = ChatStyle.memorySelfServiceSection()
        assertFalse("the prompt must not claim 'до трёх' while up to 20 are inserted",
            section.contains("трёх"))
    }
}
