package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Regression tests for the seven memory-pipeline defects (M1-M7).
 *
 * Every test uses its own temp directory and the same JVM-only harness as the neighbouring
 * memory tests, so the file store is exercised without an Android device or a network provider.
 */
class MemoryAuditFixesTest {

    private fun tempDir(name: String): File =
        Files.createTempDirectory(name).toFile().also { FileManager.init(it) }

    // ---------------------------------------------------------------- M1

    @Test
    fun m1ApplyResultAcceptsTheParsedObjectAndWritesFactsAndThought() {
        val dir = tempDir("ruri-m1")
        try {
            val parsed = JSONObject()
                .put(
                    "facts",
                    JSONArray().put(
                        JSONObject()
                            .put("text", "Сегодня я поняла, что мне важно быть рядом")
                            .put("category", "self_reported")
                            .put("confidence", 0.8)
                    )
                )
                .put("thought", "Я стала спокойнее и лучше понимаю себя.")

            // The old code fed the model NAME here, so parseJson always failed.
            val note = NightAudit.applyResult(dir, parsed, 1_700_000_000_000L)

            val facts = JSONObject(FileManager.read(dir, "memory/L1_facts.json"))
                .optJSONArray("facts") ?: JSONArray()
            assertTrue(
                "the audit fact must reach L1",
                (0 until facts.length()).any {
                    facts.optJSONObject(it)?.optString("text")?.contains("быть рядом") == true
                }
            )
            val entries = JSONObject(FileManager.read(dir, "memory/L2_diary.json"))
                .optJSONArray("entries") ?: JSONArray()
            assertTrue(
                "the audit thought must reach L2",
                (0 until entries.length()).any {
                    entries.optJSONObject(it)?.optString("text")?.contains("спокойнее") == true
                }
            )
            assertTrue("the note must report what was stored", note.contains("фактов"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M2

    @Test
    fun m2ProviderFailureKeepsCursorWhileEmptySuccessAdvances() {
        val dir = tempDir("ruri-m2")
        try {
            FileManager.appendEvent(
                dir,
                JSONObject().put("type", "message").put("who", "commander").put("text", "я люблю чай с молоком")
            )
            val state = File(dir, "memory/reflection_state.json")

            val failed = ReflectionPass.run(dir) { _ -> null }
            assertTrue("a provider failure must be marked on the result", failed.failed)
            assertFalse("failure must not write/advance the cursor state", state.exists())
            assertEquals("the cursor stays put", 0L, ReflectionPass.cursor(dir))

            val ok = ReflectionPass.run(dir) { _ -> emptyList() }
            assertFalse("an empty answer is not a failure", ok.failed)
            assertTrue("an empty success still advances past what it read", ReflectionPass.cursor(dir) > 0L)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M3

    @Test
    fun m3RejectedAndChallengedFactsStayOutOfTheAutobiographyBasics() {
        val dir = tempDir("ruri-m3")
        try {
            FileManager.write(
                dir,
                "memory/L3_summary.json",
                JSONObject().put("summary", "").put("last_compressed", 0L).toString(2)
            )
            FileManager.write(
                dir,
                "memory/L1_facts.json",
                JSONObject().put(
                    "facts",
                    JSONArray()
                        .put(
                            JSONObject().put("id", "f-ok").put("text", "Командир любит чай с молоком")
                                .put("category", "preference").put("status", "asserted").put("importance", 3)
                        )
                        .put(
                            JSONObject().put("id", "f-rej").put("text", "Командир любит горький кофе")
                                .put("category", "preference").put("status", "rejected").put("importance", 3)
                        )
                        .put(
                            JSONObject().put("id", "f-cha").put("text", "Командир любит зелёный чай")
                                .put("category", "preference").put("status", "challenged").put("importance", 3)
                        )
                ).toString(2)
            )

            // No provider in unit tests, so this exercises the offline facts-only rebuild.
            assertTrue(MemoryConsolidator.rebuildNowRoot(dir))

            val summary = JSONObject(FileManager.read(dir, "memory/L3_summary.json")).optString("summary")
            assertTrue("the asserted fact must be in L3", summary.contains("чай с молоком"))
            assertFalse("a rejected fact must not be in L3", summary.contains("горький кофе"))
            assertFalse("a challenged fact must not be in L3", summary.contains("зелёный чай"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M4

    @Test
    fun m4ExtractionWindowStopsBeforeUnprocessedMessages() {
        val dir = tempDir("ruri-m4")
        try {
            repeat(40) { index ->
                FileManager.appendEvent(
                    dir,
                    JSONObject()
                        .put("type", "message")
                        .put("who", "commander")
                        .put("text", "сообщение номер $index про важный проект")
                )
            }
            val pending = JSONObject()
                .put("initialized", true)
                .put("start_offset", 0L)
                .put("scan_offset", 0L)
                .put("transcript_messages", JSONArray())
                .put("commander_messages", JSONArray())

            val window = FactExtractor.scanMessageWindow(dir, pending, 0L)

            assertEquals("the window must be capped at 32 messages", 32, window.commanderMessages.length())
            val journalSize = File(dir, "memory/L0_raw.jsonl").length()
            assertTrue(
                "the cursor must stop before messages the window did not include",
                window.nextScanOffset < journalSize
            )
            assertTrue("there is more journal left for the next run", window.hasMore)
            assertTrue(
                "the earliest message must be in the window, not dropped for the newest",
                window.commanderMessages.getJSONObject(0).optString("text").contains("номер 0")
            )

            // Resume from the saved cursor: the rest of the batch is processed, not lost.
            val resumed = JSONObject()
                .put("transcript_messages", JSONArray())
                .put("commander_messages", JSONArray())
            val rest = FactExtractor.scanMessageWindow(dir, resumed, window.nextScanOffset)
            assertEquals("the remaining 8 messages are read next", 8, rest.commanderMessages.length())
            assertTrue(
                "the message right after the window comes next",
                rest.commanderMessages.getJSONObject(0).optString("text").contains("номер 32")
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M5

    @Test
    fun m5DiaryWithNonArrayEntriesIsPreservedNotOverwritten() {
        val dir = tempDir("ruri-m5")
        try {
            val original = "{\"entries\":\"damaged\"}"
            FileManager.write(dir, "memory/L2_diary.json", original)

            Diary.append(
                dir,
                "Новая мысль, которая не должна затереть дневник.",
                "test",
                null,
                "thought",
                bypassCadence = true
            )

            assertEquals(
                "the damaged diary must be left byte-for-byte intact",
                original,
                FileManager.read(dir, "memory/L2_diary.json")
            )
            val backup = File(dir, "backup").listFiles()
                ?.firstOrNull { it.name.contains("unreadable_") && it.name.contains("L2_diary") }
            assertNotNull("the unreadable original must be copied to backup/unreadable_*", backup)
            assertEquals("the backup holds the original bytes", original, backup!!.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M6

    @Test
    fun m6RejectedStaysRejectedAndChallengedIsNotEvidence() {
        val dir = tempDir("ruri-m6")
        try {
            FileManager.write(
                dir,
                "memory/L1_facts.json",
                JSONObject().put(
                    "facts",
                    JSONArray()
                        .put(
                            JSONObject().put("id", "f-rej").put("text", "Командир любит горький кофе")
                                .put("status", "asserted").put("importance", 5)
                        )
                        .put(
                            JSONObject().put("id", "f-cha").put("text", "Командир любит зелёный чай у моря")
                                .put("status", "challenged").put("importance", 5)
                        )
                ).toString(2)
            )

            assertTrue(Provenance.reject(dir, "L1", "f-rej", "выдумка"))
            assertFalse(
                "challenging a rejected claim must be a no-op",
                Provenance.challenge(dir, "L1", "f-rej", "ещё раз")
            )
            val facts = JSONObject(FileManager.read(dir, "memory/L1_facts.json")).getJSONArray("facts")
            val rejected = (0 until facts.length())
                .mapNotNull { facts.optJSONObject(it) }
                .first { it.optString("id") == "f-rej" }
            assertEquals("it stays rejected", "rejected", rejected.optString("status"))
            assertTrue("the rejection trail is kept", rejected.optString("reject_reason").isNotBlank())

            val pinned = MemoryPolicy.pinnedFacts(facts)
            assertTrue(
                "a challenged importance-5 fact must not be pinned",
                pinned.none { it.optString("id") == "f-cha" }
            )

            val recall = MemoryRetriever.recall(dir, "Что Командир любит пить у моря?")
            assertFalse(
                "a challenged fact must not be returned as durable evidence",
                recall.contains("зелёный чай")
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- M7

    @Test
    fun m7EvictionKeepsPinnedFactsWhileUnpinnedCandidatesExist() {
        val dir = tempDir("ruri-m7")
        try {
            val now = 1_700_000_000_000L
            val day = 24L * 60L * 60L * 1000L
            val facts = JSONArray()
            // Old and therefore very light, but pinned: it must survive.
            facts.put(
                JSONObject()
                    .put("id", "pinned-old")
                    .put("text", "Важное обещание: позвонить в четверг")
                    .put("importance", 5)
                    .put("status", "asserted")
                    .put("origin", "commander")
                    .put("created_at", now - 400L * day)
                    .put("last_confirmed_at", now - 400L * day)
                    .put("confirmations", 1)
            )
            repeat(4) { index ->
                facts.put(
                    JSONObject()
                        .put("id", "plain-$index")
                        .put("text", "мелкая бытовая деталь номер $index")
                        .put("importance", 1)
                        .put("status", "asserted")
                        .put("origin", "commander")
                        .put("created_at", now)
                        .put("last_confirmed_at", now)
                        .put("confirmations", 1)
                )
            }
            val cap = facts.length()

            val evicted = MemoryWeight.makeRoom(dir, "L1", facts, cap, "incoming", now)

            assertEquals("exactly one slot frees up", 1, evicted.size)
            assertFalse("a pinned fact must not be evicted", evicted.contains("pinned-old"))
            assertTrue(
                "the pinned fact is still in the store",
                (0 until facts.length()).any { facts.optJSONObject(it)?.optString("id") == "pinned-old" }
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
