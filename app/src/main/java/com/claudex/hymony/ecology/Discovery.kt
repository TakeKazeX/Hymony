package com.claudex.hymony.ecology

import com.claudex.hymony.DeviceType
import com.claudex.hymony.protocol.*
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.HexFormat

/** Where a device in the same network takes connections. The [id] is the same that its Bluetooth advertisements have. */
internal data class Neighbor(val id: String, val name: String, val type: DeviceType?, val host: InetAddress, val port: Int)

/** The messages devices find each other with in a local network: CoAP requests that carry JSON. */
internal object Discovery {
    const val PORT = 5684
    private const val PATH = "device_discover"
    private const val FOREIGN = "osType"

    /** What [parse] finds: the [neighbor], whether it [searches], and whether it runs something other than HarmonyOS. */
    class Heard(val neighbor: Neighbor, val searches: Boolean, val foreign: Boolean)

    private fun code(type: DeviceType) = when (type) {
        DeviceType.PHONE, DeviceType.APPLE -> 14
        DeviceType.TABLET, DeviceType.IPAD -> 17
        DeviceType.COMPUTER, DeviceType.MAC -> 12
        DeviceType.TV -> 156
        DeviceType.CAR -> 131
    }

    private fun type(code: Int) = when (code) {
        14 -> DeviceType.PHONE
        17 -> DeviceType.TABLET
        11, 12 -> DeviceType.COMPUTER
        156 -> DeviceType.TV
        131 -> DeviceType.CAR
        else -> null
    }

    /** The id others see, which is the start of the hash that belongs to the public key. */
    fun id(identity: Identity): String = HexFormat.of().formatHex(identity.ecology, 0, 6)

    /**
     * A search, or with [answers] the answer to one. HarmonyOS wants to know that this is another system, but the apps
     * for these leave out everyone who says so: [foreign] is for them. A [port] of 0 tells that this device takes nothing.
     */
    fun encode(identity: Identity, name: String, type: DeviceType, own: String, target: String, port: Int, number: Int,
               answers: Boolean = false, foreign: Boolean = false): ByteArray {
        val content = json("bType" to 5, "capabilityBitmap" to org.json.JSONArray(listOf(256)),
            "deviceId" to json("UDID" to id(identity)).encode().decodeToString(), "devicename" to name,
            "extendServiceData" to if (foreign) "nbVer:9,rssi:-58,abl:8,OH:1" else "$FOREIGN:2,nbVer:9,rssi:-58,abl:8",
            "mode" to if (answers) 10 else 1, "seqNo" to number, "serviceData" to "port:$port", "type" to code(type), "wlanIp" to own)
        if (!answers) content.put("coapUri", "coap://$own/$PATH")
        val host = target.toByteArray()
        // POST with the options Uri-Host, Uri-Path and in answers, which want a confirmation, Content-Format JSON.
        return bytes(if (answers) 0x40 else 0x50, 2, number shr 8, number) +
            (if (host.size < 13) bytes(0x30 or host.size) else bytes(0x3d, host.size - 13)) + host +
            bytes(0x8d, PATH.length - 13) + PATH.toByteArray() + (if (answers) bytes(0x11, 0x32) else byteArrayOf()) +
            bytes(0xff) + content.encode() + 0
    }

    /** The confirmation that [data] asks for, without which the peer repeats it. */
    fun confirmation(data: ByteArray): ByteArray? =
        if (data.size < 4 || data[0].toInt() and 0x30 != 0) null else bytes(0x60, 0) + data.copyOfRange(2, 4)

    /** Reads a message, whose content follows the first 0xff. Null for anything else that arrives at the port. */
    fun parse(data: ByteArray, host: InetAddress): Heard? {
        val start = data.indexOf(0xff.toByte())
        if (start < 0) return null
        return try {
            val values = jsonOf(data.copyOfRange(start + 1, data.size))
            val udid = jsonOf(values.optString("deviceId").toByteArray()).optString("UDID").ifEmpty { return null }
            val foreign = FOREIGN in values.optString("extendServiceData")
            val port = values.optString("serviceData").split(',').firstOrNull { it.startsWith("port:") }?.drop(5)?.toIntOrNull()
            // Other systems give the id they advertise, HarmonyOS what it is the hash of.
            val id = if (foreign && udid.length == 12) udid.lowercase()
                else HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(udid.toByteArray()), 0, 6)
            val name = values.optString("devicename").trim().filterNot(Char::isISOControl).ifEmpty { "附近设备" }
            Heard(Neighbor(id, name, type(values.optInt("type")), host, port?.takeIf { it in 1..65535 } ?: 0), values.has("coapUri"), foreign)
        } catch (_: IOException) {
            null
        }
    }
}
