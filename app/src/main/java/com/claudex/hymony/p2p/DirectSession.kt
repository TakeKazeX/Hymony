package com.claudex.hymony.p2p

import com.claudex.hymony.dtcp.*
import com.claudex.hymony.protocol.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val COMMAND = "DTCP:Cmd"
private const val DATA = "DTCP:Data"

// Extension fields of a channel request and its reply.
private const val ENCRYPTION = 1
private const val KEY = 2
private const val KEY_SIZE = 16
/** Encrypts commands and files; 1 is files only. */
private const val ENCRYPT_ALL = 2

// Channel, business ID and tag are followed by the protocol and optional extension fields.
internal fun ByteBuffer.socketTag(): String {
    repeat(2) { number() }
    return block().decodeToString()
}

/** How much of a channel the peer encrypts at most, read from the extension fields. */
private fun List<Pair<Int, ByteArray>>.encryption() =
    firstOrNull { it.first == ENCRYPTION }?.let { ByteBuffer.wrap(it.second).number() } ?: 0

/** The key for the channel [name] if [level] covers it. */
private fun ByteArray.keyFor(name: String, level: Int) = takeIf { level >= if (name == COMMAND) ENCRYPT_ALL else 1 }

/** Reads the extension fields of a reply. The peer leaves out the key if it does not encrypt. */
internal fun ByteBuffer.channelKey(name: String): ByteArray? {
    val fields = block(remaining()).fields()
    val key = fields.firstOrNull { it.first == KEY }?.second ?: return null
    if (key.size != KEY_SIZE) throw IOException("对方的文件通道密钥无效")
    return key.keyFor(name, fields.encryption())
}

