package com.claudex.hymony.ecology

import android.content.Context
import android.os.Handler
import com.claudex.hymony.ECOLOGY_KEY
import com.claudex.hymony.Journal
import com.claudex.hymony.ble.Exchange
import com.claudex.hymony.ble.Parcel
import com.claudex.hymony.ble.Session
import com.claudex.hymony.dtcp.BROKEN
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import kotlin.concurrent.thread

private const val CONNECT_MILLIS = 3000
/** Gives the peer time to hear that the user gave up. */
private const val CANCEL_MILLIS = 1000L

/** One transfer with a device in the same network. It sends [parcel], or receives when that is null. */
internal class LanExchange(private val context: Context, private val host: Exchange.Host, private val parcel: Parcel? = null) : Session {
    override val sending = parcel != null
    private val main = Handler(context.mainLooper)
    private val sockets = mutableListOf<Socket>()
    private var closed = false
    @Volatile private var receiver: EcologyReceiver? = null
    /** The files are over, and only the connection stays until the peer is done with it. */
    @Volatile private var done = false
    @Volatile private var talk: Conversation? = null

    private fun hold(socket: Socket) = synchronized(sockets) {
        sockets += socket
        if (closed) socket.close()
    }

    private fun close() = synchronized(sockets) {
        closed = true
        sockets.forEach(Socket::close)
    }

    private fun converse(courier: Courier) = Conversation(courier, host.identity, sending, Journal::i).also { talk = it }

    private fun Conversation.ids() = setOf(peerId.take(12)) + listOfNotNull(parcel?.beacon?.take(12)?.uppercase())

    /**
     * Sends to the device at [target], or [otherwise] another way if that cannot be reached or refuses at once. HarmonyOS does
     * so unless everyone may see it, while Huawei Share still takes files from the devices it knows.
     */
    fun send(target: Neighbor, otherwise: (() -> Unit)?) = thread(name = "Ecology send") {
        val parcel = parcel!!
        val socket = Socket()
        hold(socket)
        val local: InetAddress
        try {
            local = addressTowards(target.host) ?: throw IOException("本机与对方已不在同一网络")
            socket.bind(InetSocketAddress(local, 0))
            socket.connect(InetSocketAddress(target.host, target.port), CONNECT_MILLIS)
        } catch (e: IOException) {
            Journal.w("局域网无法连接对方", e)
            close()
            if (otherwise != null) replace(otherwise)
            else main.post { finish("无法通过局域网连接对方，请确认两台设备在同一网络") }
            return@thread
        }
        run("局域网发送") {
            val courier = Courier(socket)
            val talk = converse(courier)
            val sender = EcologySender(talk, local, host.name, parcel.files, parcel.thumbnail, object : EcologySender.Callback {
                override fun onMet() = host.met(talk.ids(), ECOLOGY_KEY + talk.peerKey)
                override fun onWaiting() = parcel.outgoing.onWaiting()
                override fun onProgress(bytes: Long) = parcel.outgoing.onProgress(bytes)
            }, ::hold)
            try {
                sender.send()
            } catch (e: Declined) {
                if (!e.instant || otherwise == null) throw e
                Journal.i("对方不接受局域网传输，改用鸿蒙分享")
                return@run replace(otherwise)
            }
            done = true
            main.post { finish(null) }
            courier.drain()
        }
    }

    /** Leaves the transfer to another way. */
    private fun replace(otherwise: () -> Unit) {
        main.post {
            if (host.active !== this) return@post
            host.active = null
            otherwise()
        }
    }

    /** Takes what the peer that sent the [request] has. */
    fun receive(socket: Socket, courier: Courier, request: JSONObject) = thread(name = "Ecology receive") {
        hold(socket)
        run("局域网接收") {
            val talk = converse(courier)
            val receiver = EcologyReceiver(talk, socket.localAddress, context.filesDir, host.callback, ::hold).also { receiver = it }
            val taken = receiver.receive(request) {
                val ids = talk.ids()
                host.admits(ids).also { if (it) host.met(ids, ECOLOGY_KEY + talk.peerKey) else Journal.i("拒绝没有分享过的设备") }
            }
            done = true
            main.post { finish(null) }
            if (taken) receiver.conclude() else courier.drain()
        }
    }

    private fun run(what: String, action: () -> Unit) {
        Journal.i("$what 开始")
        try {
            action()
            Journal.i("$what 结束")
        } catch (e: Exception) {
            // Whatever a peer sends must only end this transfer.
            Journal.w("$what 失败: ${e.message.takeIf { e is IOException }.orEmpty()}", e)
            val reason = if (e is GeneralSecurityException) "对方的消息无法解密" else e.message ?: "连接中断"
            main.post { finish(reason) }
        } finally {
            close()
        }
    }

    override fun cancel() {
        val talk = talk ?: return finish("已取消")
        talk.cancel()
        main.postDelayed({ finish("已取消") }, CANCEL_MILLIS)
    }

    override fun finish(reason: String?) {
        if (host.active !== this) return
        host.active = null
        if (!done) close()
        if (parcel != null) {
            parcel.outgoing.onFinished(reason)
            return
        }
        if (receiver?.offered != true) return
        if (reason != null) host.callback.onError(BROKEN, reason)
        host.callback.onClosed()
    }
}
