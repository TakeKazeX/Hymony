package com.claudex.hymony.protocol

import java.io.ByteArrayOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val LIMIT = 2 shl 20
private val random = SecureRandom()
internal fun nonce(size: Int) = ByteArray(size).also(random::nextBytes)
internal fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
internal fun numbers(vararg values: Int): ByteArray = ByteArrayOutputStream().apply {
    for (value in values) {
        require(value in 0..LIMIT)
        var rest = value
        while (rest >= 128) {
            write(rest and 127)
            rest = rest ushr 7
        }
        write(rest or 128)
    }
}.toByteArray()

internal fun ByteBuffer.number(): Int {
    var value = 0
    for (shift in 0..21 step 7) {
        val digit = get().toInt()
        value = value or ((digit and 127) shl shift)
        require(value <= LIMIT)
        if (digit < 0) return value
    }
    errorInvalid()
}

private fun errorInvalid(): Nothing = throw IllegalArgumentException("无效的变长整数")
internal fun ByteBuffer.block(size: Int = number()): ByteArray {
    if (size > remaining()) throw BufferUnderflowException()
    return ByteArray(size).also { get(it) }
}

internal fun field(tag: Int, body: ByteArray) = numbers(tag, body.size) + body
internal fun ByteArray.fields() = buildList {
    val source = ByteBuffer.wrap(this@fields)
    while (source.hasRemaining()) add(source.number() to source.block())
}

internal fun hmac(key: ByteArray, message: ByteArray) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, algorithm))
    doFinal(message)
}

// Nearby bootstrap constants. This layer has no peer authentication.
private val bootstrap = Base64.getDecoder().run {
    val a = decode("AnIqp+OQ+x5omVY49B1a1w==")
    val b = decode("V/a52QXvI4ujFDi+rSKiSA==")
    val c = decode("NMfQ0a8IIxBpA6bascMDnQ==")
    ByteArray(16) { i ->
        (a[(i + 14) % 16].toInt() xor b[(i + 11) % 16].toInt() xor c[i].toInt()).toByte()
    }
}

private fun crypt(mode: Int, data: ByteArray, salt: ByteArray, session: ByteArray?): ByteArray {
    val material = if (salt.size == 8) hmac(bootstrap, salt)
        else hmac(salt.copyOf(8), requireNotNull(session)) + salt
    val split = material.size - 16
    return Cipher.getInstance("AES/CFB/NoPadding").run {
        init(mode, SecretKeySpec(material, 0, split, "AES"), IvParameterSpec(material, split, 16))
        doFinal(data)
    }
}

private fun crc(data: ByteArray, start: Int, end: Int, reflected: Boolean): Int {
    var sum = 0
    for (index in start until end) {
        val octet = data[index].toInt() and 255
        sum = sum xor (if (reflected) octet else octet shl 8)
        repeat(8) {
            sum = if (reflected) (sum ushr 1) xor (if (sum and 1 != 0) 0xa001 else 0)
                else ((sum shl 1) and 65535) xor (if (sum >= 32768) 0x1021 else 0)
        }
    }
    return sum
}

internal class Wire {
    private var tail = byteArrayOf()
    var key: ByteArray? = null
    var first = true

    fun encode(module: Int, data: ByteArray): ByteArray {
        val protection = when {
            key != null -> 2
            first -> 0
            else -> 1
        }
        first = false
        val salt = nonce(8 * protection)
        val header = if (protection == 0) numbers(0) else field(1, salt).let { numbers(it.size) + it }
        val body = if (protection == 0) data else crypt(Cipher.ENCRYPT_MODE, data, salt, key)
        val packet = bytes(127) + numbers(module, protection) + header + numbers(body.size) + body
        val check = crc(packet, 0, packet.size, true)
        return packet + bytes(check, check ushr 8)
    }

    // Dispatch before parsing the next frame. A single TCP read can cross the key exchange.
    fun consume(chunk: ByteArray, deliver: (Int, ByteArray) -> Unit) {
        val input = ByteBuffer.wrap(tail + chunk).order(ByteOrder.LITTLE_ENDIAN)
        while (input.hasRemaining()) {
            val begin = input.position()
            val module: Int
            val body: ByteArray
            try {
                require(input.get().toInt() == 127)
                module = input.number()
                val protection = input.number()
                require(protection in 0..2 && (protection == 2) == (key != null))
                require(protection == 2 || module == 0)
                val salt = if (protection == 0) {
                    require(input.number() == 0)
                    byteArrayOf()
                } else {
                    require(input.number() == 2 + 8 * protection && input.number() == 1)
                    require(input.number() == 8 * protection)
                    input.block(8 * protection)
                }
                val encoded = input.block()
                val end = input.position()
                val checksum = input.short
                require(listOf(true, false).any {
                    val calculated = crc(input.array(), begin, end, it).toShort()
                    calculated == checksum || calculated == java.lang.Short.reverseBytes(checksum)
                }) { "控制帧校验失败" }
                body = if (protection == 0) encoded else crypt(Cipher.DECRYPT_MODE, encoded, salt, key)
            } catch (_: BufferUnderflowException) {
                tail = input.array().copyOfRange(begin, input.limit())
                return
            }
            deliver(module, body)
        }
        tail = byteArrayOf()
    }
}
