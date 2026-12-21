package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The task store, without any Android environment.
 *
 * `memory/goals.json` is the only owner of tasks now, so these tests cover the durable file, the
 * journal entries and the wording she gets back. The L4 copy is checked to be gone as well.
 */
class TasksTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-tasks-$prefix").toFile()

    private fun store(root: File): JSONObject = JSONObject(FileManager.read(root, Tasks.PATH))

    private fun journal(root: File): List<String> =
        FileManager.read(root, "memory/L0_raw.jsonl").lineSequence().filter { it.isNotBlank() }.toList()

    @Test
    fun aTaskIsAddedAndJournaled() {
        val root = root("add")
        try {
            FileManager.init(root)

            val result = Tasks.add(root, "Проверить целостность L0", "chat")

            assertTrue(result.message, result.ok)
            assertNotNull("the store returns the new id", result.id)
            assertTrue("the confirmation names the task", result.message.contains("Проверить целостность L0"))

            val tasks = Tasks.active(root)
            assertEquals(1, tasks.size)
            assertEquals("Проверить целостность L0", tasks[0].text)
            assertEquals("chat", tasks[0].origin)
            assertEquals(result.id, tasks[0].id)
            assertEquals(1, store(root).getJSONArray("active_tasks").length())

            val lines = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 20)
            assertTrue("the request reaches L0: $lines", lines.any { it.contains("\"type\":\"task_added\"") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun duplicateTextIsRefused() {
        val root = root("duplicate")
        try {
            FileManager.init(root)
            assertTrue(Tasks.add(root, "Купить хлеб", "chat").ok)

            val duplicate = Tasks.add(root, "  купить   ХЛЕБ  ", "thinker")

            assertFalse("case and spacing do not make a new task", duplicate.ok)
            assertTrue(duplicate.message, duplicate.message.contains("уже есть"))
            assertEquals(1, Tasks.active(root).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun limitIsEnforced() {
        val root = root("limit")
        try {
            FileManager.init(root)
            repeat(Tasks.MAX_ACTIVE) { index ->
                val result = Tasks.add(root, "задача номер $index", "chat")
                assertTrue(result.message, result.ok)
            }

            val refused = Tasks.add(root, "ещё одна задача", "chat")

            assertFalse(refused.ok)
            assertTrue(refused.message, refused.message.contains(Tasks.MAX_ACTIVE.toString()))
            assertEquals(Tasks.MAX_ACTIVE, Tasks.active(root).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun secretIsRefused() {
        val root = root("secret")
        try {
            FileManager.init(root)

            val result = Tasks.add(root, "Пароль: hunter2", "chat")

            assertFalse(result.ok)
            assertTrue("nothing is stored", Tasks.active(root).isEmpty())
            assertTrue("and nothing is journaled", journal(root).none { it.contains("task_added") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun shortAndBlankTextIsRefused() {
        val root = root("short")
        try {
            FileManager.init(root)

            assertFalse(Tasks.add(root, "ab", "chat").ok)
            assertFalse(Tasks.add(root, "   ", "chat").ok)
            assertTrue(Tasks.active(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptStoreIsPreservedNotOverwritten() {
        val root = root("corrupt")
        try {
            FileManager.init(root)
            FileManager.write(root, Tasks.PATH, "{not json")

            assertTrue(Tasks.active(root).isEmpty())
            val result = Tasks.add(root, "Проверить L0", "chat")

            assertFalse(result.ok)
            assertEquals("the damaged store is not silently replaced", "{not json",
                FileManager.read(root, Tasks.PATH))
            val backup = File(root, "backup").listFiles()
                ?.firstOrNull { it.name.startsWith("goals_corrupt_") }
            assertNotNull("the damaged store is preserved under backup/", backup)
            assertEquals("{not json", backup!!.readText(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingKeysSurviveAWrite() {
        val root = root("existing")
        try {
            FileManager.init(root)
            val goals = JSONObject(FileManager.read(root, Tasks.PATH))
                .put("active", JSONArray().put(JSONObject().put("id", "project-ruri")))
                .put("completed", JSONArray().put(JSONObject().put("id", "old-goal")))
            FileManager.write(root, Tasks.PATH, goals.toString(2))

            assertTrue(Tasks.add(root, "Проверить L0", "chat").ok)

            val saved = JSONObject(FileManager.read(root, Tasks.PATH))
            assertEquals(1, saved.getJSONArray("active").length())
            assertEquals("project-ruri", saved.getJSONArray("active").getJSONObject(0).optString("id"))
            assertEquals(1, saved.getJSONArray("completed").length())
            assertEquals("schema_version is untouched", 2, saved.optInt("schema_version"))
            assertEquals(1, saved.getJSONArray("active_tasks").length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun completeMovesTaskToCompleted() {
        val root = root("complete")
        try {
            FileManager.init(root)
            val added = Tasks.add(root, "Проверить L0", "chat")
            assertTrue(added.message, added.ok)

            val completed = Tasks.complete(root, added.id!!)

            assertTrue(completed.message, completed.ok)
            assertEquals(added.id, completed.id)
            val saved = JSONObject(FileManager.read(root, Tasks.PATH))
            assertEquals(0, saved.getJSONArray("active_tasks").length())
            val done = saved.getJSONArray("completed_tasks")
            assertEquals(1, done.length())
            assertEquals("Проверить L0", done.getJSONObject(0).optString("text"))
            assertTrue("closing a task records when", done.getJSONObject(0).has("completed_at"))

            val lines = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 20)
            assertTrue("the closing reaches L0: $lines", lines.any { it.contains("\"type\":\"task_completed\"") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun completingATaskKeepsTheOtherTasksInOrder() {
        val root = root("order")
        try {
            FileManager.init(root)
            // Explicit clocks: "newest first" must be deterministic, not decided by the millisecond
            // the three calls happened to land in.
            assertTrue(Tasks.add(root, "первая", "chat", now = 1_000L).ok)
            assertTrue(Tasks.add(root, "вторая", "chat", now = 2_000L).ok)
            assertTrue(Tasks.add(root, "третья", "chat", now = 3_000L).ok)
            val middle = Tasks.active(root).first { it.text == "вторая" }

            val completed = Tasks.complete(root, middle.id)

            assertTrue(completed.message, completed.ok)
            // The two survivors keep the same relative order as before the removal.
            assertEquals(listOf("третья", "первая"), Tasks.active(root).map { it.text })
            val saved = store(root)
            assertEquals(2, saved.getJSONArray("active_tasks").length())
            assertEquals(1, saved.getJSONArray("completed_tasks").length())
            assertEquals("вторая", saved.getJSONArray("completed_tasks").getJSONObject(0).optString("text"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun completeByUniqueTextAndAmbiguity() {
        val root = root("resolve")
        try {
            FileManager.init(root)
            assertTrue(Tasks.add(root, "купить хлеб", "chat").ok)
            assertTrue(Tasks.add(root, "купить молоко", "chat").ok)

            val byUniqueText = Tasks.complete(root, "хлеб")

            assertTrue(byUniqueText.message, byUniqueText.ok)
            assertEquals("купить молоко", Tasks.active(root).single().text)

            assertTrue(Tasks.add(root, "тест альфа", "chat").ok)
            assertTrue(Tasks.add(root, "тест бета", "chat").ok)

            val ambiguous = Tasks.complete(root, "тест")

            assertFalse("an ambiguous substring may not close two tasks", ambiguous.ok)
            assertTrue(ambiguous.message, ambiguous.message.contains("Не нашла"))
            assertEquals(3, Tasks.active(root).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun completionDriveCountsTasks() {
        val source = RepoSources.text("app/src/main/java/com/ruri/LifeStateEngine.kt")

        assertTrue("LifeStateEngine.kt must be readable", source.isNotBlank())
        assertTrue(
            "the completion drive counts tasks and goals from the store",
            source.contains(
                "\"completion\" -> (0.25 + (Tasks.active(root).size + Tasks.activeGoals(root).size) * 0.12).coerceAtMost(0.95)"
            )
        )
        assertFalse("the old goals array is not the completion source", source.contains("goals.length()"))
        assertFalse("the recovered goal state no longer feeds drives", source.contains("goalState"))
    }

    @Test
    fun recoveredStateHasNoTaskCopies() {
        val root = root("recover")
        try {
            FileManager.init(root)
            FileManager.write(root, Tasks.PATH,
                JSONObject(FileManager.read(root, Tasks.PATH))
                    .put("active", JSONArray().put(JSONObject().put("id", "project-ruri")))
                    .put("active_tasks", JSONArray().put(JSONObject().put("id", "task-memory").put("text", "Проверить L0")))
                    .toString(2))

            val recovered = LifeStateEngine.recoverStateFromHistory(root, "")

            assertFalse("tasks live only in memory/goals.json", recovered.has("active_tasks"))
            assertFalse("goals live only in memory/goals.json too", recovered.has("active_goals"))
            assertTrue("the rest of the baseline is still there", recovered.has("current_focus"))
        } finally {
            root.deleteRecursively()
        }
    }
}