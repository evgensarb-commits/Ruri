package com.ruri

import android.content.Context
import java.io.File

/**
 * Her own source code, shipped inside the APK.
 *
 * The snapshot under `assets/own_code` is a byte-for-byte copy of the build's own sources plus
 * the interface, the manifest and the XML rules. At startup it is copied into private storage, so
 * she can read the code she actually runs instead of guessing how she is built. Paging mirrors
 * [DocReader]: one window of [PAGE_CHARS] characters, a header, and a marker that says whether the
 * file continues.
 *
 * A snapshot is not memory: it is replaced wholesale on every app start, so an update can never
 * leave her reading yesterday's code.
 */
object OwnCode {
    const val DIR = "own_code"
    const val ASSET_DIR = "own_code"
    const val PAGE_CHARS = 6000

    /**
     * Copies the shipped snapshot over the stored one.
     *
     * Everything is first staged into `own_code_stage_<ts>` under filesDir and only then swapped
     * in, after which any live file the APK no longer ships is deleted. Overwriting in place used
     * to leave removed source files readable forever, so she could read code that is no longer
     * running. A failed copy is not fatal: she simply keeps reading the previous complete
     * snapshot, and the tool says so honestly instead of crashing the app.
     */
    fun sync(ctx: Context) {
        runCatching {
            val names = (ctx.assets.list(ASSET_DIR) ?: emptyArray())
                .filter { it.isNotBlank() && !it.contains('/') && !it.contains('\\') }
                .distinct()
            if (names.isEmpty()) return@runCatching
            val staging = File(ctx.filesDir, "own_code_stage_" + System.currentTimeMillis())
            if (!staging.mkdirs()) return@runCatching
            try {
                for (name in names) {
                    ctx.assets.open("$ASSET_DIR/$name").use { input ->
                        File(staging, name).outputStream().use { output -> input.copyTo(output) }
                    }
                }
                replaceWithStaging(staging, File(ctx.filesDir, DIR), names)
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    /**
     * Replaces the live snapshot with a complete staged one.
     *
     * Fresh files are copied first, then every live file that is not part of the shipped set is
     * deleted; nothing stale survives. Returns false when the target cannot be prepared, leaving
     * whatever is live untouched.
     */
    internal fun replaceWithStaging(staging: File, target: File, names: List<String>): Boolean {
        if (!target.isDirectory && !target.mkdirs()) return false
        if (names.any { !File(staging, it).isFile }) return false
        for (name in names) {
            File(staging, name).inputStream().use { input ->
                File(target, name).outputStream().use { output -> input.copyTo(output) }
            }
        }
        target.listFiles()?.forEach { live ->
            if (live.isFile && live.name !in names) live.delete()
        }
        return true
    }

    /** Sorted file names of the stored snapshot; empty before the first sync. */
    fun list(root: File): List<String> =
        File(root, DIR).listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

    /**
     * Line count per listed file.
     *
     * A trailing newline is not an extra line: the source files in the repository end with one,
     * and counting it made every file one line longer than the editor shows.
     */
    fun lineCounts(root: File): List<Pair<String, Int>> = list(root).map { name ->
        val lines = runCatching {
            val text = File(File(root, DIR), name).readText(Charsets.UTF_8)
            text.trimEnd('\r', '\n').count { it == '\n' } + 1
        }.getOrDefault(0)
        name to lines
    }

    /** One page of one file. The name is validated against [list], never joined into a path. */
    fun read(root: File, file: String, page: Int): Pair<Boolean, String> {
        val names = list(root)
        if (file.contains('/') || file.contains('\\') || file.contains("..") || file !in names) {
            return false to "Файл «$file» в моём коде не найден."
        }
        if (page < 0) return false to "Номер страницы не может быть отрицательным."
        val text = runCatching { File(File(root, DIR), file).readText(Charsets.UTF_8) }
            .getOrElse { return false to "Файл «$file» в моём коде не найден." }
        val total = maxOf(1, (text.length + PAGE_CHARS - 1) / PAGE_CHARS)
        // Page p starts at p * PAGE_CHARS; a page at or past the end is refused, not clamped.
        if (page >= total) {
            return false to "В файле «$file» только $total страниц(ы)."
        }
        val start = page * PAGE_CHARS
        val end = minOf(start + PAGE_CHARS, text.length)
        val body = SecretRedactor.redactText(text.substring(start, end))
        val header = "МОЙ КОД, файл «$file», страница ${page + 1} из $total."
        val marker = if (end < text.length) {
            "[ПРОДОЛЖЕНИЕ: вызови read_own_code с file=\"$file\" и page=${page + 1}]"
        } else {
            "[КОНЕЦ ФАЙЛА]"
        }
        return true to (header + "\n\n" + body + "\n" + marker)
    }
}
