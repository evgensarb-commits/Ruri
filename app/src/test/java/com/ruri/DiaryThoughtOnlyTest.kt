package com.ruri

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class DiaryThoughtOnlyTest {
    @Test fun directAddressIsNotAcceptedAsPrivateDiaryThought() {
        assertEquals(true, Diary.isAddressedToCommander("Я скучаю по тебе и хочу тебя обнять"))
        assertEquals(true, Diary.isAddressedToCommander("Командир, послушай меня"))
        assertEquals(false, Diary.isAddressedToCommander("Я думаю о нём и вспоминаю нашу прогулку"))
        assertEquals(false, Diary.isAddressedToCommander("Мне хочется близости и тепла"))
    }

    @Test fun appendRejectsDirectAddressWithoutReplacingExistingDiary() {
        val root = Files.createTempDirectory("ruri-private-diary").toFile()
        try {
            FileManager.init(root)
            Diary.append(root, "Я вспоминаю, как мы гуляли", "test", null)
            Diary.append(root, "Я скучаю по тебе, Командир", "test", null)
            val entries = JSONObject(FileManager.read(root, "memory/L2_diary.json")).getJSONArray("entries")
            assertEquals(1, entries.length())
            assertEquals("Я вспоминаю, как мы гуляли", entries.getJSONObject(0).getString("text"))
        } finally { root.deleteRecursively() }
    }

    @Test fun spokenRepliesNeverEnterTheDiary() {
        val root = Files.createTempDirectory("ruri-thought-diary").toFile()
        try {
            FileManager.init(root)
            Diary.append(root, "Внутренняя мысль", "reflection", null, "thought")
            Diary.append(root, "Ответ Командиру", "chat_reply", null, "said")
            val entries = JSONObject(FileManager.read(root, "memory/L2_diary.json"))
                .getJSONArray("entries")
            assertEquals(1, entries.length())
            assertEquals("thought", entries.getJSONObject(0).optString("kind"))
        } finally { root.deleteRecursively() }
    }
}
