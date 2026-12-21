package com.ruri

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Documents are the one tool whose result does not fit in the shared 9000-character budget.
 *
 * Reading a long file used to reach her cut at roughly one and a half pages, so she answered
 * from a fragment. `read_document` now gets its own larger limit; every other tool keeps the
 * shared one.
 */
class DocumentResultLimitTest {
    private fun root(): File = Files.createTempDirectory("ruri-document-limit").toFile().also {
        FileManager.init(it)
    }

    @Test fun documentResultsGetTheLargerLimit() {
        assertEquals(18_000, ChatEngine.resultLimitFor("read_document"))
        for (action in listOf("read_url", "recall", "read_raw", "read_own_code", "web_search")) {
            assertEquals(
                "$action must keep the shared tool limit",
                9_000,
                ChatEngine.resultLimitFor(action)
            )
        }
    }

    @Test fun longDocumentPageIsNotCutAtNineThousand() {
        val marker = "\n[КОНЕЦ ДОКУМЕНТА]"
        val text = "д".repeat(12_000 - marker.length) + marker
        assertEquals(12_000, text.length)

        val documentLimit = ChatEngine.resultLimitFor("read_document")
        val keptWhole = ChatEngine.trimKeepingMarker(text, documentLimit)
        assertEquals("a 12k document result must pass through untouched", text, keptWhole)
        assertTrue("nothing was dropped", !keptWhole.contains("[ТЕКСТ ОБРЕЗАН"))

        val sharedCut = ChatEngine.trimKeepingMarker(text)
        assertTrue("the shared limit would have cut it", sharedCut.contains("[ТЕКСТ ОБРЕЗАН"))
        assertTrue("but the end marker must survive the cut",
            sharedCut.endsWith("[КОНЕЦ ДОКУМЕНТА]"))
    }

    @Test fun wholeDocumentReadUsesTheDocumentBudget() {
        val dir = root()
        try {
            // Three pages at PAGE_CHARS = 6000, well past the old 9000-character cut.
            val content = "Это предложение про документ. ".repeat(500)
            assertEquals(15_000, content.length)
            DocReader.store(dir, "long.txt", content.toByteArray(Charsets.UTF_8))

            val (text, pages) = ChatEngine.readWholeDocument(dir, "long.txt")
            assertTrue("the whole file must be read", pages > 1)
            assertTrue("must deliver more than the old 9k cut", text.length > 9_000)

            val documentLimit = ChatEngine.resultLimitFor("read_document")
            assertEquals("the document budget must not cut this read",
                text, ChatEngine.trimKeepingMarker(text, documentLimit))
            assertTrue("the shared limit would have cut it",
                ChatEngine.trimKeepingMarker(text).contains("[ТЕКСТ ОБРЕЗАН"))
        } finally { dir.deleteRecursively() }
    }
}