internal class DirectSession(
    /** The address of this device in the group. */
    private val local: InetAddress,
    val client: String,
    private val identity: Identity,
    private val receiver: DtcpReceiver,
    private val sender: DtcpSender?,
    private val files: List<Outbound>,
    private val finished: (String?) -> Unit,
    private val trace: (String) -> Unit = {}
) : AutoCloseable {
    private val listener = ServerSocket()
    @Volatile private var socket: Socket? = null
    @Volatile var hasPeer = false
        private set
    /** Whether the peer sent anything over the connection. */
    @Volatile var heard = false
        private set
    @Volatile private var remote = client
    private val data = CompletableFuture<Channel>()
    private val negotiation = Nearby(identity, { socket!!.getOutputStream().write(it) }, ::connected, ::resource, trace)
    private val commandRequest = request(COMMAND)
    private val dataRequest = request(DATA)
    private var pending = COMMAND

    private fun request(name: String) = numbers(3, 1, name.length) + name.toByteArray() + numbers(1) +
        field(ENCRYPTION, numbers(ENCRYPT_ALL))

    fun start(bound: (Int) -> Unit) = thread(name = "Nearby control") {
        var failure: String? = null
        try {
            listener.bind(InetSocketAddress(local, 0), 1)
            // The user of an iPhone first has to allow it to join the group.
            listener.soTimeout = if (sender != null) 45000 else 20000
            bound(listener.localPort)
            listener.accept().use { peer ->
                socket = peer
                if (listener.isClosed) return@use
                val peerIp = peer.inetAddress.hostAddress ?: throw IOException("对端地址无效")
                val prefix = local.hostAddress!!.substringBeforeLast('.') + "."
                require(peerIp.startsWith(prefix)) { "非直连网段地址 $peerIp" }
                remote = peerIp
                hasPeer = true
                trace("TCP<< accepted")
                peer.tcpNoDelay = true
                peer.soTimeout = 60000
                negotiation.begin()
                val buffer = ByteArray(16384)
                val stream = peer.getInputStream()
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    heard = true
                    negotiation.receive(buffer.copyOf(count))
                }
            }
        } catch (e: Exception) {
            trace("TCP!! ${e.javaClass.simpleName}")
            if (!listener.isClosed) failure = e.message ?: "直连协商失败"
        } finally {
            close()
            finished(failure)
        }
    }

    private fun connected() {
        trace("TCP CCMP 已建立 sender=${sender != null}")
        if (sender != null) negotiation.send(4, 3, commandRequest)
    }

    private fun resource(module: Int, tag: Int, payload: ByteArray) {
        trace("TCP<< mod=$module tag=$tag size=${payload.size}")
        if (module != 4) return
        if (sender == null && tag == 3) {
            val request = ByteBuffer.wrap(payload)
            val name = request.socketTag()
            request.number()
            val fixed = payload.copyOf(request.position())
            val level = minOf(request.block(request.remaining()).fields().encryption(), ENCRYPT_ALL)
            val secret = nonce(KEY_SIZE)
            val local = when {
                name == COMMAND && receiver.cmdPort == -1 -> {
                    receiver.commandKey = secret.keyFor(name, level)
                    if (!receiver.start(this.local, remote, ::close)) return close()
                    receiver.cmdPort
                }
                name == DATA && receiver.dataPort > 0 -> {
                    receiver.dataKey = secret.keyFor(name, level)
                    socket!!.soTimeout = 0
                    receiver.dataPort
                }
                else -> throw IOException("无法识别的文件通道")
            }
            trace("TCP>> $name encryption=$level")
            val extension = if (level > 0) field(ENCRYPTION, numbers(level)) + field(KEY, secret) else byteArrayOf()
            negotiation.send(4, 4, numbers(0, local) + fixed + extension)
        } else if (sender != null && tag == 4) {
            val reply = ByteBuffer.wrap(payload)
            val status = reply.number()
            if (status != 0) throw IOException("对方拒绝建立文件通道（$status）")
            val remotePort = reply.number()
            if (remotePort !in 1..65535 || reply.socketTag() != pending) throw IOException("对方的文件通道参数无效")
            reply.number()
            val channel = Channel(remotePort, reply.channelKey(pending))
            trace("TCP<< $pending encrypted=${channel.key != null}")
            if (pending == COMMAND) {
                pending = DATA
                thread(name = "DTCP send") {
                    sender.send(remote, channel, {
                        negotiation.send(4, 3, dataRequest)
                        data.get(10, TimeUnit.SECONDS)
                    }, files, 45000, local)
                    close()
                }
            } else {
                socket!!.soTimeout = 0
                data.complete(channel)
            }
        }
    }

    @Volatile private var closed = false

    fun connect(target: InetAddress, remotePort: Int) = thread(name = "Nearby control client") {
        var failure: String? = null
        try {
            remote = target.hostAddress!!
            val peer = Socket()
            socket = peer
            peer.bind(InetSocketAddress(local, 0))
            peer.connect(InetSocketAddress(target, remotePort), 10000)
            if (closed) return@thread
            hasPeer = true
            trace("TCP>> connected")
            peer.tcpNoDelay = true
            // An owner that does not know this address accepts the connection but never answers.
            peer.soTimeout = 5000
            negotiation.begin(version = 4, encryptCheck = 2, nullTerminated = false, encrypted = false)
            val buffer = ByteArray(16384)
            val stream = peer.getInputStream()
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) {
                    trace("TCP<< EOF")
                    break
                }
                if (!heard) {
                    heard = true
                    peer.soTimeout = 60000
                }
                trace("TCP<< read $count")
                negotiation.receive(buffer.copyOf(count))
            }
        } catch (e: Exception) {
            trace("TCP!! ${e.javaClass.simpleName}")
            if (!closed) failure = e.message ?: "直连协商失败"
        } finally {
            close()
            finished(failure)
        }
    }

    /** Blocks on the network. */
    fun abort() = if (sender != null) sender.abort() else receiver.abort()

    override fun close() {
        closed = true
        listener.close()
        socket?.close()
        data.cancel(false)
        sender?.cancel()
        receiver.stop()
    }
}
