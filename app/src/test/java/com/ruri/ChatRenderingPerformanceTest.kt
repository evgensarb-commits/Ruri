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
}
