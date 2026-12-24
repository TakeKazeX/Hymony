package com.claudex.hymony.ecology

import com.claudex.hymony.protocol.nonce
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val BUS = "IShareEcologyAuthSession"
internal const val PACKAGE = "ohos.InterConnection.iShare"

private const val MAGIC = 0xbabeface.toInt()
private const val HEADER = 24
private const val LIMIT = 4 shl 20

internal fun little(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

internal fun json(vararg values: Pair<String, Any>) = JSONObject().apply { values.forEach { (name, value) -> put(name, value) } }

/** Android escapes slashes, which no other side of this protocol does. */
internal fun JSONObject.encode() = toString().replace("\\/", "/").toByteArray()

/** Reads an object that may end with the zero of a C string. */
internal fun jsonOf(data: ByteArray): JSONObject = try {
    JSONObject(data.decodeToString().substringBefore('\u0000'))
} catch (e: JSONException) {
    throw IOException("对方的消息格式错误", e)
}

/** AES-GCM as the soft bus packs it: nonce, ciphertext, tag. */
internal class Sealed(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")

    private fun cipher(mode: Int, iv: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)) }

    fun seal(data: ByteArray): ByteArray = nonce(12).let { it + cipher(Cipher.ENCRYPT_MODE, it).doFinal(data) }
    fun open(data: ByteArray): ByteArray {
        if (data.size < 28) throw IOException("对方的消息过短")
        return cipher(Cipher.DECRYPT_MODE, data.copyOf(12)).doFinal(data, 12, data.size - 12)
    }

    fun seal(value: JSONObject) = seal(value.encode() + 0)
    fun parse(data: ByteArray) = jsonOf(open(data))
}

/** Reads whole messages from [input], which times out in between, but never loses what came before. */
private class Inbox(private val socket: Socket, private val input: InputStream = socket.getInputStream()) {
    private val chunk = ByteArray(65536)
    private var tail = byteArrayOf()

    /** The next message behind a [header] whose last four bytes are the length of the rest, or null if none comes in time. */
    fun next(header: Int, millis: Int): ByteArray? {
        val deadline = System.nanoTime() + millis * 1_000_000L
        while (true) {
            if (tail.size >= header) {
                val head = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
                if (head.getInt(0) != MAGIC) throw IOException("对方的消息开头错误")
                val size = head.getInt(header - 4)
                if (size !in 0..LIMIT) throw IOException("对方的消息过长")
                if (tail.size >= header + size) {
                    val message = tail.copyOf(header + size)
                    tail = tail.copyOfRange(header + size, tail.size)
                    return message
                }
            }
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0 && input.available() == 0) return null
            socket.soTimeout = left.coerceAtLeast(1).toInt()
            val count = try {
                input.read(chunk)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (count < 0) throw Closed()
            tail += chunk.copyOf(count)
        }
    }
}

/** The peer closed the connection. */
internal class Closed : IOException("对方断开了连接")

/** A message of the soft bus, which sets up the connections for the files. */
internal class Meta(val type: Int, val module: Int, val sequence: Long, val flag: Int, val body: ByteArray) {
    companion object {
        const val INFO = 0xffff0002.toInt()
        const val CONTROL = 0xffff0004.toInt()
        const val ANSWER = 0xffff0008.toInt()

        fun parse(data: ByteArray): Meta {
            val source = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            if (data.size < HEADER || source.getInt(20) != data.size - HEADER) throw IOException("对方的消息长度错误")
            return Meta(source.getInt(0), source.getInt(4), source.getLong(8), source.getInt(16), data.copyOfRange(HEADER, data.size))
        }
    }

    fun encode(): ByteArray = little(HEADER + body.size)
        .putInt(type).putInt(module).putLong(sequence).putInt(flag).putInt(body.size).put(body).array()
}

internal sealed interface Message {
    class Share(val data: ByteArray) : Message
    class Bus(val meta: Meta) : Message
}

/** The main conversation of the sharing between ecosystems over TCP. Used from one thread. */
internal class Courier(private val socket: Socket) : Closeable {
    private companion object {
        const val HANDSHAKE = 8
        const val SHARE = 9
        const val META = 21
    }

    private val inbox = Inbox(socket)
    private var sequence = 0L

    init { socket.tcpNoDelay = true }

    /** Tells the receiver who wants to talk. */
    fun open(id: String) {
        send(HANDSHAKE, introduction(id, "0"))
        handshake()
    }

    /** The request of a peer that opened the connection. Other features of the peer use the same port. */
    fun handshake(): JSONObject {
        val (module, body) = packet(10_000) ?: throw IOException("对方没有回应")
        if (module != HANDSHAKE) throw IOException("对方的握手无效")
        return jsonOf(body)
    }

    fun answer(id: String, request: JSONObject) = send(HANDSHAKE, introduction(id, request.optString("REQ_ID", "0")), 1)

