package com.claudex.hymony

import com.claudex.hymony.addons.HistoryEvent
import com.claudex.hymony.addons.HistoryKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun persistsAndOrdersNewestFirst() {
        val file = temp.newFile("history.json")
        file.delete()
        val store = HistoryStore(file)
        store.append(HistoryEvent("1", HistoryKind.FILE, true, "Mate 70", "照片", timestampMs = 100L, bytes = 2048L))
        store.append(HistoryEvent("2", HistoryKind.LINK, false, "iPhone", "https://example.com", timestampMs = 200L, link = "https://example.com"))
        store.flush()

        val reloaded = HistoryStore(file).load()
        assertEquals(listOf("2", "1"), reloaded.map { it.id })
        assertEquals(HistoryKind.LINK, reloaded.first().kind)
    }

    @Test
    fun deduplicatesByIdAndCapsSize() {
        val file = temp.newFile("history.json")
        file.delete()
        val store = HistoryStore(file)
        repeat(320) { i ->
            store.append(HistoryEvent("e$i", HistoryKind.CLIPBOARD, true, "Mac", "item $i", timestampMs = i.toLong()))
        }
        store.append(HistoryEvent("e319", HistoryKind.CLIPBOARD, true, "Mac", "updated", timestampMs = 999L))
        store.flush()

        val reloaded = HistoryStore(file).load()
        assertEquals(300, reloaded.size)
        assertEquals("updated", reloaded.first().title)
        assertEquals(1, reloaded.count { it.id == "e319" })
    }

    @Test
    fun clearRemovesStoredRecords() {
        val file = temp.newFile("history.json")
        val store = HistoryStore(file)
        store.append(HistoryEvent("1", HistoryKind.DEVICE, false, "Mate 70", "响铃查找"))
        store.flush()
        assertTrue(store.clear().isEmpty())
        store.flush()
        assertTrue(HistoryStore(file).load().isEmpty())
    }
}
