package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Local, self-verifying snapshots of Ruri's durable data.
 * API credentials are deliberately excluded; they remain in Android Keystore-backed storage.
 *
 * Snapshots are streamed: each file is hashed and copied into the archive in one pass, so a
 * large journal costs disk space and time but never a whole-dataset ByteArray. Restores are
 * streamed into a staging directory under `backup/`, verified against the manifest, validated
 * as a whole before any live file is touched, and only then applied. The per-file size cap is
 * gone; only a total cap remains, because a single 33 MiB journal must not stop every backup.
 */
object LocalBackupManager {
    private const val BACKUP_DIR = "backup/automatic"
    private const val STAGING_PARENT = "backup"
    private const val MANIFEST = "manifest.json"
    private const val MAX_BACKUPS = 14
    private const val MAX_ENTRIES = 5000
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val STAGING_MAX_AGE_MS = DAY_MS
    private val lock = Any()
    private val allowedRoots = listOf("core/", "memory/", "shelf/", "research/", "skills/", "proposals/")

    /**
     * The verified contents of an archive. `files` maps each archive path to its stored size
     * (bytes); the actual bytes live in a staging directory only for the duration of a restore
     * and are never held in memory together.
     */
    data class Verification(val valid: Boolean, val files: Map<String, Long>, val error: String = "")

    private class Extracted(val files: Map<String, File>, val sizes: Map<String, Long>)

