package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OutcomeDigest.verifyClaims] must compare a capability claim with what the journal shows
 * actually happened in the current turn. Search, reading and vision are live tools now, so an
 * honest report of using them is not a lie; the same claim without a successful tool result
 * inside the turn is a mismatch.
 */
class OutcomeDigestClaimsTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-claims-$prefix").toFile()

    private fun commander(root: File, text: String = "Вот файл, прочитай его") {
        FileManager.appendEvent(root, JSONObject()
            .put("type", "message").put("who", "commander").put("text", text))
    }

    private fun toolResult(root: File, action: String, ok: Any) {
        FileManager.appendEvent(root, JSONObject()
            .put("type", "tool_result").put("action", action).put("ok", ok)
            .put("text", "результат инструмента"))
    }

    private fun l4(root: File): JSONObject =
        JSONObject(FileManager.read(root, "memory/L4_state.json"))

    private fun journal(root: File): List<String> =
        FileManager.read(root, "memory/L0_raw.jsonl").lineSequence()
            .filter { it.isNotBlank() }
            .toList()

    @Test
    fun honestDocumentReadIsNotAMismatch() {
        val root = root("document")
        try {
            FileManager.init(root)
            commander(root)
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_call").put("action", "read_document")
                .put("params", JSONObject().put("name", "budget.pdf")))
            toolResult(root, "read_document", true)

            val result = OutcomeDigest.verifyClaims(root, "Я прочитала документ, там говорится о бюджете.")

            assertNull("a successful read_document excuses the claim", result)
            assertFalse("no correction is stored", l4(root).has("pending_correction"))
            assertTrue("no claim_mismatch event is written",
                journal(root).none { it.contains("claim_mismatch") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun honestImageLookIsNotAMismatch() {
        val root = root("image")
        try {
            FileManager.init(root)
            commander(root, "Посмотри, что на фото")
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_call").put("action", "look_at_image")
                .put("params", JSONObject().put("name", "sea.jpg")))
            toolResult(root, "look_at_image", true)

            val result = OutcomeDigest.verifyClaims(root, "На фото я вижу море и маяк.")

            assertNull("a successful look_at_image excuses the claim", result)
            assertFalse("no correction is stored", l4(root).has("pending_correction"))
            assertTrue("no claim_mismatch event is written",
                journal(root).none { it.contains("claim_mismatch") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun honestPageReadIsNotAMismatch() {
        val root = root("page")
        try {
            FileManager.init(root)
            commander(root, "Прочитай страницу по ссылке")
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_call").put("action", "read_url")
                .put("params", JSONObject().put("url", "https://example.com/article")))
            toolResult(root, "read_url", true)

            val result = OutcomeDigest.verifyClaims(root, "Я изучил страницу по ссылке, вот краткое содержание.")

            assertNull("a successful read_url excuses the claim", result)
            assertFalse("no correction is stored", l4(root).has("pending_correction"))
            assertTrue("no claim_mismatch event is written",
                journal(root).none { it.contains("claim_mismatch") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedToolDoesNotExcuseTheClaim() {
        val root = root("failed")
        try {
            FileManager.init(root)
            commander(root)
            toolResult(root, "read_document", false)

            val result = OutcomeDigest.verifyClaims(root, "прочитала документ")

            assertNotNull("a failed read_document does not excuse the claim", result)
            val claims = result!!.getJSONArray("claims")
            assertEquals(1, claims.length())
            assertEquals("read", claims.getString(0))
            assertTrue("the correction is stored in L4", l4(root).has("pending_correction"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun searchWithoutTheToolIsAMismatch() {
        val root = root("search")
        try {
            FileManager.init(root)
            commander(root)

            val result = OutcomeDigest.verifyClaims(root, "Я поискала в интернете и нашла статью.")

            assertNotNull("no web_search result exists in this turn, so the claim is a mismatch", result)
            val claims = result!!.getJSONArray("claims")
            assertEquals(1, claims.length())
            assertEquals("search", claims.getString(0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun honestSearchIsNotAMismatch() {
        val root = root("honest-search")
        try {
            FileManager.init(root)
            commander(root, "Найди свежие новости про Марс")
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_call").put("action", "web_search")
                .put("params", JSONObject().put("query", "Марс").put("limit", 8)))
            toolResult(root, "web_search", true)

            val result = OutcomeDigest.verifyClaims(root, "Я поискала в интернете и нашла статью.")

            assertNull("a successful web_search excuses the claim", result)
            assertFalse("no correction is stored", l4(root).has("pending_correction"))
            assertTrue("no claim_mismatch event is written",
                journal(root).none { it.contains("claim_mismatch") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedSearchIsAMismatch() {
        val root = root("failed-search")
        try {
            FileManager.init(root)
            commander(root, "Найди свежие новости про Марс")
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_result").put("action", "web_search").put("ok", false)
                .put("text", "Поиск не сработал: HTTP 503"))

            val result = OutcomeDigest.verifyClaims(root, "Я поискала в интернете и нашла статью.")

            assertNotNull("a failed search does not excuse the claim", result)
            val claims = result!!.getJSONArray("claims")
            assertEquals(1, claims.length())
            assertEquals("search", claims.getString(0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun olderTurnToolDoesNotExcuseNewClaim() {
        val root = root("older")
        try {
            FileManager.init(root)
            commander(root, "Прочитай первый документ")
            toolResult(root, "read_document", true)
            commander(root, "А теперь просто ответь, ничего не читая")

            val result = OutcomeDigest.verifyClaims(root, "прочитала документ")

            assertNotNull("a result from the previous turn must not count", result)
            assertEquals("read", result!!.getJSONArray("claims").getString(0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stringOkIsUnderstood() {
        val root = root("string-ok")
        try {
            FileManager.init(root)
            commander(root)
            FileManager.appendEvent(root, JSONObject()
                .put("type", "tool_result").put("action", "read_document").put("ok", "true"))

            val result = OutcomeDigest.verifyClaims(root, "прочитала документ")

            assertNull("ok stored as the string \"true\" is a success", result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun wakeStartsAnAutonomousTurn() {
        val root = root("wake")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject()
                .put("type", "wake").put("reason", "мысль_по_эмоциям"))
            toolResult(root, "look_at_image", true)

            val result = OutcomeDigest.verifyClaims(root, "на фото кот")

            assertNull("the wake starts the turn, so the image result counts", result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun buildStillCountsToolsOfThePreviousTurn() {
        val root = root("build")
        try {
            FileManager.init(root)
            commander(root)
            toolResult(root, "read_document", true)
            toolResult(root, "read_url", false)
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "ruri").put("text", "Готово."))

            val digest = OutcomeDigest.build(root)

            assertTrue("ok count is unchanged: $digest", digest.contains("инструменты ok=1"))
            assertTrue("failed count is unchanged: $digest", digest.contains("failed=1"))
        } finally {
            root.deleteRecursively()
        }
    }
}
