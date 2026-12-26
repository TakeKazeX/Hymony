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
/** How long a detected air-grab stays visible after its last advertisement. */
private const val AIR_GRAB_MILLIS = 6_000L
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
    private val onAirGrab: (AirGrab?) -> Unit = {},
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
    /** Whether nearby air-grab gestures are surfaced for receiving. */
    var airReceive = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) clearAirGrab()
        }
    private var currentAirGrab: AirGrab? = null
    private val airGrabExpire = Runnable { clearAirGrab() }
    private var host: Peripheral? = null
    private var advertisingSet: AdvertisingSet? = null
    private var advertisingCallback: AdvertisingSetCallback? = null
    private var airGrabSet: AdvertisingSet? = null
    private var airGrabCallback: AdvertisingSetCallback? = null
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
    /** Devices in the same network, by the same ids as in [found]. */
    private val near = linkedMapOf<String, Near>()
    private var active: Session? = null
    val isIdle get() = active == null

    /** LAN peers discovered with a usable TCP port (for native clipboard connections). */
    fun lanNeighbors(): List<Neighbor> = near.values.map(Near::neighbor).filter { it.port in 1..65535 }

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

    private val seekers = Seekers(SystemClock::elapsedRealtime)
    private val neighborhood = Neighborhood(context, object : Neighborhood.Host {
        override val identity get() = this@BleController.identity
        override val name get() = this@BleController.name
        override val type get() = this@BleController.type
        override fun shows(id: String, harmony: Boolean): Boolean {
            val known = id.uppercase()
            // Next to a hotspot, Huawei Share makes the user join another network first.
            return isOpen && admits(setOf(known)) && (!harmony || hotspot(context) || seekers.answers(known))
        }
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

    private fun publish() {
        val all = found.values.map { it.peer } +
            near.values.map { it.neighbor }.filter { it.id !in found }.map { Peer(it.id, it.name, it.type) }
        // New devices go to the end, so that none moves while the user taps it, also not when Bluetooth finds it after the network.
        val peers = all.sortedBy { peer ->
            published.indexOfFirst { it.id == peer.id }.takeIf { it >= 0 } ?: published.size
        }
        if (peers == published) return
        published = peers
        update(peers)
    }

    private fun observe(result: ScanResult) {
        val record = result.scanRecord ?: return
        // The search for receivers hears more than the quiet scan in [listen], so an open app answers at once.
        hear(record)
        if (!result.isConnectable) return
        val services = record.serviceUuids.orEmpty().map { (it.uuid.mostSignificantBits ushr 32).toInt() }
        val primary = record.getManufacturerSpecificData(0x27d) ?: record.getManufacturerSpecificData(0x9c6)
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
        if (only == null || only.isNotEmpty()) listen()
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

    /** Waits for devices that look for receivers. The filters let the scan go on while the screen is off. */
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
                callback.onLog("无法等待寻找本机的设备（$errorCode），请重新打开蓝牙")
            }
        }
        listener = ear
        radio.startScan(listOf(filter), settings, ear)
    }

    private var heard = 0L

    private fun clearAirGrab() {
        main.removeCallbacks(airGrabExpire)
        if (currentAirGrab == null) return
        currentAirGrab = null
        onAirGrab(null)
    }

    private fun hear(record: ScanRecord) {
        val primary = record.getManufacturerSpecificData(0x27d) ?: return
        val id = Radio.seeker(primary) ?: return
        seekers.heard(id)
        if (isOpen && id in audience.orEmpty()) answer()
        if (airReceive) {
            Radio.airGrab(primary, record.getServiceData(share))?.let { grab ->
                main.removeCallbacks(airGrabExpire)
                main.postDelayed(airGrabExpire, AIR_GRAB_MILLIS)
                if (grab != currentAirGrab) {
                    Journal.i("检测到隔空分享 id=${grab.id.takeLast(4)} ch=${grab.channel} tag=${grab.tag}")
                    currentAirGrab = grab
                    onAirGrab(grab)
                }
            }
        }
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

    /** Starts a temporary non-connectable BLE air-grab advertisement on a dedicated advertising set. */
    fun startAirGrab(channel: Int, wifiMac: ByteArray, tag: String, onFailed: (String) -> Unit) {
        stopAirGrab()
        val radio = adapter.bluetoothLeAdvertiser ?: return onFailed("无法发送隔空广播，请重新打开蓝牙")
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(false)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val primary = AdvertiseData.Builder()
            .addManufacturerData(0x27d, Radio.airGrabAdv(identity, type))
            .build()
        val response = AdvertiseData.Builder()
            .addServiceData(share, Radio.airGrabResponse(channel, wifiMac, tag))
            .build()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                main.post {
                    if (airGrabCallback !== this) return@post
                    if (status != ADVERTISE_SUCCESS || set == null) {
                        stopAirGrab()
                        onFailed("无法发送隔空广播（$status）")
                        return@post
                    }
                    airGrabSet = set
                }
            }
        }
        airGrabCallback = callback
        radio.startAdvertisingSet(params, primary, response, null, null, callback)
    }

    fun stopAirGrab() {
        airGrabCallback?.let { adapter.bluetoothLeAdvertiser?.stopAdvertisingSet(it) }
        airGrabCallback = null
        airGrabSet = null
    }

    /** Releases the radios when Bluetooth goes away. */
    fun shutdown() {
        active?.finish("蓝牙已关闭")
        clearAirGrab()
        stopAirGrab()
        stopScan()
        stopVisible()
    }

    /** Where to send [size] bytes over the network, or null if that needs a direct link. */
    private fun route(id: String, size: Long, link: Link?): Neighbor? {
        // Only the older protocol has links that the receiver can open.
        if (id in found && (link != null || size > NETWORK_LIMIT)) return null
        return near[id]?.neighbor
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
