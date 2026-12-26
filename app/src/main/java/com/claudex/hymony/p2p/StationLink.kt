package com.claudex.hymony.p2p

import android.content.Context
import android.net.*
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
import android.os.Handler
import java.net.Inet4Address
import java.net.InetAddress

private const val JOIN_MILLIS = 20_000

/**
 * Joins the group of another device like any other Wi-Fi network, which the user has to allow. Unlike a direct link,
 * many devices can do so next to their own hotspot.
 */
internal class StationLink(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(context.mainLooper)
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun join(ssid: String, passphrase: String, bssid: String?, frequency: Int,
             joined: (owner: InetAddress, link: String) -> Unit, failed: () -> Unit) {
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase)
        // Together with the name this lets the system remember that the user allowed the network.
        if (bssid != null) specifier.setBssid(MacAddress.fromString(bssid))
        if (frequency > 0 && SDK_INT >= UPSIDE_DOWN_CAKE) specifier.setPreferredChannelsFrequenciesMhz(intArrayOf(frequency))
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier.build()).build()
        val next = object : ConnectivityManager.NetworkCallback() {
            private var ready = false

            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                val owner = link.dhcpServerAddress ?: return
                if (ready || callback !== this || link.linkAddresses.none { it.address is Inet4Address }) return
                ready = true
                // The network is not the default one, so sockets would leave through the mobile network.
                manager.bindProcessToNetwork(network)
                joined(owner, link.interfaceName!!)
            }

            override fun onUnavailable() {
                if (callback === this) failed()
            }
        }
        callback = next
        manager.requestNetwork(request, next, main, JOIN_MILLIS)
    }

    fun leave() {
        val current = callback ?: return
        callback = null
        manager.bindProcessToNetwork(null)
        manager.unregisterNetworkCallback(current)
    }
}
