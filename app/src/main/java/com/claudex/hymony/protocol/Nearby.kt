package com.claudex.hymony.protocol

import java.io.ByteArrayOutputStream
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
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

/** HarmonyOS recognizes a device by the same hash in Bluetooth advertisements and in the network, or lists it twice. */
internal class Identity(
    val contact: ByteArray = nonce(7),
    val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
) {
    val fingerprint = keys.public.encoded.let { hmac(it.copyOf(16), it).copyOf(20) }
    /** In the network, devices of other systems only get files when their hash belongs to their key. */
    val hash = fingerprint.copyOf(8)
    val id = hash.copyOf(6)
    val summary = HexFormat.of().withUpperCase().formatHex(id).toByteArray()
}

private fun Key.envelope(data: ByteArray) = Cipher.getInstance("RSA/ECB/OAEPPadding").run {
    val spec = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
    init(if (this@envelope is PublicKey) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, this@envelope, spec)
    doFinal(data)
}

private fun ByteArray.wrapSession(mode: Int, content: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
    init(mode, SecretKeySpec(this@wrapSession, 16, 32, "AES"), GCMParameterSpec(128, this@wrapSession, 0, 16))
    doFinal(content)
}

internal class Nearby(
    private val identity: Identity,
    private val write: (ByteArray) -> Unit,
    private val ready: () -> Unit,
    private val command: (Int, Int, ByteArray) -> Unit,
    private val trace: (String) -> Unit = {}
) {
    private val wire = Wire()
    private val versions = bytes(1, 2, 3, 4, 5)
    var peerVersion = 0
        private set
    private var summaryReceived = false
    /**
     * What the peer calls itself, which nothing proves: its summary, and the start of its device hash. Harmony 7
     * advertises the hash, which differs from the summary.
     */
    val peerIds = linkedSetOf<String>()
    /** Hash of the peer's public key. Only the owner of that key can follow the session once it is encrypted. */
    var peerKey = ""
        private set
    private var checked = false
    private var agreed = false
    private var peer: PublicKey? = null
    private var challenge: ByteArray? = null

    fun begin(version: Int = 4, encryptCheck: Int = 2, nullTerminated: Boolean = false, encrypted: Boolean = false) {
        if (encrypted) wire.first = false
        val summary = if (nullTerminated) identity.summary + bytes(0) else identity.summary
        val frame = wire.encode(0, field(1, bytes(version)) + field(3, summary) + field(5, bytes(encryptCheck)))
        trace("CCMP>> begin v$version ec=$encryptCheck nt=$nullTerminated enc=$encrypted len=${frame.size}")
        write(frame)
    }

    fun send(module: Int, tag: Int, data: ByteArray = byteArrayOf()) {
        check(wire.key != null)
        write(wire.encode(module, field(tag, data)))
    }

    fun receive(chunk: ByteArray) = wire.consume(chunk) { module, data ->
        trace("CCMP<< mod=$module len=${data.size} key=${wire.key != null}")
        if (module == 0 && wire.key == null) negotiate(data)
        else if (wire.key != null) data.fields().forEach { (tag, value) -> command(module, tag, value) }
    }

    private fun negotiate(data: ByteArray) {
        val reply = ByteArrayOutputStream()
        fun answer(tag: Int, payload: ByteArray) = reply.write(field(tag, payload))
        var secret: ByteArray? = null
        for ((tag, value) in data.fields()) {
            trace("CCMP<< tlv tag=$tag len=${value.size} ver=$peerVersion")
            when (tag) {
                1, 2 -> {
                    require(value.size == 1)
                    peerVersion = value.first().toInt() and 255
                    if (tag == 1) answer(2, bytes(4))
                }
                3, 4 -> {
                    summaryReceived = value.isNotEmpty()
                    peerIds += value.decodeToString().take(12).uppercase()
                    if (tag == 3) answer(4, identity.summary)
                }
                5, 6 -> {
                    if (tag == 5) answer(6, value)
                    else if (!checked) answer(11, versions)
                    checked = true
                }
                11, 12 -> {
                    require(4.toByte() in value) { "对方不支持 CCMP 4" }
                    agreed = true
                    if (tag == 11) answer(12, versions) else answer(9, identity.keys.public.encoded)
                }
                9, 10 -> {
                    require(agreed && peer == null)
                    val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(value))
                    peer = publicKey
                    peerKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
                    if (tag == 9) answer(10, identity.keys.public.encoded)
                    else {
                        val request = nonce(if (peerVersion > 4) 48 else 16)
                        challenge = request
                        answer(13, publicKey.envelope(request))
                    }
                }
                13 -> {
                    val target = requireNotNull(peer)
                    require(challenge == null && secret == null)
                    val request = identity.keys.private.envelope(value)
                    require(request.size == 16 || request.size == 48)
                    secret = nonce(32)
                    val response = if (request.size == 16) secret + request
                        else request.wrapSession(Cipher.ENCRYPT_MODE, secret)
                    answer(14, target.envelope(response))
                }
                14 -> {
                    val request = requireNotNull(challenge)
                    val response = identity.keys.private.envelope(value)
                    require(secret == null) { "tag14 duplicate secret" }
                    secret = if (request.size == 48) {
                        when {
                            response.size == 48 -> request.wrapSession(Cipher.DECRYPT_MODE, response)
                            response.size == 80 && MessageDigest.isEqual(request, response.copyOfRange(32, 80)) -> {
                                trace("CCMP<< tag14 echo-tail80")
                                response.copyOf(32)
                            }
                            response.size == 80 && MessageDigest.isEqual(request, response.copyOfRange(0, 48)) -> {
                                trace("CCMP<< tag14 echo-head80")
                                response.copyOfRange(48, 80)
                            }
                            response.size > 48 -> try {
                                request.wrapSession(Cipher.DECRYPT_MODE, response).also {
                                    trace("CCMP<< tag14 gcm-full resp=${response.size} plain=${it.size}")
                                }.copyOf(32)
                            } catch (e: Exception) {
                                trace("CCMP<< tag14 gcm-full failed: ${e.javaClass.simpleName}, trying prefix48")
                                request.wrapSession(Cipher.DECRYPT_MODE, response.copyOf(48)).also {
                                    trace("CCMP<< tag14 gcm-prefix48 resp=${response.size} plain=${it.size}")
                                }
                            }
                            else -> throw IllegalArgumentException("tag14 resp=${response.size} req=${request.size} ver=$peerVersion")
                        }
                    } else {
                        require(response.size == 48 && MessageDigest.isEqual(request, response.copyOfRange(32, 48))) {
                            "tag14 v4 mismatch resp=${response.size}"
                        }
                        response.copyOf(32)
                    }
                }
                // HML link reuse. Leaving it unanswered selects Wi-Fi Direct; "RecWifiDisable"
                // would make the peer ask this device to turn on Wi-Fi (4/8) instead.
                16 -> {
                    val hash = value.decodeToString().substringBefore("&&")
                    if (hash.length == 64) peerIds += hash.take(12).uppercase()
                }
            }
        }
        if (reply.size() > 0) {
            trace("CCMP>> reply len=${reply.size()}")
            write(wire.encode(0, reply.toByteArray()))
        }
        if (secret != null) {
            require(peerVersion >= 4 && agreed && checked && summaryReceived)
            wire.key = secret
            ready()
        }
    }
}
