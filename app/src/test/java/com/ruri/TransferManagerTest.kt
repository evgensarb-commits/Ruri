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
import org.junit.Assert.assertArrayEquals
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

    // ------------------------------------------------------------ 9. duplicate L0 ids

    @Test
    fun duplicateIdsAreRepairedNotRejected() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val content = listOf(
            """{"id":"shelf-1-100","type":"message","who":"commander","text":"first"}""",
            """{"id":"shelf-1-100","type":"message","who":"ruri","text":"second"}""",
            """{"id":"unique-1","type":"message","who":"commander","text":"third"}"""
        ).joinToString("\n")

        val repaired = FileManager.replaceL0FromArchive(root, content)

        assertEquals(1, repaired)
        val lines = l0Lines(root)
        assertEquals("three imported events plus one repair event", 4, lines.size)
        val events = lines.dropLast(1).map { JSONObject(it) }
        assertEquals(3, events.size)
        assertEquals(listOf("shelf-1-100", "shelf-1-100-dup2", "unique-1"), events.map { it.optString("id") })
        assertEquals(3, events.map { it.optString("id") }.toSet().size)
        assertEquals(listOf("first", "second", "third"), events.map { it.optString("text") })
        val repair = JSONObject(lines.last())
        assertEquals("l0_duplicate_ids_repaired", repair.optString("type"))
        assertEquals(1, repair.optInt("repaired_count"))
        assertEquals("shelf-1-100", repair.getJSONArray("sample_ids").optString(0))
    }

    @Test
    fun identicalDuplicateLinesAreBothKept() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val line = """{"id":"shelf-2-200","type":"message","who":"commander","text":"same"}"""
        val repaired = FileManager.replaceL0FromArchive(root, line + "\n" + line)

        assertEquals(1, repaired)
        val lines = l0Lines(root)
        assertEquals("two imported lines plus one repair event", 3, lines.size)
        val events = lines.dropLast(1).map { JSONObject(it) }
        assertEquals(listOf("shelf-2-200", "shelf-2-200-dup2"), events.map { it.optString("id") })
        assertEquals(listOf("same", "same"), events.map { it.optString("text") })
        assertEquals(1, JSONObject(lines.last()).optInt("repaired_count"))
    }

    @Test
    fun noDuplicatesNoRepairEvent() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val content = listOf(
            """{"id":"a","type":"message","text":"one"}""",
            """{"id":"b","type":"message","text":"two"}"""
        ).joinToString("\n")

        val repaired = FileManager.replaceL0FromArchive(root, content)

        assertEquals(0, repaired)
        val lines = l0Lines(root)
        assertEquals(2, lines.size)
        assertTrue(lines.none { JSONObject(it).optString("type") == "l0_duplicate_ids_repaired" })
    }

    @Test
    fun transferRestoreSucceedsWithDuplicatedJournal() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        val journal = listOf(
            """{"id":"shelf-59457372-1795487343964","type":"message","who":"commander","text":"legacy one"}""",
            """{"id":"shelf-59457372-1795487343964","type":"message","who":"ruri","text":"legacy two"}""",
            """{"id":"unique-7","type":"message","who":"commander","text":"fresh"}"""
        ).joinToString("\n")
        File(source, "memory/L0_raw.jsonl").writeText(journal + "\n", Charsets.UTF_8)
        val out = File(source, "backup/exports/duplicated.zip")
        val exported = TransferManager.exportTo(source, out, "1.6", 7)
        assertTrue(exported.message, exported.ok)

        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(dest)
        val restored = TransferManager.restoreFrom(dest, out)

        assertTrue(restored.message, restored.ok)
        val lines = l0Lines(dest)
        val events = lines.filter { JSONObject(it).optString("type") != "l0_duplicate_ids_repaired" }
            .map { JSONObject(it) }
        assertEquals(3, events.size)
        assertEquals(
            listOf("shelf-59457372-1795487343964", "shelf-59457372-1795487343964-dup2", "unique-7"),
            events.map { it.optString("id") }
        )
        assertEquals(listOf("legacy one", "legacy two", "fresh"), events.map { it.optString("text") })
        assertTrue("the success message names the repairs",
            restored.message.contains("исправлено дублирующихся id: 1"))
    }

    @Test
    fun rollbackRestoreOfDuplicatedPreRestoreJournalSucceeds() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val preRestore = listOf(
            """{"id":"shelf-3-300","type":"message","text":"before one"}""",
            """{"id":"shelf-3-300","type":"message","text":"before two"}"""
        ).joinToString("\n")

        // The restore path and the rollback path both go through replaceL0FromArchive; the
        // pre-restore copy is itself a duplicate-containing live journal.
        assertEquals(1, FileManager.replaceL0FromArchive(root, preRestore))
        assertEquals(1, FileManager.replaceL0FromArchive(root, preRestore))

        val events = l0Lines(root)
            .map { JSONObject(it) }
            .filter { it.optString("type") != "l0_duplicate_ids_repaired" }
        assertEquals(2, events.size)
        assertEquals(listOf("shelf-3-300", "shelf-3-300-dup2"), events.map { it.optString("id") })
    }

    @Test
    fun failedApplyRollsBackDuplicatedPreRestoreJournal() {
        val source = temporaryFolder.newFolder("source")
        FileManager.init(source)
        File(source, "memory/L0_raw.jsonl").writeText(
            """{"id":"archive-a","type":"message","text":"archive one"}""" + "\n" +
                """{"id":"archive-a","type":"message","text":"archive two"}""" + "\n",
            Charsets.UTF_8
        )
        val out = File(source, "backup/exports/base.zip")
        val exported = TransferManager.exportTo(source, out, "1.6", 7)
        assertTrue(exported.message, exported.ok)

        // A config with a plaintext key passes staging/checksum validation but FileManager.write
        // rejects it, so the failure happens after the archived L0 was already installed.
        val entries = readEntries(out)
        entries["core/config.json"] = JSONObject()
            .put("models", JSONArray().put(
                JSONObject().put("id", "routeway").put("api_key", "plaintext-key")
            ))
            .put("current", 0)
            .toString(2).toByteArray(Charsets.UTF_8)
        val archive = File(source, "backup/exports/failing.zip")
        writeArchive(archive, entries)

        val dest = temporaryFolder.newFolder("dest")
        FileManager.init(dest)
        File(dest, "memory/L0_raw.jsonl").writeText(
            """{"id":"shelf-9-900","type":"message","text":"pre one"}""" + "\n" +
                """{"id":"shelf-9-900","type":"message","text":"pre two"}""" + "\n",
            Charsets.UTF_8
        )

        val result = TransferManager.restoreFrom(dest, archive)

        assertFalse(result.message, result.ok)
        assertTrue("the rollback must report success: ${result.message}",
            result.message.contains("Состояние до восстановления возвращено"))
        val events = l0Lines(dest)
            .map { JSONObject(it) }
            .filter { it.optString("type") != "l0_duplicate_ids_repaired" }
        assertEquals(2, events.size)
        assertEquals(listOf("shelf-9-900", "shelf-9-900-dup2"), events.map { it.optString("id") })
        assertEquals(listOf("pre one", "pre two"), events.map { it.optString("text") })
    }

    @Test
    fun duplicateRepairNeverCollidesWithExistingSuffixId() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val content = listOf(
            """{"id":"x","type":"message","text":"one"}""",
            """{"id":"x","type":"message","text":"two"}""",
            """{"id":"x-dup2","type":"message","text":"taken"}"""
        ).joinToString("\n")

        val repaired = FileManager.replaceL0FromArchive(root, content)

        assertEquals(1, repaired)
        val events = l0Lines(root).map { JSONObject(it) }
            .filter { it.optString("type") != "l0_duplicate_ids_repaired" }
        assertEquals(listOf("x", "x-dup3", "x-dup2"), events.map { it.optString("id") })
    }

    @Test
    fun blankIdsKeepLegacyBehaviourAndMalformedLinesStillFail() {
        val root = temporaryFolder.newFolder("ruri")
        FileManager.init(root)
        val repaired = FileManager.replaceL0FromArchive(
            root,
            """{"type":"message","text":"no id"}""" + "\n" +
                """{"id":"keep","type":"message","text":"ok"}"""
        )
        assertEquals(0, repaired)
        val events = l0Lines(root).map { JSONObject(it) }
        assertTrue(events[0].optString("id").startsWith("legacy-"))
        assertEquals("keep", events[1].optString("id"))

        assertThrows(org.json.JSONException::class.java) {
            FileManager.replaceL0FromArchive(root, "{not json")
        }
        assertEquals(2, l0Lines(root).size)
    }

    // ------------------------------------------------------------ 10. streaming replacement

    /**
     * The file overload and the in-memory overload must emit the same journal. The only
     * intentionally random values are the generated `legacy-<uuid>` ids (blank-id lines) and the
     * repair event's own id/timestamp, so those are masked before the byte comparison.
     */
    @Test
    fun fileAndStringReplacementsProduceIdenticalJournals() {
        val content = listOf(
            """{"id":"dup-1","type":"message","text":"first"}""",
            """{"id":"dup-1","type":"message","text":"second"}""",
            """{"id":"dup-1-dup2","type":"message","text":"taken suffix"}""",
            "",
            """{"type":"message","text":"blank id"}""",
            """{"id":"norm-1","type":"message","ts":1700000000123}""",
            """{"id":"norm-2","type":"message","timestamp":1700000000456,"source":"app","privacy":"public","schema_version":3}""",
            """{"id":"norm-1","type":"message","text":"late duplicate"}"""
        ).joinToString("\n")

        val stringRoot = temporaryFolder.newFolder("string_root")
        val fileRoot = temporaryFolder.newFolder("file_root")
        FileManager.init(stringRoot)
        FileManager.init(fileRoot)

        val stringRepaired = FileManager.replaceL0FromArchive(stringRoot, content)
        val source = File(fileRoot, "backup/source_l0.jsonl")
        source.parentFile?.mkdirs()
        source.writeText(content, Charsets.UTF_8)
        val fileRepaired = FileManager.replaceL0FromArchive(fileRoot, source)

        assertEquals(2, stringRepaired)
        assertEquals(stringRepaired, fileRepaired)
        val stringEvents = l0ImportedEvents(stringRoot)
        val fileEvents = l0ImportedEvents(fileRoot)
        assertEquals(stringEvents.size, fileEvents.size)
        val legacy = Regex("legacy-[0-9a-fA-F-]{36}")
        assertEquals(
            stringEvents.joinToString("\n") { legacy.replace(it, "legacy-UUID") },
            fileEvents.joinToString("\n") { legacy.replace(it, "legacy-UUID") }
        )

        val stringRepair = l0Lines(stringRoot).last().let { JSONObject(it) }
        val fileRepair = l0Lines(fileRoot).last().let { JSONObject(it) }
        assertEquals("l0_duplicate_ids_repaired", fileRepair.optString("type"))
        assertEquals(stringRepair.optInt("repaired_count"), fileRepair.optInt("repaired_count"))
        assertEquals(
            stringRepair.getJSONArray("sample_ids").toString(),
            fileRepair.getJSONArray("sample_ids").toString()
        )
    }

    @Test
    fun malformedJournalFailsWithoutTouchingTheOldL0() {
        val root = temporaryFolder.newFolder("atomic_root")
        FileManager.init(root)
        val target = File(root, "memory/L0_raw.jsonl")
        target.writeText(
            """{"id":"old","type":"message","text":"keep"}""" + "\n",
            Charsets.UTF_8
        )
        val before = target.readBytes()

        val source = File(root, "backup/broken_l0.jsonl")
        source.parentFile?.mkdirs()
        source.writeText(
            """{"id":"new","type":"message","text":"would be written"}""" + "\n" +
                """{not json""" + "\n",
            Charsets.UTF_8
        )

        assertThrows(org.json.JSONException::class.java) {
            FileManager.replaceL0FromArchive(root, source)
        }
        assertArrayEquals("a failed replacement must leave the old journal intact", before, target.readBytes())
        assertTrue(
            "a failed replacement must not leave a temporary journal behind",
            File(root, "memory").listFiles().orEmpty().none { it.name.contains(".tmp-") }
        )
    }

    /**
     * A journal large enough that the old `readText` + StringBuilder + `toString` path needed
     * roughly three whole-journal copies. This test proves the round trip end to end; the JVM
     * heap is larger than a phone's, so the memory claim itself is verified on a device.
     *
     * All journal inspection below is streamed, so the test itself never loads the big file.
     */
    @Test
    fun largeJournalRoundTripStreamsWithoutLoadingItWhole() {
        val source = temporaryFolder.newFolder("large_source")
        FileManager.init(source)
        val journal = File(source, "memory/L0_raw.jsonl")
        val pad = "x".repeat(48)
        val totalLines = 200_000
        journal.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (i in 0 until totalLines) {
                val id = if (i < 12) "bulk-dup-${i / 2}" else "bulk-$i"
                val text = when (i) {
                    0 -> "duplicate one marker"
                    1 -> "duplicate two marker"
                    else -> "line-$i $pad"
                }
                writer.write(
                    """{"id":"$id","type":"message","text":"$text","timestamp":1795487343964}"""
                )
                writer.write("\n")
            }
        }
        assertTrue(
            "the generated journal must exceed 20 MiB, was ${journal.length()} bytes",
            journal.length() > 20L * 1024L * 1024L
        )

        val out = File(source, "backup/exports/large.zip")
        val exported = TransferManager.exportTo(source, out, "1.6", 7)
        assertTrue(exported.message, exported.ok)

        val dest = temporaryFolder.newFolder("large_dest")
        FileManager.init(dest)
        val restored = TransferManager.restoreFrom(dest, out)
        assertTrue(restored.message, restored.ok)
        assertTrue(
            "the success message names the six repaired ids: ${restored.message}",
            restored.message.contains("исправлено дублирующихся id: 6")
        )

        var lineCount = 0
        val ids = HashSet<String>()
        var repairEvent: JSONObject? = null
        var firstDuplicateContent = false
        var secondDuplicateContent = false
        File(dest, "memory/L0_raw.jsonl").bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                lineCount++
                val event = JSONObject(line)
                if (event.optString("type") == "l0_duplicate_ids_repaired") {
                    repairEvent = event
                    continue
                }
                val id = event.optString("id")
                assertTrue("id must be unique after repair: $id", ids.add(id))
                val text = event.optString("text")
                if (text.startsWith("duplicate one marker")) firstDuplicateContent = true
                if (text.startsWith("duplicate two marker")) secondDuplicateContent = true
            }
        }
        assertEquals("every imported event must survive", totalLines, ids.size)
        assertEquals("events plus one repair event", totalLines + 1, lineCount)
        assertTrue("both duplicate contents must survive", firstDuplicateContent && secondDuplicateContent)
        assertNotNull("duplicates must be reported", repairEvent)
        assertEquals(6, repairEvent!!.optInt("repaired_count"))
        assertEquals(5, repairEvent!!.getJSONArray("sample_ids").length())
        assertTrue(
            "the restored journal must not leave a temporary file behind",
            File(dest, "memory").listFiles().orEmpty().none { it.name.contains(".tmp-") }
        )
    }

    // ------------------------------------------------------------ helpers

    private fun l0Lines(root: File): List<String> =
        File(root, "memory/L0_raw.jsonl").readText(Charsets.UTF_8)
            .lineSequence().filter { it.isNotBlank() }.toList()

    private fun l0ImportedEvents(root: File): List<String> =
        l0Lines(root).filter { JSONObject(it).optString("type") != "l0_duplicate_ids_repaired" }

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
