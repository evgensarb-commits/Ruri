package com.ruri

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * One streaming archive that carries everything needed to recreate Ruri on a new phone.
 *
 * The archive deliberately contains provider keys in plaintext (`secrets.json`): the Commander
 * explicitly rejected password protection. Nothing is ever loaded whole into memory except the
 * small secrets packet and the config file, so a journal of tens of megabytes is fine.
 *
 * All live writes happen only after the archive has been completely verified into a staging
 * directory. A pre-restore copy is kept in `backup/transfer_prerestore_<ts>/` and any failure
 * during the write phase rolls the live tree back to that copy.
 */
object TransferManager {
    const val MANIFEST = "manifest.json"
    const val SECRETS_ENTRY = "secrets.json"
    const val KIND = "ruri-transfer"
    const val SCHEMA_VERSION = 1
    const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L

    private const val SECRET_FILE = "core/secrets.enc.json"
    private const val CONFIG_PATH = "core/config.json"
    private const val L0_PATH = "memory/L0_raw.jsonl"
    private val ROOTS = listOf("core/", "memory/", "documents/", "own_code/")
    private val lock = Any()

    data class ArchiveInfo(
        val createdAt: Long,
        val fileCount: Int,
        val totalBytes: Long,
        val secretSlots: List<String>,
        val versionName: String,
        val versionCode: Int
    )

    data class ExportResult(
        val ok: Boolean,
        val message: String,
        val file: File? = null,
        val fileCount: Int = 0,
        val totalBytes: Long = 0
    )

    data class RestoreResult(
        val ok: Boolean,
        val message: String,
        val fileCount: Int = 0,
        val preRestoreDir: String? = null
    )

    private class Verified(
        val staging: File,
        val manifest: JSONObject,
        val secrets: JSONObject,
        val entries: Map<String, File>,
        val secretSlots: List<String>,
        val fileCount: Int,
        val totalBytes: Long
    )

    // ---------------------------------------------------------------- export

