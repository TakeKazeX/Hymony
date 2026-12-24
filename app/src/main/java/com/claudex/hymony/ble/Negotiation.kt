package com.claudex.hymony.ble

import com.claudex.hymony.p2p.Band
import com.claudex.hymony.p2p.Membership
import com.claudex.hymony.protocol.*
import java.nio.ByteBuffer

// The messages with which two devices agree on a direct link, before anything uses it.

/** The module that asks for a channel: 1 is the [Request], 2 its [Answer] and 7 confirms the answer. */
internal const val CHANNEL = 4

/** The module that sets up the group: 1 asks for a hardware address, 2 is that address and 3 the [Invitation]. */
internal const val GROUP = 33

/** Reusing a group, the device that asked for the channel sends this [Contact] and then connects. */
internal const val REUSE_REQUEST = 7
/** The other one listens and answers with where it does. */
internal const val REUSE_REPLY = 8

/** The part a device plays in a group. */
internal const val OWNER = 1
internal const val CLIENT = 2

private const val WIFI_DIRECT = 3
/** Precedes the channel in a request that carries more than one number. */
private const val EXTENDED = 101

/** What a device that asks for a channel can do, by the tags of Huawei Share. */
internal class Request(val values: Map<Int, Int>) {
    /** Whether it already owns a group. */
    val owner get() = values[ROLE] == OWNER
    /** The [Membership.mark] of the group it is in. */
    val mark get() = values[MARK]
    /** Whether it can open a group. */
    val opens get() = values[OPENS] != 0
    val band get() = Band.of(values[CHANNELS] ?: 0, values[STATION] ?: 0)

    companion object {
        private const val OPENS = 1
        private const val CHANNELS = 5
        private const val STATION = 7
        private const val ROLE = 9
        private const val MARK = 10
        private const val FREQUENCY = 11

        /** The request of this device, which is in the group [member] if there is one. The peer owns the group unless this one [opens] it. */
        fun encode(band: Band, member: Membership?, opens: Boolean = true): ByteArray {
            val capabilities = numbers(OPENS,if (opens) 1 else 0, 2,1, 3,1, 4,1, 6,1, 12,1, CHANNELS,band.bits, STATION,band.station,
                ROLE,if (member == null) 0 else CLIENT, FREQUENCY,member?.frequency ?: 0, MARK,member?.mark ?: 0,
                16,1, 17,1)
            return numbers(EXTENDED, 0x18aec, WIFI_DIRECT) + field(WIFI_DIRECT, capabilities)
        }

        fun parse(data: ByteArray): Request {
            val source = ByteBuffer.wrap(data)
            val channel = source.number()
            if (channel == EXTENDED) {
                source.number()
                require(source.number() == WIFI_DIRECT)
            } else require(channel == WIFI_DIRECT)
            val body = source.block(source.remaining()).fields().firstOrNull { it.first == WIFI_DIRECT }?.second
            require(body != null)
            return Request(runCatching {
                val pairs = ByteBuffer.wrap(body)
                buildMap { while (pairs.hasRemaining()) put(pairs.number(), pairs.number()) }
            }.getOrDefault(emptyMap()))
        }
    }
}

/** What the device that was asked for a channel says to it. */
internal sealed interface Answer {
    /** It takes the [role] in a group on [frequency], which is 0 when it does not say. Confirmed with the other role. */
    data class Accepted(val role: Int, val frequency: Int) : Answer
    /** Another transfer is running. */
    data object Busy : Answer
    /** Both devices are in the same group already. */
    data object Reuse : Answer
    data class Refused(val channel: Int, val result: Int) : Answer

    fun encode() = when (this) {
        is Accepted -> numbers(WIFI_DIRECT, ACCEPTED) + field(WIFI_DIRECT, bytes(role) + numbers(frequency))
        Busy -> numbers(WIFI_DIRECT, BUSY)
        Reuse -> numbers(WIFI_DIRECT, REUSE) + field(WIFI_DIRECT, bytes(REUSE))
        is Refused -> numbers(channel, result)
    }

    companion object {
        private const val ACCEPTED = 1
        private const val BUSY = 2
        private const val REUSE = 3

        fun parse(data: ByteArray): Answer {
            val source = ByteBuffer.wrap(data)
            val channel = source.number()
            val result = source.number()
            if (result == BUSY) return Busy
            if (channel == WIFI_DIRECT && result == REUSE) return Reuse
            if (channel != WIFI_DIRECT || result != ACCEPTED) return Refused(channel, result)
            require(source.number() == WIFI_DIRECT) { "4/2 通道类型错误" }
            val choice = ByteBuffer.wrap(source.block())
            val role = choice.get().toInt()
            require(role == OWNER || role == CLIENT) { "4/2 未知角色 $role" }
            return Accepted(role, if (choice.hasRemaining()) choice.number() else 0)
        }
    }
}

/** How to join the group of the owner and reach it there. [address] is the one it expects the new member to use. */
internal data class Invitation(val address: String, val ssid: String, val bssid: String, val passphrase: String,
                          val frequency: Int, val port: Int) {
    fun encode() = "$address##$ssid\n$bssid\n$passphrase\n$frequency##version:3##$port".toByteArray()

    /** Leaves out the passphrase, as this ends up in the log. */
    override fun toString() = "address=$address ssid=$ssid bssid=$bssid freq=$frequency port=$port"

    companion object {
        fun parse(data: ByteArray): Invitation? {
            val parts = data.decodeToString().split("##")
            val group = parts.getOrNull(1)?.split('\n').orEmpty()
            val port = parts.getOrNull(3)?.toIntOrNull()
            if (group.size < 4 || port == null || port !in 1..65535) return null
            return Invitation(parts[0], group[0], group[1], group[2], group[3].toIntOrNull() ?: 0, port)
        }
    }
}

/** Where a member of a reused group is: its hardware address, its address, and the port it listens on or 0. */
internal data class Contact(val mac: String, val address: String, val port: Int) {
    override fun toString() = "$mac##$address##$port"
    fun encode() = toString().toByteArray()

    companion object {
        /** Null for anything but an address and a port, such as "busy". */
        fun parse(data: ByteArray): Contact? {
            val parts = data.decodeToString().split("##")
            val address = parts.getOrNull(1)?.takeIf(ipv4::matches) ?: return null
            val port = parts.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
            return Contact(parts[0], address, port)
        }
    }
}

private val ipv4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

/** The address a group owner reserved for this device, or null when it only names itself. */
internal fun reserved(value: String, owner: String) = value.takeIf {
    ipv4.matches(it) && it != owner &&
        it.substringBeforeLast('.') == owner.substringBeforeLast('.') &&
        it.substringAfterLast('.').toInt() in 1..254
}

/** The system picks the hardware address for a Wi-Fi network only when it joins, so the peer gets a made-up one from [id]. */
internal fun stationAddress(id: ByteArray): String {
    val address = id.copyOf()
    address[0] = (address[0].toInt() and 0xfc or 2).toByte()
    return address.joinToString(":") { "%02x".format(it) }
}