    private fun introduction(id: String, request: String) = json("API_VERSION" to 2, "CODE" to 4, "DEVICE_ID" to id,
        "DST_BUS_NAME" to BUS, "MTU_SIZE" to 39968, "PEER_NETWORK_ID" to id, "PKG_NAME" to PACKAGE, "REQ_ID" to request,
        "ROUTE_TYPE" to 2, "SRC_BUS_NAME" to BUS).encode() + 0

    fun share(message: ByteArray) = send(SHARE, message)
    fun meta(message: Meta) = send(META, message.encode())
    /** This device opened a connection that the receiver offered. */
    fun connected() = send(META, byteArrayOf())

    /** The next message if it arrives within the time. */
    fun next(millis: Int): Message? {
        while (true) {
            val (module, body) = packet(millis) ?: return null
            if (module == SHARE) return Message.Share(body)
            if (module == META && body.isNotEmpty()) return Message.Bus(Meta.parse(body))
        }
    }

    /** The receiver closes the connection when it is done, and may fail the transfer when that happens too early. */
    fun drain() {
        val deadline = System.nanoTime() + 5_000_000_000
        try {
            while (System.nanoTime() < deadline) packet(200)
        } catch (_: IOException) {
        }
    }

    override fun close() = socket.close()

    private fun send(module: Int, body: ByteArray, flag: Int = 0) {
        socket.getOutputStream().write(little(HEADER + body.size)
            .putInt(MAGIC).putInt(module).putLong(sequence++).putInt(flag).putInt(body.size).put(body).array())
    }

    private fun packet(millis: Int): Pair<Int, ByteArray>? = inbox.next(HEADER, millis)?.let {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).getInt(4) to it.copyOfRange(HEADER, it.size)
    }
}

/** The second connection, for messages that go along with the files. */
internal class ByteSession private constructor(private val socket: Socket) {
    companion object {
        private const val REQUEST = 148
        private const val REPLY = 145

        /** Opens the session. [key] protects the opening, which carries a new key for the rest. */
        fun open(socket: Socket, key: ByteArray, id: String) = ByteSession(socket).apply {
            val inner = nonce(32)
            val outer = Sealed(key)
            val body = outer.seal(json("CODE" to 1, "API_VERSION" to 2, "BUS_NAME" to "IShareReceiverBytesSession",
                "CLIENT_BUS_NAME" to "IShareSenderBytesSession", "MTU_SIZE" to LIMIT, "TRANS_CAPABILITY" to 0,
                "PKG_NAME" to PACKAGE, "ROUTE_TYPE" to 2, "DEVICE_ID" to id, "BUSINESS_TYPE" to 1, "TRANS_FLAGS" to 2,
                "SESSION_KEY" to Base64.getEncoder().encodeToString(inner)))
            write(little(HEADER + body.size).putInt(MAGIC).putInt(6).put(nonce(8)).putInt(REQUEST).putInt(body.size).put(body))
            val answer = inbox.next(HEADER, 10_000) ?: throw IOException("对方没有打开消息通道")
            outer.parse(answer.copyOfRange(HEADER, answer.size))
            box = Sealed(inner)
        }

        /** Answers the peer that opened the connection. */
        fun accept(socket: Socket, key: ByteArray, id: String) = ByteSession(socket).apply {
            val outer = Sealed(key)
            val request = inbox.next(HEADER, 10_000) ?: throw IOException("对方没有打开消息通道")
            val inner = secret(outer.parse(request.copyOfRange(HEADER, request.size)))
            val body = outer.seal(json("API_VERSION" to 2, "CODE" to 1, "DEVICE_ID" to id, "MTU_SIZE" to LIMIT,
                "PKG_NAME" to PACKAGE, "TRANS_CAPABILITY" to 0))
            write(little(HEADER + body.size).put(request, 0, 16).putInt(REPLY).putInt(body.size).put(body))
            box = Sealed(inner)
        }
    }

    private val inbox = Inbox(socket)
    private lateinit var box: Sealed
    private var sequence = 0

    init { socket.tcpNoDelay = true }

    private fun write(data: ByteBuffer) = socket.getOutputStream().write(data.array())

    fun next(): ByteArray? = inbox.next(16, 0)?.let { box.open(it.copyOfRange(16, it.size)) }

    fun send(data: ByteArray) {
        val body = box.seal(data)
        write(little(16 + body.size).putInt(MAGIC).putInt(++sequence).putInt(0).putInt(body.size).put(body))
    }
}

/** The key a peer chose for one of the connections. */
internal fun secret(values: JSONObject): ByteArray = try {
    Base64.getDecoder().decode(values.getString("SESSION_KEY")).also { require(it.size == 32) }
} catch (e: Exception) {
    throw IOException("对方没有给出有效的通道密钥", e)
}
