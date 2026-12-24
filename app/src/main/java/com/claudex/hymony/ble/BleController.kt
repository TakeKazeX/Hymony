@file:Suppress("MissingPermission")
package com.claudex.hymony.ble

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.*
import com.claudex.hymony.DeviceType
import com.claudex.hymony.Journal
import com.claudex.hymony.Peer
import com.claudex.hymony.dtcp.*
import com.claudex.hymony.ecology.*
import com.claudex.hymony.p2p.*
import com.claudex.hymony.protocol.*
import org.json.JSONObject
import java.net.Socket

/** How long a known device that looks for receivers keeps finding this one after it was last heard. */
private const val ANSWER_MILLIS = 60_000L
/** A direct link takes ten seconds to open but is then up to ten times faster than a network, so it is for more than this. */
private const val NETWORK_LIMIT = 30_000_000L

internal class BleController(
    private val context: Context,
    private var identity: Identity,
    private var type: DeviceType,
    addresses: P2pLink.AddressResolver,
    /** Gives the network interface an address, and tells whether that was possible. */
    assignAddress: (String, String) -> Boolean,
    /** Whether [assignAddress] works. */
    canAssign: () -> Boolean,
    private val callback: DtcpReceiver.Callback,
    private val update: (List<Peer>) -> Unit
) {
    private val main = Handler(context.mainLooper)
    private val adapter = context.getSystemService(BluetoothManager::class.java)!!.adapter
    private val share = ParcelUuid(uuid("fe35"))
    private val range = ParcelUuid(uuid("fdee"))
    var name = ""
    /** The picture senders get to see, or empty. */
    var avatar = byteArrayOf()
    /** Whether both devices agree on the channel of the group, instead of always using the basic one. */
    var tuned = false
    private var host: Peripheral? = null
    private var advertisingSet: AdvertisingSet? = null
    private var advertisingCallback: AdvertisingSetCallback? = null
    private var showSecurity = false
    private var scanner: ScanCallback? = null
    val isScanning get() = scanner != null
    private val isOpen get() = host != null
    /** The only devices that may find and reach this one, or null for everyone. */
    private var audience: Set<String>? = null
    private var listener: ScanCallback? = null
    private var answering = false
    private val isAdvertising get() = isOpen && (audience == null || answering)
    /** The ids and the key hash of the device in the latest session. */
    @Volatile var partner = emptySet<String>() to ""
        private set
    private data class Seen(val peer: Peer, val device: BluetoothDevice, val time: Long)
    private val found = linkedMapOf<String, Seen>()
    private data class Near(val neighbor: Neighbor, val time: Long)
    /** Devices in the same network by the ids they have there, which may be others than in [found]. */
    private val near = linkedMapOf<String, Near>()
    /** The ids in the network that belong to addresses, as devices advertise both in turn. */
    private val aliases = HashMap<String, String>()
    private var active: Session? = null
    val isIdle get() = active == null

    private val exchanges = object : Exchange.Host {
        override var active by this@BleController::active
        override val identity get() = this@BleController.identity
        override val name get() = this@BleController.name
        override val avatar get() = this@BleController.avatar
        override val tuned get() = this@BleController.tuned
        override val addresses = addresses
        override val memberships = Memberships(context)
        override val callback = this@BleController.callback
        override val assignable get() = canAssign()
        override fun assign(link: String, address: String) = assignAddress(link, address)
        override fun admits(ids: Set<String>) = this@BleController.admits(ids)
        override fun met(ids: Set<String>, key: String) { partner = ids to key }
    }

    private val neighborhood = Neighborhood(context, object : Neighborhood.Host {
        override val identity get() = this@BleController.identity
        override val name get() = this@BleController.name
        override val type get() = this@BleController.type
        override fun shows(id: String) = isOpen && admits(setOf(id.uppercase()))
        override fun found(neighbor: Neighbor) {
            near[neighbor.id] = Near(neighbor, SystemClock.elapsedRealtime())
            publish()
        }
        override fun called(socket: Socket, courier: Courier, request: JSONObject) {
            main.post {
                if (active != null || !isOpen) {
                    Journal.i("传输进行中，拒绝局域网连接")
                    return@post socket.close()
                }
                LanExchange(context, exchanges).also { active = it }.receive(socket, courier, request)
            }
        }
    })

    private fun admits(ids: Set<String>) = audience?.let { ids.any(it::contains) } ?: true

    interface Outgoing {
        /** The picture of the receiver, empty when it has none. */
        fun onAvatar(data: ByteArray)
        fun onWaiting()
        fun onProgress(bytes: Long)
        fun onFinished(error: String?)
    }

    private var published = emptyList<Peer>()

    /** Where the device [id] is in the network. */
    private fun neighbor(id: String) = (near[id] ?: found[id]?.device?.address?.let(aliases::get)?.let(near::get))?.neighbor

    private fun publish() {
        val known = found.keys + found.values.mapNotNull { aliases[it.device.address] }
        val all = found.values.map { it.peer } +
            near.values.map { it.neighbor }.filter { it.id !in known }.map { Peer(it.id, it.name, it.type) }
        // New devices go to the end, so that none moves while the user taps it, also not when Bluetooth finds it after the network.
        val peers = all.sortedBy { peer ->
            val alias = found[peer.id]?.let { aliases[it.device.address] }
            published.indexOfFirst { it.id == peer.id || it.id == alias }.takeIf { it >= 0 } ?: published.size
        }
        if (peers == published) return
        published = peers
        update(peers)
    }

    private fun observe(result: ScanResult) {
        if (!result.isConnectable) return
        val record = result.scanRecord ?: return
        // The search for receivers hears more than the quiet scan in [listen], so an open app answers at once.
        hear(record)
        val services = record.serviceUuids.orEmpty().map { (it.uuid.mostSignificantBits ushr 32).toInt() }
        val primary = record.getManufacturerSpecificData(0x27d) ?: record.getManufacturerSpecificData(0x9c6)
        primary?.let(Radio::ecology)?.let { id ->
            if (aliases.put(result.device.address, id) != id) publish()
        }
        val beacon = primary?.let { Radio.parse(it, record.getServiceData(share), services) }
            ?: record.getServiceData(range)?.let(Radio::compact)
            ?: Radio.apple(services, record.deviceName)
            ?: return
        val last = found[beacon.id]
        val label = beacon.name ?: last?.peer?.name ?: "鸿蒙 Harmony ${beacon.type?.label ?: "设备"} · ${beacon.id.takeLast(4)}"
        // The exact type comes with the name.
        val peer = Peer(beacon.id, label, if (beacon.name == null) last?.peer?.type ?: beacon.type else beacon.type)
        found[peer.id] = Seen(peer, result.device, SystemClock.elapsedRealtime())
        if (peer != last?.peer) publish()
    }

    private val expire = object : Runnable {
        override fun run() {
            val cutoff = SystemClock.elapsedRealtime() - 10000
            found.values.removeAll { it.time < cutoff }
            near.values.removeAll { it.time < cutoff }
            publish()
            main.postDelayed(this, 1500)
        }
    }

    private fun endScan() {
        scanner?.let { adapter.bluetoothLeScanner?.stopScan(it) }
        scanner = null
        main.removeCallbacks(expire)
        found.clear()
        near.clear()
        aliases.clear()
        publish()
    }

    fun stopScan() {
        if (!isScanning) return
        endScan()
        broadcast()
    }

    fun startScan() {
        if (isScanning) return
        val radio = adapter.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (adapter.isLeExtendedAdvertisingSupported) settings.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        val listener = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                if (scanner === this) observe(result)
            }
            override fun onScanFailed(errorCode: Int) {
                if (scanner !== this) return
                stopScan()
                callback.onLog("搜索设备失败（$errorCode），请重新打开蓝牙")
            }
        }
        scanner = listener
        radio.startScan(emptyList(), settings.build(), listener)
        main.post(expire)
        broadcast()
    }

    private val flip = object : Runnable {
        override fun run() {
            val set = advertisingSet ?: return
            if (!isAdvertising) return
            showSecurity = !showSecurity
            val (primary, response) = advFrame(showSecurity)
            set.setAdvertisingData(primary)
            set.setScanResponseData(response)
            main.postDelayed(this, 350)
        }
    }

    private fun advFrame(security: Boolean): Pair<AdvertiseData, AdvertiseData> = if (security) {
        AdvertiseData.Builder().addManufacturerData(0x27d, Radio.security(identity)).build() to
            AdvertiseData.Builder().addServiceData(share, Radio.special(identity)).build()
    } else {
        AdvertiseData.Builder().addManufacturerData(0x27d, Radio.announce(identity, type, isScanning, isAdvertising)).build() to
            AdvertiseData.Builder().addServiceData(share, Radio.response(Radio.label(name, type), avatar.isNotEmpty()))
                .apply { Radio.mark(type)?.let { addServiceUuid(ParcelUuid(uuid("%04x".format(it)))) } }.build()
    }

    fun present(identity: Identity, type: DeviceType) {
        this.identity = identity
        this.type = type
        broadcast()
    }

    private fun stopBroadcast() {
        main.removeCallbacks(flip)
        advertisingCallback?.let { adapter.bluetoothLeAdvertiser?.stopAdvertisingSet(it) }
        advertisingCallback = null
        advertisingSet = null
        showSecurity = false
    }

    private fun broadcast() {
        neighborhood.update(isScanning, isOpen)
        val radio = adapter.bluetoothLeAdvertiser
        stopBroadcast()
        if (!isAdvertising) return
        if (radio == null) return failed(-1)
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                main.post {
                    if (advertisingCallback !== this) return@post
                    if (status != ADVERTISE_SUCCESS || set == null) return@post failed(status)
                    advertisingSet = set
                    if (isAdvertising) main.postDelayed(flip, 350)
                }
            }
        }
        advertisingCallback = callback
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val (primary, response) = advFrame(false)
        radio.startAdvertisingSet(params, primary, response, null, null, callback)
    }

    private fun failed(code: Int) {
        stopBroadcast()
        endScan()
        silence()
        host?.close()
        host = null
        neighborhood.update(searches = false, open = false)
        callback.onLog("无法让附近设备发现本机（$code），请重新打开蓝牙")
    }

    private fun welcome(hangUp: () -> Unit): Endpoint =
        if (active == null) Exchange(context, exchanges, hangUp = hangUp).also { active = it } else Busy(hangUp)

    /** Tells a device that a transfer is running already, which its user would otherwise see as a failed connection. */
    private inner class Busy(private val hangUp: () -> Unit) : Endpoint {
        private lateinit var channel: Nearby
        private val end = Runnable(hangUp)
        init { main.postDelayed(end, 10000) }

        override fun connected(send: (ByteArray) -> Unit) {
            channel = Nearby(identity, send, ::ready, ::handle)
        }
        private fun ready() {
            if (!admits(channel.peerIds)) close(0)
        }
        private fun handle(module: Int, tag: Int, data: ByteArray) {
            if (module != CHANNEL || tag != 1) return
            Journal.i("传输进行中，回复忙碌")
            channel.send(CHANNEL, 2, Answer.Busy.encode())
            close(2000)
        }
        private fun close(delay: Long) {
            main.removeCallbacks(end)
            main.postDelayed(end, delay)
        }
        override fun received(value: ByteArray) {
            try {
                channel.receive(value)
            } catch (e: Exception) {
                Journal.w("忙碌时握手失败", e)
                close(0)
            }
        }
        override fun disconnected(reason: String) = main.removeCallbacks(end)
    }

    /** Everyone finds this device, or with [only] just those devices, and only while they look for receivers. */
    fun advertiseVisible(only: Set<String>?) {
        if (isOpen && audience == only) return
        if (!isOpen) {
            val server = Peripheral(context, ::welcome, ::failed)
            if (!server.open(context)) return server.close()
            host = server
        }
        audience = only
        silence()
        if (!only.isNullOrEmpty()) listen()
        broadcast()
    }

    private val silent = Runnable {
        Journal.i("分享过的设备不再寻找，停止广播")
        answering = false
        broadcast()
    }

    private fun silence() {
        listener?.let { adapter.bluetoothLeScanner?.stopScan(it) }
        listener = null
        main.removeCallbacks(silent)
        answering = false
    }

    /** Waits for known devices. The filters let the scan go on while the screen is off. */
    private fun listen() {
        val radio = adapter.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setManufacturerData(0x27d, Radio.search, Radio.searchMask).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        val ear = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                if (listener === this) result.scanRecord?.let(::hear)
            }
            override fun onScanFailed(errorCode: Int) {
                if (listener !== this) return
                listener = null
                callback.onLog("无法等待分享过的设备（$errorCode），请重新打开蓝牙")
            }
        }
        listener = ear
        radio.startScan(listOf(filter), settings, ear)
    }

    private var heard = 0L

    private fun hear(record: ScanRecord) {
        val id = record.getManufacturerSpecificData(0x27d)?.let(Radio::seeker) ?: return
        if (isOpen && id in audience.orEmpty()) answer()
    }

    private fun answer() {
        val gap = SystemClock.elapsedRealtime() - heard
        heard += gap
        if (gap > 3000) Journal.i("再次听到分享过的设备，间隔 ${gap / 1000} 秒")
        main.removeCallbacks(silent)
        main.postDelayed(silent, ANSWER_MILLIS)
        if (answering) return
        Journal.i("分享过的设备正在寻找，开始广播")
        answering = true
        broadcast()
    }

    fun stopVisible() {
        if (!isOpen) return
        active?.takeUnless(Session::sending)?.finish()
        silence()
        host?.close()
        host = null
        broadcast()
    }

    /** Releases the radios when Bluetooth goes away. */
    fun shutdown() {
        active?.finish("蓝牙已关闭")
        stopScan()
        stopVisible()
    }

    /** Where to send [size] bytes over the network, or null if that needs a direct link. */
    private fun route(id: String, size: Long, link: Link?): Neighbor? {
        // Only the older protocol has links that the receiver can open.
        if (id in found && (link != null || size > NETWORK_LIMIT)) return null
        return neighbor(id)
    }

    fun needsLink(id: String, size: Long, link: Link?) = route(id, size, link) == null

    fun sendFiles(id: String, files: List<Outbound>, thumbnail: ByteArray?, link: Link?, outgoing: Outgoing) {
        val seen = found[id]
        val neighbor = route(id, files.sumOf { it.file.length() }, link)
        if (seen == null && neighbor == null) return outgoing.onFinished("找不到对方设备，请让对方重新打开鸿蒙 Harmony 分享")
        if (active != null) return outgoing.onFinished("已有传输进行中")
        val parcel = Parcel(files, thumbnail, link, outgoing, id, seen?.device)
        fun direct() = Exchange(context, exchanges, parcel).also { active = it }.start()
        if (neighbor == null) return direct()
        LanExchange(context, exchanges, parcel).also { active = it }.send(neighbor, if (seen != null) ::direct else null)
    }

    fun cancel() { active?.cancel() }
}
