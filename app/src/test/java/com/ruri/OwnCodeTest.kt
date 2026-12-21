package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading her own source: paging, the path rules and the two tool answers.
 *
 * The snapshot itself is not copied here — every test creates `own_code/` on a temporary root, so
 * these cases exercise the pure file work without Android assets or the build's real sources.
 */
class OwnCodeTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-own-code-$prefix").toFile()

    private fun snapshot(root: File): File = File(root, OwnCode.DIR).also { it.mkdirs() }

    @Test
    fun listingAndPaginationWork() {
        val root = root("pages")
        try {
            FileManager.init(root)
            val dir = snapshot(root)
            File(dir, "A.kt").writeText("class A\n", Charsets.UTF_8)
            // 6500 characters: two pages, the second one short.
            File(dir, "B.kt").writeText("x".repeat(6500), Charsets.UTF_8)

            assertEquals(listOf("A.kt", "B.kt"), OwnCode.list(root))

            val first = OwnCode.read(root, "B.kt", 0)
            assertTrue(first.second, first.first)
            assertTrue(
                "the header names the file and both pages: ${first.second.take(80)}",
                first.second.startsWith("МОЙ КОД, файл «B.kt», страница 1 из 2.")
            )
            assertTrue(
                "the last line must say how to continue: ${first.second.takeLast(120)}",
                first.second.endsWith(
                    "[ПРОДОЛЖЕНИЕ: вызови read_own_code с file=\"B.kt\" и page=1]"
                )
            )

            val second = OwnCode.read(root, "B.kt", 1)
            assertTrue(second.second, second.first)
            assertTrue(
                "the second page is the last one: ${second.second.take(80)}",
                second.second.startsWith("МОЙ КОД, файл «B.kt», страница 2 из 2.")
            )
            assertTrue(second.second.endsWith("[КОНЕЦ ФАЙЛА]"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun traversalIsRefused() {
        val root = root("traversal")
        try {
            FileManager.init(root)
            File(snapshot(root), "A.kt").writeText("class A\n", Charsets.UTF_8)

            for (name in listOf("../secrets", "a/b", "missing.kt")) {
                val (ok, text) = OwnCode.read(root, name, 0)
                assertFalse("must refuse «$name»: $text", ok)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pagePastTheEndIsRefused() {
        val root = root("past-end")
        try {
            FileManager.init(root)
            File(snapshot(root), "A.kt").writeText("class A\n", Charsets.UTF_8)

            val (ok, text) = OwnCode.read(root, "A.kt", 5)

            assertFalse(ok)
            assertTrue("the refusal must name the page count: $text", text.contains("страниц"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingSnapshotIsHonest() {
        val root = root("no-snapshot")
        try {
            FileManager.init(root)

            assertTrue("nothing is stored yet", OwnCode.list(root).isEmpty())

            val (ok, text) = ChatEngine.executeTool(root, "read_own_code", JSONObject())

            assertFalse(ok)
            assertTrue("it must say the code is not there yet: $text", text.contains("не скопирован"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun executeToolListsFiles() {
        val root = root("list")
        try {
            FileManager.init(root)
            File(snapshot(root), "ChatEngine.kt")
                .writeText("class A\nobject B\nfun c()\n", Charsets.UTF_8)

            val (ok, text) = ChatEngine.executeTool(root, "read_own_code", JSONObject())

            assertTrue(text, ok)
            assertTrue("the listing names the file: $text", text.contains("ChatEngine.kt"))
            assertTrue("and its size: $text", text.contains("3 строк"))
            assertTrue("and how to open it: $text", text.contains("read_own_code"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun executeToolReadsAPage() {
        val root = root("read")
        try {
            FileManager.init(root)
            File(snapshot(root), "ChatEngine.kt")
                .writeText("class A\nobject B\nfun c()\n", Charsets.UTF_8)

            val (ok, text) = ChatEngine.executeTool(
                root, "read_own_code", JSONObject().put("file", "ChatEngine.kt")
            )

            assertTrue(text, ok)
            assertTrue("the body must be the file: $text", text.contains("object B"))
            assertTrue("with its page header: $text", text.contains("страница 1 из 1"))
            assertTrue("and the end marker: $text", text.contains("[КОНЕЦ ФАЙЛА]"))
        } finally {
            root.deleteRecursively()
        }
    }
}