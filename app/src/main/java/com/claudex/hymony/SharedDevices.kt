package com.claudex.hymony

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** How long files of a device are accepted without asking, counted from when it is chosen. */
enum class Trust(val label: String, private val end: (ZonedDateTime) -> ZonedDateTime?) {
    ASK("每次询问", { null }),
    WEEK("一周", { it.plusWeeks(1) }),
    MONTH("一个月", { it.plusMonths(1) }),
    HALF("半年", { it.plusMonths(6) }),
    FOREVER("永久", { null });

    fun until(now: Long): Long = when (this) {
        ASK -> 0
        FOREVER -> Long.MAX_VALUE
        else -> end(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()))!!.toInstant().toEpochMilli()
    }
}

/**
 * A device files were exchanged with. Its search beacon and its handshake may each use another one of its [ids],
 * which anyone can copy. Only the device itself can use the public key with the hash [key].
 */
data class SharedDevice(val ids: Set<String>, val name: String, val type: DeviceType?, val time: Long, val key: String,
                        val trust: Trust = Trust.ASK, val until: Long = 0) {
    /** What applies at [now], as trust runs out. */
    fun trust(now: Long) = if (until > now) trust else Trust.ASK

    fun accepts(ids: Set<String>, key: String, now: Long) =
        this.key.isNotEmpty() && this.key == key && this.ids.any(ids::contains) && trust(now) != Trust.ASK

    /** Whether someone else seems to use the ids of this device, or it was reset. */
    fun differs(ids: Set<String>, key: String) = this.key.isNotEmpty() && this.key != key && this.ids.any(ids::contains)

    /** The record after another transfer. A new key only replaces the known one once the user has [confirmed] it, and starts without trust. */
    fun update(next: SharedDevice, confirmed: Boolean): SharedDevice {
        val merged = copy(ids = ids + next.ids, name = next.name, type = next.type ?: type, time = next.time)
        return when {
            key == next.key || key.isNotEmpty() && !confirmed -> merged
            else -> merged.copy(key = next.key, trust = Trust.ASK, until = 0)
        }
    }
}

internal class SharedDevices(context: Context) {
    private val prefs = context.getSharedPreferences("shared", Context.MODE_PRIVATE)

    /** Each record is stored under its first id, which stays the same. */
    fun all(): List<SharedDevice> = prefs.all.map { (id, value) ->
        val entry = JSONObject(value as String)
        val ids = entry.optJSONArray("ids")?.let { list -> List(list.length(), list::getString) }.orEmpty()
        SharedDevice(setOf(id) + ids, entry.getString("name"), entry.optString("type").ifEmpty { null }?.let(DeviceType::valueOf),
            entry.getLong("time"), entry.optString("key"),
            entry.optString("trust").ifEmpty { null }?.let(Trust::valueOf) ?: Trust.ASK, entry.optLong("until"))
    }.sortedByDescending(SharedDevice::time)

    fun add(device: SharedDevice, confirmed: Boolean): SharedDevice =
        (all().find { known -> known.ids.any(device.ids::contains) }?.update(device, confirmed) ?: device).also(::save)

    fun save(device: SharedDevice) {
        val entry = JSONObject().put("ids", JSONArray(device.ids)).put("name", device.name).put("type", device.type?.name)
            .put("time", device.time).put("key", device.key).put("trust", device.trust.name).put("until", device.until)
        prefs.edit { putString(device.ids.first(), entry.toString()) }
    }

    fun remove(device: SharedDevice) = prefs.edit { remove(device.ids.first()) }
}
