package com.claudex.hymony.ecology

import java.util.concurrent.ConcurrentHashMap

/** How long Bluetooth has to hear a device whose search came over the network. */
private const val PATIENCE = 4000L
/** A search that comes after a longer silence is a new one. */
private const val SILENCE = 5000L
private const val MEMORY = 60_000L

/**
 * Tells which HarmonyOS devices to answer in the network. They list a device that they find there apart from the same one in
 * Huawei Share, without its picture. So only those get an answer that Bluetooth does not hear, as they cannot find this one there.
 */
internal class Seekers(private val clock: () -> Long) {
    private class Search(val began: Long, val last: Long)
    private val heard = ConcurrentHashMap<String, Long>()
    private val searches = HashMap<String, Search>()

    /** Bluetooth heard the device [id] look for receivers. */
    fun heard(id: String) { heard[id] = clock() }

    /** Whether to answer the search of [id]. Always called from the same thread. */
    fun answers(id: String): Boolean {
        val now = clock()
        val search = searches[id]?.takeIf { now - it.last < SILENCE }
        searches[id] = Search(search?.began ?: now, now)
        if (heard[id]?.let { now - it < MEMORY } == true) return false
        return search != null && now - search.began >= PATIENCE
    }
}
