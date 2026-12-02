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

private fun bTestRoot(prefix: String): File = Files.createTempDirectory(prefix).toFile()

class TurnInFlightTest {
    @Test fun flagIsSetAndClearedDurably() {
        val root = bTestRoot("ruri-in-flight")
        try {
            FileManager.init(root)
            ChatEngine.setTurnInFlight(root, true)
            assertTrue(JSONObject(FileManager.read(root, "memory/L4_state.json")).optBoolean("turn_in_flight"))
            ChatEngine.setTurnInFlight(root, false)
            assertFalse(JSONObject(FileManager.read(root, "memory/L4_state.json")).optBoolean("turn_in_flight"))
        } finally { root.deleteRecursively() }
    }
}

class ReplyMessageIdTest {
    @Test fun finalReplyReturnsItsPersistedL0Id() {
        val root = bTestRoot("ruri-reply-id")
        try {
            FileManager.init(root)
            val id = ChatEngine.appendFinalReply(root, "Ответ с id")
            assertTrue(id.isNotBlank())
            val event = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 10)
                .map { JSONObject(it) }
                .last { it.optString("who") == "ruri" && it.optString("type") == "message" }
            assertEquals(id, event.optString("id"))
        } finally { root.deleteRecursively() }
    }
}

class CommanderMessageSubmissionTest {
    @Test fun submittingTheSameCommanderIdTwiceCreatesOnlyOneL0Event() {
        val root = bTestRoot("ruri-atomic-submit")
        try {
            FileManager.init(root)
            val event = JSONObject()
                .put("id", "commander-submit-1")
                .put("type", "message")
                .put("who", "commander")
                .put("text", "Проверь, что сообщение надёжно сохранено")
            val first = ChatEngine.ensureCommanderMessage(root, event)
            val second = ChatEngine.ensureCommanderMessage(root, JSONObject(event.toString()))
            assertEquals(first.optString("id"), second.optString("id"))
            assertTrue(ChatEngine.isCommanderMessage(root, "commander-submit-1"))
            val matching = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 20)
                .map { JSONObject(it) }
                .count { it.optString("id") == "commander-submit-1" }
            assertEquals(1, matching)
        } finally { root.deleteRecursively() }
    }

    @Test fun reusingACommanderIdForDifferentTextIsRejected() {
        val root = bTestRoot("ruri-atomic-submit-conflict")
        try {
            FileManager.init(root)
            val event = JSONObject()
                .put("id", "commander-submit-conflict")
                .put("type", "message")
                .put("who", "commander")
                .put("text", "Первый текст")
            ChatEngine.ensureCommanderMessage(root, event)
            val conflict = JSONObject(event.toString()).put("text", "Другой текст")
            assertTrue(runCatching { ChatEngine.ensureCommanderMessage(root, conflict) }.isFailure)
        } finally { root.deleteRecursively() }
    }
}

class DuplicateInitiativeGuardTest {
    @Test fun exactRecentRuriInitiativeIsRecognizedButDifferentTextIsNot() {
        val root = bTestRoot("ruri-duplicate-initiative")
        try {
            FileManager.init(root)
            val now = System.currentTimeMillis()
            FileManager.appendEvent(root, JSONObject()
                .put("id", "ruri-initiative-1")
                .put("type", "message")
                .put("who", "ruri")
                .put("text", "Тот же текст\nс пробелами")
                .put("ts", now - 60_000L))
            assertEquals(
                "ruri-initiative-1",
                Thinker.recentRuriMessageId(root, "Тот же текст с пробелами", now)
            )
            assertEquals(null, Thinker.recentRuriMessageId(root, "совсем другая мысль", now))
        } finally { root.deleteRecursively() }
    }

    @Test fun initiativeDuplicateWindowExpires() {
        val root = bTestRoot("ruri-duplicate-initiative-expired")
        try {
            FileManager.init(root)
            val now = System.currentTimeMillis()
            FileManager.appendEvent(root, JSONObject()
                .put("id", "ruri-initiative-old")
                .put("type", "message")
                .put("who", "ruri")
                .put("text", "Старое сообщение")
                .put("ts", now - 16L * 60L * 1000L))
            assertEquals(null, Thinker.recentRuriMessageId(root, "Старое сообщение", now))
        } finally { root.deleteRecursively() }
    }
}