    fun createIfDue(root: File, now: Long = System.currentTimeMillis()): JSONObject = synchronized(lock) {
        val directory = File(root, BACKUP_DIR)
        directory.mkdirs()
        val latest = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".zip") }?.maxByOrNull { it.lastModified() }
        if (latest != null && now - latest.lastModified() < DAY_MS) {
            return@synchronized status(root).put("created", false).put("reason", "not_due")
        }
        val created = createSnapshotLocked(root, now)
        status(root).put("created", true).put("file", created.name)
    }

    fun createSnapshot(root: File, now: Long = System.currentTimeMillis()): File = synchronized(lock) {
        createSnapshotLocked(root, now)
    }

    fun status(root: File): JSONObject {
        val directory = File(root, BACKUP_DIR)
        val files = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        val latest = files.firstOrNull()
        val items = JSONArray()
        files.forEach { item -> items.put(JSONObject().put("name", item.name).put("modified_at", item.lastModified()).put("size_bytes", item.length())) }
        return JSONObject()
            .put("backups", items)
            .put("directory", BACKUP_DIR)
            .put("count", files.size)
            .put("maximum", MAX_BACKUPS)
            .put("latest_file", latest?.name ?: JSONObject.NULL)
            .put("latest_at", latest?.lastModified() ?: 0L)
            .put("latest_size_bytes", latest?.length() ?: 0L)
            .put("retention_days_approx", 14)
    }

    /**
     * Verifies an archive by streaming every entry into a temporary staging directory, checking
     * the manifest hash and size of each one. The staging copy is removed before returning, so
     * callers get the file list and sizes, never a resident copy of the dataset.
     */
    fun verify(file: File): Verification {
        if (!file.isFile) return Verification(false, emptyMap(), "Backup file not found")
        val base = file.absoluteFile.parentFile
        val stageParent = if (base != null && base.canWrite()) base else File(System.getProperty("java.io.tmpdir") ?: ".")
        val stage = File(stageParent, "restore_stage_verify_${System.currentTimeMillis()}_${UUID.randomUUID()}")
        return try {
            val extracted = extractVerified(file, stage)
            Verification(true, extracted.sizes)
        } catch (e: Exception) {
            Verification(false, emptyMap(), e.message ?: "Backup verification failed")
        } finally {
            stage.deleteRecursively()
        }
    }

    /**
     * Verifies every byte before changing live files, then applies it in a safe order:
     * stream-verify -> pre-restore snapshot -> write all files -> delete extras. Any failure
     * during writing restores the pre-restore snapshot. A malformed journal aborts before the
     * live tree is touched.
     */
    fun restore(root: File, fileName: String, now: Long = System.currentTimeMillis()): JSONObject = synchronized(lock) {
        require(fileName.matches(Regex("ruri_auto_[0-9]{8}_[0-9]{6}_[0-9]+\\.zip"))) { "Invalid backup name" }
        val backupDirectory = File(root, BACKUP_DIR)
        val archive = File(backupDirectory, fileName)
        require(archive.isFile && archive.parentFile?.canonicalFile == backupDirectory.canonicalFile) {
            "Backup file not found"
        }
        val stage = beginStaging(root, now)
        try {
            val extracted = extractVerified(archive, stage)
            // A sha-valid archive can still contain a corrupt journal. Validate it line by line
            // before the pre-restore snapshot or any live write, so a bad line changes nothing.
            validateStagedL0(extracted.files["memory/L0_raw.jsonl"])
            val preRestore = createSnapshotLocked(root, now)
            try {
                applyExtracted(root, extracted)
            } catch (applyError: Exception) {
                val rollback = runCatching { rollbackFromSnapshot(root, preRestore, now) }
                val outcome = rollback.fold(
                    onSuccess = { "rollback succeeded" },
                    onFailure = { "rollback failed: ${it.message ?: "unknown error"}" }
                )
                throw IllegalStateException("Restore failed; $outcome", applyError)
            }
            JSONObject().put("restored", true).put("files", extracted.files.size)
                .put("source", fileName).put("pre_restore_backup_created", true)
        } finally {
            stage.deleteRecursively()
        }
    }

    private fun createSnapshotLocked(root: File, now: Long): File {
        val directory = File(root, BACKUP_DIR)
        if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("Cannot create backup directory")
        val manifestEntries = JSONObject()
        var fileCount = 0
        var total = 0L
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(now))
        val target = File(directory, "ruri_auto_${stamp}_${now}.zip")
        val temp = File(directory, target.name + ".tmp")
        try {
            ZipOutputStream(FileOutputStream(temp)).use { zip ->
                // One pass: hash and copy each file straight into the zip. The manifest is written
                // last, so it carries the exact hashes and sizes of the bytes actually archived.
                forEachSnapshotFile(root) { file, relative ->
                    fileCount++
                    require(fileCount <= MAX_ENTRIES) { "Too many files for a backup" }
                    if (relative == "core/config.json") {
                        // Small and secret-free by construction: the transformed bytes are stored.
                        val bytes = SecretStore.configForBackup(file.readText(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
                        total += bytes.size.toLong()
                        require(total <= MAX_TOTAL_BYTES) { "Backup exceeds size limit" }
                        zip.putNextEntry(ZipEntry(relative))
                        zip.write(bytes)
                        zip.closeEntry()
                        manifestEntries.put(relative, JSONObject().put("sha256", sha256(bytes)).put("size", bytes.size))
                    } else {
                        total += writeStreamedEntry(zip, file, relative, MAX_TOTAL_BYTES - total, manifestEntries)
                    }
                }
                val manifest = JSONObject()
                    .put("schema_version", 1)
                    .put("created_at", now)
                    .put("file_count", fileCount)
                    .put("total_bytes", total)
                    .put("files", manifestEntries)
                    .toString(2)
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            FileOutputStream(temp, true).use { it.fd.sync() }
            if (!temp.renameTo(target)) throw IllegalStateException("Cannot finalize backup archive")
            target.setLastModified(now)
        } finally {
            if (temp.exists()) temp.delete()
        }
        prune(directory)
        return target
    }

    /** Streams one live file into the zip while hashing it; returns the number of bytes copied. */
    private fun writeStreamedEntry(
        zip: ZipOutputStream,
        file: File,
        relative: String,
        maxBytes: Long,
        manifestEntries: JSONObject
    ): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        zip.putNextEntry(ZipEntry(relative))
        try {
            FileInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count.toLong()
                    require(size <= maxBytes) { "Backup exceeds size limit" }
                    digest.update(buffer, 0, count)
                    zip.write(buffer, 0, count)
                }
            }
        } finally {
            zip.closeEntry()
        }
        manifestEntries.put(relative, JSONObject().put("sha256", digestHex(digest.digest())).put("size", size))
        return size
    }

    private fun applyExtracted(root: File, extracted: Extracted) {
        val files = extracted.files
        // Append-only history first, then ordinary state files. Both are written before any
        // deletion so a failure in the middle cannot leave a half-deleted tree.
        // Streamed file-to-file: a large journal is never loaded whole into a String.
        files["memory/L0_raw.jsonl"]?.let { staged ->
            FileManager.replaceL0FromArchive(root, staged)
        }
        files.keys.filter { it != "memory/L0_raw.jsonl" }.sorted().forEach { path ->
            val staged = files.getValue(path)
            when (path) {
                // Small files whose write path has extra safety rules (config key validation,
                // monotonic L4 emotion markers) keep going through FileManager.write.
                "core/config.json", "memory/L4_state.json" ->
                    FileManager.write(root, path, staged.readText(Charsets.UTF_8))
                else -> copyStagedFile(root, path, staged)
            }
        }
        // Only now, after every write succeeded, remove live files the snapshot does not contain.
        allowedRoots.forEach { relative ->
            val base = File(root, relative)
            if (base.exists()) removeFilesNotInSnapshot(root, base, files.keys)
        }
    }

    private fun copyStagedFile(root: File, relative: String, staged: File) {
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, relative).canonicalFile
        require(target.path.startsWith(rootCanonical.path + File.separator)) { "Backup path escaped app storage" }
        require(!target.isDirectory) { "Backup target is a directory: $relative" }
        val parent = target.parentFile ?: throw IllegalArgumentException("Backup path has no parent")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("Cannot create data directory")
        val temporary = File(parent, target.name + ".restore-" + UUID.randomUUID())
        try {
            FileInputStream(staged).use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            try {
                Files.move(
                    temporary.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    /** Restores a snapshot without creating another one; used only for failure rollback. */
    private fun rollbackFromSnapshot(root: File, archive: File, now: Long) {
        val stage = beginStaging(root, now)
        try {
            val extracted = extractVerified(archive, stage)
            applyExtracted(root, extracted)
        } finally {
            stage.deleteRecursively()
        }
    }

    private fun beginStaging(root: File, now: Long): File {
        val base = File(root, STAGING_PARENT)
        if (!base.exists() && !base.mkdirs()) throw IllegalStateException("Cannot create backup directory")
        var candidate = File(base, "restore_stage_$now")
        var suffix = 0
        while (candidate.exists()) {
            suffix++
            candidate = File(base, "restore_stage_${now}_$suffix")
        }
        require(candidate.mkdirs()) { "Cannot create restore staging directory" }
        return candidate
    }

    private fun removeFilesNotInSnapshot(root: File, file: File, included: Set<String>) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { removeFilesNotInSnapshot(root, it, included) }
            if (file != root && file.listFiles()?.isEmpty() == true) file.delete()
            return
        }
        if (!file.isFile) return
        val canonicalRoot = root.canonicalFile
        val canonical = file.canonicalFile
        require(canonical.toPath().startsWith(canonicalRoot.toPath())) { "Backup path escaped app storage" }
        val relative = canonicalRoot.toPath().relativize(canonical.toPath()).toString()
            .replace(File.separatorChar, '/')
        if (relative == "core/secrets.enc.json") return
        if (relative !in included) {
            require(file.delete()) { "Cannot remove file absent from backup: $relative" }
        }
    }

    /** Walks the six durable roots in stable order, skipping temporary and forbidden files. */
    private fun forEachSnapshotFile(root: File, action: (File, String) -> Unit) {
        val canonicalRoot = root.canonicalFile
        allowedRoots.forEach { relative ->
            val base = File(canonicalRoot, relative)
            if (base.exists()) collectFiles(canonicalRoot, base, action)
        }
    }

    private fun collectFiles(root: File, file: File, action: (File, String) -> Unit) {
        if (file.isDirectory) {
            file.listFiles()?.sortedBy { it.name }?.forEach { collectFiles(root, it, action) }
            return
        }
        if (!file.isFile || file.name.endsWith(".tmp") || file.name.contains(".tmp-")) return
        val canonical = file.canonicalFile
        require(canonical.toPath().startsWith(root.toPath())) { "Backup path escaped app storage" }
        val relative = root.toPath().relativize(canonical.toPath()).toString().replace(File.separatorChar, '/')
        if (!allowedRoots.any { relative.startsWith(it) }) return
        if (relative == "core/secrets.enc.json" || relative.startsWith("backup/")) return
        action(file, relative)
    }

    /**
     * Streams every archive entry into [stageDir] while hashing it, then checks the manifest.
     * Nothing outside the staging directory is written. A manifest mismatch fails the whole
     * archive rather than accepting a partial one.
     */
    private fun extractVerified(file: File, stageDir: File): Extracted {
        require(file.isFile) { "Backup file not found" }
        if (stageDir.exists()) stageDir.deleteRecursively()
        require(stageDir.mkdirs()) { "Cannot create restore staging directory" }
        val stageCanonical = stageDir.canonicalFile
        val files = linkedMapOf<String, File>()
        val sizes = linkedMapOf<String, Long>()
        val digests = linkedMapOf<String, String>()
        var manifestText: String? = null
        var total = 0L
        ZipInputStream(FileInputStream(file)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                require(!entry.isDirectory && !entry.name.startsWith("/") &&
                    entry.name.split('/').none { it == ".." }) { "Unsafe archive entry" }
                if (entry.name == MANIFEST) {
                    require(manifestText == null) { "Duplicate manifest" }
                    manifestText = zip.readBytesBounded(MAX_MANIFEST_BYTES).toString(Charsets.UTF_8)
                } else {
                    require(allowedRoots.any { entry.name.startsWith(it) }) { "Unexpected archive path" }
                    require(entry.name != "core/secrets.enc.json" && !entry.name.startsWith("backup/")) {
                        "Forbidden archive path"
                    }
                    require(files.size < MAX_ENTRIES) { "Too many archive entries" }
                    // Canonical containment: the entry may not escape the staging directory through
                    // "..", a drive prefix or a platform separator (Windows treats "\" as one).
                    // The canonical relative path must also equal the stored name, so "memory/./x"
                    // or a doubled separator cannot smuggle a path past the checks above (for
                    // example onto core/secrets.enc.json or onto the append-only journal).
                    val target = File(stageCanonical, entry.name).canonicalFile
                    val relative = if (target == stageCanonical) "" else
                        stageCanonical.toPath().relativize(target.toPath()).toString()
                            .replace(File.separatorChar, '/')
                    require(relative.isNotEmpty() && relative == entry.name) { "Unsafe archive entry" }
                    require(!files.containsKey(relative)) { "Duplicate archive entry" }
                    val parent = target.parentFile
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw IllegalStateException("Cannot create restore directory")
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            total += count.toLong()
                            require(total <= MAX_TOTAL_BYTES) { "Archive too large" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            size += count.toLong()
                        }
                    }
                    files[relative] = target
                    sizes[relative] = size
                    digests[relative] = digestHex(digest.digest())
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        val manifest = JSONObject(manifestText ?: throw IllegalArgumentException("Manifest missing"))
        require(manifest.optInt("schema_version") == 1) { "Unsupported backup version" }
        require(!manifest.has("file_count") || manifest.optInt("file_count") == files.size) {
            "Backup file count mismatch"
        }
        require(!manifest.has("total_bytes") || manifest.optLong("total_bytes") == total) {
            "Backup total size mismatch"
        }
        val expected = manifest.optJSONObject("files") ?: throw IllegalArgumentException("Manifest file list missing")
        require(expected.length() == files.size) { "Backup file count mismatch" }
        val keys = expected.keys()
        while (keys.hasNext()) {
            val path = keys.next()
            val staged = files[path] ?: throw IllegalArgumentException("Missing backup file: $path")
            require(staged.isFile) { "Missing backup file: $path" }
            val record = expected.getJSONObject(path)
            require(record.optLong("size", -1L) == sizes.getValue(path)) { "Size mismatch: $path" }
            require(record.optString("sha256") == digests.getValue(path)) { "Checksum mismatch: $path" }
        }
        sanitizeStagedConfig(files["core/config.json"])
        return Extracted(files, sizes)
    }

    /** A verified config entry is re-sanitised before it can replace the live config. */
    private fun sanitizeStagedConfig(staged: File?) {
        if (staged == null) return
        require(staged.length() <= 32L * 1024L * 1024L) { "Config entry too large" }
        val raw = staged.readText(Charsets.UTF_8)
        val clean = SecretStore.configForBackup(raw)
        if (clean != raw) staged.writeText(clean, Charsets.UTF_8)
    }

    /** Every non-blank journal line must be valid JSON before any live file is touched. */
    private fun validateStagedL0(staged: File?) {
        if (staged == null) return
        staged.bufferedReader(Charsets.UTF_8).use { reader ->
            var lineNumber = 0
            while (true) {
                val line = reader.readLine() ?: break
                lineNumber++
                if (line.isBlank()) continue
                try {
                    JSONObject(line)
                } catch (e: Exception) {
                    throw IllegalArgumentException("Backup journal line $lineNumber is not valid JSON", e)
                }
            }
        }
    }

    private fun java.util.zip.ZipInputStream.readBytesBounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(out.size().toLong() + count <= limit.toLong()) { "Archive entry exceeds size limit" }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String = digestHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun digestHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun prune(directory: File) {
        val archives = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() } ?: return
        archives.drop(MAX_BACKUPS).forEach { it.delete() }
        // Staging directories from an interrupted verify/restore are harmless but should not
        // accumulate; only ones older than a day are removed, so an active restore is safe.
        // Verify stages sit beside the archive in backup/automatic, restore stages in backup/.
        val now = System.currentTimeMillis()
        listOfNotNull(directory, directory.parentFile).distinct().forEach { parent ->
            parent.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("restore_stage_") && now - it.lastModified() > STAGING_MAX_AGE_MS }
                ?.forEach { it.deleteRecursively() }
        }
    }
}
