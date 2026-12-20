package com.ruri

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web search: parser bounds, loop pass-through, the honest refusal without a key, the encrypted
 * secret slot and the prompt hint. No test calls the real Serper endpoint.
 */
class WebSearchTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-websearch-$prefix").toFile().also { FileManager.init(it) }

    @Test
    fun parseActionAcceptsWebSearch() {
        val ok = ChatEngine.parseAction("""{"action":"web_search","query":"погода","limit":5}""")
        assertNotNull("a well-formed call is accepted", ok)
        assertNotNull("limit is optional",
            ChatEngine.parseAction("""{"action":"web_search","query":"погода"}"""))
        assertNull("empty query is rejected",
            ChatEngine.parseAction("""{"action":"web_search","query":"   "}"""))
        assertNull("query longer than MAX_QUERY is rejected",
            ChatEngine.parseAction("""{"action":"web_search","query":"${"а".repeat(301)}"}"""))
        assertNull("limit 0 is rejected",
            ChatEngine.parseAction("""{"action":"web_search","query":"погода","limit":0}"""))
        assertNull("limit above MAX_RESULTS is rejected",
            ChatEngine.parseAction("""{"action":"web_search","query":"погода","limit":11}"""))
        assertNull("an unknown extra key is rejected",
            ChatEngine.parseAction("""{"action":"web_search","query":"погода","extra":1}"""))
    }

    @Test
    fun toolLoopPassesWebSearchThrough() {
        val tools = ToolLoop.stripActions("""{"action":"web_search","query":"погода"}""").third
        assertTrue("stripActions must keep web_search", tools.isNotEmpty())
        assertTrue(tools.any { it.optString("action") == "web_search" })
    }

    @Test
    fun searchWithoutKeyRefusesHonestly() {
        val dir = root("nokey")
        try {
            assertFalse("a fresh root has no search key", WebSearch.hasKey(dir))
            val (ok, text) = WebSearch.search(dir, "тест")
            assertFalse("without a key the tool reports failure", ok)
            assertTrue("the refusal explains the cause: $text", text.contains("не задан"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun secretSlotStoresAndRemovesTheKey() {
        val dir = root("secret")
        try {
            SecretStore.setSecret(dir, WebSearch.SECRET_SLOT, "test-key")
            assertTrue("the slot is reported as present", SecretStore.hasSecret(dir, "serper"))
            assertTrue(WebSearch.hasKey(dir))
            assertTrue("the value round-trips",
                SecretStore.secretFor(dir, "serper") == "test-key")
            val config = FileManager.read(dir, "core/config.json")
            assertFalse("the key never lands in config.json", config.contains("test-key"))
            val encrypted = FileManager.read(dir, "core/secrets.enc.json")
            assertTrue("the encrypted store was written", encrypted.isNotBlank())
            assertFalse("the store holds no plaintext key", encrypted.contains("test-key"))

            SecretStore.setSecret(dir, WebSearch.SECRET_SLOT, "")
            assertFalse("a blank value removes the slot", SecretStore.hasSecret(dir, "serper"))
            assertFalse(WebSearch.hasKey(dir))
            assertTrue("the removed slot reads as empty", SecretStore.secretFor(dir, "serper").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun searchHintAppearsWhenAskedOrConfigured() {
        assertTrue("neither asked nor configured: no hint",
            ChatStyle.webSearchHint("привет", false).isEmpty())
        val asked = ChatStyle.webSearchHint("найди мне рецепт", false)
        assertTrue("a search request advertises the tool", asked.isNotEmpty())
        val configured = ChatStyle.webSearchHint("привет", true)
        assertTrue("a configured key advertises the tool", configured.isNotEmpty())
        for (hint in listOf(asked, configured)) {
            assertTrue("the hint names web_search", hint.contains("web_search"))
            assertTrue("the hint names read_url", hint.contains("read_url"))
            assertTrue("the hint shows the JSON shape",
                hint.contains("""{"action":"web_search","query":"...","limit":8}"""))
        }
    }
}
