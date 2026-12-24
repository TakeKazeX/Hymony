package com.claudex.hymony.ecology

import com.claudex.hymony.dtcp.Item
import com.claudex.hymony.dtcp.Outbound
import com.claudex.hymony.dtcp.textFiles
import com.claudex.hymony.protocol.nonce
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import kotlin.random.Random

/** The name HarmonyOS gives a shared text. */
internal const val TEXT_NAME = "Huawei Share.txt"

private const val INSTANT_MILLIS = 500

/** Sends files with the sharing between ecosystems, which HarmonyOS 6 and later offer to other systems. */
internal class EcologySender(
    private val talk: Conversation,
    private val local: InetAddress,
    private val name: String,
    private val files: List<Outbound>,
    private val thumbnail: ByteArray?,
    private val callback: Callback,
    /** Keeps a connection, to close it when the transfer ends early. */
    private val hold: (Socket) -> Unit
) {
    interface Callback {
        /** Both agreed on a key, so the other side is known. */
        fun onMet()
        fun onWaiting()
        fun onProgress(bytes: Long)
    }

    private val text = files.singleOrNull()?.file?.name in textFiles
    private val folders = files.any { '/' in it.name && !it.album }
    private val items = files.map {
        Item(if (text) TEXT_NAME else if (folders) it.name else it.name.substringAfterLast('/'), it.file.length())
    }

    /** Returns once the receiver has everything. */
    fun send() {
        talk.greet()
        callback.onMet()
        talk.say(OFFER, *offer().mapIndexed { index, value -> index + 1 to value.toByteArray() }.toTypedArray())
        callback.onWaiting()
        val asked = System.nanoTime()
        try {
            talk.hear(STATUS, 90) { DECISION in it }
        } catch (_: Declined) {
            throw Declined(instant = (System.nanoTime() - asked) / 1_000_000 < INSTANT_MILLIS)
        }
        val own = local.hostAddress!!
        // The names of the networks stay empty, as reading them needs the location permission.
        talk.say(NETWORK, 1 to byteArrayOf(), 2 to byteArrayOf(), 3 to byteArrayOf(), 4 to own.toByteArray())
        talk.hear(ROUTE)
        talk.say(ADDRESS, 1, own)
        talk.introduce(patience = 2000)
        deliver(own)
    }

    private fun offer(): List<String> {
        val total = items.sumOf(Item::fileSize).toString()
        if (text) return listOf(TEXT, name, "1", total, "0", "0", "")
        if (folders) {
            val roots = items.filter { '/' in it.fileName }.map { it.fileName.substringBefore('/') }.toSet()
            return listOf(FOLDERS, name, "0", total, roots.size.toString(), items.size.toString(), "{}")
        }
        val kinds = JSONObject()
        items.groupingBy { "." + it.fileName.substringAfterLast('.', "").lowercase() }.eachCount().forEach(kinds::put)
        return listOf(FILES, name, items.size.toString(), total, "0", "0", kinds.encode().decodeToString())
    }

    private fun connect(host: String, port: Int) = Socket().also {
        hold(it)
        it.bind(InetSocketAddress(local, 0))
        it.connect(InetSocketAddress(host, port), 10_000)
        talk.courier.connected()
    }

    private fun JSONObject.port() = optInt("P2P_PORT").takeIf { it in 1..65535 } ?: throw IOException("对方没有给出文件通道")

    private fun deliver(own: String) {
        val place = talk.ask(16, json("CODE" to 3, "P2P_IP" to own, "P2P_PORT" to Random.nextInt(20000, 60000), "PROTOCOL_TYPE" to 4))
        val messages = ByteSession.open(connect(place.getString("P2P_IP"), place.port()), talk.session, talk.id)
        val key = nonce(32)
        val channel = talk.ask(17, json("MY_CHANNEL_ID" to 6, "MY_IP" to own, "DEVICE_ID" to talk.id, "CODE" to 1538,
            "API_VERSION" to 2, "BUSINESS_TYPE" to 3, "STREAM_TYPE" to -1, "CHANNEL_TYPE" to 1, "UDP_CONN_TYPE" to 1,
            "BUS_NAME" to "IShareReceiverFileSession", "CLIENT_BUS_NAME" to "IShareSenderFileSession", "PKG_NAME" to PACKAGE,
            "TRANS_CAPABILITY" to 0, "SESSION_KEY" to Base64.getEncoder().encodeToString(key)))
        val stream = connect(channel.optString("MY_IP").ifEmpty { place.getString("P2P_IP") }, channel.port())
        fun poll() {
            talk.poll()
            while (true) talk.decode(messages.next() ?: break).let { talk.check(it.first, it.second) }
        }
        val total = items.sumOf(Item::fileSize)
        var sent = 0L
        var percent = -1L
        DFileStreamSender(stream, key, talk.trace).send(files.zip(items), ::poll, { index, part ->
            // Later transfers wait until the receiver knows the names in them.
            val known = talk.previews
            messages.send(preview(part, thumbnail.takeIf { index == 0 }))
            val deadline = System.nanoTime() + 3_000_000_000
            while (index > 0 && talk.previews == known && System.nanoTime() < deadline) {
                poll()
                Thread.sleep(10)
            }
        }) { size ->
            sent += size
            if (sent * 100 / total != percent) callback.onProgress(sent)
            percent = sent * 100 / total
        }
        // The receiver reports once the files are in place, then closes.
        val deadline = System.nanoTime() + 10_000_000_000
        try {
            while (!talk.received && System.nanoTime() < deadline) {
                poll()
                talk.courier.next(20)?.let { if (it is Message.Share) talk.decode(it.data).let { (c, v) -> talk.check(c, v) } }
            }
        } catch (_: Closed) {
        }
        talk.trace("互联>> 对方确认收齐=${talk.received}")
    }

    private fun preview(items: List<Item>, image: ByteArray?): ByteArray {
        val unknown = JSONArray(items.map { -1 })
        val detail = json("date_added" to unknown, "date_taken" to unknown, "detail_time" to JSONArray(items.map { "" }))
        return talk.encode(PREVIEW, listOfNotNull(11 to items.joinToString("|", transform = Item::fileName).toByteArray(),
            image?.let { 12 to it }, 13 to detail.encode()))
    }
}
