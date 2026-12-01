package com.ruri

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptsBatchTest {
    @Test fun batchReadMarksArePersistedTogetherAndAreIdempotent() {
        val root = Files.createTempDirectory("ruri-receipts-batch").toFile()
        try {
            Receipts.delivered(root, "r1")
            Receipts.delivered(root, "r2")

            Receipts.readByCommanderMany(root, listOf("r1", "r2", "r1", ""))

            val saved = JSONObject(FileManager.read(root, "memory/receipts.json"))
            assertTrue(saved.getJSONObject("r1").getBoolean("read_by_commander"))
            assertTrue(saved.getJSONObject("r2").getBoolean("read_by_commander"))
            val before = FileManager.read(root, "memory/receipts.json")

            Receipts.readByCommanderMany(root, listOf("r1", "r2"))
            assertEquals(before, FileManager.read(root, "memory/receipts.json"))
        } finally {
            root.deleteRecursively()
        }
    }
}
