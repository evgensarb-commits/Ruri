package com.ruri

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The task tools, from the parser through both prompt paths.
 *
 * `set_task` / `complete_task` are the only way she writes her task list, and the list has one
 * owner (`memory/goals.json`). These tests pin the contract, the origin recorded for the chat and
 * the autonomous path, what the two prompts actually say, and the rejected-fact rule.
 */
class TaskToolsTest {
    private fun root(prefix: String): File =
        Files.createTempDirectory("ruri-task-tools-$prefix").toFile()

    /** buildMessages needs a real dialogue turn; the task lines are checked in its system prompt. */
    private fun commanderMessage(root: File, text: String = "Привет") {
        FileManager.appendEvent(
            root,
            JSONObject().put("type", "message").put("who", "commander")
                .put("text", text).put("ts", System.currentTimeMillis())
        )
    }

    private fun systemPrompt(root: File): String =
        ChatEngine.buildMessages(root, null, 80).getJSONObject(0).optString("content")

    /**
     * Simple brace scanner, the same shape as ToolLoop.extractJsonObjects: returns every `{...}`
     * object in the text so each advertised example can be checked as real JSON.
     */
    private fun jsonObjectsIn(text: String): List<String> {
        val objects = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '{') { i++; continue }
            var depth = 0
            var j = i
            var inString = false
            var escaped = false
            while (j < text.length) {
                val c = text[j]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                } else when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                j++
            }
            assertTrue("the hint has an unclosed JSON example", j < text.length)
            objects.add(text.substring(i, j + 1))
            i = j + 1
        }
        return objects
    }

    @Test
    fun parseActionAcceptsTheTaskTools() {
        assertNotNull(
            ChatEngine.parseAction("""{"action":"set_task","text":"Купить хлеб"}""")
        )
        assertNull(
            "a two-character task is refused like the store refuses it",
            ChatEngine.parseAction("""{"action":"set_task","text":"ab"}""")
        )
        assertNull(
            "an unknown key is refused",
            ChatEngine.parseAction("""{"action":"set_task","text":"Купить хлеб","priority":1}""")
        )
        assertNotNull(
            ChatEngine.parseAction("""{"action":"complete_task","id":"task-1"}""")
        )
        assertNull(
            "closing a task needs its id",
            ChatEngine.parseAction("""{"action":"complete_task"}""")
        )
    }

    @Test
    fun toolLoopPassesTheTaskToolsThrough() {
        assertTrue(
            ToolLoop.stripActions("""{"action":"set_task","text":"Купить хлеб"}""").third.isNotEmpty()
        )
        assertTrue(
            ToolLoop.stripActions("""{"action":"complete_task","id":"task-1"}""").third.isNotEmpty()
        )
    }

    @Test
    fun parseActionAcceptsGoalTools() {
        assertNotNull(
            ChatEngine.parseAction("""{"action":"set_goal","text":"Понять, как устроена моя память"}""")
        )
        assertNull(
            "a two-character goal is refused like the store refuses it",
            ChatEngine.parseAction("""{"action":"set_goal","text":"ab"}""")
        )
        assertNull(
            "an unknown key is refused",
            ChatEngine.parseAction("""{"action":"set_goal","text":"Понять, как устроена моя память","priority":1}""")
        )
        assertNotNull(
            ChatEngine.parseAction("""{"action":"complete_goal","id":"goal-1"}""")
        )
        assertNull(
            "closing a goal needs its id",
            ChatEngine.parseAction("""{"action":"complete_goal"}""")
        )
    }

    @Test
    fun toolLoopPassesGoalToolsThrough() {
        assertTrue(
            ToolLoop.stripActions("""{"action":"set_goal","text":"Понять, как устроена моя память"}""").third.isNotEmpty()
        )
        assertTrue(
            ToolLoop.stripActions("""{"action":"complete_goal","id":"goal-1"}""").third.isNotEmpty()
        )
    }

    @Test
    fun executeToolSetsAndCompletesATask() {
        val root = root("execute")
        try {
            FileManager.init(root)

            val added = ChatEngine.executeTool(root, "set_task", JSONObject().put("text", "Позвонить маме"))

            assertTrue(added.second, added.first)
            val tasks = Tasks.active(root)
            assertEquals(1, tasks.size)
            assertEquals("Позвонить маме", tasks[0].text)
            assertEquals("chat", tasks[0].origin)

            val completed = ChatEngine.executeTool(root, "complete_task", JSONObject().put("id", tasks[0].id))

            assertTrue(completed.second, completed.first)
            assertTrue(Tasks.active(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun autonomousTaskRecordsItsOrigin() {
        val root = root("origin")
        try {
            FileManager.init(root)

            val added = ChatEngine.executeTool(
                root, "set_task", JSONObject().put("text", "Проверить дневник"), origin = "thinker"
            )

            assertTrue(added.second, added.first)
            val task = Tasks.active(root).single()
            assertEquals("thinker", task.origin)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun autonomousGoalRecordsItsOrigin() {
        val root = root("goal-origin")
        try {
            FileManager.init(root)

            val added = ChatEngine.executeTool(
                root, "set_goal", JSONObject().put("text", "Понять, как устроена моя память"), origin = "thinker"
            )

            assertTrue(added.second, added.first)
            val goal = Tasks.activeGoals(root).single()
            assertEquals("Понять, как устроена моя память", goal.text)
            assertEquals("thinker", goal.origin)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chatPromptShowsGoalsFromTheStore() {
        val root = root("goal-prompt")
        try {
            FileManager.init(root)
            commanderMessage(root)
            assertTrue(Tasks.addGoal(root, "Научиться понимать свой код", "chat").ok)

            val system = systemPrompt(root)

            assertTrue(system, system.contains("Научиться понимать свой код"))
            assertTrue("the task and goal tools must be advertised", system.contains("ТВОИ ЗАДАЧИ И ЦЕЛИ"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chatPromptSaysNoGoalsWhenStoreIsEmpty() {
        val root = root("goal-empty")
        try {
            FileManager.init(root)
            commanderMessage(root)

            val system = systemPrompt(root)

            assertTrue(system, system.contains("Активные цели:\n- нет"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun thinkerPromptShowsGoalsFromTheStore() {
        val source = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue("Thinker.kt must be readable", source.isNotBlank())

        val prompt = source.substringAfter("private fun buildPrompt")
            .substringBefore("\n    private fun requestModel")
        assertTrue("the autonomous prompt must read the goal store", prompt.contains("Tasks.goalLines"))
    }

    @Test
    fun chatPromptShowsTasksFromTheStore() {
        val root = root("prompt")
        try {
            FileManager.init(root)
            commanderMessage(root)
            assertTrue(Tasks.add(root, "Оплатить счёт за свет", "chat").ok)

            val system = systemPrompt(root)

            assertTrue(system, system.contains("Оплатить счёт за свет"))
            assertTrue("the task tools must be advertised", system.contains("ТВОИ ЗАДАЧИ"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chatPromptSaysNoTasksWhenStoreIsEmpty() {
        val root = root("empty")
        try {
            FileManager.init(root)
            commanderMessage(root)

            val system = systemPrompt(root)

            assertTrue(system, system.contains("Незавершённые задачи:"))
            assertTrue(system, system.contains("Незавершённые задачи:\n- нет"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chatPromptNeverShowsTasksFromL4() {
        val root = root("l4")
        try {
            FileManager.init(root)
            commanderMessage(root)
            // The old copy is gone; a stale L4 task must not resurface as a second source.
            FileManager.updateL4State(root) { state ->
                state.put("active_tasks", JSONArray().put(
                    JSONObject().put("id", "l4-only-task").put("text", "Задача только из L4")
                ))
            }

            val system = systemPrompt(root)

            assertFalse("tasks live only in memory/goals.json", system.contains("Задача только из L4"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun thinkerPromptSkipsRejectedFacts() {
        val source = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue("Thinker.kt must be readable", source.isNotBlank())

        val prompt = source.substringAfter("private fun buildPrompt")
            .substringBefore("\n    private fun requestModel")
        assertTrue("the fact loop must be found", prompt.contains("factText.append"))

        val rejected = prompt.indexOf("== \"rejected\"")
        assertTrue("rejected facts are filtered", rejected >= 0)
        val continueAt = prompt.indexOf("continue", rejected)
        assertTrue("a rejected fact is skipped", continueAt > rejected)
        val appendAt = prompt.indexOf("factText.append")
        assertTrue("the skip happens before the fact reaches the prompt", continueAt < appendAt)
        assertFalse(
            "challenged claims stay visible, exactly like in the chat prompt",
            prompt.contains("== \"challenged\"")
        )
    }

    @Test
    fun thinkerPassesItsOriginIntoTheToolLoop() {
        val source = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        val calls = Regex("ToolLoop\\.unwrapDiaryReply\\(").findAll(source).toList()
        assertEquals("both autonomous paths are checked", 2, calls.size)
        for (call in calls) {
            val site = source.substring(call.range.first, minOf(source.length, call.range.first + 400))
            assertTrue("each call names the autonomous origin: $site", site.contains("toolOrigin = \"thinker\""))
        }
    }

    @Test
    fun taskHintIsValidJsonInside() {
        val hint = ChatEngine.taskHint()

        // Every advertised example must be a real JSON object, otherwise the model cannot copy it.
        val objects = jsonObjectsIn(hint)

        assertEquals("exactly the four examples", 4, objects.size)
        val actions = objects.map { JSONObject(it).optString("action") }
        assertEquals(listOf("set_task", "complete_task", "set_goal", "complete_goal"), actions)
    }

    @Test
    fun taskHintCarriesFourValidExamples() {
        val hint = ChatEngine.taskHint()

        for (action in listOf("set_task", "complete_task", "set_goal", "complete_goal")) {
            assertTrue("the hint must advertise $action", hint.contains("\"action\":\"$action\""))
        }
        val objects = jsonObjectsIn(hint)
        assertEquals("exactly four JSON examples", 4, objects.size)
        val actions = objects.map { JSONObject(it).optString("action") }
        assertEquals(listOf("set_task", "complete_task", "set_goal", "complete_goal"), actions)
    }

    @Test
    fun parseActionAcceptsReadOwnCode() {
        assertNotNull(
            "a bare listing request is valid",
            ChatEngine.parseAction("""{"action":"read_own_code"}""")
        )
        assertNotNull(
            ChatEngine.parseAction("""{"action":"read_own_code","file":"ChatEngine.kt","page":0}""")
        )
        assertNull(
            "a path separator must never reach the file system",
            ChatEngine.parseAction("""{"action":"read_own_code","file":"a/b"}""")
        )
        assertNull(
            "a parent reference must be refused",
            ChatEngine.parseAction("""{"action":"read_own_code","file":"../x"}""")
        )
        assertNull(
            "a negative page is refused",
            ChatEngine.parseAction("""{"action":"read_own_code","page":-1}""")
        )
        assertNull(
            "an unknown key is refused",
            ChatEngine.parseAction("""{"action":"read_own_code","path":"ChatEngine.kt"}""")
        )
    }

    @Test
    fun ownCodeHintIsAlwaysPresent() {
        val root = root("own-code-hint")
        try {
            FileManager.init(root)
            commanderMessage(root)

            val system = systemPrompt(root)

            assertTrue("her own code must be advertised without a keyword", system.contains("СВОЙ КОД"))
            assertTrue("and the tool named", system.contains("read_own_code"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun thinkerPromptCarriesTheOwnCodeHint() {
        val source = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue("Thinker.kt must be readable", source.isNotBlank())

        val prompt = source.substringAfter("private fun buildPrompt")
            .substringBefore("\n    private fun requestModel")
        assertTrue("the autonomous prompt must read her own code too",
            prompt.contains("ownCodeHint"))
    }
}
