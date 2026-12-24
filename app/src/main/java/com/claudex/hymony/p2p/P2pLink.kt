package com.claudex.hymony.p2p

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import com.claudex.hymony.Journal
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.function.Consumer

@SuppressLint("MissingPermission")
class P2pLink(private val context: Context, private val addresses: AddressResolver, private val listener: Listener) {
    fun interface AddressResolver {
        fun resolve(group: String, result: Consumer<String?>)
    }
    interface Listener {
        fun onGroupReady(group: GroupInfo, owner: InetAddress)
        fun onJoined(owner: InetAddress, link: String)
        fun onFailure(reason: String)
    }
    class GroupInfo(@JvmField val ssid: String, @JvmField val passphrase: String,
                    @JvmField val bssid: String, @JvmField val frequency: Int)

    private val main = Handler(context.mainLooper)
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val channel = manager?.initialize(context, context.mainLooper) {
        if (requested != null) listener.onFailure("无线直连服务已断开")
    }
    private val station = StationLink(context)
    private var requested: String? = null
        set(value) {
            field = value?.also(own::add)
        }
    private var probe: ((String) -> Unit)? = null
    /** Whether a connection was asked for that has not come about yet. */
    private var joining = false

    /** Many devices cannot keep a hotspot and a direct link at once, as Huawei Share also tells its users. */
    private fun explain(failure: String, reason: Int? = null) = when {
        hotspot(context) -> "请关闭个人热点后再试"
        reason == WifiP2pManager.BUSY -> "无线直连正被其他功能占用，请稍后再试"
        reason == WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持无线直连"
        reason != null -> "$failure（$reason）"
        else -> failure
    }

    /** The address can only be read while a group exists, so this opens one for a moment. */
    fun readAddress(result: (String) -> Unit) {
        probe = result
        createGroup(BASIC)
    }

