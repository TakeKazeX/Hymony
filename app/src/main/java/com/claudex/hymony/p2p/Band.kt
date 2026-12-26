package com.claudex.hymony.p2p

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiAvailableChannel
import android.net.wifi.WifiManager
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/** The channel every device supports. */
internal const val BASIC = 2412

/** WifiScanner.WIFI_BAND_5_GHZ_WITH_DFS, which is not public. The system refuses the band without radar channels. */
private const val FIVE_GHZ = 6

/** What a device tells about its Wi-Fi: the 5 GHz channels it can use, and the frequency of its network or 0. */
internal class Band(val channels: Set<Int> = emptySet(), val station: Int = 0) {
    /** One bit per channel, in the order of [known]. */
    val bits get() = known.foldIndexed(0) { index, sum, channel -> if (channel in channels) sum or (1 shl index) else sum }

    /** Staying on the channel of a network that is in use spares the radio from switching back and forth. */
    fun choose(peer: Band): Int {
        val common = known.filter { it in channels && it in peer.channels }
        return listOf(station, peer.station).firstOrNull { it in common } ?: common.firstOrNull() ?: BASIC
    }

    /** The frequency the other device decided on, unless this one cannot open a group there. */
    fun accept(frequency: Int) = frequency.takeIf { it in channels || it in BASIC..2472 } ?: BASIC

    companion object {
        /** The 5 GHz channels without radar, as Huawei Share numbers them. */
        private val known = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165).map { 5000 + 5 * it }

        fun of(bits: Int, station: Int) = Band(known.filterIndexed { index, _ -> bits shr index and 1 == 1 }.toSet(), station)

        /** The system also opens groups on the channel of the network in use, even one it does not list as [allowed]. */
        internal fun usable(allowed: List<Int>, station: Int) = Band((allowed + station).filter(known::contains).toSet(), station)

        @SuppressLint("MissingPermission")
        fun local(context: Context): Band {
            val wifi = context.getSystemService(WifiManager::class.java)
            val allowed = if (SDK_INT >= UPSIDE_DOWN_CAKE) {
                try {
                    wifi.getAllowedChannels(FIVE_GHZ, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO)
                        .map { it.frequencyMhz }
                } catch (_: UnsupportedOperationException) {
                    emptyList()
                }
            } else emptyList()
            @Suppress("DEPRECATION")
            return usable(allowed, wifi.connectionInfo.frequency.coerceAtLeast(0))
        }
    }
}