    fun exportTo(
        root: File,
        out: File,
        versionName: String,
        versionCode: Int,
        now: Long = System.currentTimeMillis()
    ): ExportResult = synchronized(lock) {
        var staging: File? = null
        val temp = File(out.absolutePath + ".tmp")
        try {
            val stageDir = uniqueDir(File(root, "backup"), "transfer_stage_", now)
            staging = stageDir
            val staged = linkedMapOf<String, File>()
            var total = 0L

            for ((path, source) in collectLiveFiles(root)) {
                val target = File(stageDir, path)
                target.parentFile?.mkdirs()
                val size = if (path == CONFIG_PATH) {
                    val bytes = SecretStore.configForBackup(source.readText(Charsets.UTF_8))
                        .toByteArray(Charsets.UTF_8)
                    writeFully(target, bytes)
                    bytes.size.toLong()
                } else {
                    copyStream(source, target)
                }
                total += size
                require(total <= MAX_ARCHIVE_BYTES) {
                    "Данные превышают предельный размер архива (512 МиБ)"
                }
                staged[path] = target
            }

            // Reading the encrypted store happens last: a corrupt store must fail the export
            // before any archive exists, so a "successful" archive can never hide lost keys.
            val secrets = filteredSecrets(SecretStore.allSecrets(root))
            val secretsFile = File(stageDir, SECRETS_ENTRY)
            writeFully(secretsFile, secrets.toString(2).toByteArray(Charsets.UTF_8))
            total += secretsFile.length()
            require(total <= MAX_ARCHIVE_BYTES) {
                "Данные превышают предельный размер архива (512 МиБ)"
            }
            staged[SECRETS_ENTRY] = secretsFile

            val filesJson = JSONObject()
            for ((path, file) in staged.toSortedMap()) {
                filesJson.put(
                    path,
                    JSONObject().put("sha256", sha256Of(file)).put("size", file.length())
                )
            }
            val manifest = JSONObject()
                .put("schema_version", SCHEMA_VERSION)
                .put("kind", KIND)
                .put("created_at", now)
                .put("app_version_name", versionName)
                .put("app_version_code", versionCode)
                .put("file_count", staged.size)
                .put("total_bytes", total)
                .put("files", filesJson)
            val manifestFile = File(stageDir, MANIFEST)
            writeFully(manifestFile, manifest.toString(2).toByteArray(Charsets.UTF_8))

            out.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(temp)).use { zip ->
                for ((path, file) in staged.toSortedMap()) {
                    val entry = ZipEntry(path)
                    entry.time = now
                    zip.putNextEntry(entry)
                    FileInputStream(file).use { input -> copyInto(zip, input) }
                    zip.closeEntry()
                }
                val entry = ZipEntry(MANIFEST)
                entry.time = now
                zip.putNextEntry(entry)
                FileInputStream(manifestFile).use { input -> copyInto(zip, input) }
                zip.closeEntry()
            }
            fsync(temp)
            moveAtomic(temp, out)
            out.setLastModified(now)
            ExportResult(
                true,
                "Архив переноса создан: ${staged.size} файлов, $total байт",
                out,
                staged.size,
                total
            )
        } catch (e: Exception) {
            ExportResult(false, e.message ?: "Не удалось создать архив переноса")
        } finally {
            if (temp.exists()) temp.delete()
            staging?.let { deleteRecursively(it) }
        }
    }

    // ---------------------------------------------------------------- inspect

    fun inspect(archive: File): ArchiveInfo = synchronized(lock) {
        // inspect has no root argument: stage next to the archive and clean up immediately.
        val base = archive.absoluteFile.parentFile ?: File(".")
        val verified = verifyInto(base, archive, System.currentTimeMillis())
        try {
            ArchiveInfo(
                createdAt = verified.manifest.optLong("created_at", 0L),
                fileCount = verified.fileCount,
                totalBytes = verified.totalBytes,
                secretSlots = verified.secretSlots,
                versionName = verified.manifest.optString("app_version_name"),
                versionCode = verified.manifest.optInt("app_version_code", 0)
            )
        } finally {
            deleteRecursively(verified.staging)
        }
    }

    // ---------------------------------------------------------------- restore

    fun restoreFrom(root: File, archive: File): RestoreResult = synchronized(lock) {
        val now = System.currentTimeMillis()
        val verified = try {
            verifyInto(File(root, "backup"), archive, now)
        } catch (e: Exception) {
            return@synchronized RestoreResult(false, e.message ?: "Архив не прошёл проверку")
        }
        try {
            // Restore deletes live files absent from the archive, so an archive without the
            // journal would mean "delete the journal". Refuse it like the JSON import does.
            if (!verified.entries.containsKey(L0_PATH)) {
                return@synchronized RestoreResult(
                    false,
                    "В архиве нет журнала L0 — восстановление отменено"
                )
            }

            var preDirValue: File? = null
            var preFiles: Set<String> = emptySet()
            var preSecrets: File? = null
            try {
                val dir = uniqueDir(File(root, "backup"), "transfer_prerestore_", now)
                preDirValue = dir
                preFiles = copyLiveTree(root, dir)
                // The encrypted key packet is kept byte-for-byte beside the safety copy; it is
                // never staged as a data entry, only used to undo the secrets write on failure.
                val secretSource = File(root, SECRET_FILE)
                if (secretSource.isFile) {
                    val secretCopy = File(dir, SECRET_FILE)
                    secretCopy.parentFile?.mkdirs()
                    copyStream(secretSource, secretCopy)
                    preSecrets = secretCopy
                }
            } catch (e: Exception) {
                preDirValue?.let { deleteRecursively(it) }
                return@synchronized RestoreResult(
                    false,
                    "Не удалось создать копию перед восстановлением: ${e.message ?: "ошибка"}"
                )
            }
            val preDir = preDirValue
                ?: return@synchronized RestoreResult(
                    false,
                    "Не удалось создать копию перед восстановлением: каталог не создан"
                )

            var repairedIds = 0
            try {
                repairedIds = applyEntries(root, verified)
                deleteStaleFiles(root, verified.entries.keys)
                applySecrets(root, verified.secrets)
            } catch (e: Exception) {
                val rolledBack = rollback(root, preDir, preFiles, preSecrets)
                val suffix = if (rolledBack) {
                    "Состояние до восстановления возвращено."
                } else {
                    "Откат не удался; используйте копию ${preDir.name}."
                }
                return@synchronized RestoreResult(
                    false,
                    "Восстановление прервано: ${e.message ?: "ошибка"}. $suffix",
                    verified.entries.size,
                    preDir.name
                )
            }

            val message = if (repairedIds > 0) {
                "Восстановлено файлов: ${verified.entries.size}; исправлено дублирующихся id: $repairedIds"
            } else {
                "Восстановлено файлов: ${verified.entries.size}"
            }
            return@synchronized RestoreResult(
                true,
                message,
                verified.entries.size,
                preDir.name
            )
        } finally {
            deleteRecursively(verified.staging)
        }
    }

    // ---------------------------------------------------------------- verify

    private fun verifyInto(base: File, archive: File, now: Long): Verified {
        require(archive.isFile) { "Архив не найден: ${archive.name}" }
        val staging = try {
            uniqueDir(base, "transfer_verify_", now)
        } catch (e: Exception) {
            throw IllegalArgumentException("Не удалось создать каталог проверки архива", e)
        }
        try {
            extract(archive, staging)
            return validateStaging(staging)
        } catch (e: IllegalArgumentException) {
            deleteRecursively(staging)
            throw e
        } catch (e: Exception) {
            deleteRecursively(staging)
            throw IllegalArgumentException(
                "Не удалось прочитать архив: ${e.message ?: "ошибка"}",
                e
            )
        }
    }

    private fun extract(archive: File, staging: File) {
        val stagingCanonical = staging.canonicalFile
        val seen = HashSet<String>()
        var total = 0L
        ZipInputStream(FileInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                validateEntryName(name)
                require(seen.add(name)) { "Повторяющаяся запись в архиве: $name" }
                if (name == SECRET_FILE) {
                    throw IllegalArgumentException("Запрещённая запись в архиве: $name")
                }
                if (name != MANIFEST && name != SECRETS_ENTRY && ROOTS.none { name.startsWith(it) }) {
                    throw IllegalArgumentException("Запрещённый путь в архиве: $name")
                }
                val target = File(staging, name).canonicalFile
                require(target.path.startsWith(stagingCanonical.path + File.separator)) {
                    "Небезопасный путь в архиве: $name"
                }
                target.parentFile?.mkdirs()
                var entryBytes = 0L
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        entryBytes += count
                        total += count
                        require(entryBytes <= MAX_ARCHIVE_BYTES) {
                            "Запись архива слишком велика: $name"
                        }
                        require(total <= MAX_ARCHIVE_BYTES) {
                            "Архив превышает предельный размер (512 МиБ)"
                        }
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
                zip.closeEntry()
            }
        }
    }

    private fun validateEntryName(name: String) {
        require(name.isNotBlank()) { "Пустое имя записи в архиве" }
        require(!name.startsWith("/")) { "Абсолютный путь в архиве: $name" }
        require(!name.contains('\\')) { "Недопустимый путь в архиве: $name" }
        require(!name.endsWith("/")) { "Каталоги в архиве не допускаются: $name" }
        val segments = name.split('/')
        require(segments.none { it.isEmpty() }) { "Пустой сегмент пути в архиве: $name" }
        require(segments.none { it == "." || it == ".." }) { "Небезопасный путь в архиве: $name" }
    }

    private fun validateStaging(staging: File): Verified {
        val manifestFile = File(staging, MANIFEST)
        require(manifestFile.isFile) { "В архиве нет manifest.json" }
        val manifestText = try {
            manifestFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalArgumentException("Не удалось прочитать manifest.json", e)
        }
        val manifest = try {
            JSONObject(manifestText)
        } catch (e: Exception) {
            throw IllegalArgumentException("manifest.json повреждён", e)
        }
        val version = manifest.optInt("schema_version", -1)
        require(version == SCHEMA_VERSION) {
            "Неподдерживаемая версия архива переноса: $version"
        }
        require(manifest.optString("kind") == KIND) {
            "Файл не является архивом переноса Рури"
        }
        val filesJson = manifest.optJSONObject("files")
            ?: throw IllegalArgumentException("В manifest.json отсутствует список файлов")

        val stagingCanonical = staging.canonicalFile
        val stagedFiles = linkedMapOf<String, File>()
        walkAll(staging) { file ->
            val relative = stagingCanonical.toPath()
                .relativize(file.canonicalFile.toPath()).toString()
                .replace(File.separatorChar, '/')
            if (relative != MANIFEST) stagedFiles[relative] = file
        }

        require(filesJson.length() == stagedFiles.size) {
            "Состав файлов архива не совпадает с manifest.json"
        }
        var actualTotal = 0L
        for ((path, file) in stagedFiles) {
            val record = filesJson.optJSONObject(path)
                ?: throw IllegalArgumentException("Лишний файл в архиве: $path")
            val size = file.length()
            require(record.optLong("size", -1L) == size) { "Размер файла не совпадает: $path" }
            require(record.optString("sha256") == sha256Of(file)) {
                "Контрольная сумма файла не совпадает: $path"
            }
            actualTotal += size
        }
        require(manifest.optInt("file_count", -1) == stagedFiles.size) {
            "Число файлов в manifest.json неверно"
        }
        require(manifest.optLong("total_bytes", -1L) == actualTotal) {
            "Итоговый размер в manifest.json неверен"
        }

        val secrets = JSONObject()
        val secretsFile = stagedFiles[SECRETS_ENTRY]
        if (secretsFile != null) {
            val parsed = try {
                JSONObject(secretsFile.readText(Charsets.UTF_8))
            } catch (e: Exception) {
                throw IllegalArgumentException("secrets.json повреждён", e)
            }
            val keys = parsed.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = parsed.opt(key)
                require(value is String) {
                    "secrets.json должен содержать только строковые значения"
                }
                secrets.put(key, value)
            }
        }

        val dataEntries = linkedMapOf<String, File>()
        for ((path, file) in stagedFiles) {
            if (path == SECRETS_ENTRY) continue
            require(ROOTS.any { path.startsWith(it) }) { "Недопустимый путь в архиве: $path" }
            require(path != SECRET_FILE) { "Запрещённая запись в архиве: $path" }
            dataEntries[path] = file
        }

        val slots = ArrayList<String>()
        val secretKeys = secrets.keys()
        while (secretKeys.hasNext()) slots.add(secretKeys.next())
        slots.sort()

        return Verified(
            staging = staging,
            manifest = manifest,
            secrets = secrets,
            entries = dataEntries,
            secretSlots = slots,
            fileCount = stagedFiles.size,
            totalBytes = actualTotal
        )
    }

    // ---------------------------------------------------------------- apply

    /** Returns the number of duplicate L0 ids repaired while installing the archived journal. */
    private fun applyEntries(root: File, verified: Verified): Int {
        // Streamed file-to-file: the journal can be tens of megabytes, so it is never read whole.
        val repaired = verified.entries[L0_PATH]?.let {
            FileManager.replaceL0FromArchive(root, it)
        } ?: 0
        for ((path, staged) in verified.entries.toSortedMap()) {
            when (path) {
                L0_PATH -> Unit
                CONFIG_PATH -> FileManager.write(root, CONFIG_PATH, staged.readText(Charsets.UTF_8))
                else -> copyAtomic(root, path, staged)
            }
        }
        return repaired
    }

    private fun applySecrets(root: File, secrets: JSONObject) {
        if (secrets.length() == 0) {
            // Nothing to install and nothing to erase; skip a needless keystore write.
            val store = File(root, SECRET_FILE)
            if (!store.exists() || store.length() == 0L) return
        }
        SecretStore.replaceSecrets(root, secrets)
    }

    private fun deleteStaleFiles(root: File, keep: Set<String>) {
        for ((path, live) in collectLiveFiles(root)) {
            if (path == SECRET_FILE) continue
            if (path in keep) continue
            if (live.name.endsWith(".tmp")) continue
            require(live.delete()) { "Не удалось удалить файл, отсутствующий в архиве: $path" }
        }
        pruneEmptyDirs(root)
    }

    // ---------------------------------------------------------------- rollback

    private fun rollback(
        root: File,
        preDir: File,
        preFiles: Set<String>,
        preSecrets: File?
    ): Boolean = try {
        val preL0 = File(preDir, L0_PATH)
        if (preL0.isFile) {
            // Streamed from the pre-restore copy for the same reason as applyEntries.
            FileManager.replaceL0FromArchive(root, preL0)
        } else {
            File(root, L0_PATH).delete()
        }
        for (path in preFiles.sorted()) {
            if (path == L0_PATH || path == SECRET_FILE) continue
            copyAtomic(root, path, File(preDir, path))
        }
        for ((path, live) in collectLiveFiles(root)) {
            if (path == SECRET_FILE) continue
            if (path in preFiles) continue
            if (live.name.endsWith(".tmp")) continue
            live.delete()
        }
        pruneEmptyDirs(root)
        val secretFile = File(root, SECRET_FILE)
        if (preSecrets != null && preSecrets.isFile) {
            // The pre-restore packet is rewritten through FileManager so the canonical-path
            // guard sees the exact "core/secrets.enc.json" path (no special rule blocks it).
            FileManager.write(root, SECRET_FILE, preSecrets.readText(Charsets.UTF_8))
        } else if (secretFile.exists()) {
            secretFile.delete()
        }
        true
    } catch (e: Exception) {
        false
    }

    // ---------------------------------------------------------------- file helpers

    private fun collectLiveFiles(root: File): List<Pair<String, File>> {
        val rootCanonical = root.canonicalFile
        val output = ArrayList<Pair<String, File>>()
        for (prefix in ROOTS) {
            val base = File(rootCanonical, prefix.removeSuffix("/"))
            if (!base.isDirectory) continue
            walkLive(rootCanonical, base, output)
        }
        output.sortBy { it.first }
        return output
    }

    private fun walkLive(
        rootCanonical: File,
        directory: File,
        output: MutableList<Pair<String, File>>
    ) {
        val children = directory.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            if (child.isDirectory) {
                walkLive(rootCanonical, child, output)
                continue
            }
            if (!child.isFile) continue
            if (child.name.endsWith(".tmp")) continue
            val canonical = child.canonicalFile
            if (!canonical.path.startsWith(rootCanonical.path + File.separator)) continue
            val relative = rootCanonical.toPath().relativize(canonical.toPath()).toString()
                .replace(File.separatorChar, '/')
            if (relative == SECRET_FILE) continue
            if (ROOTS.none { relative.startsWith(it) }) continue
            output.add(relative to canonical)
        }
    }

    private fun copyLiveTree(root: File, preDir: File): Set<String> {
        val copied = HashSet<String>()
        for ((path, source) in collectLiveFiles(root)) {
            if (path == SECRET_FILE) continue
            val target = File(preDir, path)
            target.parentFile?.mkdirs()
            copyStream(source, target)
            copied.add(path)
        }
        return copied
    }

    private fun copyAtomic(root: File, path: String, source: File) {
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, path).canonicalFile
        require(target.path.startsWith(rootCanonical.path + File.separator)) {
            "Недопустимый путь восстановления: $path"
        }
        val parent = target.parentFile
            ?: throw IllegalStateException("У файла нет родительского каталога: $path")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Не удалось создать каталог: ${parent.name}")
        }
        val temp = File(parent, "." + target.name + ".transfer-" + UUID.randomUUID() + ".tmp")
        try {
            copyStream(source, temp)
            moveAtomic(temp, target)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun pruneEmptyDirs(root: File) {
        for (prefix in ROOTS) {
            val base = File(root, prefix.removeSuffix("/"))
            if (base.isDirectory) pruneEmpty(base, true)
        }
    }

    private fun pruneEmpty(directory: File, keepRoot: Boolean) {
        val children = directory.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory && child.name != "backup") pruneEmpty(child, false)
        }
        if (!keepRoot && directory.name != "backup" && directory.listFiles()?.isEmpty() == true) {
            directory.delete()
        }
    }

    private fun walkAll(directory: File, action: (File) -> Unit) {
        val children = directory.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) walkAll(child, action) else if (child.isFile) action(child)
        }
    }

    private fun filteredSecrets(source: JSONObject): JSONObject {
        val filtered = JSONObject()
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = source.opt(key)
            if (value is String && value.isNotBlank()) filtered.put(key, value)
        }
        return filtered
    }

    private fun uniqueDir(parent: File, prefix: String, now: Long): File {
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Не удалось создать каталог: ${parent.name}")
        }
        var candidate = File(parent, prefix + now)
        var counter = 2
        while (candidate.exists()) {
            candidate = File(parent, prefix + now + "_" + counter)
            counter++
        }
        if (!candidate.mkdirs()) {
            throw IllegalStateException("Не удалось создать каталог: ${candidate.name}")
        }
        return candidate
    }

    private fun copyStream(source: File, target: File): Long {
        var total = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    output.write(buffer, 0, count)
                }
                output.flush()
                output.fd.sync()
            }
        }
        return total
    }

    private fun copyInto(output: java.io.OutputStream, input: FileInputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
    }

    private fun writeFully(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
    }

    private fun fsync(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    private fun moveAtomic(source: File, target: File) {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) file.listFiles()?.forEach { deleteRecursively(it) }
        file.delete()
    }
}