    /** Opens the group on the [BASIC] channel when [frequency] does not work. */
    fun createGroup(frequency: Int) {
        if (manager == null || channel == null) return listener.onFailure("设备不支持无线直连")
        val name = "DIRECT-" + UUID.randomUUID().toString().take(8)
        requested = name
        val config = WifiP2pConfig.Builder().setNetworkName(name)
            .setPassphrase(UUID.randomUUID().toString().replace("-", "").take(16))
            .setGroupOperatingFrequency(frequency).build()
        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (requested == name) awaitOwner(name, 30) else removeOwned(name)
            }
            override fun onFailure(reason: Int) {
                if (requested != name) return
                if (frequency == BASIC) return listener.onFailure(explain("创建无线直连组失败，请检查 WLAN 和定位", reason))
                Journal.i("无法在 $frequency MHz 建组（$reason），改用 $BASIC MHz")
                createGroup(BASIC)
            }
        })
    }

    private fun awaitOwner(name: String, attempts: Int) {
        if (requested != name) return
        if (attempts == 0) return listener.onFailure(explain("等待无线直连超时"))
        manager!!.requestConnectionInfo(channel) { info ->
            if (requested != name) return@requestConnectionInfo
            manager.requestGroupInfo(channel) { group ->
                if (requested != name) return@requestGroupInfo
                if (group?.networkName != name || !group.isGroupOwner || info?.groupOwnerAddress == null || !info.isGroupOwner) {
                    main.postDelayed({ awaitOwner(name, attempts - 1) }, 200)
                    return@requestGroupInfo
                }
                fun ready(mac: String?) {
                    if (requested != name) return
                    if (!valid(mac)) return listener.onFailure("无法读取直连地址，请到设置中检查直连授权")
                    val probing = probe
                    if (probing != null) {
                        probe = null
                        requested = null
                        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() = probing(mac!!)
                            override fun onFailure(reason: Int) = listener.onFailure(explain("无线直连正忙，请重试", reason))
                        })
                        return
                    }
                    listener.onGroupReady(GroupInfo(name, group.passphrase, mac!!, group.frequency), info.groupOwnerAddress)
                }
                val address = group.owner?.deviceAddress?.takeIf(::valid) ?: linkAddress(group.`interface`)
                when {
                    address != null -> {
                        Journal.i("直连地址无需特权")
                        ready(address)
                    }
                    attempts > 20 -> main.postDelayed({ awaitOwner(name, attempts - 1) }, 200)
                    else -> addresses.resolve(name) { ready(it) }
                }
            }
        }
    }

    /** Joins a group next to the hotspot of this device, where a direct link cannot be. */
    fun joinAsStation(ssid: String, passphrase: String, bssid: String, frequency: Int) {
        if (!context.getSystemService(WifiManager::class.java).isWifiEnabled)
            return listener.onFailure("请打开 WLAN 后再试，个人热点可以保持开启")
        station.join(ssid, passphrase, bssid.takeIf(::valid), frequency, { owner, link ->
            listener.onJoined(owner, link)
        }) { listener.onFailure("没有加入对方的网络，请在弹出提示时尽快允许，或关闭个人热点后再试") }
    }

    fun joinGroup(ssid: String, passphrase: String, frequency: Int) {
        if (manager == null || channel == null) return listener.onFailure("设备不支持无线直连")
        requested = ssid
        // The system refuses to connect to a group this device is still in.
        manager.requestGroupInfo(channel) { group ->
            if (requested != ssid) return@requestGroupInfo
            if (group?.networkName == ssid) awaitClient(ssid, 50) else connect(ssid, passphrase, frequency)
        }
    }

    private fun connect(ssid: String, passphrase: String, frequency: Int) {
        val builder = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(passphrase)
        if (frequency > 0) builder.setGroupOperatingFrequency(frequency)
        joining = true
        manager!!.connect(channel!!, builder.build(), object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (requested == ssid) awaitClient(ssid, 50)
            }
            override fun onFailure(reason: Int) {
                joining = false
                if (requested == ssid) listener.onFailure(explain("加入对方直连组失败", reason))
            }
        })
    }

    private fun awaitClient(name: String, attempts: Int) {
        if (requested != name) return
        if (attempts == 0) return listener.onFailure(explain("等待加入直连组超时"))
        manager!!.requestConnectionInfo(channel) { info ->
            if (requested != name) return@requestConnectionInfo
            manager.requestGroupInfo(channel) { group ->
                if (requested != name) return@requestGroupInfo
                if (info?.groupFormed == true && info.groupOwnerAddress != null && group?.networkName == name) {
                    joining = false
                    listener.onJoined(info.groupOwnerAddress, group.`interface`)
                } else {
                    main.postDelayed({ awaitClient(name, attempts - 1) }, 200)
                }
            }
        }
    }

    private fun removeOwned(name: String) {
        manager!!.requestGroupInfo(channel) { group ->
            if (group?.networkName == name) manager.removeGroup(channel, null)
        }
    }

    fun removeGroup() {
        station.leave()
        val name = requested ?: return
        requested = null
        if (joining) {
            joining = false
            // There is no group to remove yet, and it would stay once it came about.
            manager!!.cancelConnect(channel, null)
        }
        removeOwned(name)
    }

    companion object {
        private val own = mutableSetOf<String>()
        /** Whether the group [name] was opened or joined here; it may take a moment to go. */
        fun owns(name: String) = name in own
        /** Apps cannot read the hardware address, but the link-local IPv6 address is made from it (EUI-64). */
        private fun linkAddress(name: String): String? = NetworkInterface.getByName(name)?.inetAddresses?.asSequence()
            ?.filterIsInstance<Inet6Address>()?.filter { it.isLinkLocalAddress }
            ?.firstNotNullOfOrNull { hardwareAddress(it.address) }

        internal fun hardwareAddress(ip: ByteArray): String? {
            if (ip[11] != 0xff.toByte() || ip[12] != 0xfe.toByte()) return null
            val mac = byteArrayOf((ip[8].toInt() xor 2).toByte(), ip[9], ip[10], ip[13], ip[14], ip[15])
            return mac.joinToString(":") { "%02x".format(it) }.takeIf(::valid)
        }

        private val hardware = Regex("(?i)[0-9a-f][02468ace](:[0-9a-f]{2}){5}")
        fun valid(value: String?) = value != null && hardware.matches(value) &&
            value != "02:00:00:00:00:00" && value != "00:00:00:00:00:00"
    }
}

/** A system API that any app may call. Android 17 no longer tells apps by a sticky broadcast. */
internal fun hotspot(context: Context) = WifiManager::class.java.getMethod("isWifiApEnabled")
    .invoke(context.getSystemService(WifiManager::class.java)) as Boolean
