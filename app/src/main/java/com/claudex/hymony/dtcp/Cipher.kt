package com.claudex.hymony.dtcp

import com.claudex.hymony.protocol.nonce
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A port of the receiver and the key agreed for what goes through it, which is null if that stays plain. */
class Channel(val port: Int, val key: ByteArray? = null)

/** Wraps every line on the command connection as Huawei Share does. */
internal class CommandCipher(key: ByteArray) {
    private companion object {
        /** The peer reads capital digits only. */
        val HEX: HexFormat = HexFormat.of().withUpperCase()
        val FIELD = Regex("\"(CMD_IV|CMD_CONTENT)\"\\s*:\\s*\"((?:[0-9A-Fa-f]{2})+)\"")
    }

    private val key = SecretKeySpec(key, "AES")

    private fun crypt(mode: Int, iv: ByteArray, data: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, key, GCMParameterSpec(128, iv))
        doFinal(data)
    }

    fun seal(text: String): String {
        val iv = nonce(16)
        val content = crypt(Cipher.ENCRYPT_MODE, iv, text.toByteArray())
        return """{"CMD_IV":"${HEX.formatHex(iv)}","CMD_CONTENT":"${HEX.formatHex(content)}"}"""
    }

    fun open(line: String): String {
        val fields = FIELD.findAll(line).associate { it.groupValues[1] to HEX.parseHex(it.groupValues[2]) }
        val iv = fields["CMD_IV"]
        val content = fields["CMD_CONTENT"]
        if (iv == null || content == null) throw IOException("对方的命令没有加密")
        return try {
            crypt(Cipher.DECRYPT_MODE, iv, content).decodeToString()
        } catch (e: GeneralSecurityException) {
            throw IOException("命令解密失败", e)
        }
    }
}

/** Encrypts the content of DFile data frames, which is followed by its tag and nonce. Headers stay plain. */
internal class BlockCipher(key: ByteArray) {
    companion object {
        private const val TAG = 16
        private const val NONCE = 12
        const val ADDED = TAG + NONCE
        private val AAD = ByteArray(64) { 'A'.code.toByte() }
    }

    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    fun seal(source: ByteBuffer, target: ByteBuffer) {
        val nonce = nonce(NONCE)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, nonce))
        cipher.updateAAD(AAD)
        cipher.doFinal(source, target)
        target.put(nonce)
    }

    fun open(source: ByteArray, offset: Int = 0, length: Int = source.size): ByteArray = try {
        val sealed = length - NONCE
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, source, offset + sealed, NONCE))
        cipher.updateAAD(AAD)
        cipher.doFinal(source, offset, sealed)
    } catch (e: GeneralSecurityException) {
        throw IOException("文件数据解密失败", e)
    }
}
