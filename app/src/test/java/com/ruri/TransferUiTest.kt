package com.ruri

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // ------------------------------------------------------------------ document upload / bounds

    private fun fakePdf(text: String): ByteArray =
        ("%PDF-1.4\n1 0 obj\n<<>>\nstream\nBT (" + text + ") Tj ET\nendstream\nendobj\n")
            .toByteArray(Charsets.UTF_8)

    @Test
    fun collidingDocumentNamesAreBothStoredAndReadable() {
        val dir = root()
        try {
            // Both names sanitise to "файл_.pdf"; the second must not overwrite the first.
            val first = DocReader.store(dir, "файл?.pdf", fakePdf("First document"))
            val second = DocReader.store(dir, "файл*.pdf", fakePdf("Second document"))
            assertTrue("the stored names must differ: $first vs $second", first != second)
            assertEquals("both files must exist", 2, DocReader.list(dir).size)

            val (ok1, text1) = DocReader.read(dir, first, 0)
            val (ok2, text2) = DocReader.read(dir, second, 0)
            assertTrue("the first must be readable: $text1", ok1)
            assertTrue("the second must be readable: $text2", ok2)
            assertTrue(text1.contains("First document"))
            assertTrue(text2.contains("Second document"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun base64IsMeasuredBeforeItIsDecoded() {
        val tenBytes = "0123456789".toByteArray(Charsets.UTF_8)
        val encoded = java.util.Base64.getEncoder().encodeToString(tenBytes)
        assertEquals("the estimate must match the payload", 10L, DocReader.decodedSize(encoded))
        assertEquals(
            "a fitting payload decodes",
            "0123456789",
            String(DocReader.decodeBounded(encoded, 10L)!!, Charsets.UTF_8)
        )
        assertNull("an oversized payload is refused before decoding", DocReader.decodeBounded(encoded, 9L))
        // Huge garbage would throw inside a decoder; it must be refused by the length check first.
        val garbage = "!".repeat(4 * 1024 * 1024)
        assertNull(DocReader.decodeBounded(garbage, 16L))
        assertEquals("padding is handled", 1L, DocReader.decodedSize("YQ=="))
    }

    @Test
    fun theBoundedStreamReaderRefusesOversizedBodies() {
        val small = "hello".toByteArray(Charsets.UTF_8)
        assertEquals("hello", String(readBoundedStream(small.inputStream(), 5)!!, Charsets.UTF_8))
        assertNull("one byte over the ceiling is refused", readBoundedStream(small.inputStream(), 4))
        assertNull("a larger stream is refused", readBoundedStream(ByteArray(64).inputStream(), 16))

        val webSearch = RepoSources.text("app/src/main/java/com/ruri/WebSearch.kt")
        assertTrue("search reads with the shared helper",
            webSearch.contains("readBoundedStream(stream, MAX_RESPONSE_BYTES)"))
        assertTrue("search caps the body at 2 MiB",
            webSearch.contains("MAX_RESPONSE_BYTES = 2 * 1024 * 1024"))
        assertTrue(webSearch.contains("Поиск вернул слишком большой ответ."))
        val transport = RepoSources.text("app/src/main/java/com/ruri/Transport.kt")
        assertTrue("transport reads with the shared helper",
            transport.contains("readBoundedStream(it, MAX_RESPONSE_BYTES)"))
        assertTrue("transport caps the body at 8 MiB",
            transport.contains("MAX_RESPONSE_BYTES = 8 * 1024 * 1024"))
    }

    @Test
    fun uploadsAreSizeCheckedBeforeTheyAreRead() {
        val html = html()
        assertTrue(html.contains("MAX_DOCUMENT_UPLOAD_BYTES = 12 * 1024 * 1024"))
        assertTrue(html.contains("MAX_IMAGE_UPLOAD_BYTES = 8 * 1024 * 1024"))
        val document = html.substringAfter("function uploadDocument(file){")
            .substringBefore("reader.readAsDataURL(file);")
        assertTrue("the document is measured before it is read",
            document.indexOf("file.size") in 0 until document.indexOf("new FileReader()"))
        val image = html.substringAfter("function uploadImage(file){")
            .substringBefore("reader.readAsDataURL(file);")
        assertTrue("the image is measured before it is read",
            image.indexOf("file.size") in 0 until image.indexOf("new FileReader()"))
        val activity = activity()
        assertTrue("saveDocument checks the length before decoding",
            activity.contains("DocReader.decodeBounded(base64, DocReader.MAX_FILE_BYTES)"))
        assertTrue("describeImage checks the length before decoding",
            activity.contains("DocReader.decodeBounded(base64, MAX_IMAGE_TRANSFER_BYTES)"))
    }

    // ------------------------------------------------------------------ platform fixes

    @Test
    fun ownCodeSyncReplacesTheSnapshotWholesale() {
        val dir = root()
        try {
            val live = File(dir, OwnCode.DIR).also { it.mkdirs() }
            File(live, "Old.kt").writeText("old", Charsets.UTF_8)
            File(live, "ChatEngine.kt").writeText("stale copy", Charsets.UTF_8)
            val staging = File(dir, "own_code_stage_test").also { it.mkdirs() }
            File(staging, "ChatEngine.kt").writeText("fresh copy", Charsets.UTF_8)
            File(staging, "New.kt").writeText("new", Charsets.UTF_8)

            assertTrue(OwnCode.replaceWithStaging(staging, live, listOf("ChatEngine.kt", "New.kt")))
            assertEquals("the fresh content must win", "fresh copy",
                File(live, "ChatEngine.kt").readText(Charsets.UTF_8))
            assertTrue("a new file is copied", File(live, "New.kt").isFile)
            assertFalse("a removed file must not stay readable", File(live, "Old.kt").exists())
            assertEquals(setOf("ChatEngine.kt", "New.kt"), live.listFiles()!!.map { it.name }.toSet())

            val source = RepoSources.text("app/src/main/java/com/ruri/OwnCode.kt")
            assertTrue(source.contains("own_code_stage_"))
            assertTrue(source.contains("replaceWithStaging"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theAlarmForegroundUsesAWeakActivityReference() {
        val scheduler = RepoSources.text("app/src/main/java/com/ruri/AlarmScheduler.kt")
        assertTrue(scheduler.contains("WeakReference<android.app.Activity>"))
        assertTrue(scheduler.contains("if (context is android.app.Activity)"))
        assertTrue(scheduler.contains("fun detachActivity()"))
        assertTrue(scheduler.contains("foreground = hasForegroundActivity()"))
        assertFalse("the application context must not be cast to an Activity",
            scheduler.contains("(context as? android.app.Activity)"))

        val activity = activity()
        assertTrue("resume re-records the Activity", activity.contains("AlarmScheduler.attach(this)"))
        assertTrue("pause clears it", activity.contains("AlarmScheduler.detachActivity()"))
    }

    @Test
    fun theDestroyReleasesTheChooserCallbackBeforeTearingDownTheView() {
        val activity = activity()
        val destroy = activity.substringAfter("override fun onDestroy()")
            .substringBefore("private fun requestNotificationPermission(")
        assertTrue(destroy.contains("importFileCallback?.onReceiveValue(null)"))
        assertTrue("the callback is cleared", destroy.contains("importFileCallback = null"))
        assertTrue("before the WebView is destroyed",
            destroy.indexOf("onReceiveValue(null)") < destroy.indexOf("web.destroy()"))
    }

    @Test
    fun theManifestIsTightened() {
        val manifest = RepoSources.text("app/src/main/AndroidManifest.xml")
        assertTrue("rotation must not recreate the WebView",
            manifest.contains("android:configChanges=\"orientation|screenSize|keyboardHidden\""))
        assertTrue("cleartext stays off", manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertFalse("WAKE_LOCK is not needed", manifest.contains("android.permission.WAKE_LOCK"))
    }

    @Test
    fun httpPagesAreRefusedWithAnHonestMessageAndNoPermissiveConfig() {
        val dir = root()
        try {
            val (ok, message) = UrlReader.read(dir, "http://example.com/page")
            assertFalse("http must be refused", ok)
            assertTrue("the reason must mention https: $message", message.contains("нужна https-ссылка"))
            // https still goes through the ordinary public-address guard.
            val (localOk, localMessage) = UrlReader.read(dir, "https://127.0.0.1/admin")
            assertFalse(localOk)
            assertTrue(localMessage.isNotBlank())
        } finally {
            dir.deleteRecursively()
        }
        val manifest = RepoSources.text("app/src/main/AndroidManifest.xml")
        assertFalse("no permissive network config may be referenced",
            manifest.contains("networkSecurityConfig"))
        assertFalse("and none may be created",
            File("app/src/main/res/xml/network_security_config.xml").exists() ||
                File("src/main/res/xml/network_security_config.xml").exists())
    }

    @Test
    fun theSmallUiDefectsAreGone() {
        val html = html()
        assertTrue("the boredom label is translated", html.contains("boredom: 'скука'"))
        assertTrue("the lust label is translated", html.contains("lust: 'томление'"))
        assertFalse("no dead CSS variable", html.contains("var(--text-dim)"))
        assertTrue("diagnostics read the key the bridge sends", html.contains("backups.latest_at"))
        assertFalse(html.contains("latest_copy_at"))
        assertTrue("a journal bridge failure is visible", html.contains("Не удалось прочитать журнал"))
        assertTrue("a document bridge failure is visible", html.contains("Не удалось прочитать документы"))
        assertTrue("a backup bridge failure is visible", html.contains("Не удалось прочитать копии"))
        assertTrue("the failed read is distinguished by hasBridge()", html.contains("function bridgeReadFailure"))
    }
}
