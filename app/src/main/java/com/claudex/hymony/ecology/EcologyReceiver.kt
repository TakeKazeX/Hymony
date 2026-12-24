package com.claudex.hymony.ecology

import com.claudex.hymony.dtcp.DtcpReceiver
import com.claudex.hymony.dtcp.Item
import com.claudex.hymony.dtcp.Offer
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

/** Takes files with the sharing between ecosystems. The other side of [EcologySender]. */
internal class EcologyReceiver(
    private val talk: Conversation,
    private val local: InetAddress,
    private val storage: File,
    private val callback: DtcpReceiver.Callback,
    private val hold: (Socket) -> Unit
) {
    /** Whether the user got to know about the transfer. */
    @Volatile var offered = false
        private set

    /** Answers the [request] of the peer. [admits] tells whether it may send, once it is known. False if nothing was taken. */
    fun receive(request: JSONObject, admits: () -> Boolean): Boolean {
        talk.welcome(request)
        if (!admits()) return false
        val offer = read(talk.hear(OFFER, 15))
        //noinspection UsableSpace
        val space = offer.size <= storage.usableSpace
        offered = true
        val accepted = space && ask(offer)
        talk.say(STATUS, DECISION, if (accepted) ACCEPT else REJECT)
        if (!space) throw IOException("本机空间不足，无法接收 ${offer.sender} 的文件")
        if (!accepted) return false

        val network = talk.hear(NETWORK)
        val own = local.hostAddress!!
        // The Mac app wants a direct link unless this names a network. Reading the name needs the location permission, but
        // this connection shows that both are in the network the sender named.
        talk.say(ROUTE, 1 to (network[1] ?: byteArrayOf()), 2 to byteArrayOf(), 3 to (network[3] ?: byteArrayOf()),
            4 to own.toByteArray())
        talk.hear(ADDRESS, 20)
        talk.say(ADDRESS, 1, own)
        // Less than senders wait, so that both do not begin at once.
        talk.introduce(patience = 1000)
        take(offer, own)
        callback.onDone(offer.count)
        return true
    }

    /** Tells the sender that everything is here, which may then leave at once, and stays until it does. */
    fun conclude() = try {
        talk.say(STATUS, RECEIVED, EVERYTHING)
        serve()
        talk.courier.drain()
    } catch (e: IOException) {
        talk.trace("互联<< ${e.javaClass.simpleName}")
    }

    /** The names only come with the files, so the offer tells how many there are of each kind. */
    private fun read(values: Values): Offer {
        fun number(tag: Int) = values.text(tag).toLongOrNull()?.takeIf { it >= 0 } ?: throw IOException("对方的文件信息无效")
        val kind = values.text(1)
        val count = (number(3) + number(6)).toInt()
        val size = number(4)
        val names = when (kind) {
            TEXT -> listOf(TEXT_NAME)
            FOLDERS -> listOf("${number(5)} 个文件夹")
            FILES -> kinds(values.text(7)).ifEmpty { listOf("$count 个文件") }
            else -> throw IOException("不支持对方分享的内容")
        }
        return Offer(names.map { Item(it, 0) }, values.text(2), kind = if (kind == FOLDERS) Offer.FOLDERS else Offer.FILES,
            count = maxOf(count, 1), size = size)
    }

    private fun kinds(summary: String): List<String> = try {
        JSONObject(summary).let { all -> all.keys().asSequence().map { "${all.getInt(it)} 个 ${if (it == ".") "文件" else it}" }.toList() }
    } catch (_: JSONException) {
        emptyList()
    }

    /** Waits for the user while the peer hears from this device. */
    private fun ask(offer: Offer): Boolean {
        val answer = CompletableFuture<Boolean>()
        val asking = thread(name = "Ecology question") { answer.complete(callback.onIncoming(offer)) }
        try {
            while (!answer.isDone) {
                talk.attend()
                val message = talk.courier.next(100) as? Message.Share ?: continue
                talk.decode(message.data).let { talk.check(it.first, it.second) }
            }
        } catch (e: IOException) {
            asking.interrupt()
            asking.join()
            throw e
        }
        return answer.get()
    }

    private fun accept(listener: ServerSocket): Socket {
        listener.soTimeout = 100
        val deadline = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < deadline) {
            talk.attend()
            val socket = try {
                listener.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            hold(socket)
            return socket
        }
        throw IOException("对方没有连接文件通道")
    }

    private fun listen() = ServerSocket().apply { bind(InetSocketAddress(local, 0), 1) }

    /** Lets the sender open the connections for the files and takes them. */
    private fun take(offer: Offer, own: String) {
        val messages = listen().use {
            talk.reply(talk.asked(16), json("CODE" to 3, "P2P_IP" to own, "P2P_PORT" to it.localPort, "PROTOCOL_TYPE" to 4))
            ByteSession.accept(accept(it), talk.session, talk.id)
        }
        val request = talk.asked(17)
        val channel = talk.box.parse(request.body)
        val key = secret(channel)
        val stream = listen().use {
            talk.reply(request, json("API_VERSION" to 2, "BUSINESS_TYPE" to 3, "CODE" to channel.optInt("CODE", 1538),
                "MY_CHANNEL_ID" to 6, "MY_IP" to own, "P2P_PORT" to it.localPort, "PKG_NAME" to PACKAGE, "STREAM_TYPE" to -1,
                "TRANS_CAPABILITY" to 0))
            accept(it)
        }
        var received = 0L
        var percent = -1
        DFileStreamReceiver(stream, key, talk.trace).receive(offer.size, offer.kind == Offer.FOLDERS, {
            talk.poll()
            while (true) {
                val (command, values) = talk.decode(messages.next() ?: break)
                talk.check(command, values)
                if (command == PREVIEW) messages.send(talk.encode(STATUS, listOf(PROGRESS to PREVIEW_READ.toByteArray())))
            }
        }, callback::open) { size ->
            received += size
            val next = (received * 100 / offer.size).toInt()
            if (next != percent) callback.onProgress(next, received, offer.size)
            percent = next
        }
    }

    /** The sender closes the connection for the files before it leaves. */
    private fun serve() {
        val deadline = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < deadline) {
            val meta = (talk.courier.next(1000) as? Message.Bus ?: continue).meta
            if (meta.type != Meta.CONTROL) continue
            talk.reply(meta, json("API_VERSION" to 2, "BUSINESS_TYPE" to 3, "CODE" to talk.box.parse(meta.body).optInt("CODE", 1538),
                "PKG_NAME" to PACKAGE, "STREAM_TYPE" to -1, "TRANS_CAPABILITY" to 0))
        }
    }
}
