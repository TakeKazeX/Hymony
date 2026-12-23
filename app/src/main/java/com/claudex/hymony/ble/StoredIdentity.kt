package com.claudex.hymony.ble

import android.content.Context
import androidx.core.content.edit
import com.claudex.hymony.protocol.Identity
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Kept across restarts: a peer visible only to devices it has shared with looks this device up by its id. */
internal fun storedIdentity(context: Context): Identity {
    val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
    fun read(name: String) = Base64.getDecoder().decode(prefs.getString(name, null)!!)
    if (prefs.contains("id")) {
        val rsa = KeyFactory.getInstance("RSA")
        return Identity(read("id"), read("contact"), KeyPair(
            rsa.generatePublic(X509EncodedKeySpec(read("public"))),
            rsa.generatePrivate(PKCS8EncodedKeySpec(read("private")))))
    }
    return newStoredIdentity(context)
}

/** Replaces the kept identity, so peers see this device as one they have never met. */
internal fun newStoredIdentity(context: Context): Identity {
    val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
    return Identity().also {
        fun text(data: ByteArray) = Base64.getEncoder().encodeToString(data)
        prefs.edit {
            putString("id", text(it.id))
            putString("contact", text(it.contact))
            putString("public", text(it.keys.public.encoded))
            putString("private", text(it.keys.private.encoded))
        }
    }
}
