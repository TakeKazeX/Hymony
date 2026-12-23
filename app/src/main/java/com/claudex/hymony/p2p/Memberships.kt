package com.claudex.hymony.p2p

import android.content.Context
import androidx.core.content.edit

/** The group of another device, and the hardware address this one joined it with. */
internal data class Membership(val ssid: String, val passphrase: String, val frequency: Int, val mac: String) {
    /** How Huawei Share tells whether two devices are in the same group. */
    val mark get() = ssid.sumOf { it.code } % 0x200000

    fun encode() = "$ssid\n$passphrase\n$frequency\n$mac"

    companion object {
        fun decode(text: String): Membership {
            val (ssid, passphrase, frequency, mac) = text.split('\n')
            return Membership(ssid, passphrase, frequency.toInt(), mac)
        }
    }
}

/** Groups of devices that only talk to members they know the address of, by the hash of the device's key. */
internal class Memberships(context: Context) {
    private val prefs = context.getSharedPreferences("groups", Context.MODE_PRIVATE)
    operator fun get(key: String) = prefs.getString(key, null)?.let(Membership::decode)
    operator fun set(key: String, value: Membership) = prefs.edit { putString(key, value.encode()) }
    fun remove(key: String) = prefs.edit { remove(key) }
}
