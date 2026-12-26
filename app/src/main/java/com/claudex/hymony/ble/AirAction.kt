package com.claudex.hymony.ble

import android.content.Context
import com.claudex.hymony.DeviceType
import com.claudex.hymony.Journal
import com.claudex.hymony.protocol.Identity
import com.claudex.hymony.protocol.bytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class AirActionBody(
    val bytes: ByteArray,
    val macOffset: Int,
    val seqOffset: Int,
)

/**
 * Builds and transmits the 802.11 Public Action Frame that answers an air-grab
 * peer and steers it into Hymony's standard BLE GATT + Wi-Fi Direct receive path.
 */
internal object AirAction {
    private val headerPrefix = bytes(0x04, 0x09, 0x00, 0xe0, 0xfc, 0x88, 0xf5, 0x01, 0x0a)
    private val macPattern = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
    private const val HELPER = "libhymony_action.so"
    private const val BURST_COUNT = 1
    private const val BURST_INTERVAL_MS = 250

    fun channelFrequency(channel: Int): Int? = when {
        channel in 1..13 -> 2407 + channel * 5
        channel == 14 -> 2484
        channel in 36..177 -> 5000 + channel * 5
        else -> null
    }

    /** Serializes the non-HML action body; [AirActionBody.macOffset] points to the 6-byte local MAC slot. */
    fun buildBody(
        grab: AirGrab,
        identity: Identity,
        name: String,
        type: DeviceType,
        localMac: ByteArray = ByteArray(6),
    ): AirActionBody {
        val payload = ByteArrayOutputStream()
        // 80-byte device identifier field: 64 ASCII hex chars + 16 NUL bytes.
        val networkId = (identity.fingerprint.toHexString() + "0".repeat(24)).encodeToByteArray()
        payload.write(networkId)
        payload.write(ByteArray(16))

        fun tlv(tag: Int, value: ByteArray) {
            payload.write(tag)
            payload.write(value.size)
            payload.write(value)
        }

        val label = trimUtf8(name.ifBlank { "Hymony" }, 63)
        tlv(0x00, identity.hash.copyOf(8))
        tlv(0x04, label)
        tlv(0x08, byteArrayOf(type.shown.toByte()))
        tlv(0x10, identity.fingerprint)
        tlv(0x0c, identity.contact)
        tlv(0x14, byteArrayOf(0x09))
        // isOh = 0 and ability = 15 keep the peer on standard BLE GATT + Wi-Fi P2P instead of HML.
        tlv(0x1c, byteArrayOf(0x00))
        tlv(0x34, byteArrayOf(0x01))
        tlv(0x20, byteArrayOf(grab.channel.toByte()))
        val macOffsetInPayload = payload.size() + 2
        tlv(0x24, localMac.copyOf(6))
        tlv(0x28, byteArrayOf(0x0f))
        tlv(0x30, "E7${grab.tag}01\u0000".encodeToByteArray())

        val payloadBytes = payload.toByteArray()
        val body = ByteArrayOutputStream()
        body.write(headerPrefix)
        writeLe16(body, payloadBytes.size + 11)
        body.write(bytes(0x01, grab.channel, grab.channel, 0x01, 0x00, 0x00, 0x00))
        val seqOffset = body.size()
        writeLe16(body, 1)
        writeLe16(body, payloadBytes.size)
        val macOffset = body.size() + macOffsetInPayload
        body.write(payloadBytes)
        return AirActionBody(body.toByteArray(), macOffset, seqOffset)
    }

    /** Sends a short burst of action frames via Root. Blocks until finished. */
    fun send(context: Context, grab: AirGrab, identity: Identity, name: String, type: DeviceType) {
        val freq = channelFrequency(grab.channel)
            ?: throw IOException("对方信道无效（${grab.channel}）")
        val dstMac = grab.wifiMac.lowercase()
        if (!macPattern.matches(dstMac)) throw IOException("对方直连地址无效")

        val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
        if (!helper.isFile) throw IOException("缺少隔空响应组件，请重新安装应用")

        val built = buildBody(grab, identity, name, type)
        val bodyHex = built.bytes.toHexString()
        val cmd = "'${helper.absolutePath}' p2p0 $freq $dstMac $bodyHex ${built.macOffset} ${built.seqOffset} $BURST_COUNT $BURST_INTERVAL_MS"
        Journal.i("发送隔空响应 dst=$dstMac ch=${grab.channel} ($freq MHz) tag=${grab.tag}")

        val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(8, TimeUnit.SECONDS)) throw IOException("Root 授权超时")
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (process.exitValue() != 0) {
                Journal.w("隔空响应失败 (${process.exitValue()}): $output")
                throw IOException("无法发送隔空响应，请检查 Root 授权和 WLAN 状态")
            }
            Journal.i("隔空响应已发送: $output")
        } finally {
            process.destroy()
        }
    }

    private fun writeLe16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xff)
        out.write((value ushr 8) and 0xff)
    }

    private fun trimUtf8(text: String, maxBytes: Int): ByteArray {
        var end = text.length
        while (end > 0 && text.substring(0, end).encodeToByteArray().size > maxBytes) {
            end = text.offsetByCodePoints(end, -1)
        }
        return text.substring(0, end).encodeToByteArray()
    }
}
