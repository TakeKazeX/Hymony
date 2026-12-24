package com.claudex.hymony.ecology

import com.claudex.hymony.protocol.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

internal const val STATUS = 1
internal const val HELLO = 2
internal const val GREETING = 3
internal const val NETWORK = 4
internal const val ROUTE = 5
internal const val KEYS = 6
internal const val OFFER = 7
internal const val PREVIEW = 8
internal const val ADDRESS = 10

// Fields of a status.
internal const val DECISION = 1
internal const val SENDER_CANCEL = 2
internal const val SENDER_CANCELLED = 3
internal const val RECEIVER_CANCEL = 4
internal const val RECEIVER_CANCELLED = 5
internal const val PROGRESS = 8
internal const val RECEIVED = 9
internal const val ALIVE = 16

// What an offer is about.
internal const val FILES = "0"
internal const val FOLDERS = "4"
internal const val TEXT = "8"

internal const val ACCEPT = "user_confirm"
internal const val REJECT = "user_reject"
internal const val PREVIEW_READ = "previewOK"
internal const val EVERYTHING = "dfileRecvPercent#100.000000"

internal typealias Values = Map<Int, ByteArray>

internal fun Values.text(tag: Int) = this[tag]?.decodeToString().orEmpty()

/** The receiver does not want the files. */
internal class Declined : IOException("对方拒绝了接收，或没有设为所有人可见")

private const val KEEP_ALIVE = 5000L

private fun now() = System.nanoTime() / 1_000_000

/** The id in the sharing between ecosystems. HarmonyOS only sends to a device whose id belongs to its public key. */
internal val Identity.ecology get() = fingerprint.copyOf(8)

private val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

