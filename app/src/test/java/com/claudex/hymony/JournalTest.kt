package com.claudex.hymony

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException

class JournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun exportExcludesLegacyLogsAndExceptionDetails() {
        val legacy = listOf("transfers.log", "transfers.old.log").map {
            folder.newFile(it).apply { writeText("private-frame") }
        }
        folder.newFile("diagnostics.old.log").writeText("earlier event\n")
        Journal.open(folder.root)
        Journal.w("receive failed", IOException("private-file.jpg"))
        val output = ByteArrayOutputStream().also(Journal::export).toString("UTF-8")
        assertTrue(output.startsWith("earlier event\n"))
        assertTrue(output.contains("receive failed IOException"))
        assertFalse(output.contains("private"))
        assertTrue(legacy.all { it.readText() == "private-frame" })
    }
}