class ResponseWatchdogStartTest {
    @Test fun nativeStartSignalFiresOnlyAfterTheSerializedResponseLockIsAcquired() {
        val source = RepoSources.text("app/src/main/java/com/ruri/ChatEngine.kt")
        val respond = source.substringAfter("fun respond(")
            .substringBefore("// ---------------------------------------------------------------- one turn")
        assertTrue(respond.contains("synchronized(responseLock)"))
        assertTrue(respond.indexOf("onStarted?.invoke()") in 0 until respond.indexOf("lastFinalMessageId.remove()"))
    }
}

class ChatWatchdogLifecycleTest {
    @Test fun watchdogStartsOnlyAfterNativeWorkerDequeuesTurn() {
        val html = RepoSources.text("app/src/main/assets/index.html")
        val submit = html.substringAfter("function submitMessage(text){")
            .substringBefore("\nfunction sendMessage()")
        val started = html.substringAfter("window.onNativeChatStarted = function(callbackId){")
            .substringBefore("\nwindow.onNativeChatResult")
        assertTrue(submit.contains("submitCommanderMessage"))
        assertFalse(submit.contains("setTimeout"))
        assertTrue(started.contains("setTimeout"))
        assertTrue(started.contains("1500000"))
    }
}

class ReplyMessageIdThreadIsolationTest {
    @Test fun parallelRepliesKeepTheirOwnNotificationIds() {
        val root = bTestRoot("ruri-reply-thread-id")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            FileManager.init(root)
            val firstStored = java.util.concurrent.CountDownLatch(1)
            val secondStored = java.util.concurrent.CountDownLatch(1)
            val first = pool.submit<Pair<String, String>> {
                val ownId = ChatEngine.appendFinalReply(root, "Ответ из первого потока")
                firstStored.countDown()
                check(secondStored.await(5, java.util.concurrent.TimeUnit.SECONDS))
                ownId to (ChatEngine.lastSavedReplyId() ?: "")
            }
            val second = pool.submit<String> {
                check(firstStored.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val ownId = ChatEngine.appendFinalReply(root, "Ответ из второго потока")
                secondStored.countDown()
                ownId
            }
            val secondId = second.get(10, java.util.concurrent.TimeUnit.SECONDS)
            val (firstId, firstObservedId) = first.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(firstId.isNotBlank())
            assertTrue(secondId.isNotBlank())
            assertEquals(firstId, firstObservedId)
        } finally {
            pool.shutdownNow()
            root.deleteRecursively()
        }
    }
}

class TransportTimeoutTest {
    @Test fun chatAndThinkerShareAProviderReadTimeoutLongEnoughForSlowCompletions() {
        assertEquals(25_000, Transport.CONNECT_TIMEOUT_MS)
        assertEquals(0, Transport.READ_TIMEOUT_MS)
        assertEquals(20_000, Transport.PROBE_READ_TIMEOUT_MS)
        val thinker = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue(thinker.contains("connectTimeout = Transport.CONNECT_TIMEOUT_MS"))
        assertTrue(thinker.contains("readTimeout = Transport.READ_TIMEOUT_MS"))
    }
}

class CommanderPresenceOnMessageTest {
    @Test fun commanderActivityAdvancesQuietHoursImmediatelyBeforeReply() {
        val state = JSONObject()
            .put("last_seen_commander", 100L)
            .put("waiting_for_reply", true)
            .put("ignored_count", 2)
        val event = JSONObject().put("id", "c-1")
            .put("type", "message").put("who", "commander").put("ts", 900L)
        assertTrue(LifeStateEngine.applyCommanderActivity(state, listOf(event)))
        assertEquals(900L, state.optLong("last_seen_commander"))
        assertFalse(state.optBoolean("waiting_for_reply"))
        assertEquals(0, state.optInt("ignored_count"))
    }

