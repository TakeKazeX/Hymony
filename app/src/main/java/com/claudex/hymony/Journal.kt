package com.claudex.hymony

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/** Keeps transfer diagnostics in app-private storage. */
internal object Journal {
    private const val LIMIT = 2_000_000L
    private val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val writer = Executors.newSingleThreadExecutor()
    private lateinit var current: File
    private lateinit var previous: File

    fun open(dir: File) {
        // Legacy transfers*.log files contain raw frames and must never be exported.
        current = File(dir, "diagnostics.log")
        previous = File(dir, "diagnostics.old.log")
    }

    fun i(text: String) {
        append('I', text)
    }

    fun w(text: String, e: Throwable? = null) {
        append('W', if (e == null) text else "$text ${e.javaClass.simpleName}")
    }

    private fun append(level: Char, text: String) {
        val line = "${LocalDateTime.now().format(time)} $level $text\n"
        writer.execute {
            if (current.length() > LIMIT) current.renameTo(previous)
            FileOutputStream(current, true).use { it.write(line.toByteArray()) }
        }
    }

    /** Writes everything that is kept, oldest first. Blocks. */
    fun export(out: OutputStream) {
        writer.submit {
            for (file in listOf(previous, current)) if (file.exists()) file.inputStream().use { it.copyTo(out) }
        }.get()
    }
}
