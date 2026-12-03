package com.ruri

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The alarm store and the model-facing action, without any Android environment.
 *
 * Nothing here may touch AlarmManager: the unit tests run on a plain JVM, so scheduling is
 * exercised only through the durable record and the journal.
 */
class AlarmsTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private lateinit var previousZone: TimeZone

    @Before
    fun useAFixedZone() {
        previousZone = TimeZone.getDefault()
        // A zone without daylight saving keeps "today 07:30" arithmetic readable in assertions.
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    @After
    fun restoreZone() {
        TimeZone.setDefault(previousZone)
    }

    private fun root(): File = temporaryFolder.newFolder().also { FileManager.init(it) }

    /** Today at HH:MM in the fixed test zone. */
    private fun todayAt(hour: Int, minute: Int, second: Int = 0): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, second)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun stored(root: File): List<JSONObject> {
        val raw = FileManager.read(root, Alarms.PATH)
        val array = JSONObject(raw).getJSONArray("alarms")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun journal(root: File): List<JSONObject> = FileManager.read(root, "memory/L0_raw.jsonl")
        .lineSequence()
        .filter { it.isNotBlank() }
        .map { JSONObject(it) }
        .toList()

    private fun journalTypes(root: File): List<String> = journal(root).map { it.optString("type") }

    @Test
    fun aOneShotAlarmIsStoredListedAndJournaled() {
        val root = root()
        val now = todayAt(12, 0)

        val result = Alarms.add(root, now + 2 * 3_600_000L, "позвонить маме", Alarms.KIND_ONCE, now)

        assertTrue(result.message, result.ok)
        val alarm = result.alarm
        assertNotNull("the stored alarm must come back", alarm)
        assertEquals(Alarms.KIND_ONCE, alarm!!.kind)
        assertEquals(now + 2 * 3_600_000L, alarm.at)
        assertEquals(Alarms.STATE_ACTIVE, alarm.state)
        assertEquals("позвонить маме", alarm.label)

        val rows = stored(root)
        assertEquals(1, rows.size)
        assertEquals(now + 2 * 3_600_000L, rows[0].optLong("at"))
        assertEquals("позвонить маме", rows[0].optString("label"))
        assertEquals("once", rows[0].optString("kind"))
        assertEquals("active", rows[0].optString("state"))
        assertTrue(rows[0].has("id"))
        assertTrue(rows[0].has("created_at"))
        assertTrue("the shape is exactly the documented one", rows[0].keys().asSequence().toSet() ==
            setOf("id", "at", "label", "kind", "state", "created_at"))

        assertEquals(1, Alarms.list(root).size)
        assertEquals(1, Alarms.activeCount(root))
        assertTrue("the request reaches L0", "alarm_set" in journalTypes(root))
    }

    @Test
    fun aMomentInThePastIsRefused() {
        val root = root()
        val now = todayAt(12, 0)

        val result = Alarms.add(root, now - 5 * 60_000L, "слишком поздно", Alarms.KIND_ONCE, now)

        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("прошло"))
        assertTrue(Alarms.list(root).isEmpty())
        assertTrue("a refused request is not stored", stored(root).isEmpty())
    }

    @Test
    fun aMomentMoreThanAYearAheadIsRefused() {
        val root = root()
        val now = todayAt(12, 0)

        val result = Alarms.add(root, now + 400L * 24 * 3_600_000L, "далёкое", Alarms.KIND_ONCE, now)

        assertFalse(result.ok)
        assertTrue(Alarms.list(root).isEmpty())
    }

    @Test
    fun noMoreThanTwentyActiveAlarms() {
        val root = root()
        val now = todayAt(12, 0)
        repeat(Alarms.MAX_ACTIVE) { index ->
            assertTrue(Alarms.add(root, now + 3_600_000L + index, "будильник $index", Alarms.KIND_ONCE, now).ok)
        }

        val refused = Alarms.add(root, now + 7_200_000L, "лишний", Alarms.KIND_ONCE, now)

        assertFalse(refused.ok)
        assertTrue(refused.message, refused.message.contains("20"))
        assertEquals(Alarms.MAX_ACTIVE, Alarms.activeCount(root))
        // Freeing one slot makes room again.
        val first = Alarms.active(root).first()
        assertTrue(Alarms.cancel(root, first.id, now))
        assertTrue(Alarms.add(root, now + 7_200_000L, "теперь можно", Alarms.KIND_ONCE, now).ok)
    }

    @Test
    fun aLabelIsCappedAtEightyCharacters() {
        val root = root()
        val now = todayAt(12, 0)

        val result = Alarms.add(root, now + 60_000L, "т".repeat(100), Alarms.KIND_ONCE, now)

        assertTrue(result.message, result.ok)
        assertEquals(Alarms.MAX_LABEL, result.alarm!!.label.length)
        assertEquals(Alarms.MAX_LABEL, stored(root)[0].optString("label").length)
    }

    @Test
    fun aDailyReminderFiresAndStaysActive() {
        val root = root()
        val now = todayAt(6, 0)
        val set = Alarms.add(root, "07:30", "зарядка", Alarms.KIND_DAILY, now)
        assertTrue(set.message, set.ok)
        val alarm = set.alarm!!
        assertEquals(Alarms.KIND_DAILY, alarm.kind)
        assertEquals(0L, alarm.at)
        assertEquals("07:30", alarm.time)
        assertEquals("the file keeps the wall-clock string", "07:30",
            stored(root)[0].optString("at"))

        val due = Alarms.due(root, todayAt(7, 30, 5))
        assertEquals(1, due.size)
        assertEquals(alarm.id, due[0].id)

        val fired = Alarms.fire(root, alarm, todayAt(7, 30, 5))
        assertEquals("a daily reminder survives its own firing", Alarms.STATE_ACTIVE, fired!!.state)
        assertEquals("and the file agrees it is still waiting", Alarms.STATE_ACTIVE,
            stored(root)[0].optString("state"))
        assertEquals("and waits for tomorrow", todayAt(7, 30) + 24 * 3_600_000L,
            Alarms.nextTriggerMs(fired, todayAt(7, 30, 5)))

        assertTrue("alarm_fired" in journalTypes(root))
        val messages = journal(root).filter { it.optString("type") == "message" }
        assertEquals(1, messages.size)
        assertEquals("ruri", messages[0].optString("who"))
        assertEquals("Сработал будильник: зарядка", messages[0].optString("text"))
    }

    @Test
    fun aFiredOneShotAlarmIsClosedAndCannotFireAgain() {
        val root = root()
        val now = todayAt(12, 0)
        val alarm = Alarms.add(root, now + 60_000L, "тренировка", Alarms.KIND_ONCE, now).alarm!!

        assertEquals(1, Alarms.due(root, alarm.at).size)
        val fired = Alarms.fire(root, alarm, alarm.at)

        assertEquals(Alarms.STATE_DONE, fired!!.state)
        assertTrue("it is no longer active", Alarms.active(root).isEmpty())
        assertTrue("and no longer due", Alarms.due(root, alarm.at + 60_000L).isEmpty())
        assertNull("firing twice is impossible", Alarms.fire(root, alarm, alarm.at + 1_000L))
        assertFalse("a closed alarm cannot be cancelled", Alarms.cancel(root, alarm.id))
    }

    @Test
    fun cancelClosesAnActiveAlarmOnceAndIsJournaled() {
        val root = root()
        val now = todayAt(12, 0)
        val alarm = Alarms.add(root, now + 3_600_000L, "выпить воды", Alarms.KIND_ONCE, now).alarm!!

        assertTrue(Alarms.cancel(root, alarm.id, now))
        assertFalse("cancelling twice is not a second cancellation", Alarms.cancel(root, alarm.id, now))
        assertEquals(Alarms.STATE_CANCELLED, Alarms.find(root, alarm.id)!!.state)
        assertTrue(Alarms.active(root).isEmpty())
        assertEquals(1, journalTypes(root).count { it == "alarm_cancelled" })
    }

    @Test
    fun anAlarmCanBeCalledOffByItsLabelOrTime() {
        val root = root()
        val now = todayAt(6, 0)
        val alarm = Alarms.add(root, "07:30", "зарядка", Alarms.KIND_ONCE, now).alarm!!

        assertEquals(alarm.id, Alarms.resolveId(root, "зарядка", now))
        assertEquals(alarm.id, Alarms.resolveId(root, "07:30", now))

        val tool = ChatEngine.cancelAlarm(root, "зарядка", now)
        assertTrue(tool.second, tool.first)
        assertTrue(Alarms.active(root).isEmpty())
    }

    @Test
    fun theConfirmationNamesTheMomentSheActuallySet() {
        val root = root()

        val today = Alarms.add(root, "07:30", "зарядка", Alarms.KIND_ONCE, todayAt(6, 0))
        assertTrue(today.message, today.message.contains("сегодня 07:30"))
        assertTrue("the id she needs to cancel it is included", today.message.contains(today.alarm!!.id))

        val tomorrow = Alarms.add(root, "07:30", "зарядка", Alarms.KIND_ONCE, todayAt(23, 0))
        assertTrue(tomorrow.message, tomorrow.message.contains("завтра 07:30"))

        val daily = Alarms.add(root, "07:30", "зарядка", Alarms.KIND_DAILY, todayAt(6, 0))
        assertTrue(daily.message, daily.message.contains("ежедневно в 07:30"))
    }

    @Test
    fun theWordingSheUsesForAMomentIsUnderstood() {
        val now = todayAt(6, 0)

        assertEquals(todayAt(7, 30), Alarms.parseAt("07:30", Alarms.KIND_ONCE, now)!!.at)
        assertEquals(todayAt(7, 30), Alarms.parseAt("7:30", Alarms.KIND_ONCE, now)!!.at)
        assertEquals(Alarms.nextDailyTriggerMs("07:30", todayAt(9, 0)),
            Alarms.parseAt("07:30", Alarms.KIND_ONCE, todayAt(9, 0))!!.at)
        assertEquals(todayAt(7, 30) + 24 * 3_600_000L, Alarms.parseAt("завтра 07:30", Alarms.KIND_ONCE, now)!!.at)
        assertEquals(now + 15 * 60_000L, Alarms.parseAt("через 15 минут", Alarms.KIND_ONCE, now)!!.at)
        assertEquals(now + 2 * 3_600_000L, Alarms.parseAt("через 2 часа", Alarms.KIND_ONCE, now)!!.at)
        val expected = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 5, 7, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(expected, Alarms.parseAt("2026-12-05T07:30", Alarms.KIND_ONCE, now)!!.at)
        assertEquals(1_800_000_000_000L, Alarms.parseAt("1800000000000", Alarms.KIND_ONCE, now)!!.at)
        assertEquals("07:30", Alarms.parseAt("07:30", Alarms.KIND_DAILY, now)!!.time)

        assertNull(Alarms.parseAt("ерунда", Alarms.KIND_ONCE, now))
        assertNull(Alarms.parseAt("25:99", Alarms.KIND_ONCE, now))
        assertNull(Alarms.parseAt("через много минут", Alarms.KIND_ONCE, now))
        assertNull("a daily reminder needs a wall-clock time", Alarms.parseAt("через 15 минут", Alarms.KIND_DAILY, now))
    }

    @Test
    fun theActionIsParsedWithItsOwnWhitelist() {
        assertNotNull(ChatEngine.parseAction("""{"action":"set_alarm","at":"07:30"}"""))
        assertNotNull(ChatEngine.parseAction("""{"action":"set_alarm","at":"07:30","label":"зарядка","kind":"daily"}"""))
        assertNull("at is mandatory", ChatEngine.parseAction("""{"action":"set_alarm"}"""))
        assertNull("an empty at is not a moment", ChatEngine.parseAction("""{"action":"set_alarm","at":"  "}"""))
        assertNull("an unknown kind is dropped", ChatEngine.parseAction("""{"action":"set_alarm","at":"07:30","kind":"weekly"}"""))
        assertNull("a label longer than 80 characters is dropped",
            ChatEngine.parseAction("""{"action":"set_alarm","at":"07:30","label":"${"л".repeat(81)}"}"""))
        assertNull("an undeclared parameter is dropped",
            ChatEngine.parseAction("""{"action":"set_alarm","at":"07:30","seconds":30}"""))
        assertNotNull(ChatEngine.parseAction("""{"action":"cancel_alarm","id":"alm-1"}"""))
        assertNull("cancel needs an id", ChatEngine.parseAction("""{"action":"cancel_alarm"}"""))
        assertNull("cancel takes no extra parameters",
            ChatEngine.parseAction("""{"action":"cancel_alarm","id":"alm-1","label":"x"}"""))

        // The tool loop has to pass both actions through, or the parser above never sees them.
        assertTrue(ToolLoop.stripActions("""{"action":"set_alarm","at":"07:30"}""").third.isNotEmpty())
        assertTrue(ToolLoop.stripActions("""{"action":"cancel_alarm","id":"alm-1"}""").third.isNotEmpty())
    }

    @Test
    fun theToolLayerSetsAndCancelsThroughTheStore() {
        val root = root()
        val now = todayAt(6, 0)
        val at = now + 3_600_000L

        val set = ChatEngine.executeTool(root, "set_alarm", JSONObject()
            .put("at", SimpleDateFormat("HH:mm", Locale.US).format(Date(at)))
            .put("label", "созвон")
            .put("kind", "once"))
        assertTrue(set.second, set.first)
        assertTrue("the answer names the moment", set.second.contains("07:00"))
        val alarm = Alarms.active(root).single()
        assertEquals("созвон", alarm.label)

        val cancel = ChatEngine.executeTool(root, "cancel_alarm", JSONObject().put("id", alarm.id))
        assertTrue(cancel.second, cancel.first)
        assertTrue(cancel.second.contains("созвон"))
        assertTrue(Alarms.active(root).isEmpty())
    }

    @Test
    fun aMomentMissedWhileThePhoneWasOffIsSkippedNotReplayed() {
        val root = root()
        val now = todayAt(12, 0)
        val alarm = Alarms.add(root, now - 5 * 3_600_000L + 60_000L, "утренняя встреча", Alarms.KIND_ONCE,
            now - 5 * 3_600_000L).alarm!!
        val later = todayAt(14, 0)

        assertEquals(alarm.at, Alarms.missedOccurrence(alarm, later))

        Alarms.recordBootSkip(root, alarm, later, later - alarm.at)
        assertTrue("boot_alarm_skipped" in journalTypes(root))

        assertTrue(Alarms.complete(root, alarm.id, later))
        assertEquals(Alarms.STATE_DONE, Alarms.find(root, alarm.id)!!.state)
        assertTrue(Alarms.active(root).isEmpty())
    }

    @Test
    fun theFiringIsReachableThroughOrdinaryMemoryRetrieval() {
        val root = root()
        val now = todayAt(6, 0)
        val alarm = Alarms.add(root, "07:30", "тренировка", Alarms.KIND_ONCE, now).alarm!!

        Alarms.fire(root, alarm, todayAt(7, 30, 2))

        // MemoryRetriever collects only "message" and "phone_notification" events, so a firing
        // alarm has to leave a message behind, not just an alarm_fired record.
        val recalled = MemoryRetriever.recall(root, "Сработал будильник тренировка")
        assertTrue("she must be able to remember the alarm: $recalled", recalled.contains("тренировка"))
    }
}
