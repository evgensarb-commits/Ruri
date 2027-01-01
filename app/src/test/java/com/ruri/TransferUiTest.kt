package com.ruri

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Transfer UI (T5): one save/restore archive, a least-privilege bridge and the canonical
 * secrets guard.
 *
 * The bridge is only constructible inside an Activity, so the wiring is asserted from the
 * sources the same way the other contract tests in this suite do it. The pure guard helpers and
 * the document/upload limits are exercised directly.
 */
class TransferUiTest {
    private fun root(): File = Files.createTempDirectory("ruri-transfer-ui").toFile().also {
        FileManager.init(it)
    }

    private fun activity(): String = RepoSources.text("app/src/main/java/com/ruri/MainActivity.kt")
    private fun html(): String = RepoSources.text("app/src/main/assets/index.html")

    // ------------------------------------------------------------------ canonical secrets guard

    @Test
    fun canonicalAliasesOfTheSecretsStoreAreBlocked() {
        val dir = root()
        try {
            for (alias in listOf(
                "core/secrets.enc.json",
                "core//secrets.enc.json",
                "core/./secrets.enc.json",
                "memory/../core/secrets.enc.json",
                "./core/secrets.enc.json"
            )) {
                assertEquals(
                    "alias must canonically resolve: $alias",
                    "core/secrets.enc.json",
                    FileManager.canonicalRelative(dir, alias)
                )
                assertTrue("alias must be recognised as the secrets store: $alias", isSecretsPath(dir, alias))
            }
            // A Windows-style separator must also be normalised by the guard.
            assertTrue(isSecretsPath(dir, "core\\secrets.enc.json"))

            assertFalse(isSecretsPath(dir, "core/config.json"))
            assertFalse(isSecretsPath(dir, "memory/L1_facts.json"))
            assertFalse("a path escaping the root is not the secrets store",
                isSecretsPath(dir, "../secrets.enc.json"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun thePageNeverReadsTheEncryptedKeyStore() {
        val dir = root()
        try {
            File(dir, "core/secrets.enc.json").writeText("ENCRYPTED-PACKET", Charsets.UTF_8)
            // The bridge read route is guarded by a canonical comparison, not by a literal string,
            // so every alias spelling is covered by the same rule.
            val read = activity().substringAfter("fun read(path: String): String")
                .substringBefore("@JavascriptInterface")
            assertTrue("the read route must canonicalise first", read.contains("canonicalRelative"))
            assertTrue("and compare against the secrets path", read.contains("isSecretsPath"))
            assertFalse("no literal-only secrets rule may remain",
                read.contains("\"core/secrets.enc.json\" -> \"\""))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ reverse bridge contract

    private fun annotatedMethods(): Set<String> =
        Regex("@JavascriptInterface\\s+fun\\s+([A-Za-z][A-Za-z0-9_]*)\\s*\\(")
            .findAll(activity()).map { it.groupValues[1] }.toSet()

    private fun pageCalls(): Set<String> {
        val viaHelper = Regex("call\\(\\s*[\"']([A-Za-z][A-Za-z0-9_]*)[\"']")
            .findAll(html()).map { it.groupValues[1] }.toSet()
        val direct = Regex("Ruri\\.([A-Za-z][A-Za-z0-9_]*)")
            .findAll(html()).map { it.groupValues[1] }.toSet()
        return viaHelper + direct
    }

    @Test
    fun everyExposedBridgeMethodIsCalledByThePage() {
        val annotated = annotatedMethods()
        val called = pageCalls()
        assertTrue("the bridge must expose methods", annotated.isNotEmpty())
        // Deliberately exposed even though the page never calls it: none right now.
        val allowed = emptySet<String>()
        for (method in annotated) {
            if (method in allowed) continue
            assertTrue("@JavascriptInterface exposes $method but index.html never calls it", method in called)
        }
    }

    @Test
    fun thePageNeverCallsAnUnexposedMethod() {
        val annotated = annotatedMethods()
        for (method in pageCalls()) {
            assertTrue("index.html calls $method but it is not exposed", method in annotated)
        }
    }

    @Test
    fun theUnusedBridgeMethodsAreNoLongerExposed() {
        val activity = activity()
        for (method in listOf(
            "saveRuntimeConfig", "readPublicRuntimeConfig", "openUrl",
            "openNotificationAccessSettings", "openUsageAccessSettings", "hasUsageAccess",
            "hasPostNotificationsPermission", "requestPostNotificationsPermission",
            "markCommanderSeen", "routeraiModelId", "closeRouterModelId", "list", "exists",
            "readLastLines"
        )) {
            val exposed = Regex("@JavascriptInterface\\s+fun\\s+" + method + "\\s*\\(")
                .containsMatchIn(activity)
            assertFalse("@JavascriptInterface must not expose $method", exposed)
        }
    }

    @Test
    fun kotlinInternalCallersStillUseTheBridge() {
        val activity = activity()
        // Dropping the annotation must not delete methods the Activity itself uses.
        assertTrue(activity.contains("fun markCommanderSeen("))
        assertTrue(activity.contains("Bridge().markCommanderSeen()"))
        assertTrue(activity.contains("fun readPublicRuntimeConfig("))
        assertTrue(
            "read() still serves core/config.json through it",
            activity.substringAfter("fun read(path: String): String").contains("readPublicRuntimeConfig()")
        )
    }

    // ------------------------------------------------------------------ transfer UI wiring

    @Test
    fun theTransferCallbacksAndButtonsAreWired() {
        val html = html()
        assertTrue(html.contains("СОХРАНЕНИЕ И ПЕРЕНОС"))
        assertTrue(html.contains("id=\"transferExportBtn\""))
        assertTrue(html.contains("id=\"transferImportBtn\""))
        assertTrue(html.contains("Сохранить всё"))
        assertTrue(html.contains("Восстановить из файла"))
        for (fn in listOf("exportTransfer", "pickTransferToRestore", "confirmRestoreTransfer")) {
            assertTrue("missing JS function $fn", html.contains("function $fn("))
        }
        assertTrue(html.contains("window.onTransferResult"))
        assertTrue(html.contains("window.onTransferInspected"))
        assertTrue("the text must warn about plaintext keys", html.contains("ОТКРЫТЫМ ТЕКСТОМ"))
        assertTrue("and forbid cloud storage", html.contains("только офлайн"))
        assertFalse("the old export button must be gone", html.contains("id=\"exportBtn\""))
        assertFalse("the old import button must be gone", html.contains("id=\"importBtn\""))
        assertFalse("the old file input must be gone", html.contains("id=\"importFile\""))
        assertFalse(html.contains("Экспорт памяти"))
        assertFalse(html.contains("Импорт памяти"))
    }

    @Test
    fun theNativeTransferFlowUsesSafAndTheTransferManager() {
        val activity = activity()
        assertTrue(activity.contains("registerForActivityResult("))
        assertTrue(activity.contains("ActivityResultContracts.StartActivityForResult()"))
        assertTrue(activity.contains("Intent.ACTION_CREATE_DOCUMENT"))
        assertTrue(activity.contains("Intent.ACTION_OPEN_DOCUMENT"))
        assertTrue(activity.contains("TransferManager.exportTo(filesDir"))
        assertTrue(activity.contains("TransferManager.inspect("))
        assertTrue(activity.contains("TransferManager.restoreFrom(filesDir"))
        assertTrue(activity.contains("TransferManager.MAX_ARCHIVE_BYTES"))
        assertTrue(activity.contains("ruri_full_backup_"))
        assertTrue(activity.contains("window.onTransferResult"))
        assertTrue(activity.contains("window.onTransferInspected"))
        assertFalse("the old JSON export must be gone", activity.contains("fun exportArchive("))
        assertFalse("the old JSON import must be gone", activity.contains("fun importArchive("))
    }
}
