package com.ruri

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Behavior tests for the streaming transfer archive.
 *
 * They run on a plain JVM. Android Keystore is not available there, so anything that encrypts a
 * secret (setSecret / saveRuntimeConfig / replaceSecrets with data) cannot round-trip; those
 * assertions are skipped with an explicit comment and must be verified on a device.
 */
class TransferManagerTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    // ------------------------------------------------------------ 1. round trip

    @Test
    fun roundTripRestoresEverythingIncludingKeys() {
        val source = temporaryFolder.newFolder("source")
        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(source)
        FileManager.appendEvent(
            source,
            JSONObject().put("type", "message").put("who", "commander").put("text", "Привет, Рури")
        )
        FileManager.appendEvent(
            source,
            JSONObject().put("type", "message").put("who", "ruri").put("text", "На связи")
        )
        FileManager.write(source, "memory/L2_diary.json", """{"entries":[{"text":"день"}]}""")
        FileManager.write(source, "memory/L1_facts.json", """{"facts":[{"text":"факт"}]}""")
        FileManager.write(source, "memory/L4_state.json", """{"schema_version":1,"mood":"ok"}""")
        FileManager.write(
            source, "memory/goals.json",
            """{"schema_version":2,"active":[],"completed":[],"active_tasks":[{"id":"task-1","text":"сделать"}],"completed_tasks":[],"updated_at":0}"""
        )
        FileManager.write(source, "documents/note.txt", "документ")
        FileManager.write(source, "own_code/TransferManager.kt", "// own code")
        FileManager.write(source, "own_code/nested/deep.txt", "deep")

        // setSecret encrypts through AndroidKeyStore; on a plain JVM it is a silent no-op, so the
        // real key round-trip can only be asserted on a device. Both maps below are then empty.
        SecretStore.setSecret(source, "routeway", "sk-test-transfer-key")
        val sourceSecrets = runCatching { SecretStore.allSecrets(source) }.getOrNull() ?: JSONObject()

        val out = File(source, "backup/exports/ruri_transfer.zip")
        val exported = TransferManager.exportTo(source, out, "1.6", 7, 1_800_000_000_000L)
        assertTrue(exported.message, exported.ok)
        assertEquals(out, exported.file)
        assertTrue(out.isFile)

        val entries = readEntries(out)
        assertTrue("archive must carry secrets.json", entries.containsKey(TransferManager.SECRETS_ENTRY))
        assertEquals(
            sourceSecrets.toString(),
            JSONObject(entries.getValue(TransferManager.SECRETS_ENTRY).toString(Charsets.UTF_8)).toString()
        )

        val info = TransferManager.inspect(out)
        assertEquals(1_800_000_000_000L, info.createdAt)
        assertEquals(7, info.versionCode)
        assertEquals("1.6", info.versionName)
        assertEquals(0, info.secretSlots.size)
        assertTrue(info.fileCount > 0)
        assertTrue(info.totalBytes > 0)

        FileManager.init(dest)
        FileManager.write(dest, "memory/L1_facts.json", """{"facts":[{"text":"junk"}]}""")
        FileManager.write(dest, "documents/junk.txt", "junk")

        val restored = TransferManager.restoreFrom(dest, out)
        assertTrue(restored.message, restored.ok)
        assertNotNull(restored.preRestoreDir)

        assertEquals(
            FileManager.read(source, "memory/L0_raw.jsonl"),
            FileManager.read(dest, "memory/L0_raw.jsonl")
        )
        for ((path, file) in collect(source)) {
            if (path == "core/config.json" || path == "core/secrets.enc.json") continue
            assertEquals("file differs: $path", file.readText(Charsets.UTF_8), File(dest, path).readText(Charsets.UTF_8))
        }
        assertEquals(
            SecretStore.configForBackup(FileManager.read(source, "core/config.json")),
            SecretStore.configForBackup(FileManager.read(dest, "core/config.json"))
        )
        assertFalse("stale destination file must be removed", File(dest, "documents/junk.txt").exists())

        val destSecrets = runCatching { SecretStore.allSecrets(dest) }.getOrNull() ?: JSONObject()
        assertEquals(sourceSecrets.toString(), destSecrets.toString())
    }

    @Test
    fun corruptSecretStoreFailsExportWithoutArchive() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        File(source, "core/secrets.enc.json").writeText("not a valid packet", Charsets.UTF_8)
        val out = File(source, "backup/exports/should_not_exist.zip")
        val result = TransferManager.exportTo(source, out, "1.6", 7, 1_800_000_000_000L)
        assertFalse(result.message, result.ok)
        assertFalse("a failed export must leave no archive", out.exists())
    }

    // ------------------------------------------------------------ 2. checksums

    @Test
    fun manifestAndChecksumsAreVerified() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        FileManager.write(source, "memory/L1_facts.json", """{"facts":["a"]}""")
        val out = File(source, "backup/exports/base.zip")
        assertTrue(TransferManager.exportTo(source, out, "1.6", 7).message,
            TransferManager.exportTo(source, out, "1.6", 7).ok)

        val entries = readEntries(out)
        val tampered = LinkedHashMap(entries)
        val key = "memory/L1_facts.json"
        val bytes = tampered.getValue(key).copyOf()
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        tampered[key] = bytes
        val badChecksum = File(source, "backup/exports/tampered.zip")
        writeRawZip(badChecksum, tampered)
        assertThrows(IllegalArgumentException::class.java) { TransferManager.inspect(badChecksum) }

        val manifest = JSONObject(entries.getValue(TransferManager.MANIFEST).toString(Charsets.UTF_8))
        manifest.put("file_count", manifest.optInt("file_count") + 1)
        val badCountEntries = LinkedHashMap(entries)
        badCountEntries[TransferManager.MANIFEST] = manifest.toString(2).toByteArray(Charsets.UTF_8)
        val badCount = File(source, "backup/exports/badcount.zip")
        writeRawZip(badCount, badCountEntries)
        assertThrows(IllegalArgumentException::class.java) { TransferManager.inspect(badCount) }
    }

    // ------------------------------------------------------------ 3. unsafe names

    @Test
    fun unsafeEntriesAreRejected() {
        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(dest)
        FileManager.write(dest, "memory/sentinel.json", "keep")
        val before = File(dest, "memory/sentinel.json").readText(Charsets.UTF_8)

        val doubleSlash = File(dest.parentFile, "unsafe_double_slash.zip")
        writeRawZip(doubleSlash, mapOf("core//config.json" to "{}".toByteArray(Charsets.UTF_8)))
        assertFalse(TransferManager.restoreFrom(dest, doubleSlash).ok)
        assertThrows(IllegalArgumentException::class.java) { TransferManager.inspect(doubleSlash) }

        val traversal = File(dest.parentFile, "unsafe_traversal.zip")
        writeRawZip(traversal, mapOf("../evil.txt" to "evil".toByteArray(Charsets.UTF_8)))
        assertFalse(TransferManager.restoreFrom(dest, traversal).ok)
        assertThrows(IllegalArgumentException::class.java) { TransferManager.inspect(traversal) }

        assertEquals(before, File(dest, "memory/sentinel.json").readText(Charsets.UTF_8))
        assertFalse(File(dest.parentFile, "evil.txt").exists())
    }

    // ------------------------------------------------------------ 4. missing journal

    @Test
    fun missingJournalIsRejected() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        FileManager.appendEvent(
            source,
            JSONObject().put("type", "message").put("who", "commander").put("text", "hi")
        )
        val out = File(source, "backup/exports/with_l0.zip")
        val exported = TransferManager.exportTo(source, out, "1.6", 7)
        assertTrue(exported.message, exported.ok)

        val withoutJournal = LinkedHashMap(readEntries(out))
        withoutJournal.remove("memory/L0_raw.jsonl")
        val archive = File(source, "backup/exports/no_l0.zip")
        writeArchive(archive, withoutJournal)

        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(dest)
        FileManager.replaceL0FromArchive(
            dest, """{"id":"keep","type":"message","who":"commander","text":"не трогать"}""" + "\n"
        )
        val before = FileManager.read(dest, "memory/L0_raw.jsonl")
        val result = TransferManager.restoreFrom(dest, archive)
        assertFalse(result.message, result.ok)
        assertEquals(before, FileManager.read(dest, "memory/L0_raw.jsonl"))
    }

    // ------------------------------------------------------------ 5. stale files + failed restore

    @Test
    fun restoreRemovesStaleFilesAndKeepsSecretsOnFailure() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        FileManager.write(source, "memory/L1_facts.json", """{"facts":["source"]}""")
        val out = File(source, "backup/exports/source.zip")
        assertTrue(TransferManager.exportTo(source, out, "1.6", 7).ok)

        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(dest)
        FileManager.write(dest, "memory/stale_extra.json", """{"stale":true}""")
        val restored = TransferManager.restoreFrom(dest, out)
        assertTrue(restored.message, restored.ok)
        assertFalse("file absent from the archive must be removed", File(dest, "memory/stale_extra.json").exists())

        FileManager.write(dest, "memory/sentinel.json", "keepme")
        val sentinel = File(dest, "memory/sentinel.json").readText(Charsets.UTF_8)
        val raw = out.readBytes()
        val broken = File(source, "backup/exports/broken.zip")
        broken.writeBytes(raw.copyOf(raw.size / 2))
        val second = TransferManager.restoreFrom(dest, broken)
        assertFalse(second.message, second.ok)
        assertEquals(sentinel, File(dest, "memory/sentinel.json").readText(Charsets.UTF_8))
    }

    // ------------------------------------------------------------ 6. S4 top-level key

    @Test
    fun topLevelApiKeyIsStripped() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val raw = JSONObject()
            .put("models", JSONArray().put(
                JSONObject().put("id", "routeway").put("name", "R").put("api_key", "model-secret")
            ))
            .put("api_key", "root-secret")
            .put("current", 0)
            .toString()
        // Simulate an old installation: bypass the write guard with a direct file write.
        File(root, "core/config.json").writeText(raw, Charsets.UTF_8)

        val public = SecretStore.readPublicRuntimeConfig(root)
        assertFalse(public, public.contains("root-secret"))
        assertFalse(public, public.contains("model-secret"))
        assertEquals("", JSONObject(public).getJSONArray("models").getJSONObject(0).optString("api_key"))

        val saved = runCatching { SecretStore.saveRuntimeConfig(root, raw) }
        if (saved.isSuccess) {
            val text = FileManager.read(root, "core/config.json")
            assertFalse(text, text.contains("root-secret"))
            assertFalse(text, text.contains("model-secret"))
            assertFalse("top-level api_key must be removed", JSONObject(text).has("api_key"))
        } else {
            // saveRuntimeConfig encrypts through AndroidKeyStore, which plain JVM unit tests do
            // not have. The stripping rule itself is still asserted through configForBackup.
            val sanitized = SecretStore.configForBackup(raw)
            assertFalse(sanitized, sanitized.contains("root-secret"))
            assertFalse(sanitized, sanitized.contains("model-secret"))
        }
    }

    // ------------------------------------------------------------ 7. canonical alias guard

    @Test
    fun configAliasHitsTheKeyGuard() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val keyed = """{"models":[{"id":"routeway","api_key":"secret"}],"current":0}"""
        assertThrows(IllegalArgumentException::class.java) {
            FileManager.write(root, "core//config.json", keyed)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileManager.write(root, "core/config.json", keyed)
        }
        val clean = """{"models":[{"id":"routeway","api_key":""}],"current":0}"""
        FileManager.write(root, "core//config.json", clean)
        assertEquals(clean, FileManager.read(root, "core/config.json"))
    }

    // ------------------------------------------------------------ 8. corrupt L4 marker

    @Test
    fun corruptL4MarkerUpdatePreservesBackup() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val broken = "{broken json"
        File(root, "memory/L4_state.json").writeText(broken, Charsets.UTF_8)

        FileManager.updateL4EmotionMarker(root, "last_emotion_msg_id", "msg-42")

        val backups = File(root, "backup").listFiles()
            ?.filter { it.isFile && it.name.startsWith("L4_state_corrupt_") } ?: emptyList()
        assertEquals(1, backups.size)
        assertEquals(broken, backups[0].readText(Charsets.UTF_8))
        val state = JSONObject(File(root, "memory/L4_state.json").readText(Charsets.UTF_8))
        assertEquals("msg-42", state.optString("last_emotion_msg_id"))
    }

    // ------------------------------------------------------------ helpers

    private fun collect(root: File): List<Pair<String, File>> {
        val output = ArrayList<Pair<String, File>>()
        for (prefix in listOf("core", "memory", "documents", "own_code")) {
            val base = File(root, prefix)
            if (!base.isDirectory) continue
            base.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = root.toPath().relativize(file.toPath()).toString()
                    .replace(File.separatorChar, '/')
                output.add(relative to file)
            }
        }
        return output.sortedBy { it.first }
    }

    private fun readEntries(archive: File): LinkedHashMap<String, ByteArray> {
        val output = LinkedHashMap<String, ByteArray>()
        ZipInputStream(FileInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = zip.read(chunk)
                    if (count < 0) break
                    buffer.write(chunk, 0, count)
                }
                output[entry.name] = buffer.toByteArray()
                zip.closeEntry()
            }
        }
        return output
    }

    private fun writeRawZip(target: File, entries: Map<String, ByteArray>) {
        target.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Writes an archive whose manifest is recomputed from the given entries. */
    private fun writeArchive(target: File, entries: Map<String, ByteArray>) {
        val files = entries.filterKeys { it != TransferManager.MANIFEST }.toSortedMap()
        var total = 0L
        val filesJson = JSONObject()
        for ((path, bytes) in files) {
            total += bytes.size
            filesJson.put(path, JSONObject().put("sha256", sha256(bytes)).put("size", bytes.size))
        }
        val manifest = JSONObject()
            .put("schema_version", 1)
            .put("kind", TransferManager.KIND)
            .put("created_at", 1L)
            .put("app_version_name", "1.6")
            .put("app_version_code", 7)
            .put("file_count", files.size)
            .put("total_bytes", total)
            .put("files", filesJson)
        val output = LinkedHashMap(files)
        output[TransferManager.MANIFEST] = manifest.toString(2).toByteArray(Charsets.UTF_8)
        writeRawZip(target, output)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
