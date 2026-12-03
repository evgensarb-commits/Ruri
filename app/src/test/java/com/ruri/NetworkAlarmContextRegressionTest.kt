package com.ruri

import java.nio.file.Files
import java.time.OffsetDateTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRetryPolicyRegressionTest {
    @Test fun networkAndVpnHintsAreNeverTerminalDeliveryFailures() {
        for (kind in listOf(
            "offline", "no_vpn", "network", "timeout", "server", "rate_limit", "empty_response",
            "no_credits", "quota", "forbidden", "region"
        )) {
            assertFalse("$kind must keep automatic retries", RetryPolicy.isTerminal(kind))
            assertTrue("$kind must retry", RetryPolicy.autoDelayMs(kind) > 0L)
        }
        assertEquals(RetryPolicy.PROVIDER_QUOTA_RETRY_DELAY_MS, RetryPolicy.autoDelayMs("quota"))
        assertEquals(RetryPolicy.PROVIDER_ACCESS_RETRY_DELAY_MS, RetryPolicy.autoDelayMs("region"))
        assertTrue(RetryPolicy.isTerminal("auth"))
        assertTrue(RetryPolicy.isTerminal("no_key"))
    }

    @Test fun chatProviderWaitHasNoReadTimeoutButDiagnosticProbesRemainBounded() {
        assertEquals(0, Transport.READ_TIMEOUT_MS)
        assertEquals(20_000, Transport.PROBE_READ_TIMEOUT_MS)
        val transport = RepoSources.text("app/src/main/java/com/ruri/Transport.kt")
        assertFalse("chat completion must not gate requests on a separate DNS preflight",
            transport.contains("InetAddress.getAllByName"))
        assertTrue(transport.contains("connection.connect()"))
        val chat = RepoSources.text("app/src/main/java/com/ruri/ChatEngine.kt")
        assertFalse("the Android online flag must not block a Commander send", chat.contains("if (!NetState.online)"))
        assertFalse("a stale VPN flag must not reclassify the real provider result",
            chat.contains("Route.requiresVpn(root) && !NetState.vpn"))
    }

    @Test fun oldManualRetryNetworkEntriesAreReleasedAfterUpgrade() {
        val root = Files.createTempDirectory("ruri-retry-migration").toFile()
        try {
            FileManager.init(root)
            val item = JSONObject()
                .put("message_id", "commander-old-no-vpn")
                .put("created_at", 10L)
                .put("attempts", 5)
                .put("next_attempt_at", 100L)
                .put("last_error_kind", "no_vpn")
                .put("manual_retry", true)
            FileManager.write(root, "memory/commander_reply_queue.json",
                JSONObject().put("pending", JSONArray().put(item)).toString(2))

            val due = CommanderReplyQueue.nextDue(root, now = 1_000L)

            assertNotNull(due)
            assertEquals("commander-old-no-vpn", due!!.optString("message_id"))
            assertFalse(due.optBoolean("manual_retry", true))
        } finally {
            root.deleteRecursively()
        }
    }
}

