package com.ruri

import java.nio.file.Files
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReflectionNightAuditTest {
    private fun at(hour: Int, minute: Int): Long {
        val calendar = Calendar.getInstance()
        calendar.set(2026, Calendar.DECEMBER, 3, hour, minute, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    @Test fun auditWindowOpensAtFourLocalTime() {
        assertFalse(ReflectionRunner.isNightAuditDue(at(3, 59), "", 0L, true))
        assertTrue(ReflectionRunner.isNightAuditDue(at(4, 0), "", 0L, true))
    }

    @Test fun completedAuditDoesNotRepeatUntilTheNextLocalDay() {
        val now = at(4, 15)
        assertFalse(ReflectionRunner.isNightAuditDue(
            now, ReflectionRunner.auditDayKey(now), 0L, true
        ))
        assertTrue(ReflectionRunner.isNightAuditDue(
            at(4, 15) + 24L * 60L * 60L * 1000L,
            ReflectionRunner.auditDayKey(now), 0L, true
        ))
    }

    @Test fun failedDerivationDoesNotAdvanceTheJournalCursor() {
        val root = Files.createTempDirectory("ruri-reflection-failure").toFile()
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, org.json.JSONObject()
                .put("type", "message").put("who", "commander").put("text", "Важная мысль"))
            val before = ReflectionPass.cursor(root)

            val result = ReflectionPass.run(root) { throw IllegalStateException("provider unavailable") }

            assertEquals(before, ReflectionPass.cursor(root))
            assertEquals("derivation failed: IllegalStateException", result.reason)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun nightlyAuditPromptCapsFactCandidatesToTheDurableWriteBudget() {
        val promptSource = RepoSources.text("app/src/main/java/com/ruri/ReflectionRunner.kt")
        assertTrue(promptSource.contains("не более 8 кандидатов"))
    }

    @Test fun unsuccessfulNightAttemptCanRetryAfterTheBackoffWindow() {
        val now = at(4, 30)
        assertFalse(ReflectionRunner.isNightAuditDue(now, "", now - 5L * 60L * 1000L, true))
        assertTrue(ReflectionRunner.isNightAuditDue(now, "", now - 11L * 60L * 1000L, true))
    }
}
