package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The goal store, without any Android environment.
 *
 * Goals live in `memory/goals.json` next to the tasks, but in their own `active` / `completed`
 * arrays: they are long-term aspirations she works towards, not chores that get closed. These
 * tests cover the durable file, the journal entries, the limits, ambiguity refusal and that the
 * two lists never mix.
 */
class GoalsTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-goals-$prefix").toFile()

    private fun store(root: File): JSONObject = JSONObject(FileManager.read(root, Tasks.PATH))

    @Test
    fun aGoalIsAddedAndJournaled() {
        val root = root("add")
        try {
            FileManager.init(root)

            val result = Tasks.addGoal(root, "Научиться понимать свой код", "chat")

            assertTrue(result.message, result.ok)
            assertNotNull("the store returns the new id", result.id)
            assertTrue("the confirmation names the goal", result.message.contains("Научиться понимать свой код"))
            assertTrue("a goal id uses the goal prefix", result.id!!.startsWith("goal-"))

            val goals = Tasks.activeGoals(root)
            assertEquals(1, goals.size)
            assertEquals("Научиться понимать свой код", goals[0].text)
            assertEquals("chat", goals[0].origin)
            assertEquals(result.id, goals[0].id)
            val saved = store(root).getJSONArray("active")
            assertEquals(1, saved.length())
            assertEquals(result.id, saved.getJSONObject(0).optString("id"))
            assertTrue("a new goal records where it came from", saved.getJSONObject(0).has("source_event_ids"))

            val lines = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 20)
            assertTrue("the goal request reaches L0: $lines", lines.any { it.contains("\"type\":\"goal_added\"") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun goalLimitAndDedupAreEnforced() {
        val root = root("limit")
        try {
            FileManager.init(root)
            repeat(Tasks.MAX_ACTIVE_GOALS) { index ->
                val result = Tasks.addGoal(root, "цель номер $index", "chat")
                assertTrue(result.message, result.ok)
            }

            val refused = Tasks.addGoal(root, "ещё одна цель", "chat")

            assertFalse(refused.ok)
            assertTrue(refused.message, refused.message.contains(Tasks.MAX_ACTIVE_GOALS.toString()))
            assertEquals(Tasks.MAX_ACTIVE_GOALS, Tasks.activeGoals(root).size)

            val duplicate = Tasks.addGoal(root, "  ЦЕЛЬ   номер 0  ", "thinker")

            assertFalse("case and spacing do not make a new goal", duplicate.ok)
            assertTrue(duplicate.message, duplicate.message.contains("уже есть"))
            assertEquals(Tasks.MAX_ACTIVE_GOALS, Tasks.activeGoals(root).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun goalCompletionMovesItToCompleted() {
        val root = root("complete")
        try {
            FileManager.init(root)
            val added = Tasks.addGoal(root, "Понять, как устроена моя память", "chat")
            assertTrue(added.message, added.ok)

            val completed = Tasks.completeGoal(root, added.id!!)

            assertTrue(completed.message, completed.ok)
            assertEquals(added.id, completed.id)
            assertTrue(Tasks.activeGoals(root).isEmpty())
            val saved = store(root)
            assertEquals(0, saved.getJSONArray("active").length())
            val done = saved.getJSONArray("completed")
            assertEquals(1, done.length())
            assertEquals("Понять, как устроена моя память", done.getJSONObject(0).optString("text"))
            assertTrue("closing a goal records when", done.getJSONObject(0).has("completed_at"))

            val lines = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 20)
            assertTrue("the closing reaches L0: $lines", lines.any { it.contains("\"type\":\"goal_completed\"") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun goalAmbiguousTextIsRefused() {
        val root = root("ambiguous")
        try {
            FileManager.init(root)
            assertTrue(Tasks.addGoal(root, "научиться писать код", "chat").ok)
            assertTrue(Tasks.addGoal(root, "научиться читать код", "chat").ok)

            val ambiguous = Tasks.completeGoal(root, "научиться")

            assertFalse("an ambiguous substring may not close two goals", ambiguous.ok)
            assertEquals(2, Tasks.activeGoals(root).size)

            val unique = Tasks.completeGoal(root, "читать")

            assertTrue(unique.message, unique.ok)
            assertEquals("научиться писать код", Tasks.activeGoals(root).single().text)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun goalsAndTasksDoNotMix() {
        val root = root("mix")
        try {
            FileManager.init(root)
            assertTrue(Tasks.add(root, "Проверить целостность L0", "chat").ok)
            assertTrue(Tasks.addGoal(root, "Понять, как устроена моя память", "chat").ok)

            assertEquals(listOf("Проверить целостность L0"), Tasks.active(root).map { it.text })
            assertEquals(listOf("Понять, как устроена моя память"), Tasks.activeGoals(root).map { it.text })
            val saved = store(root)
            assertEquals(1, saved.getJSONArray("active_tasks").length())
            assertEquals(1, saved.getJSONArray("active").length())
        } finally {
            root.deleteRecursively()
        }
    }
}
