package com.claudex.hymony.addons

import android.app.Application
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress
import java.util.ServiceLoader

/** A peer discovered on the local network with a reachable TCP port. */
data class LanPeer(val id: String, val name: String, val host: String, val port: Int)

/** Minimal host surface exposed to optional local addon modules. */
interface AddonHost {
    val app: Application
    val deviceName: String
    val lanPeers: StateFlow<List<LanPeer>>
    fun notice(message: String)
    fun log(message: String)
    fun addressTowards(target: InetAddress): InetAddress?
}

/** A settings entry and destination screen provided by an optional addon module. */
data class AddonEntry(
    val id: String,
    val sectionTitle: String,
    val title: String,
    val summary: @Composable () -> String,
    val screen: @Composable (back: () -> Unit) -> Unit,
)

/** Service-loaded entry point for optional local addon modules. */
interface HymonyAddon {
    fun createEntries(host: AddonHost): List<AddonEntry>
}

object AddonRegistry {
    fun load(host: AddonHost): List<AddonEntry> =
        ServiceLoader.load(HymonyAddon::class.java, HymonyAddon::class.java.classLoader)
            .flatMap { it.createEntries(host) }
}
