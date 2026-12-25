package com.claudex.hymony

import com.claudex.hymony.addons.HistoryEvent
import com.claudex.hymony.addons.HistoryKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors

@Serializable
private data class StoredHistoryEvent(
    val id: String,
    val kind: String,
    val outgoing: Boolean,
    val peer: String,
    val title: String,
    val detail: String = "",
    val timestampMs: Long,
    val bytes: Long = 0L,
    val failed: Boolean = false,
    val uri: String? = null,
    val text: String? = null,
    val link: String? = null,
    val targetId: String? = null,
)

private fun HistoryEvent.toStored() = StoredHistoryEvent(
    id = id,
    kind = kind.name,
    outgoing = outgoing,
    peer = peer,
    title = title,
    detail = detail,
    timestampMs = timestampMs,
    bytes = bytes,
    failed = failed,
    uri = uri,
    text = text?.take(TEXT_PREVIEW_LIMIT),
    link = link,
    targetId = targetId,
)

private fun StoredHistoryEvent.toEvent() = HistoryEvent(
    id = id,
    kind = HistoryKind.entries.firstOrNull { it.name == kind } ?: HistoryKind.FILE,
    outgoing = outgoing,
    peer = peer,
    title = title,
    detail = detail,
    timestampMs = timestampMs,
    bytes = bytes,
    failed = failed,
    uri = uri,
    text = text,
    link = link,
    targetId = targetId,
)

private const val MAX_HISTORY_ENTRIES = 300
private const val TEXT_PREVIEW_LIMIT = 4000

/** Keeps structured, user-facing transfer and interconnection records separate from diagnostics.log. */
internal class HistoryStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val writer = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private var cache: MutableList<HistoryEvent>? = null

    fun load(): List<HistoryEvent> = synchronized(lock) {
        ensureLoaded().toList()
    }

    fun append(event: HistoryEvent): List<HistoryEvent> = synchronized(lock) {
        val list = ensureLoaded()
        list.removeAll { it.id == event.id }
        list.add(0, event)
        if (list.size > MAX_HISTORY_ENTRIES) {
            list.subList(MAX_HISTORY_ENTRIES, list.size).clear()
        }
        val snapshot = list.toList()
        persistAsync(snapshot)
        snapshot
    }

    fun clear(): List<HistoryEvent> = synchronized(lock) {
        cache = mutableListOf()
        writer.execute {
            runCatching { if (file.exists()) file.delete() }
        }
        emptyList()
    }

    private fun ensureLoaded(): MutableList<HistoryEvent> {
        cache?.let { return it }
        val loaded = if (file.exists()) {
            runCatching {
                json.decodeFromString<List<StoredHistoryEvent>>(file.readText())
                    .map { it.toEvent() }
                    .sortedByDescending { it.timestampMs }
                    .take(MAX_HISTORY_ENTRIES)
                    .toMutableList()
            }.getOrElse { mutableListOf() }
        } else mutableListOf()
        cache = loaded
        return loaded
    }

    private fun persistAsync(snapshot: List<HistoryEvent>) {
        val encoded = json.encodeToString(snapshot.map { it.toStored() })
        writer.execute {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded)
                    tmp.delete()
                }
            }
        }
    }

    internal fun flush() {
        writer.submit {}.get()
    }
}
