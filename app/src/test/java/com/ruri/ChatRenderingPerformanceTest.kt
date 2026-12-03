package com.ruri

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRenderingPerformanceTest {
    @Test fun chatRefreshUsesOneBatchedSnapshotInsteadOfPerMessageDiskBridgeCalls() {
        val html = RepoSources.text("app/src/main/assets/index.html")
        val refresh = html.substringAfter("function refreshChat(").substringBefore("function pushError(")
        val collect = html.substringAfter("function collectChatEvents(").substringBefore("function refreshStatus(")

        assertTrue(refresh.contains("call('readChatSnapshot'"))
        assertFalse(refresh.contains("call('readReceipts'"))
        assertFalse(collect.contains("isDeleted("))
        assertFalse(collect.contains("markReadByCommander"))
    }

    @Test fun unchangedChatStateDoesNotReplaceTheMessageDom() {
        val html = RepoSources.text("app/src/main/assets/index.html")
        val render = html.substringAfter("function renderChat(").substringBefore("function refreshChat(")

        assertTrue(render.contains("chatState.renderSignature"))
        assertTrue(render.contains("if(signature === chatState.renderSignature)"))
        assertTrue(render.indexOf("if(signature === chatState.renderSignature)") < render.indexOf("list.innerHTML = html"))
    }

    @Test fun expensiveSettingsReadsAreNotPartOfInitialChatStartup() {
        val html = RepoSources.text("app/src/main/assets/index.html")
        val init = html.substringAfter("function init(){").substringBefore("if(doc.readyState")
        assertFalse(init.contains("refreshSettings()"))
    }

    @Test fun nativeSnapshotBatchesReadReceipts() {
        val native = RepoSources.text("app/src/main/java/com/ruri/MainActivity.kt")
        val receipts = RepoSources.text("app/src/main/java/com/ruri/Receipts.kt")
        assertTrue(native.contains("fun readChatSnapshot()"))
        assertTrue(native.contains("Tombstone.ids(filesDir)"))
        assertTrue(native.contains("Receipts.readByCommanderMany(filesDir, toMarkRead)"))
        assertTrue(receipts.contains("fun readByCommanderMany"))
    }

    @Test fun idleChatHasNoPollingLoopOrArtificialResponseTimeout() {
        val html = RepoSources.text("app/src/main/assets/index.html")
        val init = html.substringAfter("function init(){").substringBefore("if(doc.readyState")
        assertFalse("idle WebView must not run an always-on interval", init.contains("setInterval("))
        assertTrue(init.contains("scheduleUiMaintenance()"))
        assertFalse("a slow live model response must not be marked timed out", html.contains("expirePending("))
        assertFalse(html.contains("1500000"))
        assertTrue(html.contains("function scheduleUiMaintenance()"))
        assertTrue(html.contains("var delay = hasCountdown ? 1000 : 3000"))
    }
}