    @Test fun successfulReplyAdvancesQuietHoursAndWritesReceipts() {
        val root = bTestRoot("ruri-quiet-success")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject().put("id", "commander-1")
                .put("type", "message").put("who", "commander").put("text", "Привет").put("ts", 123456L))
            ChatEngine.appendFinalReply(root, "Ответ")
            val state = JSONObject(FileManager.read(root, "memory/L4_state.json"))
            assertEquals(123456L, state.optLong("last_seen_commander"))
            val receipts = JSONObject(Receipts.export(root)).getJSONObject("commander-1")
            assertTrue(receipts.optBoolean("replied_by_ruri"))
            assertTrue(receipts.optBoolean("read_by_ruri"))
        } finally { root.deleteRecursively() }
    }
}

class ReceiptsAndTombstoneTest {
    @Test fun receiptFieldsPersistAndTombstonesAreIdempotent() {
        val root = bTestRoot("ruri-receipt-tombstone")
        try {
            FileManager.init(root)
            Receipts.delivered(root, "message-1")
            Receipts.readByRuri(root, "message-1")
            Receipts.repliedByRuri(root, "message-1")
            val rec = JSONObject(Receipts.export(root)).getJSONObject("message-1")
            assertTrue(rec.optBoolean("delivered"))
            assertTrue(rec.optBoolean("read_by_ruri"))
            assertTrue(rec.optBoolean("replied_by_ruri"))

            Tombstone.add(root, "message-1")
            Tombstone.add(root, "message-1")
            assertTrue(Tombstone.isDeleted(root, "message-1"))
            assertEquals(1, Tombstone.ids(root).size)
            val deletionEvents = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 50)
                .map { JSONObject(it) }.count { it.optString("type") == "message_deleted" }
            assertEquals(1, deletionEvents)
        } finally { root.deleteRecursively() }
    }

    @Test fun deletedMessageIsExcludedFromChatHistoryPredicate() {
        val root = bTestRoot("ruri-history-tombstone")
        try {
            FileManager.init(root)
            val event = JSONObject().put("id", "gone-1").put("type", "message").put("who", "commander")
            assertTrue(ChatEngine.shouldIncludeInChatHistory(root, event))
            Tombstone.add(root, "gone-1")
            assertFalse(ChatEngine.shouldIncludeInChatHistory(root, event))
        } finally { root.deleteRecursively() }
    }

    @Test fun deletedMessagesAndDiaryEntriesAreNotRecalled() {
        val root = bTestRoot("ruri-recall-tombstone")
        try {
            FileManager.init(root)
            val oldId = "old-secret-id"
            FileManager.appendEvent(root, JSONObject().put("id", oldId)
                .put("type", "message").put("who", "commander")
                .put("text", "секретная обсерватория на марсе"))
            repeat(15) { i ->
                FileManager.appendEvent(root, JSONObject().put("type", "message")
                    .put("who", "commander").put("text", "обычный разговор номер $i"))
            }
            FileManager.write(root, "memory/L2_diary.json", JSONObject().put("entries", JSONArray()
                .put(JSONObject().put("id", "diary-gone").put("text", "секретная обсерватория заметка"))).toString())
            Tombstone.add(root, oldId)
            Tombstone.add(root, "diary-gone")
            val recalled = MemoryRetriever.recall(root, "секретная обсерватория марсе заметка", limit = 10)
            assertFalse(recalled.contains("секретная обсерватория"))
        } finally { root.deleteRecursively() }
    }
}

class TimestampNormalizationTest {
    @Test fun timestampIsPromotedToTsAndTsIsCanonical() {
        val root = bTestRoot("ruri-ts-normalize")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject().put("type", "legacy").put("timestamp", 111L))
            FileManager.appendEvent(root, JSONObject().put("type", "canonical").put("ts", 222L).put("timestamp", 333L))
            FileManager.appendEvent(root, JSONObject().put("type", "now"))
            val events = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 10).map { JSONObject(it) }
            val legacy = events.first { it.optString("type") == "legacy" }
            val canonical = events.first { it.optString("type") == "canonical" }
            val now = events.first { it.optString("type") == "now" }
            assertEquals(111L, legacy.optLong("ts"))
            assertEquals(111L, legacy.optLong("timestamp"))
            assertEquals(222L, canonical.optLong("ts"))
            assertEquals(222L, canonical.optLong("timestamp"))
            assertTrue(now.optLong("ts") > 0L)
        } finally { root.deleteRecursively() }
    }
}

