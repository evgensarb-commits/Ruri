package com.ruri

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Anti-drift guard for the source snapshot shipped in the APK.
 *
 * `assets/own_code/` must be a byte-for-byte copy of the files she is described by. A file that
 * is edited in the repository without re-copying the snapshot would make her read yesterday's
 * code, so this test compares every source with its snapshot entry, and refuses stale leftovers.
 */
class OwnCodeAssetsTest {
    // The same four roots RepoSources uses: CI runs Gradle from the module directory, where the
    // repository root is one level up.
    private val roots = listOf("", "app/", "../", "../app/")

    private fun resolve(relative: String): File? {
        for (root in roots) {
            val file = File(root + relative)
            if (file.exists()) return file
        }
        return null
    }

    private fun requirePath(relative: String, what: String): File {
        val file = resolve(relative)
        assertTrue("$what not found at $relative", file != null)
        return file!!
    }

    private fun requireRegularFile(relative: String, what: String): File {
        val file = requirePath(relative, what)
        assertTrue("$what is not a file: $relative", file.isFile)
        return file
    }

    /** Snapshot entries that are copies of existing files, by basename. */
    private fun snapshotFiles(): Map<String, File> {
        val dir = requirePath("app/src/main/assets/own_code", "own_code snapshot directory")
        assertTrue("own_code must be a directory", dir.isDirectory)
        return dir.listFiles().orEmpty()
            .filter { it.isFile }
            .associateBy { it.name }
    }

    private fun assertSameBytes(source: File, target: File) {
        assertArrayEquals(
            "snapshot is out of date: ${target.name} differs from ${source.path} " +
                "(re-copy it into app/src/main/assets/own_code/)",
            source.readBytes(),
            target.readBytes()
        )
    }

    @Test
    fun everyKotlinSourceIsSnapshotByteForByte() {
        val sourceDir = requirePath("app/src/main/java/com/ruri", "source directory")
        assertTrue("source directory must exist", sourceDir.isDirectory)
        val snapshot = snapshotFiles()
        val sources = sourceDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .sortedBy { it.name }
        assertTrue("there must be Kotlin sources to compare", sources.isNotEmpty())

        for (source in sources) {
            val copy = snapshot[source.name]
            assertTrue(
                "missing from assets/own_code in the APK: ${source.name}",
                copy != null
            )
            assertSameBytes(source, copy!!)
        }
    }

    @Test
    fun interfaceManifestAndXmlRulesAreSnapshotByteForByte() {
        val snapshot = snapshotFiles()
        val copies = listOf(
            "app/src/main/assets/index.html" to "index.html",
            "app/src/main/AndroidManifest.xml" to "AndroidManifest.xml",
            "app/src/main/res/xml/backup_rules.xml" to "backup_rules.xml",
            "app/src/main/res/xml/data_extraction_rules.xml" to "data_extraction_rules.xml",
            "app/src/main/res/xml/filepaths.xml" to "filepaths.xml"
        )
        for ((path, name) in copies) {
            val source = requireRegularFile(path, "source file")
            val copy = snapshot[name]
            assertTrue("missing from assets/own_code in the APK: $name", copy != null)
            assertSameBytes(source, copy!!)
        }
    }

    @Test
    fun snapshotHasNoStaleLeftovers() {
        val sourceDir = requirePath("app/src/main/java/com/ruri", "source directory")
        val expected = HashSet<String>()
        for (source in sourceDir.listFiles().orEmpty()) {
            if (source.isFile && source.name.endsWith(".kt")) expected.add(source.name)
        }
        expected.addAll(listOf(
            "index.html", "AndroidManifest.xml",
            "backup_rules.xml", "data_extraction_rules.xml", "filepaths.xml"
        ))

        val dir = requirePath("app/src/main/assets/own_code", "own_code snapshot directory")
        assertTrue("own_code must be a directory", dir.isDirectory)
        val actual = dir.listFiles().orEmpty().map { it.name }
        for (name in actual) {
            assertTrue("stale or unexpected file in assets/own_code: $name", name in expected)
        }
        for (name in expected) {
            assertTrue("expected snapshot file is missing: $name", name in actual)
        }
    }
}
