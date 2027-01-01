package com.ruri

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T2: streaming snapshots/restores, safe restore ordering, corrupt-store preservation and the
 * newest-window journal fix. The backup tests build archives by hand so hashes and manifest
 * shapes are exact.
 */
class BackupStorageFixesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    // ---------------------------------------------------------------- S5 streaming

    @Test
    fun largeL0SnapshotsAndRestores() {
        val root = temporaryFolder.newFolder("source")
        FileManager.init(root)
        val l0 = File(root, "memory/L0_raw.jsonl")
        // 140k lines of ~270 bytes is ~38 MiB: past the old 32 MiB per-file cap, but small
        // enough for a unit test to build, zip, verify and restore without excessive runtime.
        val lines = 140_000
        val pad = "x".repeat(220)
        l0.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (index in 0 until lines) {
                writer.write("""{"id":"e$index","type":"message","who":"ruri","text":"$pad"}""")
                writer.newLine()
            }
        }
        assertTrue("seed must exceed the old 32 MiB per-file cap", l0.length() > 32L * 1024L * 1024L)

        val archive = LocalBackupManager.createSnapshot(root, 1_800_000_000_000L)
        assertTrue(archive.isFile)

        val manifest = readManifest(archive)
        assertEquals(1, manifest.optInt("schema_version"))
        val record = manifest.getJSONObject("files").getJSONObject("memory/L0_raw.jsonl")
        assertEquals("the streamed manifest must describe the whole journal", l0.length(), record.optLong("size"))

        // The per-file cap is gone; the total cap is the new constant.
        val source = repoSource("app/src/main/java/com/ruri/LocalBackupManager.kt")
        assertFalse("the 32 MiB per-file cap must be gone", source.contains("MAX_ENTRY_BYTES"))
        assertTrue("a 512 MiB total cap remains", source.contains("512L * 1024L * 1024L"))

        val destination = temporaryFolder.newFolder("destination")
        FileManager.init(destination)
        val backupDir = File(destination, "backup/automatic")
        backupDir.mkdirs()
        archive.copyTo(File(backupDir, archive.name), overwrite = true)
        val result = LocalBackupManager.restore(destination, archive.name, 1_800_000_100_000L)
        assertTrue(result.optBoolean("restored"))

        val restored = File(destination, "memory/L0_raw.jsonl")
        assertTrue("restored journal is the large one", restored.length() > 32L * 1024L * 1024L)
        var restoredLines = 0
        var firstId = ""
        var lastId = ""
        restored.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val id = JSONObject(line).optString("id")
                restoredLines++
                if (firstId.isEmpty()) firstId = id
                lastId = id
            }
        }
        assertEquals(lines, restoredLines)
        assertEquals("e0", firstId)
        assertEquals("e${lines - 1}", lastId)
    }

    // ---------------------------------------------------------------- S6 restore ordering

    @Test
    fun restoreWithMalformedL0LeavesLiveTreeIntact() {
        val root = temporaryFolder.newFolder("malformed")
        FileManager.init(root)
        FileManager.write(root, "memory/L1_facts.json", "LIVE_FACTS")
        File(root, "core/secrets.enc.json").writeText("LIVE_SECRET", Charsets.UTF_8)

        val name = "ruri_auto_20260101_000000_1.zip"
        val archive = File(File(root, "backup/automatic"), name)
        writeArchive(archive, linkedMapOf(
            "memory/L0_raw.jsonl" to "{\"id\":\"ok\",\"type\":\"message\"}\n{bad json\n",
            "memory/L1_facts.json" to "ARCHIVED_FACTS"
        ))

        val attempt = runCatching { LocalBackupManager.restore(root, name, 1_800_000_000_000L) }
        assertTrue("a malformed journal must abort the restore", attempt.isFailure)
        assertEquals("LIVE_FACTS", FileManager.read(root, "memory/L1_facts.json"))
        assertEquals("LIVE_SECRET", File(root, "core/secrets.enc.json").readText(Charsets.UTF_8))
        val status = LocalBackupManager.status(root)
        assertEquals("only the source archive may be present: no pre-restore snapshot before validation",
            1, status.optInt("count"))
        assertEquals("the single archive must be the one that was restored", name, status.optString("latest_file"))
    }

    @Test
    fun restoreDeletesExtrasOnlyAfterWrites() {
        val root = temporaryFolder.newFolder("extras")
        FileManager.init(root)
        FileManager.write(root, "memory/keep.json", "KEEP")
        File(root, "core/secrets.enc.json").writeText("LIVE_SECRET", Charsets.UTF_8)
        val archive = LocalBackupManager.createSnapshot(root, 1_800_000_000_000L)

        FileManager.write(root, "memory/keep.json", "CHANGED")
        FileManager.write(root, "memory/extra.json", "EXTRA")

        val result = LocalBackupManager.restore(root, archive.name, 1_800_000_100_000L)
        assertTrue(result.optBoolean("restored"))
        assertEquals("the archived file is written", "KEEP", FileManager.read(root, "memory/keep.json"))
        assertFalse("the extra file is removed after the writes", FileManager.exists(root, "memory/extra.json"))
        assertEquals("secrets are never touched", "LIVE_SECRET",
            File(root, "core/secrets.enc.json").readText(Charsets.UTF_8))
    }

    // ---------------------------------------------------------------- S7 corrupt stores

    @Test
    fun corruptReceiptsArePreserved() {
        val root = temporaryFolder.newFolder("receipts")
        FileManager.init(root)
        val garbage = "{this is not a receipt store"
        File(root, "memory/receipts.json").writeText(garbage, Charsets.UTF_8)

        Receipts.delivered(root, "m-1")

        val preserved = corruptBackup(root, "receipts_corrupt_")
        assertEquals("the raw corrupt file is kept", garbage, preserved!!.readText(Charsets.UTF_8))
        val receipts = JSONObject(FileManager.read(root, "memory/receipts.json"))
        assertTrue(receipts.getJSONObject("m-1").optBoolean("delivered"))
    }

    @Test
    fun corruptTombstonesArePreserved() {
        val root = temporaryFolder.newFolder("tombstones")
        FileManager.init(root)
        val garbage = "not a tombstone store at all"
        File(root, "memory/tombstones.json").writeText(garbage, Charsets.UTF_8)

        Tombstone.add(root, "gone-1")

        val preserved = corruptBackup(root, "tombstones_corrupt_")
        assertEquals("the raw corrupt file is kept", garbage, preserved!!.readText(Charsets.UTF_8))
        assertTrue(Tombstone.isDeleted(root, "gone-1"))

        // Wrong shape: a valid JSON object without an "ids" array is corruption too.
        val wrongShape = """{"other":true}"""
        File(root, "memory/tombstones.json").writeText(wrongShape, Charsets.UTF_8)
        assertTrue(Tombstone.ids(root).isEmpty())
        val second = corruptBackup(root, "tombstones_corrupt_")
        assertNotNull(second)
        assertTrue((root.listFiles().orEmpty()).isNotEmpty())
        assertTrue(
            File(root, "backup").listFiles().orEmpty()
                .filter { it.name.startsWith("tombstones_corrupt_") }
                .any { it.readText(Charsets.UTF_8) == wrongShape }
        )
    }

    // ---------------------------------------------------------------- S11 newest entries

    @Test
    fun readRecentReturnsNewest() {
        val root = temporaryFolder.newFolder("rawlog")
        FileManager.init(root)
        for (index in 0 until 500) {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "message").put("who", "ruri").put("text", "seq-$index"))
        }
        val recent = RawLog.readRecent(root, limit = 20, types = setOf("message"))
        assertEquals(20, recent.size)
        val texts = recent.map { it.json.optString("text") }
        assertEquals((480..499).map { "seq-$it" }, texts)
    }

    // ---------------------------------------------------------------- helpers

    private fun readManifest(archive: File): JSONObject = ZipFile(archive).use { zip ->
        val entry = zip.getEntry("manifest.json")
        assertNotNull("manifest must exist", entry)
        zip.getInputStream(entry).readBytes().toString(Charsets.UTF_8).let { JSONObject(it) }
    }

    private fun writeArchive(target: File, files: Map<String, String>) {
        target.parentFile?.mkdirs()
        val manifestEntries = JSONObject()
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            files.toSortedMap().forEach { (path, text) ->
                val bytes = text.toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
                manifestEntries.put(path, JSONObject().put("sha256", sha256(bytes)).put("size", bytes.size))
            }
            val manifest = JSONObject()
                .put("schema_version", 1)
                .put("created_at", 1_800_000_000_000L)
                .put("file_count", files.size)
                .put("total_bytes", files.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() })
                .put("files", manifestEntries)
                .toString(2)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private fun corruptBackup(root: File, prefix: String): File? =
        File(root, "backup").listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(prefix) }
            .maxByOrNull { it.lastModified() }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun repoSource(relative: String): String {
        for (prefix in listOf("", "app/", "../", "../app/")) {
            val file = File(prefix + relative)
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        fail("source not found: $relative")
        return ""
    }
}
