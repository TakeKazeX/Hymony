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
import java.util.concurrent.atomic.AtomicBoolean

internal data class AirActionBody(
    val bytes: ByteArray,
    val macOffset: Int,
    val seqOffset: Int,
)

internal data class AirReply(
    val id: String,
    val name: String?,
    val type: DeviceType?,
    val channel: Int,
    val wifiMac: String,
    val tag: String,
    val released: Boolean,
    val isOh: Boolean,
    val ability: Int,
    val rawReply: String,
)

internal interface ActionListener {
    fun stop()
}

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

    fun frequencyChannel(freqMhz: Int): Int? = when {
        freqMhz in 2412..2472 && (freqMhz - 2407) % 5 == 0 -> (freqMhz - 2407) / 5
        freqMhz == 2484 -> 14
        freqMhz in 5180..5885 && (freqMhz - 5000) % 5 == 0 -> (freqMhz - 5000) / 5
        else -> null
    }

    /** Parses an incoming 802.11 Public Action body replying to an air-grab advertisement. */
    fun parseReply(body: ByteArray): AirReply? {
        if (body.size < 22 + 80) return null
        if (body.copyOf(6).contentEquals(headerPrefix.copyOf(6)).not()) return null
        if (body[7] != headerPrefix[7] || body[8] != headerPrefix[8]) return null
        val payloadLen = readLe16(body, 20)
        val payloadEnd = 22 + payloadLen
        if (payloadLen < 80 || payloadEnd > body.size) return null

        val tlvs = linkedMapOf<Int, ByteArray>()
        var cursor = 22 + 80
        while (cursor + 2 <= payloadEnd) {
            val tag = body[cursor].toInt() and 0xff
            val len = body[cursor + 1].toInt() and 0xff
            cursor += 2
            if (cursor + len > payloadEnd) break
            tlvs[tag] = body.copyOfRange(cursor, cursor + len)
            cursor += len
        }

        val rawReply = tlvs[0x30]?.decodeToString()?.substringBefore('\u0000')?.trim()?.uppercase()
            ?: return null
        if (!rawReply.startsWith("E7") || rawReply.length < 8) return null
        val replyTag = rawReply.substring(2, 6)
        val flag = rawReply.substring(6, 8)
        val idBytes = tlvs[0x00]?.takeIf { it.size >= 6 } ?: return null
        val id = idBytes.copyOf(6).toHexString(HexFormat.UpperCase)
        val name = tlvs[0x04]?.decodeToString()?.substringBefore('\u0000')?.trim()?.takeIf(String::isNotEmpty)
        val typeCode = tlvs[0x08]?.firstOrNull()?.toInt()?.and(0xff)
        val type = typeCode?.let { code -> DeviceType.entries.find { it.code == code || it.shown == code } }
        val isOh = tlvs[0x1c]?.firstOrNull() == 1.toByte()
        val channel = tlvs[0x20]?.firstOrNull()?.toInt()?.and(0xff) ?: 0
        val wifiMac = tlvs[0x24]?.takeIf { it.size == 6 }?.joinToString(":") { "%02x".format(it) }.orEmpty()
        val ability = tlvs[0x28]?.firstOrNull()?.toInt()?.and(0xff) ?: 0
        return AirReply(
            id = id,
            name = name,
            type = type,
            channel = channel,
            wifiMac = wifiMac,
            tag = replyTag,
            released = flag == "01",
            isOh = isOh,
            ability = ability,
            rawReply = rawReply,
        )
    }

    /** Listens for incoming Huawei Share Public Action frames via Root until [stop] or [timeoutMs]. */
    fun listen(
        context: Context,
        channel: Int,
        timeoutMs: Long,
        onReady: (iface: String, mac: ByteArray, roc: Boolean) -> Unit,
        onReply: (AirReply) -> Unit,
        onError: (String) -> Unit,
        onClosed: () -> Unit,
    ): ActionListener {
        val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
        val stopped = AtomicBoolean(false)
        if (!helper.isFile) {
            onError("缺少隔空组件，请重新安装应用")
            return object : ActionListener { override fun stop() = Unit }
        }

        val freq = channelFrequency(channel) ?: 0
        val cmd = "exec '${helper.absolutePath}' listen p2p0 $timeoutMs $freq"
        var proc: Process? = null
        val thread = Thread({
            var ready = false
            try {
                val started = ProcessBuilder("su", "-c", cmd).start()
                proc = started
                val errBuf = StringBuilder()
                val errThread = Thread({
                    val text = runCatching {
                        started.errorStream.bufferedReader().use { it.readText().trim() }
                    }.getOrDefault("")
                    errBuf.append(text)
                }, "air-action-err").apply { isDaemon = true; start() }

                started.inputStream.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        if (stopped.get()) break
                        val line = raw.trim()
                        if (line.startsWith("READY ")) {
                            val parts = line.split(' ').associate {
                                val k = it.substringBefore('=')
                                val v = it.substringAfter('=', "")
                                k to v
                            }
                            val iface = parts["if"].orEmpty()
                            val macHex = parts["mac"].orEmpty().replace(":", "")
                            val roc = parts["roc"] == "1"
                            if (iface.isNotEmpty() && macHex.length == 12) {
                                ready = true
                                onReady(iface, macHex.hexToByteArray(), roc)
                            }
                        } else if (line.startsWith("FRAME ")) {
                            val parts = line.split(' ', limit = 4)
                            if (parts.size == 4) {
                                val body = runCatching { parts[3].hexToByteArray() }.getOrNull() ?: continue
                                val parsed = parseReply(body)
                                if (parsed == null) {
                                    Journal.w("隔空收到未识别帧 sa=${parts[1]} freq=${parts[2]} len=${body.size} head=${body.copyOf(minOf(32, body.size)).toHexString()} tail=${body.copyOfRange(maxOf(0, body.size - 24), body.size).toHexString()}")
                                } else {
                                    Journal.i("隔空收到响应帧 sa=${parts[1]} freq=${parts[2]} id=${parsed.id.takeLast(4)} tag=${parsed.tag} rel=${parsed.released} raw=${parsed.rawReply} isOh=${parsed.isOh} abl=${parsed.ability}")
                                    onReply(parsed)
                                }
                            }
                        }
                    }
                }
                errThread.join(1000)
                val code = runCatching { started.waitFor() }.getOrDefault(-1)
                if (!stopped.get() && code != 0) {
                    val detail = errBuf.toString().ifEmpty { "退出码 $code" }
                    Journal.w("隔空监听失败 ($code): $detail")
                    onError(if (!ready) "无法启动隔空监听，请检查 Root 授权和 WLAN 状态" else "隔空监听异常中断")
                }
            } catch (e: IOException) {
                if (!stopped.get()) {
                    Journal.w("隔空监听异常", e)
                    onError("无法启动隔空监听，请检查 Root 授权")
                }
            } finally {
                proc?.destroy()
                onClosed()
            }
        }, "air-action-listen").apply { isDaemon = true }
        thread.start()

        return object : ActionListener {
            override fun stop() {
                if (!stopped.compareAndSet(false, true)) return
                proc?.destroy()
                thread.interrupt()
            }
        }
    }

    /** Serializes the non-HML action body; [AirActionBody.macOffset] points to the 6-byte local MAC slot. */
    fun buildBody(
        grab: AirGrab,
        identity: Identity,
        name: String,
        type: DeviceType,
        localMac: ByteArray = ByteArray(6),
        released: Boolean = true,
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
        tlv(0x30, "E7${grab.tag}${if (released) "01" else "00"}\u0000".encodeToByteArray())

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
    fun send(
        context: Context,
        grab: AirGrab,
        identity: Identity,
        name: String,
        type: DeviceType,
        released: Boolean = true,
    ) {
        val freq = channelFrequency(grab.channel)
            ?: throw IOException("对方信道无效（${grab.channel}）")
        val dstMac = grab.wifiMac.lowercase()
        if (!macPattern.matches(dstMac)) throw IOException("对方直连地址无效")

        val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
        if (!helper.isFile) throw IOException("缺少隔空响应组件，请重新安装应用")

        val built = buildBody(grab, identity, name, type, released = released)
        val bodyHex = built.bytes.toHexString()
        val cmd = "'${helper.absolutePath}' p2p0 $freq $dstMac $bodyHex ${built.macOffset} ${built.seqOffset} $BURST_COUNT $BURST_INTERVAL_MS"
        Journal.i("发送隔空响应 dst=$dstMac ch=${grab.channel} ($freq MHz) tag=${grab.tag} rel=$released")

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

    private fun readLe16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

    private fun trimUtf8(text: String, maxBytes: Int): ByteArray {
        var end = text.length
        while (end > 0 && text.substring(0, end).encodeToByteArray().size > maxBytes) {
            end = text.offsetByCodePoints(end, -1)
        }
        return text.substring(0, end).encodeToByteArray()
    }
}
