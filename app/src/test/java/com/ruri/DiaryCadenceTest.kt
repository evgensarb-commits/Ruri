package com.ruri

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    fun onlyRealPhoneNotificationsBypassRoutineDiaryCadence() {
        val thinker = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue("only phone notifications may bypass fatigue pacing",
            thinker.contains("originalReason.contains(\"phone_notification\")"))

        val initiativeOnlyThought = thinker.substringAfter("if (initiative && effective != \"write\") {")
            .substringBefore("if (effective == \"veto\")")
        assertTrue("initiative thoughts must use the notification-only bypass",
            initiativeOnlyThought.contains("bypassCadence = notificationWake"))
        assertFalse("ordinary initiatives must remain paced",
            initiativeOnlyThought.contains("bypassCadence = true"))

        val initiativeChat = thinker.substringAfter("if (publishesToChat(initiative, effective)) {")
            .substringBefore("} else {")
        assertTrue("initiative diary entries must use the notification-only bypass",
            initiativeChat.contains("bypassCadence = notificationWake"))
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

    @Test
    fun theCadenceIsTunableFromTheEmotionConfig() {
        val drift = JSONObject()
            .put("diary_min_gap_min", 5.0)
            .put("diary_max_gap_min", 10.0)
        val now = 10_000_000L
        // Six minutes after the previous entry, with a five-minute minimum: allowed.
        assertTrue(DiaryCadence.allowsAt(now, now - 6 * 60_000L, 0.0, drift))
        // Four minutes: still too soon.
        assertFalse(DiaryCadence.allowsAt(now, now - 4 * 60_000L, 0.0, drift))
    }

    @Test
    fun theDefaultsCarryTheCadenceSoItCanBeEdited() {
        val root = java.nio.file.Files.createTempDirectory("ruri-cadence-config").toFile()
        try {
            FileManager.init(root)
            EmotionEngine.ensure(root)
            val drift = JSONObject(FileManager.read(root, "core/emotions.json"))
                .optJSONObject("drift")
            assertNotNull("the emotion config must have a drift section", drift)
            // An hour, stretchable to four, resting at critical fatigue: the numbers the Commander
            // agreed to, written where he can see and change them.
            assertEquals(60.0, drift!!.optDouble("diary_min_gap_min", -1.0), 0.001)
            assertEquals(240.0, drift.optDouble("diary_max_gap_min", -1.0), 0.001)
            assertEquals(95.0, drift.optDouble("diary_pause_fatigue_at", -1.0), 0.001)
            assertEquals(15L, drift.optLong("initiative_min_silence_min", -1L))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun anHourIsReallyTheFloorWithThoseDefaults() {
        val root = java.nio.file.Files.createTempDirectory("ruri-cadence-floor").toFile()
        try {
            FileManager.init(root)
            EmotionEngine.ensure(root)
            val drift = EmotionEngine.drift(root)
            val now = 20_000_000L
            // She cannot write twice within the hour, which is what stops the every-minute flood.
            assertFalse(DiaryCadence.allowsAt(now, now - 59 * 60_000L, 0.0, drift))
            assertTrue(DiaryCadence.allowsAt(now, now - 60 * 60_000L, 0.0, drift))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun aRoutineWakeThatCannotWriteIsNotPaidFor() {
        val thinker = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        // The cadence lives in the store, so without this check every routine wake spent a model
        // request and the entry was then dropped silently.
        val gate = thinker.substringAfter("if (routineWake && !initiative) {")
            .substringBefore("reason = \"мысль_по_эмоциям\"")
        assertTrue("the routine gate must consult the cadence",
            gate.contains("DiaryCadence.allows(root, now, lastThoughtTurn)"))
        // And it must come before the request, which is why the gate sits above the model call.
        val gateAt = thinker.indexOf("if (routineWake && !initiative) {")
        val callAt = thinker.indexOf("val initial = requestModel(")
        assertTrue("the gate must precede the request", gateAt in 1 until callAt)
    }
}