/** What two devices tell each other before and while files go over other connections. Used from one thread, except for [cancel]. */
internal class Conversation(val courier: Courier, private val identity: Identity, private val sends: Boolean,
                            val trace: (String) -> Unit) {
    private val hash = HexFormat.of().withUpperCase().formatHex(identity.ecology)
    /** The first bytes of the hash, with each two swapped as they come out of the advertised service ids. */
    val id = hash.lowercase().take(12).chunked(4).joinToString("") { it.drop(2) + it.take(2) }
    /** The key both sides agreed on. */
    lateinit var session: ByteArray
        private set
    private val secured get() = ::session.isInitialized
    val box by lazy { Sealed(session) }
    /** What the peer calls itself, which nothing proves. */
    var peerId = ""
        private set
    /** Hash of the peer's public key, as in the older protocol. Only the owner of that key can read the session key. */
    var peerKey = ""
        private set
    /** The receiver has everything. */
    var received = false
        private set
    /** How many previews the receiver has read. */
    var previews = 0
        private set
    private var spoken = now()
    @Volatile private var cancelled = false

    /** The thread of the conversation tells the peer when it next looks. */
    fun cancel() { cancelled = true }

    // Messages

    fun encode(command: Int, values: List<Pair<Int, ByteArray>>): ByteArray {
        val body = field(command, content(values))
        if (!secured) return message(0, byteArrayOf(), body)
        val salt = nonce(16)
        return message(2, field(1, salt), crypt(Cipher.ENCRYPT_MODE, session, salt, body))
    }

    private fun content(values: List<Pair<Int, ByteArray>>) =
        ByteArrayOutputStream().apply { values.forEach { (tag, value) -> write(field(tag, value)) } }.toByteArray()

    private fun message(protection: Int, header: ByteArray, body: ByteArray) = hash.toByteArray() +
        numbers(1, 101, protection, header.size) + header + numbers(body.size) + body

    private fun crypt(mode: Int, key: ByteArray, salt: ByteArray, data: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, salt))
        doFinal(data)
    }

    fun say(command: Int, vararg values: Pair<Int, ByteArray>) {
        courier.share(encode(command, values.asList()))
        spoken = now()
    }

    fun say(command: Int, tag: Int, text: String) = say(command, tag to text.toByteArray())

    /** Seals a part of the key exchange for the owner of [key]. */
    private fun entrust(key: PublicKey, tag: Int, data: ByteArray) {
        val sealed = Cipher.getInstance("RSA/ECB/OAEPPadding").run {
            init(Cipher.ENCRYPT_MODE, key, OAEP)
            doFinal(field(KEYS, field(tag, data)))
        }
        courier.share(message(3, field(1, nonce(8)), sealed))
        spoken = now()
    }

    fun decode(data: ByteArray): Pair<Int, Values> {
        val source = ByteBuffer.wrap(data)
        peerId = source.block(16).decodeToString().uppercase()
        source.number()
        source.number()
        val protection = source.number()
        val header = source.block().fields()
        val body = source.block()
        val plain = when (protection) {
            0 -> if (secured) throw IOException("对方的消息没有加密") else body
            2 -> crypt(Cipher.DECRYPT_MODE, if (secured) session else throw IOException("对方的消息无法解密"), header.first().second, body)
            else -> Cipher.getInstance("RSA/ECB/OAEPPadding").run {
                init(Cipher.DECRYPT_MODE, identity.keys.private, OAEP)
                doFinal(body)
            }
        }
        val (command, content) = plain.fields().first()
        val values = content.fields().toMap()
        trace("互联<< $command ${values.map { "${it.key}:${it.value.size}" }.joinToString(" ")}")
        return command to values
    }

    /** Ends the transfer if either user wants that, and answers the peer. */
    fun check(command: Int, values: Values) {
        if (command != STATUS) return
        if (DECISION in values && values.text(DECISION) != ACCEPT) throw Declined()
        if (values.text(RECEIVED).endsWith("#100.000000")) received = true
        if (values.text(PROGRESS) == PREVIEW_READ) previews++
        if (!sends && SENDER_CANCEL in values) {
            say(STATUS, SENDER_CANCELLED, "senderCancelACK")
            throw IOException("对方已取消")
        }
        if (sends && RECEIVER_CANCEL in values) {
            say(STATUS, RECEIVER_CANCELLED, "receiverCancelACK")
            throw IOException("对方取消了接收")
        }
    }

    /** To be called often: tells the peer that this device is still there, or that its user gave up. */
    fun attend() {
        if (cancelled) {
            if (secured) say(STATUS, if (sends) SENDER_CANCEL else RECEIVER_CANCEL, if (sends) "senderCancel" else "receiverCancel")
            throw IOException("已取消")
        }
        if (secured && now() - spoken >= KEEP_ALIVE) say(STATUS, ALIVE, "keepAlive")
    }

    private fun next(seconds: Int): Message {
        val deadline = now() + seconds * 1000
        while (now() < deadline) {
            attend()
            courier.next(200)?.let { return it }
        }
        throw IOException("等待对方超时")
    }

    /** The next share message of any kind. */
    fun listen(seconds: Int): Pair<Int, Values> {
        while (true) {
            val message = next(seconds) as? Message.Share ?: continue
            return decode(message.data).also { check(it.first, it.second) }
        }
    }

    fun hear(command: Int, seconds: Int = 10, accept: (Values) -> Boolean = { true }): Values {
        while (true) listen(seconds).let { (heard, values) -> if (heard == command && accept(values)) return values }
    }

    /** Handles what arrived without waiting. */
    fun poll() {
        attend()
        while (true) {
            val message = courier.next(0) ?: return
            if (message is Message.Share) decode(message.data).let { check(it.first, it.second) }
        }
    }

    // Greeting

    /** Exchanges the versions and agrees on the key, as the side that opened the conversation. */
    fun greet() {
        courier.open(id)
        // The Mac app never answers a hello with the version of another major release, and nobody needs one.
        say(HELLO, 1 to byteArrayOf())
        hear(GREETING)
        say(KEYS, 1 to identity.keys.public.encoded)
        val key = meet(hear(KEYS)[2])
        val salt = nonce(16)
        val wrapping = nonce(32)
        entrust(key, 3, salt + wrapping)
        val answer = hear(KEYS)[4] ?: throw IOException("对方没有给出会话密钥")
        session = crypt(Cipher.DECRYPT_MODE, wrapping, salt, answer)
    }

    /** The same as the side that is spoken to. */
    fun welcome(request: JSONObject) {
        courier.answer(id, request)
        hear(HELLO)
        say(GREETING, 1 to byteArrayOf())
        val key = meet(hear(KEYS)[1])
        say(KEYS, 2 to identity.keys.public.encoded)
        val wrapping = hear(KEYS)[3]?.takeIf { it.size == 48 } ?: throw IOException("对方没有给出密钥")
        val secret = nonce(32)
        entrust(key, 4, crypt(Cipher.ENCRYPT_MODE, wrapping.copyOfRange(16, 48), wrapping.copyOf(16), secret))
        session = secret
    }

    private fun meet(encoded: ByteArray?): PublicKey {
        if (encoded == null) throw IOException("对方没有给出公钥")
        peerKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded))
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded))
    }

    // Soft bus

    /** Asks over the soft bus and waits for the reply. */
    fun ask(module: Int, request: JSONObject): JSONObject {
        val sequence = Random.nextLong(1, Long.MAX_VALUE)
        courier.meta(Meta(Meta.CONTROL, module, sequence, 0, box.seal(request)))
        while (true) {
            when (val message = next(10)) {
                is Message.Bus -> if (message.meta.type == Meta.CONTROL && message.meta.sequence == sequence) return box.parse(message.meta.body)
                is Message.Share -> decode(message.data).let { check(it.first, it.second) }
            }
        }
    }

    /** Waits until the peer asks. */
    fun asked(module: Int): Meta {
        while (true) {
            when (val message = next(15)) {
                is Message.Bus -> if (message.meta.type == Meta.CONTROL && message.meta.module == module) return message.meta
                is Message.Share -> decode(message.data).let { check(it.first, it.second) }
            }
        }
    }

    fun reply(request: Meta, values: JSONObject) =
        courier.meta(Meta(Meta.CONTROL, request.module, request.sequence, 1, box.seal(values)))

    /**
     * Both sides introduce themselves to the soft bus. HarmonyOS begins, whichever side it is, and the apps for other systems
     * wait for that, so this side begins when nothing came for [patience] milliseconds.
     */
    fun introduce(patience: Int) {
        val own = Random.nextLong(1, Long.MAX_VALUE)
        fun send(type: Int, sequence: Long) {
            val body = if (type == Meta.ANSWER) "META_DEVICE_INFO_ACK".toByteArray() + 0 else json("DEVICE_NAME" to "Hymony",
                "DEVICE_TYPE_ID" to 20, "META_NODE_ID" to HexFormat.of().formatHex(nonce(32)), "FLAG" to 100).encode()
            courier.meta(Meta(type, 5, sequence, 0, box.seal(body)))
        }
        val started = now()
        var began = false
        var heard = false
        while (now() - started < 15_000) {
            attend()
            if (!heard && !began && now() - started > patience) {
                began = true
                send(Meta.INFO, own)
            }
            when (val message = courier.next(200)) {
                null -> Unit
                is Message.Share -> decode(message.data).let { check(it.first, it.second) }
                is Message.Bus -> {
                    val meta = message.meta
                    heard = true
                    if (began && meta.sequence == own) {
                        if (meta.type == Meta.ANSWER) return
                        if (meta.type == Meta.INFO) send(Meta.ANSWER, own)
                    } else if (meta.type == Meta.INFO) {
                        send(Meta.INFO, meta.sequence)
                    } else if (meta.type == Meta.ANSWER) {
                        return send(Meta.ANSWER, meta.sequence)
                    }
                }
            }
        }
        throw IOException("等待对方超时")
    }
}
