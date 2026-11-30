package com.ruri

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiaryCadenceTest {
    private val defaults = JSONObject()

    @Test
    fun ordinaryThoughtsCannotBeWrittenEveryTwoMinutes() {
        val now = 10_000_000L
        val last = now - 2 * 60_000L
        assertFalse(DiaryCadence.allowsAt(now, last, 0.0, defaults))
        assertTrue(DiaryCadence.allowsAt(now, now - 61 * 60_000L, 0.0, defaults))
    }

    @Test
    fun moderateFatigueAllowsAtMostOneThoughtEveryTwoHours() {
        val now = 10_000_000L
        assertFalse(DiaryCadence.allowsAt(now, now - 119 * 60_000L, 50.0, defaults))
        assertTrue(DiaryCadence.allowsAt(now, now - 120 * 60_000L, 50.0, defaults))
    }

    @Test
    fun highFatigueAllowsAtMostOneThoughtEveryFourHours() {
        // Keep the synthetic timestamp larger than the tested interval so lastThoughtAt stays positive.
        val now = 1_000_000_000L
        assertFalse(DiaryCadence.allowsAt(now, now - 239 * 60_000L, 80.0, defaults))
        assertTrue(DiaryCadence.allowsAt(now, now - 240 * 60_000L, 80.0, defaults))
    }

    @Test
    fun criticalFatigueStopsDiaryWritingEvenAfterLongPause() {
        val now = 10_000_000L
        assertFalse(DiaryCadence.allowsAt(now, now - 8 * 60 * 60_000L, 95.0, defaults))
    }

    @Test
    fun realNotificationCanBypassCriticalFatiguePause() {
        val now = 10_000_000L
        assertFalse(DiaryCadence.allowsAt(now, now - 8 * 60 * 60_000L, 100.0, defaults))
        assertTrue(DiaryCadence.allowsAt(now, now - 2 * 60_000L, 100.0, defaults, bypass = true))
    }

    @Test
    fun cadenceCanBeAdjustedThroughEmotionDriftConfig() {
        val now = 10_000_000L
        val config = JSONObject()
            .put("diary_min_gap_min", 30)
            .put("diary_max_gap_min", 180)
            .put("diary_pause_fatigue_at", 99)
        assertTrue(DiaryCadence.allowsAt(now, now - 31 * 60_000L, 0.0, config))
        assertFalse(DiaryCadence.allowsAt(now, now - 6 * 60_000L, 100.0, config))
    }

    @Test
    fun anExplicitDiaryWriteIsNeverSwallowedByTheCadence() {
        val dir = java.nio.file.Files.createTempDirectory("ruri-explicit-diary").toFile()
        try {
            FileManager.init(dir)
            EmotionEngine.ensure(dir)

            // A routine thought lands first, which starts the cadence clock.
            Diary.append(dir, "обычная мысль по эмоциям", "routine", null, "thought")

            // An explicit write from chat follows immediately. The cadence paces unprompted
            // thoughts; it must not silently discard a deliberate entry.
            ChatEngine.routeChatDiaryAction(dir, "это я решила записать сама")

            val entries = JSONObject(FileManager.read(dir, "memory/L2_diary.json"))
                .getJSONArray("entries")
            val texts = (0 until entries.length()).map { entries.getJSONObject(it).optString("text") }
            assertTrue("the explicit entry must be stored: " + texts, 
                texts.any { it.contains("решила записать сама") })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun routineThoughtsAreStillPaced() {
        val dir = java.nio.file.Files.createTempDirectory("ruri-paced-diary").toFile()
        try {
            FileManager.init(dir)
            EmotionEngine.ensure(dir)
            Diary.append(dir, "первая мысль", "routine", null, "thought")
            // Same path, no bypass: the second routine thought must be paced out.
            Diary.append(dir, "вторая мысль сразу же", "routine", null, "thought")

            val entries = JSONObject(FileManager.read(dir, "memory/L2_diary.json"))
                .getJSONArray("entries")
            assertEquals("a routine repeat must be paced", 1, entries.length())
        } finally { dir.deleteRecursively() }
    }
}
