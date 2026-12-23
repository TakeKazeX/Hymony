package com.claudex.hymony.ble

import com.claudex.hymony.DeviceType
import com.claudex.hymony.protocol.*
import java.util.HexFormat

internal data class Beacon(val id: String, val name: String?, val type: DeviceType?)

internal object Radio {
    private fun text(data: ByteArray) = data.decodeToString().substringBefore('\u0000')
        .substringBefore('\ufffd').trim().takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }

    private fun blocks(data: ByteArray, offset: Int) = buildMap {
        var index = offset
        while (index < data.size) {
            val header = data[index++].toInt() and 255
            val end = index + (header and 31)
            if (end > data.size) break
            put(header ushr 5, data.copyOfRange(index, end))
            index = end
        }
    }

    /** Start of the frame a device sends while its share panel looks for receivers, and the bits that matter in it. */
    val search = bytes(14, 0, 0, 1, 0, 1)
    val searchMask = bytes(255, 0, 0, 1, 0, 1)

    /** The id of the device looking for receivers, written as in the handshake. */
    fun seeker(primary: ByteArray): String? {
        if (primary.size < 9 || search.indices.any { primary[it].toInt() and searchMask[it].toInt() != search[it].toInt() }) return null
        return blocks(primary, 9)[0]?.takeIf { it.size == 6 }?.let(HexFormat.of().withUpperCase()::formatHex)
    }

    fun parse(primary: ByteArray, response: ByteArray?): Beacon? {
        if (primary.size < 9 || primary[0].toInt() != 14) return null
        if (primary[6].toInt() and 1 == 0 || primary[8].toInt() and 1 == 0) return null
        val values = blocks(primary, 9) + if (response?.firstOrNull()?.toInt() == 15) blocks(response, 1) else emptyMap()
        val id = values[0]?.takeIf { it.size == 6 } ?: return null
        val kind = DeviceType.entries.find { it.code == primary[1].toInt() and 15 }
        return Beacon(HexFormat.of().formatHex(id), values[2]?.let(::text) ?: values[3]?.let(::text), kind)
    }

    fun compact(data: ByteArray): Beacon? {
        val offset = when {
            data.size >= 16 && data[0].toInt() == 4 -> 8
            data.size >= 20 && data[0].toInt() == 6 && data[3] == 0xa1.toByte() &&
                data[4] == 0xce.toByte() && data[11].toInt() in listOf(14, 15, 30, 31, 47) -> 12
            else -> return null
        }
        val id = data.copyOfRange(offset, offset + 8)
        if (id.all { it == id.first() }) return null
        val name = if (offset == 8 && data.size > 19) text(data.copyOfRange(19, data.size)) else null
        return Beacon(HexFormat.of().formatHex(id), name, null)
    }

    /**
     * Hymony on iOS, where apps can only advertise 16-bit service ids and a name. Three of the [services] hold the first
     * six bytes of its id, low byte first.
     */
    fun apple(services: List<Int>, name: String?): Beacon? {
        if (services.size != 6 || services[0] != 0xfe35 || services[1] != 0x903e || services[5] != 0x0300) return null
        val id = services.subList(2, 5).flatMap { listOf(it.toByte(), (it shr 8).toByte()) }.toByteArray()
        return Beacon(HexFormat.of().formatHex(id), name?.trim()?.takeIf(String::isNotEmpty), DeviceType.APPLE)
    }

    fun announce(identity: Identity, type: DeviceType, search: Boolean, receive: Boolean): ByteArray {
        val data = bytes(1, 0, 1)
        val idle = ByteArray(3)
        return bytes(14, 0x90 or type.code, 0x82) + (if (search) data else idle) +
            (if (receive) data else idle) + bytes(6) + identity.id + bytes(39) + identity.contact
    }

    /** The scan response leaves 23 bytes for the name. */
    fun label(name: String): String {
        var end = name.length
        while (name.substring(0, end).toByteArray().size > 23) end = name.offsetByCodePoints(end, -1)
        return name.substring(0, end).trim()
    }

    /** Huawei Share only keeps the picture of a device that gives its name as a [nickname] instead of a Bluetooth name. */
    fun response(name: String, nickname: Boolean): ByteArray {
        val label = name.toByteArray()
        return bytes(15, 0x81, 15, (if (nickname) 0x40 else 0x60) + label.size) + label
    }

    fun security(identity: Identity): ByteArray = bytes(0x1e, 0xf4) + identity.fingerprint

    fun special(identity: Identity): ByteArray = bytes(0x2f, 0, 0, 1) + identity.hash8
}