class L0FullEventFilterTest {
    @Test fun errorFilterMatchesErrorTypesAndReturnsFullEvent() {
        val root = bTestRoot("ruri-l0-full-event")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject().put("type", "thinker_error")
                .put("text", "test failure").put("custom_field", "full-data"))
            val items = FileManager.readLastEvents(root, "error", 100)
            assertEquals(1, items.length())
            val event = items.getJSONObject(0).getJSONObject("event")
            assertEquals("full-data", event.optString("custom_field"))
            assertEquals("thinker_error", event.optString("type"))
            assertNotNull(event.optString("id"))
        } finally { root.deleteRecursively() }
    }

    @Test fun factsExtractedIsFilterable() {
        val root = bTestRoot("ruri-l0-facts")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject().put("type", "facts_extracted"))
            assertEquals(1, FileManager.readLastEvents(root, "facts_extracted", 100).length())
        } finally { root.deleteRecursively() }
    }
}

class DiaryDedupTest {
    @Test fun repeatedRecentThoughtIsSkippedButNewThoughtIsKept() {
        val entries = JSONArray().put(JSONObject().put("kind", "thought").put("text", "Повторная   мысль"))
        assertFalse(Thinker.shouldAppendDiaryEntry(entries, "повторная мысль"))
        assertTrue(Thinker.shouldAppendDiaryEntry(entries, "другая мысль"))
    }
}

class L4AtomicUpdateTest {
    @Test fun concurrentFieldUpdatesAreNotLost() {
        val root = bTestRoot("ruri-l4-atomic")
        try {
            FileManager.init(root)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
            val tasks = (0 until 8).map {
                pool.submit {
                    repeat(100) {
                        FileManager.updateL4State(root) { state ->
                            state.put("atomic_counter", state.optInt("atomic_counter", 0) + 1)
                        }
                    }
                }
            }
            tasks.forEach { it.get() }
            pool.shutdown()
            assertEquals(800, JSONObject(FileManager.read(root, "memory/L4_state.json")).optInt("atomic_counter"))
        } finally { root.deleteRecursively() }
    }

    @Test fun malformedL4IsPreservedWhenAnAtomicUpdateIsAttempted() {
        val root = bTestRoot("ruri-l4-corrupt")
        try {
            FileManager.init(root)
            val file = File(root, "memory/L4_state.json")
            file.writeText("{broken", Charsets.UTF_8)
            val result = runCatching { FileManager.updateL4State(root) { it.put("onboarding_done", true) } }
            assertTrue(result.isFailure)
            assertEquals("{broken", file.readText(Charsets.UTF_8))
        } finally { root.deleteRecursively() }
    }
}

class PerMessageReplyAssociationTest {
    @Test fun onlyTheTargetCommanderMessageIsMarkedAnswered() {
        val root = bTestRoot("ruri-reply-association")
        try {
            FileManager.init(root)
            FileManager.appendEvent(root, JSONObject().put("id", "commander-a")
                .put("type", "message").put("who", "commander").put("text", "Первое").put("ts", 100L))
            FileManager.appendEvent(root, JSONObject().put("id", "commander-b")
                .put("type", "message").put("who", "commander").put("text", "Второе").put("ts", 200L))
            assertTrue(ChatEngine.isCommanderMessage(root, "commander-a"))
            assertTrue(ChatEngine.isCommanderMessage(root, "commander-b"))
            assertFalse(ChatEngine.isCommanderMessage(root, "not-in-l0"))
            CommanderReplyQueue.enqueue(root, "commander-a")
            CommanderReplyQueue.enqueue(root, "commander-b")
            val replyId = ChatEngine.appendFinalReply(root, "Ответ на первое", commanderMessageId = "commander-a")
            val reply = FileManager.readLastLines(root, "memory/L0_raw.jsonl", 10)
                .map { JSONObject(it) }.first { it.optString("id") == replyId }
            assertEquals("commander-a", reply.optString("reply_to"))
            assertTrue(CommanderReplyQueue.isAnswered(root, "commander-a"))
            assertFalse(CommanderReplyQueue.isAnswered(root, "commander-b"))
            assertEquals(1, CommanderReplyQueue.pendingCount(root))
        } finally { root.deleteRecursively() }
    }
}

