package com.claudex.hymony.p2p

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/** A direct link that belongs to another feature, such as casting. Opening an own one would fail or cut it off. */
@SuppressLint("MissingPermission")
class Occupant(context: Context) {
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val channel by lazy { manager?.initialize(context, context.mainLooper, null) }

    suspend fun present(): Boolean {
        val channel = channel ?: return false
        val name = suspendCancellableCoroutine { done ->
            manager!!.requestGroupInfo(channel) { done.resume(it?.networkName) }
        }
        return name != null && !P2pLink.owns(name)
    }

    /** Ends the link and waits for it to go; false if the system refuses. */
    suspend fun remove(): Boolean {
        val accepted = suspendCancellableCoroutine { done ->
            manager!!.removeGroup(channel!!, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = done.resume(true)
                override fun onFailure(reason: Int) = done.resume(false)
            })
        }
        if (accepted) repeat(15) {
            if (!present()) return true
            delay(200)
        }
        return false
    }
}
