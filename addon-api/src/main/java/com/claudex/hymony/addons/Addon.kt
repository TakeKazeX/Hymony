package com.claudex.hymony.addons

import android.app.Application
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress
import java.util.ServiceLoader

/** A peer discovered on the local network with a reachable TCP port. */
data class LanPeer(val id: String, val name: String, val host: String, val port: Int)

/** Kind of user-visible record shown in the history tab. */
enum class HistoryKind { FILE, TEXT, LINK, CLIPBOARD, DEVICE }

/** A structured transfer or interconnection event for the history tab. */
data class HistoryEvent(
    val id: String,
    val kind: HistoryKind,
    val outgoing: Boolean,
    val peer: String,
    val title: String,
    val detail: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val bytes: Long = 0L,
    val failed: Boolean = false,
    val uri: String? = null,
    val text: String? = null,
    val link: String? = null,
    val targetId: String? = null,
)

/** Placement of an addon entry. */
enum class AddonPlacement { SETTINGS, HUB }

/** High-priority ongoing alert shown as a dialog in foreground or live/island notification in background. */
data class AlertPrompt(
    val id: String,
    val title: String,
    val summary: String,
    val actionLabel: String,
    val badge: String = title.take(4),
    val onAction: () -> Unit,
)

/** Minimal host surface exposed to optional local addon modules. */
interface AddonHost {
    val app: Application
    val deviceName: String
    val lanPeers: StateFlow<List<LanPeer>>
    fun notice(message: String)
    fun log(message: String)
    fun addressTowards(target: InetAddress): InetAddress?
    fun record(event: HistoryEvent) {}
    fun showAlert(alert: AlertPrompt) {}
    fun dismissAlert(id: String) {}
}

/** A settings entry, hub section, or navigable destination provided by an optional addon module. */
data class AddonEntry(
    val id: String,
    val sectionTitle: String,
    val title: String,
    val summary: @Composable () -> String,
    val screen: @Composable (back: () -> Unit) -> Unit,
    val placement: AddonPlacement = AddonPlacement.SETTINGS,
    val hubOrder: Int = 0,
    val hubContent: (@Composable (open: (String) -> Unit) -> Unit)? = null,
    val banner: (@Composable (open: (String) -> Unit) -> Unit)? = null,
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
