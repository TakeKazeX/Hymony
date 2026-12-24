package com.claudex.hymony.ecology

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import com.claudex.hymony.DeviceType
import com.claudex.hymony.Journal
import com.claudex.hymony.protocol.Identity
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val INTERVAL = 1000L

/**
 * Finds devices in the networks this one is in, which include its own hotspot, and lets them find and reach it.
 * The functions are called on the main thread, and so is [found].
 */
internal class Neighborhood(context: Context, private val host: Host) {
    interface Host {
        val identity: Identity
        val name: String
        val type: DeviceType
        /** Whether the device [id], which may run [harmony], gets to find this one. */
        fun shows(id: String, harmony: Boolean): Boolean
        fun found(neighbor: Neighbor)
        /** A device wants to send something. The [socket] is for whoever takes the call. */
        fun called(socket: Socket, courier: Courier, request: JSONObject)
    }

    private val main = Handler(context.mainLooper)
    private val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("neighbors")
        .apply { setReferenceCounted(false) }
    private var link: Link? = null

    /** Looks for devices while it [searches] and answers them while it is [open] for them. */
    fun update(searches: Boolean, open: Boolean) {
        if (link?.let { it.searches == searches && it.open == open } == true) return
        link?.close()
        link = null
        if (searches || open) {
            lock.acquire()
            link = try {
                Link(searches, open)
            } catch (e: IOException) {
                Journal.w("无法使用局域网发现", e)
                null
            }
        } else if (lock.isHeld) lock.release()
    }

    private inner class Link(val searches: Boolean, val open: Boolean) {
        private val datagrams = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            try {
                bind(InetSocketAddress(Discovery.PORT))
            } catch (e: IOException) {
                close()
                throw e
            }
        }
        private val listener = if (open) ServerSocket(0) else null
        private val port = listener?.localPort ?: 0
        private val sender: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        private var number = (0..0xffff).random()

        init {
            thread(name = "Neighbors") { read() }
            if (listener != null) thread(name = "Ecology listener") { accept(listener) }
            if (searches) sender.scheduleWithFixedDelay(::search, 0, INTERVAL, TimeUnit.MILLISECONDS)
            Journal.i("局域网发现: 搜索=$searches 可见=$open")
        }

        fun close() {
            datagrams.close()
            listener?.close()
            sender.shutdownNow()
        }

        private fun send(data: ByteArray, target: InetAddress) = try {
            datagrams.send(DatagramPacket(data, data.size, target, Discovery.PORT))
        } catch (_: IOException) {
            // Networks come and go; the next search finds out.
        }

        private fun announce(own: InetAddress, target: InetAddress, answers: Boolean, foreign: Boolean, port: Int) {
            number = (number + 1) and 0xffff
            send(Discovery.encode(host.identity, host.name, host.type, own.hostAddress!!, target.hostAddress!!, port, number,
                answers, foreign), target)
        }

        /** HarmonyOS answers a search while everyone may see it. Only those who look for receivers search themselves. */
        private fun search() = networks().forEach { announce(it.address, it.broadcast, answers = false, foreign = false, port = 0) }

        private fun read() {
            val packet = DatagramPacket(ByteArray(8192), 8192)
            while (true) {
                packet.length = packet.data.size
                try {
                    datagrams.receive(packet)
                } catch (_: IOException) {
                    if (datagrams.isClosed) return
                    continue
                }
                val data = packet.data.copyOf(packet.length)
                val source = packet.address as? Inet4Address ?: continue
                try {
                    sender.execute { hear(data, source) }
                } catch (_: RejectedExecutionException) {
                    return
                }
            }
        }

        private fun hear(data: ByteArray, source: Inet4Address) {
            val network = networks().firstOrNull { it.reaches(source) }
            if (network == null || network.address == source) return
            Discovery.confirmation(data)?.let { send(it, source) }
            val heard = Discovery.parse(data, source) ?: return
            if (open && heard.searches && host.shows(heard.neighbor.id, !heard.foreign))
                announce(network.address, source, answers = true, foreign = heard.foreign, port)
            if (heard.neighbor.port > 0 && searches) main.post { if (link === this) host.found(heard.neighbor) }
        }

        private fun accept(listener: ServerSocket) {
            while (true) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    if (listener.isClosed) return
                    continue
                }
                thread(name = "Ecology greeting") { greet(socket) }
            }
        }

        /** The Mac app also connects to look for a shared clipboard, which is none of our business. */
        private fun greet(socket: Socket) = try {
            val courier = Courier(socket)
            val request = courier.handshake()
            if (request.optString("DST_BUS_NAME") == BUS) host.called(socket, courier, request) else socket.close()
        } catch (e: Exception) {
            Journal.i("局域网连接无效: ${e.javaClass.simpleName}")
            socket.close()
        }
    }
}

/** The networks of this device that have other devices in them, without direct links and mobile data. */
private fun networks(): List<InterfaceAddress> = try {
    NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("p2p") && !it.name.startsWith("rmnet") }
        .flatMap { it.interfaceAddresses }.filter { it.address is Inet4Address && it.broadcast != null }.toList()
} catch (_: IOException) {
    emptyList()
}

private fun InterfaceAddress.reaches(other: InetAddress): Boolean {
    fun bits(address: InetAddress) = java.nio.ByteBuffer.wrap(address.address).int
    val mask = if (networkPrefixLength.toInt() == 0) 0 else -1 shl (32 - networkPrefixLength)
    return bits(address) and mask == bits(other) and mask
}

/** The address of this device in the network that [target] is in, or null if they share none. */
internal fun addressTowards(target: InetAddress) = networks().firstOrNull { it.reaches(target) }?.address