class LegacyTransientRetryMigrationTest {
    @Test fun previouslyParkedNoVpnTurnIsReturnedToAutomaticQueue() {
        val root = Files.createTempDirectory("ruri-legacy-vpn-retry").toFile()
        try {
            FileManager.init(root)
            val item = JSONObject()
                .put("message_id", "legacy-no-vpn")
                .put("created_at", 1L)
                .put("attempts", 60)
                .put("next_attempt_at", 100L)
                .put("last_error_kind", "no_vpn")
                .put("manual_retry", true)
            FileManager.write(root, "memory/commander_reply_queue.json",
                JSONObject().put("pending", JSONArray().put(item)).toString(2))

            val due = CommanderReplyQueue.nextDue(root, now = 2_000L)

            assertNotNull(due)
            assertFalse(due!!.optBoolean("manual_retry", true))
            assertEquals(2_000L, due.optLong("next_attempt_at"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun invalidKeyAndAuthFailuresRemainManual() {
        val root = Files.createTempDirectory("ruri-auth-retry").toFile()
        try {
            FileManager.init(root)
            val item = JSONObject()
                .put("message_id", "invalid-key")
                .put("created_at", 1L)
                .put("attempts", 1)
                .put("next_attempt_at", 100L)
                .put("last_error_kind", "auth")
                .put("manual_retry", true)
            FileManager.write(root, "memory/commander_reply_queue.json",
                JSONObject().put("pending", JSONArray().put(item)).toString(2))

            assertNull(CommanderReplyQueue.nextDue(root, now = 2_000L))
        } finally {
            root.deleteRecursively()
        }
    }
}

class RuriServiceNetworkWakeRegressionTest {
    @Test fun networkChangesWakeTheQueueWithoutReadingVpnOrOnlineAsAGate() {
        val service = RepoSources.text("app/src/main/java/com/ruri/RuriService.kt")
        assertTrue(service.contains("LifeScheduler.enqueueEvent(applicationContext, \"net_change\")"))
        assertFalse(service.contains("NetState.online &&"))
        assertFalse(service.contains("commander_reply_network_available"))
    }
}

class CapabilitiesEmotionProtocolMigrationTest {
    @Test fun staleSchemaCannotTellTheModelToNarrateMoodChangesInVisibleText() {
        val root = Files.createTempDirectory("ruri-capability-migration").toFile()
        try {
            FileManager.init(root)
            FileManager.write(root, "core/capabilities.json",
                JSONObject().put("schema_version", 4)
                    .put("actions", JSONArray().put(
                        "Внутренняя жизнь: инициатива, дневник и смена настроения — обычным текстом ответа, не JSON."
                    )).toString(2))

            Capabilities.ensure(root)
            val body = Capabilities.bodySection(root)
            val migrated = JSONObject(FileManager.read(root, "core/capabilities.json"))
            val selfModel = JSONObject(FileManager.read(root, "memory/self_model.json"))
            val knownCapabilities = selfModel.getJSONArray("known_capabilities").toString()

            assertEquals(5, migrated.optInt("schema_version"))
            assertFalse(body.contains("смена настроения — обычным текстом ответа"))
            assertFalse(knownCapabilities.contains("смена настроения — обычным текстом ответа"))
            assertTrue(body.contains("EMOTION_DELTA"))
        } finally {
            root.deleteRecursively()
        }
    }
}

class ProviderFailureRetryMigrationTest {
    @Test fun parkedQuotaAndRegionTurnsReturnToAutomaticQueueAfterUpgrade() {
        val root = Files.createTempDirectory("ruri-provider-retry-migration").toFile()
        try {
            FileManager.init(root)
            val pending = JSONArray()
                .put(JSONObject().put("message_id", "old-quota").put("created_at", 1L)
                    .put("attempts", 5).put("next_attempt_at", 100L)
                    .put("last_error_kind", "quota").put("manual_retry", true))
                .put(JSONObject().put("message_id", "old-region").put("created_at", 2L)
                    .put("attempts", 3).put("next_attempt_at", 100L)
                    .put("last_error_kind", "region").put("manual_retry", true))
            FileManager.write(root, "memory/commander_reply_queue.json",
                JSONObject().put("pending", pending).toString(2))

            assertNotNull(CommanderReplyQueue.nextDue(root, now = 2_000L))
            val migrated = JSONObject(FileManager.read(root, "memory/commander_reply_queue.json"))
                .getJSONArray("pending")
            assertFalse(migrated.getJSONObject(0).optBoolean("manual_retry", true))
            assertFalse(migrated.getJSONObject(1).optBoolean("manual_retry", true))
            assertEquals(2_000L, migrated.getJSONObject(0).optLong("next_attempt_at"))
            assertEquals(2_000L, migrated.getJSONObject(1).optLong("next_attempt_at"))
        } finally {
            root.deleteRecursively()
        }
    }
}

class AlarmToolProtocolRegressionTest {
    @Test fun offsetDateTimeIsParsedAsTheSameInstant() {
        val input = "2099-10-15T10:00:00+02:00"
        assertEquals(
            OffsetDateTime.parse(input).toInstant().toEpochMilli(),
            AlarmScheduler.parseTriggerAt(input)
        )
        assertNull(AlarmScheduler.parseTriggerAt("tomorrow at ten"))
    }

    @Test fun setAlarmIsAnActualAllowedToolAndAcceptsAnOffsetTimestamp() {
        val at = "2099-10-15T10:00:00+02:00"
        val action = JSONObject()
            .put("action", "set_alarm")
            .put("at", at)
            .put("label", "Проснуться")

        val parsed = ChatEngine.parseAction(action.toString())
        assertNotNull(parsed)
        assertEquals("set_alarm", parsed!!.optString("action"))

        val stripped = ToolLoop.stripActions(action.toString())
        assertTrue(stripped.third.any { it.optString("action") == "set_alarm" })
        assertTrue(ChatStyle.alarmToolSection().contains("set_alarm"))
    }

    @Test fun alarmActionRejectsMissingLabelAndUnknownFields() {
        val missingLabel = JSONObject()
            .put("action", "set_alarm")
            .put("at", "2099-10-15T10:00:00+02:00")
        assertNull(ChatEngine.parseAction(missingLabel.toString()))

        val extra = JSONObject(missingLabel.toString())
            .put("label", "Проснуться")
            .put("arbitrary", true)
        assertNull(ChatEngine.parseAction(extra.toString()))
    }
}

class ChatContextContinuityRegressionTest {
    @Test fun toolRoundTripPreservesDialogueAndRecallSystemMessages() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "PRIMARY SYSTEM"))
            .put(JSONObject().put("role", "system").put("content", "RECALL CONTEXT"))
            .put(JSONObject().put("role", "user").put("content", "Мы обсуждали важную тему"))
            .put(JSONObject().put("role", "assistant").put("content", "Я помню первый ответ"))
            .put(JSONObject().put("role", "user").put("content", "[ИНСТРУМЕНТ recall]: найденное воспоминание"))
            .put(JSONObject().put("role", "assistant").put("content", "{\"action\":\"self_check\"}"))

        val followup = ChatEngine.leanFollowup(messages)
        val content = (0 until followup.length()).mapNotNull {
            followup.optJSONObject(it)?.optString("content")
        }

        assertTrue(content.contains("PRIMARY SYSTEM"))
        assertTrue(content.contains("RECALL CONTEXT"))
        assertTrue(content.contains("Мы обсуждали важную тему"))
        assertTrue(content.contains("Я помню первый ответ"))
        assertTrue(content.any { it.contains("найденное воспоминание") })
    }

    @Test fun toolRoundTripRetainsTheFullRecentConversationWindow() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "PRIMARY"))
        for (index in 0 until 36) {
            val role = if (index % 2 == 0) "user" else "assistant"
            messages.put(JSONObject().put("role", role).put("content", "dialogue-$index"))
        }

        val followup = ChatEngine.leanFollowup(messages)
        assertEquals(37, followup.length())
        assertEquals("dialogue-0", followup.optJSONObject(1)?.optString("content"))
        assertEquals("dialogue-35", followup.optJSONObject(36)?.optString("content"))
    }

    @Test fun gyaruVoiceUsesKaomojiAndNoUnicodeEmojiInstruction() {
        val chat = RepoSources.text("app/src/main/java/com/ruri/ChatEngine.kt")
        val thinker = RepoSources.text("app/src/main/java/com/ruri/Thinker.kt")
        assertTrue(chat.contains("gyaru"))
        assertTrue(chat.contains("(^_^;)"))
        assertTrue(chat.contains("не используй обычные Unicode emoji") || chat.contains("Unicode emoji-пиктограммы"))
        assertTrue(thinker.contains("gyaru"))
        val messenger = ChatStyle.messengerDirective()
        assertTrue("text kaomoji must remain allowed in ordinary chat", messenger.contains("каомодзи"))
        assertTrue(messenger.contains("(^_^;)"))
    }
}
