package com.claudex.hymony.ble

import com.claudex.hymony.DeviceType
import com.claudex.hymony.protocol.*

internal data class Beacon(val id: String, val name: String?, val type: DeviceType?)
data class AirGrab(val id: String, val channel: Int, val wifiMac: String, val tag: String)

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
        return blocks(primary, 9)[0]?.takeIf { it.size == 6 }?.toHexString(HexFormat.UpperCase)
    }

    /** Parses an active air-grab advertisement from manufacturer [primary] and FE35 [response] data. */
    fun airGrab(primary: ByteArray, response: ByteArray?): AirGrab? {
        val id = seeker(primary) ?: return null
        if (response == null || response.firstOrNull()?.toInt() != 15) return null
        val info = blocks(response, 1)[3] ?: return null
        if (info.size < 17) return null
        val channel = info[2].toInt() and 255
        if (channel <= 0) return null
        val macBytes = info.copyOfRange(3, 9)
        if (macBytes.all { it == 0.toByte() }) return null
        val cust = info.copyOfRange(9, 17)
        if (cust[7] != 0x31.toByte()) return null
        val mac = macBytes.joinToString(":") { "%02x".format(it) }
        val tag = "%02X%02X".format(cust[5], cust[6])
        return AirGrab(id, channel, mac, tag)
    }

    /** 4-char uppercase tag advertised in air-grab frames and echoed back in the peer's E7 reply. */
    fun airGrabTag(identity: Identity): String = identity.hash.copyOf(2).toHexString(HexFormat.UpperCase)

    /** Manufacturer payload (0x027D) for an active air-grab gesture. */
    fun airGrabAdv(identity: Identity, type: DeviceType): ByteArray =
        bytes(0x0e, 0x90 or type.shown, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x06) +
            identity.id + bytes(0x27) + identity.contact

    /** FE35 service data payload carrying the local channel, direct MAC, and active grab tag. */
    fun airGrabResponse(channel: Int, wifiMac: ByteArray, tag: String): ByteArray {
        val tagBytes = tag.hexToByteArray()
        require(channel in 1..255) { "Invalid channel: $channel" }
        require(wifiMac.size == 6) { "Invalid MAC length: ${wifiMac.size}" }
        require(tagBytes.size == 2) { "Invalid tag: $tag" }
        return bytes(0x0f, 0x71, 0x00, 0x0f, channel) +
            wifiMac +
            bytes(0x30, 0x30, 0x30, 0x30, 0x00) +
            tagBytes +
            bytes(0x31)
    }

    /** The service id that tells other devices with Hymony the exact type, which the advertisement cannot. */
    fun mark(type: DeviceType): Int? = (0x4800 or type.code).takeIf { type.shown != type.code }

    /** [services] are the 16-bit ids next to the [response]. */
    fun parse(primary: ByteArray, response: ByteArray?, services: List<Int> = emptyList()): Beacon? {
        if (primary.size < 9 || primary[0].toInt() != 14) return null
        if (primary[6].toInt() and 1 == 0 || primary[8].toInt() and 1 == 0) return null
        val values = blocks(primary, 9) + if (response?.firstOrNull()?.toInt() == 15) blocks(response, 1) else emptyMap()
        val id = values[0]?.takeIf { it.size == 6 } ?: return null
        val code = primary[1].toInt() and 15
        // Earlier versions of Hymony send 11 for desktops and 12 for laptops.
        val kind = if (code == 11 || code == 12) DeviceType.COMPUTER
            else DeviceType.entries.run { find { mark(it) in services } ?: find { it.code == code } }
        return Beacon(id.toHexString(), values[2]?.let(::text) ?: values[3]?.let(::text), kind)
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
        return Beacon(id.toHexString(), name, null)
    }

    /**
     * Hymony on iOS, where apps can only advertise 16-bit service ids and a name. Three of the [services] hold the first
     * six bytes of its id, low byte first, and one its type as Huawei Share knows it.
     */
    fun apple(services: List<Int>, name: String?): Beacon? {
        if (services.size != 6 || services[0] != 0xfe35 || services[1] and 0xf0ff != 0x903e || services[5] != 0x0300) return null
        val id = services.subList(2, 5).flatMap { listOf(it.toByte(), (it shr 8).toByte()) }.toByteArray()
        val type = when (services[1] shr 8 and 15) {
            DeviceType.PHONE.code -> DeviceType.APPLE
            DeviceType.TABLET.code -> DeviceType.IPAD
            DeviceType.COMPUTER.code -> DeviceType.MAC
            else -> null
        }
        return Beacon(id.toHexString(), name?.trim()?.takeIf(String::isNotEmpty), type)
    }

    fun announce(identity: Identity, type: DeviceType, search: Boolean, receive: Boolean): ByteArray {
        val data = bytes(1, 0, 1)
        val idle = ByteArray(3)
        return bytes(14, 0x90 or type.shown, 0x82) + (if (search) data else idle) +
            (if (receive) data else idle) + bytes(6) + identity.id + bytes(39) + identity.contact
    }

    /** The scan response leaves 23 bytes for the name, or four less next to a [mark]. */
    fun label(name: String, type: DeviceType = DeviceType.PHONE): String {
        val limit = if (mark(type) == null) 23 else 19
        var end = name.length
        while (name.substring(0, end).toByteArray().size > limit) end = name.offsetByCodePoints(end, -1)
        return name.substring(0, end).trim()
    }

    /** Huawei Share only keeps the picture of a device that gives its name as a [nickname] instead of a Bluetooth name. */
    fun response(name: String, nickname: Boolean): ByteArray {
        val label = name.toByteArray()
        return bytes(15, 0x81, 15, (if (nickname) 0x40 else 0x60) + label.size) + label
    }

    fun security(identity: Identity): ByteArray = bytes(0x1e, 0xf4) + identity.fingerprint

    fun special(identity: Identity): ByteArray = bytes(0x2f, 0, 0, 1) + identity.hash
}
