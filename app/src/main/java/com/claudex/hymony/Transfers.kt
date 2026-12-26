package com.claudex.hymony

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.core.content.edit
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.CINNAMON_BUN
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import com.claudex.hymony.addons.AddonEntry
import com.claudex.hymony.addons.AddonHost
import com.claudex.hymony.addons.AddonRegistry
import com.claudex.hymony.addons.AlertPrompt
import com.claudex.hymony.addons.HistoryEvent
import com.claudex.hymony.addons.HistoryKind
import com.claudex.hymony.addons.LanPeer
import com.claudex.hymony.ecology.addressTowards
import java.net.InetAddress
import com.claudex.hymony.ble.ActionListener
import com.claudex.hymony.ble.AirAction
import com.claudex.hymony.ble.AirGrab
import com.claudex.hymony.ble.BleController
import com.claudex.hymony.ble.Radio
import com.claudex.hymony.ble.newStoredIdentity
import com.claudex.hymony.ble.storedIdentity
import com.claudex.hymony.dtcp.*
import com.claudex.hymony.p2p.Occupant
import com.claudex.hymony.protocol.Identity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class Hymony : Application() {
    val transfers by lazy { Transfers(this) }
    val updates by lazy { Updates(this, transfers) }

    override fun onCreate() {
        super.onCreate()
        Journal.open(filesDir)
        Journal.i("启动 ${packageManager.getPackageInfo(packageName, 0).versionName} Android ${Build.VERSION.RELEASE}")
        Notices(this).start()
    }
}

/**
 * What a device says it is. Huawei Share only marks devices whose advertisement has the types 0, 3, 4, 5 or 8, so every
 * type is [shown] to it as one of these. The [code] is for Hymony.
 */
enum class DeviceType(val code: Int, val label: String, @DrawableRes val icon: Int, val shown: Int = code) {
    PHONE(0, "手机", R.drawable.ic_type_phone),
    TABLET(5, "平板", R.drawable.ic_type_tablet),
    COMPUTER(3, "电脑", R.drawable.ic_type_computer),
    /** The name is kept in the settings of devices that shared something. */
    APPLE(1, "iPhone", R.drawable.ic_type_iphone, 0),
    IPAD(2, "iPad", R.drawable.ic_type_ipad, 5),
    MAC(7, "Mac", R.drawable.ic_type_mac, 3),
    TV(4, "电视", R.drawable.ic_type_tv),
    CAR(8, "车机", R.drawable.ic_type_car);

    /** Like Huawei Share, only phones and tablets are offered links; others get the text as a file. */
    val links get() = this in setOf(PHONE, TABLET, APPLE, IPAD, MAC)

    companion object {
        /** Reads a kept type. Earlier versions told desktops and laptops apart. */
        fun named(name: String) = if (name == "DESKTOP" || name == "LAPTOP") COMPUTER else valueOf(name)
    }
}

/** [type] is null when the device does not say. */
data class Peer(val id: String, val name: String, val type: DeviceType?)
/** Something to send: a file, whose [name] starts with the folders or the [album] it was chosen with, or a [text] without a [uri]. */
data class Picked(val uri: Uri, val name: String, val size: Long, val text: String? = null, val album: Boolean = false)
/** What goes to [peer] once the transfers before it are over. */
data class Queued(val peer: Peer, val files: List<Picked>)

/** What keeps nearby sharing from working at all. */
enum class Blocker { PERMISSION, BLUETOOTH, WIFI }

enum class Phase { PREPARING, CONNECTING, WAITING, ASKING, RUNNING, DONE, FAILED }

/** How transfers look outside the app. HyperOS replaces island data on live updates, so only one can be used. */
enum class Style(val label: String) {
    ISLAND("超级岛"),
    LIVE("实况通知"),
    PLAIN("普通通知")
}

/** What becomes of received live photos, which galleries on Android only play as JPEG. */
enum class LiveMode(val label: String, val summary: String) {
    CONVERT("转换", "转为 JPEG 以便在相册播放，会丢失 HDR"),
    KEEP("不转换", "保留原文件，相册可能只显示静态照片"),
    BOTH("存双份", "同时保留原文件和可播放的 JPEG")
}

/** Who can find this device, the same choices Harmony offers plus everyone without a time limit. */
enum class Audience(val label: String) {
    NOBODY("关闭"),
    SHARED("仅分享过的设备"),
    SHORT("所有人（10 分钟）"),
    EVERYONE("所有人")
}

private const val SHORT_MILLIS = 10 * 60_000L
/** Longer texts are saved as files instead of being shown. */
private const val TEXT_LIMIT = 100_000
private const val FILE_LIMIT = 4096
private const val SENT = "已发送"
/** Leaves the system time to take down the last direct link before the next one. */
private const val PAUSE_MILLIS = 1000L

data class Transfer(
    val sending: Boolean, val peer: String, val names: List<String>, val total: Long,
    val phase: Phase, val target: String = "", val bytes: Long = 0,
    val message: String = "", val saved: List<Saved> = emptyList(), val cancelling: Boolean = false,
    val preview: Preview? = null,
    /** The device uses the name of a known one but not its key. */
    val changed: Boolean = false,
    /** Received text to show. */
    val text: String? = null,
    /** The web address that is sent, or that is in the received [text]. */
    val link: String? = null,
    /** There can be more files than [names]. */
    val count: Int = names.size
) {
    val content get() = if (link != null) " 1 个链接" else amount(names, count)
    val active get() = phase < Phase.DONE
    /** A text arrived and waits for the user to copy, open or save it. */
    val readable get() = phase == Phase.DONE && text != null
    val fraction get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f
}

data class TransferState(
    val foreground: Boolean = false, val scanning: Boolean = false, val name: String = "",
    val systemName: String = "",
    val blocker: Blocker? = null, val peers: List<Peer> = emptyList(), val files: List<Picked> = emptyList(),
    val transfer: Transfer? = null, val alert: AlertPrompt? = null, val recent: List<Saved> = emptyList(), val history: List<HistoryEvent> = emptyList(), val notice: String = "",
    val access: Access, val checking: Boolean = false, val authorization: String = "",
    val type: DeviceType = DeviceType.PHONE, val fixed: Boolean = true, val tuned: Boolean = true, val identity: String = "",
    val airReceive: Boolean = false, val airGrab: AirGrab? = null, val airResponding: Boolean = false,
    val airSend: Boolean = false, val airSending: Boolean = false, val airSendStatus: String = "",
    val airGesture: Boolean = false,
    val audience: Audience, val until: Long, val shared: List<SharedDevice>,
    val style: Style, val live: LiveMode = LiveMode.CONVERT, val serving: Boolean = false,
    val queue: List<Queued> = emptyList(),
    /** How sending the chosen files ended, by the id of the device. */
    val outcomes: Map<String, String> = emptyMap(),
    /** The albums to choose from while that sheet is open. */
    val albums: List<Album>? = null,
    /** Whether sending waits for the user to give up another direct link. */
    val conflict: Boolean = false,
    /** Whether the system leaves the app alone in the background. */
    val unrestricted: Boolean = false,
    /** Whether the app stays out of the recent tasks, where it could be swiped away. */
    val hidden: Boolean = false,
    private val avatars: Map<String, Bitmap> = emptyMap()
) {
    val visible get() = audience != Audience.NOBODY
    val avatar get() = avatars[OWN]
    fun avatar(device: SharedDevice) = avatars[device.ids.first()]
    fun avatar(peer: Peer) = shared.find { peer.id.take(12).uppercase() in it.ids }?.let(::avatar)
    /** When being discoverable by everyone ends by itself, as a time of day. */
    fun closing(context: Context): String? =
        if (audience != Audience.SHORT) null else DateFormat.getTimeFormat(context).format(Date(until))
    val busy get() = transfer?.active == true
    /** What sending to [peer] has come to, or null if nothing was sent there. */
    fun status(peer: Peer) = when {
        queue.any { it.peer.id == peer.id } -> "等待发送"
        transfer?.active == true && transfer.sending && transfer.target == peer.id -> "正在发送"
        else -> outcomes[peer.id]
    }
}

class Transfers(private val app: Application) : DtcpReceiver.Callback {
    companion object {
        /** Before Android 17 the local network needs no permission. */
        val permissions = arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, NEARBY_WIFI_DEVICES) +
            if (SDK_INT >= CINNAMON_BUN) arrayOf(ACCESS_LOCAL_NETWORK) else emptyArray()
        private const val UNTIL = "until"
        private const val AUDIENCE = "audience"
        private const val LAST = "last"
        private const val STYLE = "style"
        private const val LIVE = "live"
        private const val TYPE = "type"
        private const val FIXED = "fixed"
        private const val TUNED = "tuned"
        private const val NAME = "name"
        private const val HIDDEN = "hidden"
        private const val AIR_RECEIVE = "air_receive"
        private const val AIR_SEND = "air_send"
        private const val AIR_GESTURE = "air_gesture"
    }

    private val prefs = app.getSharedPreferences("share", Context.MODE_PRIVATE)
    private val addresses = AddressAccess(app)
    private val devices = SharedDevices(app)
    private val avatars = Avatars(app)
    private val historyStore = HistoryStore(File(app.filesDir, "history.json"))
    val styles = Style.entries.filter {
        when (it) {
            Style.ISLAND -> islandSupported(app)
            Style.LIVE -> liveSupported()
            Style.PLAIN -> true
        }
    }
    val state = MutableStateFlow(TransferState(access = addresses.mode,
        audience = prefs.getString(AUDIENCE, null)?.let(Audience::valueOf) ?: Audience.NOBODY,
        until = prefs.getLong(UNTIL, 0), shared = devices.all(),
        type = prefs.getString(TYPE, null)?.let(DeviceType::named) ?: DeviceType.PHONE,
        fixed = prefs.getBoolean(FIXED, true), tuned = prefs.getBoolean(TUNED, true),
        airReceive = prefs.getBoolean(AIR_RECEIVE, false),
        airSend = prefs.getBoolean(AIR_SEND, false),
        airGesture = prefs.getBoolean(AIR_GESTURE, false),
        hidden = prefs.getBoolean(HIDDEN, false), style = prefs.getString(STYLE, null)?.let(Style::valueOf) ?: styles.first(),
        live = prefs.getString(LIVE, null)?.let(LiveMode::valueOf) ?: LiveMode.CONVERT))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val documents = Documents(app.contentResolver)
    private val service = Intent(app, TransferService::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val bluetooth = app.getSystemService(BluetoothManager::class.java).adapter
    private val power = app.getSystemService(PowerManager::class.java)
    @Volatile private var decision: CompletableFuture<Boolean>? = null
    /** One-shot auto-accept for a peer the user just tapped "接收" on via air-receive. */
    @Volatile private var pendingAirAccept: Pair<String, Long>? = null
    private var airWaiting: Job? = null
    private var airPreJob: Job? = null
    private var airSendJob: Job? = null
    private var airListener: ActionListener? = null
    private var airSendTag: String? = null
    private var preparing: Job? = null
    private var leaving: Job? = null
    private val lanPeersFlow = MutableStateFlow<List<LanPeer>>(emptyList())
    val addonEntries: List<AddonEntry> by lazy {
        AddonRegistry.load(object : AddonHost {
            override val app: Application get() = this@Transfers.app
            override val deviceName: String get() = state.value.name
            override val lanPeers = lanPeersFlow
            override fun notice(message: String) = this@Transfers.notice(message)
            override fun log(message: String) = Journal.i(message)
            override fun addressTowards(target: InetAddress): InetAddress? =
                com.claudex.hymony.ecology.addressTowards(target)
            override fun record(event: HistoryEvent) = recordEvent(event)
            override fun showAlert(alert: AlertPrompt) = this@Transfers.showAlert(alert)
            override fun dismissAlert(id: String) = this@Transfers.dismissAlert(id)
        })
    }
    /** Whether the current incoming session already has a card, which later errors must not replace. */
    @Volatile private var reported = false
    private val foreground get() = state.value.foreground
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val expiry = AlarmManager.OnAlarmListener(::expire)
    private var identity = if (state.value.fixed) storedIdentity(app) else Identity()
    private val ble = BleController(app, identity, state.value.type, { group, result ->
        scope.launch { result.accept(readAddress(group)) }
    }, addresses::assign, addresses::assignable, this, { grab ->
        state.update { it.copy(airGrab = grab) }
    }) { peers ->
        lanPeersFlow.value = currentLanPeers()
        state.update { it.copy(peers = peers) }
    }

    init {
        ble.avatar = avatars.own
        ble.tuned = state.value.tuned
        ble.airReceive = state.value.airReceive
        scope.launch { loadAvatars() }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { historyStore.load() }
            state.update { it.copy(history = loaded) }
        }
        state.update { it.copy(identity = identity.label, unrestricted = exempt()) }
        if (state.value.audience == Audience.SHORT && state.value.until <= System.currentTimeMillis()) save(afterwards)
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        filter.addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED)
        filter.addAction(Intent.ACTION_SCREEN_ON)
        filter.addAction(Intent.ACTION_SCREEN_OFF)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }, filter)
    }

    // Radios

    fun granted() = permissions.all { app.checkSelfPermission(it) == PERMISSION_GRANTED }

    private fun exempt() = power.isIgnoringBatteryOptimizations(app.packageName)

    fun enter() {
        state.update { it.copy(foreground = true) }
        leaving?.cancel()
        val unrestricted = exempt()
        // The service tells the system each time it is started whether to bring it back.
        if (unrestricted != state.value.unrestricted && state.value.serving) app.startForegroundService(service)
        state.update { it.copy(unrestricted = unrestricted) }
        refresh()
        loadRecent()
    }

    private fun loadRecent() {
        scope.launch {
            val recent = withContext(Dispatchers.IO) { documents.recent() }
            state.update { it.copy(recent = recent) }
        }
    }

    /** The name set in system settings; the plain device_name setting only holds the model on HyperOS. */
    @SuppressLint("MissingPermission")
    private fun systemName() = (if (granted()) bluetooth.name else null)
        ?: Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

    /** An empty name goes back to the one of the system, and so does the same one, to follow later changes. */
    fun rename(name: String) {
        prefs.edit { putString(NAME, name.takeIf { it.isNotEmpty() && it != systemName() }) }
        refresh()
        ble.present(identity, state.value.type)
    }

    private suspend fun loadAvatars() {
        val loaded = withContext(Dispatchers.IO) { avatars.all() }
        state.update { it.copy(avatars = loaded) }
    }

    private suspend fun showAvatar() {
        ble.avatar = avatars.own
        ble.present(identity, state.value.type)
        loadAvatars()
    }

    internal fun setAvatar(image: Bitmap, crop: Crop) = scope.launch {
        withContext(Dispatchers.IO) { avatars.choose(image, crop) }
        showAvatar()
    }

    fun clearAvatar() = scope.launch {
        avatars.remove(OWN)
        showAvatar()
    }

    /** Keeps the device list through short trips to the file picker or quick settings. */
    fun leave() {
        state.update { it.copy(foreground = false) }
        leaving = scope.launch {
            delay(60_000)
            ble.stopScan()
            state.update { it.copy(scanning = ble.isScanning) }
        }
    }

    /** Like Huawei Share, the radios rest while the screen is off, except for transfers that are under way or waiting. */
    private val resting get() = !power.isInteractive && ble.isIdle && !state.value.busy && state.value.queue.isEmpty()

    @SuppressLint("MissingPermission")
    internal fun blocker() = when {
        !granted() -> Blocker.PERMISSION
        !bluetooth.isEnabled -> Blocker.BLUETOOTH
        !wifi.isWifiEnabled -> Blocker.WIFI
        else -> null
    }

    internal val scanning get() = ble.isScanning

    fun refresh(startable: Boolean = foreground) {
        val blocker = blocker()
        val systemName = systemName()
        ble.name = prefs.getString(NAME, null) ?: systemName
        if (blocker == Blocker.BLUETOOTH) ble.shutdown()
        if (resting) {
            ble.stopScan()
            ble.stopVisible()
        } else if (blocker == null || blocker == Blocker.WIFI) {
            if (foreground) ble.startScan()
            when (state.value.audience) {
                Audience.NOBODY -> ble.stopVisible()
                Audience.SHARED -> ble.advertiseVisible(state.value.shared.flatMap(SharedDevice::ids).toSet())
                Audience.SHORT, Audience.EVERYONE -> ble.advertiseVisible(null)
            }
        }
        state.update { it.copy(blocker = blocker, scanning = ble.isScanning, name = ble.name, systemName = systemName) }
        syncService(startable)
    }

    fun setHidden(hidden: Boolean) {
        prefs.edit { putBoolean(HIDDEN, hidden) }
        state.update { it.copy(hidden = hidden) }
        hideTasks()
    }

    /** Every new task starts out among the recent ones. */
    fun hideTasks() = app.getSystemService(ActivityManager::class.java).appTasks
        .forEach { it.setExcludeFromRecents(state.value.hidden) }

    fun select(live: LiveMode) {
        prefs.edit { putString(LIVE, live.name) }
        state.update { it.copy(live = live) }
    }

    fun select(style: Style) {
        prefs.edit { putString(STYLE, style.name) }
        state.update { it.copy(style = style) }
    }

    fun select(type: DeviceType) {
        prefs.edit { putString(TYPE, type.name) }
        state.update { it.copy(type = type) }
        ble.present(identity, type)
    }

    /** Without a fixed identity every start of the app gets a new one; the kept one stays for later. */
    fun setFixed(fixed: Boolean) {
        prefs.edit { putBoolean(FIXED, fixed) }
        state.update { it.copy(fixed = fixed) }
        replace { if (fixed) storedIdentity(app) else Identity() }
    }

    fun setTuned(tuned: Boolean) {
        prefs.edit { putBoolean(TUNED, tuned) }
        state.update { it.copy(tuned = tuned) }
        ble.tuned = tuned
    }

    fun setAirReceive(enabled: Boolean) {
        prefs.edit { putBoolean(AIR_RECEIVE, enabled) }
        ble.airReceive = enabled
        if (!enabled) airWaiting?.cancel()
        state.update {
            it.copy(
                airReceive = enabled,
                airGrab = if (enabled) it.airGrab else null,
                airResponding = if (enabled) it.airResponding else false,
            )
        }
    }

    fun setAirSend(enabled: Boolean) {
        prefs.edit { putBoolean(AIR_SEND, enabled) }
        if (!enabled) stopAirSend()
        state.update { it.copy(airSend = enabled) }
    }

    fun setAirGesture(enabled: Boolean) {
        prefs.edit { putBoolean(AIR_GESTURE, enabled) }
        state.update { it.copy(airGesture = enabled) }
    }

    @Suppress("DEPRECATION")
    fun startAirSend() {
        val current = state.value
        if (current.files.isEmpty() || current.busy) return
        if (current.airSending) return stopAirSend()
        if (current.blocker != null) return notice("请先打开蓝牙和 WLAN")
        val channel = AirAction.frequencyChannel(wifi.connectionInfo?.frequency ?: 0)
            ?: return notice("请先连接 WLAN 后再隔空发送")

        stopAirSend()
        val tag = Radio.airGrabTag(identity)
        airSendTag = tag
        state.update { it.copy(airSending = true, airSendStatus = "正在启动隔空监听…") }
        Journal.i("开始隔空发送 ch=$channel tag=$tag")

        var releasedHandled = false
        airListener = AirAction.listen(
            context = app,
            channel = channel,
            timeoutMs = 30_000L,
            onReady = { iface, mac, roc ->
                scope.launch {
                    if (airSendTag != tag) return@launch
                    Journal.i("隔空监听就绪 if=$iface ch=$channel roc=$roc tag=$tag")
                    state.update { it.copy(airSendStatus = "等待附近设备「放一放」…") }
                    ble.startAirGrab(channel, mac, tag) { error ->
                        stopAirSend()
                        notice(error)
                    }
                }
            },
            onReply = { reply ->
                scope.launch {
                    if (airSendTag != tag || releasedHandled) return@launch
                    val label = reply.name ?: reply.id.takeLast(4)
                    if (!reply.released) {
                        Journal.i("隔空发送收到预响应 peer=$label ch=${reply.channel} raw=${reply.rawReply}")
                        state.update { it.copy(airSendStatus = "检测到 $label，等待对方松手…") }
                        return@launch
                    }
                    releasedHandled = true
                    Journal.i("隔空发送收到确认响应 peer=$label id=${reply.id.takeLast(4)} isOh=${reply.isOh} abl=${reply.ability}")
                    ble.stopAirGrab()
                    airListener?.stop()
                    airListener = null
                    state.update { it.copy(airSendStatus = "已响应，正在连接 $label…") }
                    airSendJob = scope.launch {
                        val deadline = SystemClock.elapsedRealtime() + 3_500L
                        var peer = state.value.peers.firstOrNull { it.id.take(12).equals(reply.id, ignoreCase = true) }
                        while (peer == null && SystemClock.elapsedRealtime() < deadline) {
                            delay(250)
                            peer = state.value.peers.firstOrNull { it.id.take(12).equals(reply.id, ignoreCase = true) }
                        }
                        airSendTag = null
                        state.update { it.copy(airSending = false, airSendStatus = "") }
                        if (peer != null) send(peer.id)
                        else notice("已收到「$label」响应，但附近未找到可连接的分享通道")
                    }
                }
            },
            onError = { message ->
                scope.launch {
                    if (airSendTag != tag) return@launch
                    Journal.w("隔空发送出错: $message")
                    stopAirSend()
                    notice(message)
                }
            },
            onClosed = {
                scope.launch {
                    if (airSendTag != tag || releasedHandled) return@launch
                    Journal.i("隔空发送超时")
                    stopAirSend()
                    notice("隔空发送超时，未收到接收响应")
                }
            },
        )
    }

    fun stopAirSend() {
        airSendTag = null
        airSendJob?.cancel()
        airSendJob = null
        airListener?.stop()
        airListener = null
        ble.stopAirGrab()
        state.update { it.copy(airSending = false, airSendStatus = "") }
    }

    fun preAcceptAirGrab() {
        val current = state.value
        val grab = current.airGrab ?: return
        if (current.busy || current.airResponding) return
        if (current.blocker != null) return
        airPreJob?.cancel()
        airPreJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    AirAction.send(app, grab, identity, state.value.name, state.value.type, released = false)
                }
            } catch (e: IOException) {
                Journal.w("发送隔空预响应失败", e)
            }
        }
    }

    fun acceptAirGrab() {
        val current = state.value
        val grab = current.airGrab ?: return
        if (current.busy || current.airResponding) return
        if (current.blocker != null) return notice("请先打开蓝牙和 WLAN")
        airPreJob?.cancel()
        airWaiting?.cancel()
        state.update { it.copy(airResponding = true) }
        airWaiting = scope.launch {
            try {
                val needsOpen = current.audience == Audience.NOBODY ||
                    (current.audience == Audience.SHARED && current.shared.none { grab.id in it.ids })
                if (needsOpen) {
                    select(Audience.SHORT)
                    delay(400)
                }
                pendingAirAccept = grab.id to (SystemClock.elapsedRealtime() + 15_000L)
                withContext(Dispatchers.IO) {
                    AirAction.send(app, grab, identity, state.value.name, state.value.type)
                }
                // Keep the button disabled while waiting for the peer's incoming BLE handshake.
                delay(6_000)
                state.update { it.copy(airResponding = false) }
            } catch (e: IOException) {
                pendingAirAccept = null
                state.update { it.copy(airResponding = false) }
                notice(e.message ?: "无法发送隔空响应")
            }
        }
    }

    fun resetIdentity() = replace { newStoredIdentity(app) }

    private var replacing: Job? = null
    private fun replace(create: () -> Identity) {
        val previous = replacing
        replacing = scope.launch {
            previous?.join()
            identity = withContext(Dispatchers.Default) { create() }
            state.update { it.copy(identity = identity.label) }
            ble.present(identity, state.value.type)
        }
    }

    /** Choosing ten minutes again starts them again. */
    fun select(audience: Audience) {
        save(audience)
        refresh(startable = true)
    }

    private fun save(audience: Audience) {
        val until = if (audience == Audience.SHORT) System.currentTimeMillis() + SHORT_MILLIS else 0
        prefs.edit { putString(AUDIENCE, audience.name).putLong(UNTIL, until) }
        if (audience != Audience.NOBODY) prefs.edit { putString(LAST, audience.name) }
        state.update { it.copy(audience = audience, until = until) }
    }

    /** The quick settings tile switches between nobody and the last other choice. */
    fun setVisible(visible: Boolean) = select(if (!visible) Audience.NOBODY
        else prefs.getString(LAST, null)?.let(Audience::valueOf) ?: Audience.SHORT)

    /** Like Harmony, being visible to everyone falls back to the devices already shared with. */
    private val afterwards get() = if (state.value.shared.isEmpty()) Audience.NOBODY else Audience.SHARED

    /** Only receivers show their picture, so [avatar] is null when nothing is known about it. */
    private fun remember(name: String, confirmed: Boolean, avatar: ByteArray? = null) {
        val (ids, key) = ble.partner
        val type = state.value.peers.find { it.id.take(12).uppercase() in ids }?.type
        scope.launch {
            val device = devices.add(SharedDevice(ids, name, type, System.currentTimeMillis(), key), confirmed)
            reload()
            if (avatar != null) keepAvatar(device, avatar)
        }
    }

    private suspend fun keepAvatar(device: SharedDevice, data: ByteArray) {
        val id = device.ids.first()
        withContext(Dispatchers.IO) {
            try {
                if (data.isEmpty()) avatars.remove(id) else avatars.save(id, data)
            } catch (e: IOException) {
                Journal.w("无法读取设备头像", e)
            }
        }
        loadAvatars()
    }

    fun trust(device: SharedDevice, trust: Trust) {
        devices.save(device.copy(trust = trust, until = trust.until(System.currentTimeMillis())))
        reload()
    }

    fun forget(device: SharedDevice) {
        devices.remove(device)
        avatars.remove(device.ids.first())
        reload()
    }

    private fun reload() {
        state.update { it.copy(shared = devices.all()) }
        refresh()
    }

    /** Switching off would cut a running transfer, so that one is waited for: [syncService] sets the alarm again at its end. */
    private fun expire() {
        if (!state.value.busy && !reported) select(afterwards)
    }

    /** An alarm, unlike a coroutine, keeps counting while the phone sleeps. */
    private fun schedule() {
        if (state.value.audience != Audience.SHORT) alarms.cancel(expiry)
        else alarms.setExact(AlarmManager.RTC_WAKEUP, state.value.until, "visible", expiry, null)
    }

    private fun syncService(startable: Boolean = foreground) {
        schedule()
        val needed = granted() && (state.value.visible || state.value.busy || state.value.queue.isNotEmpty())
        if (needed == state.value.serving) return
        // The system only allows a start while the app is on screen or right after a tile click or a restart.
        if (needed && !startable) return
        state.update { it.copy(serving = needed) }
        // The service stops itself: stopping it from here before it reached the foreground would crash the app.
        if (needed) app.startForegroundService(service)
    }

    override fun onLog(line: String) {
        scope.launch { state.update { it.copy(notice = line, scanning = ble.isScanning) } }
    }

    fun notice(text: String) = state.update { it.copy(notice = text) }

    private fun currentLanPeers(): List<LanPeer> =
        ble.lanNeighbors().mapNotNull { n -> n.host.hostAddress?.let { LanPeer(n.id, n.name, it, n.port) } }

    // Direct address access

    private suspend fun readAddress(group: String): String? {
        state.update { it.copy(checking = true) }
        return try {
            addresses.read(group).also { result ->
                state.update { s -> s.copy(authorization = if (result == "ready") "已授权，可以使用" else "工作正常") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.update { it.copy(authorization = e.message ?: "未能读取直连地址") }
            null
        } finally {
            state.update { it.copy(checking = false) }
        }
    }

    fun select(mode: Access) {
        addresses.mode = mode
        state.update { it.copy(access = mode, authorization = "") }
        if (mode != Access.SYSTEM) checkAccess()
    }

    fun checkAccess() { scope.launch { readAddress("") } }

    // Transfers

    private fun change(edit: (Transfer) -> Transfer) =
        state.update { s -> if (s.transfer?.active == true) s.copy(transfer = edit(s.transfer)) else s }

    fun recordEvent(event: HistoryEvent) {
        val updated = historyStore.append(event)
        state.update { it.copy(history = updated) }
    }

    fun clearHistory() {
        val updated = historyStore.clear()
        state.update { it.copy(history = updated) }
    }

    fun showAlert(alert: AlertPrompt) {
        state.update { it.copy(alert = alert) }
    }

    fun dismissAlert(id: String) {
        state.update { if (it.alert?.id == id) it.copy(alert = null) else it }
    }

    fun triggerAlertAction() {
        val active = state.value.alert ?: return
        state.update { it.copy(alert = null) }
        active.onAction()
    }

    private fun recordTransfer(transfer: Transfer, failed: Boolean = false, reason: String = "") {
        val kind = when {
            transfer.link != null -> HistoryKind.LINK
            transfer.text != null -> HistoryKind.TEXT
            else -> HistoryKind.FILE
        }
        val title = when {
            transfer.link != null -> transfer.link
            transfer.text != null -> transfer.text.trim().lineSequence().firstOrNull().orEmpty().take(60).ifEmpty { "文字" }
            transfer.names.size == 1 -> transfer.names.first().substringAfterLast('/')
            transfer.names.isNotEmpty() -> amount(transfer.names, transfer.count).trim()
            else -> "传输"
        }
        val detail = when {
            failed -> reason.ifEmpty { "传输失败" }
            transfer.link != null -> "链接"
            transfer.text != null -> "${transfer.text.length} 字"
            else -> ""
        }
        recordEvent(
            HistoryEvent(
                id = UUID.randomUUID().toString(),
                kind = kind,
                outgoing = transfer.sending,
                peer = transfer.peer,
                title = title,
                detail = detail,
                bytes = if (kind == HistoryKind.FILE) transfer.total else 0L,
                failed = failed,
                uri = transfer.saved.firstOrNull()?.uri?.toString(),
                text = transfer.text,
                link = transfer.link,
                targetId = transfer.target.takeIf { it.isNotEmpty() && transfer.sending },
            )
        )
    }

    private fun fail(message: String?) {
        var recorded: Pair<Transfer, String>? = null
        change {
            // Exceptions raised by the platform carry English texts that mean nothing to the user.
            val text = message?.takeIf { text -> text.any { it in '\u4e00'..'\u9fa5' } } ?: "连接中断，请重试"
            val updated = it.copy(phase = Phase.FAILED, message = text)
            recorded = updated to text
            updated
        }
        recorded?.let { (transfer, text) -> recordTransfer(transfer, failed = true, reason = text) }
    }

    /** Removes the card of a finished transfer. */
    fun dismiss() = state.update {
        if (it.busy) it
        else it.copy(transfer = null, outcomes = if (it.files.isEmpty() && it.queue.isEmpty()) emptyMap() else it.outcomes)
    }

    fun choose(files: List<Uri>, then: String? = null) {
        if (files.isEmpty()) return
        if (files.size > FILE_LIMIT || files.any { it.scheme != "content" }) return notice("请选择可读取的文件，最多 $FILE_LIMIT 个")
        choose(then) { files.mapIndexed { index, uri -> documents.describe(uri, index) } }
    }

    fun chooseFolder(folder: Uri, then: String? = null) = choose(then) { documents.contents(folder, FILE_LIMIT) }

    fun openAlbums() {
        scope.launch {
            val albums = withContext(Dispatchers.IO) { documents.albums() }
            if (albums.isEmpty()) notice("没有可以分享的相册") else state.update { it.copy(albums = albums) }
        }
    }

    fun closeAlbums() = state.update { it.copy(albums = null) }

    fun choose(album: Album, then: String? = null) {
        closeAlbums()
        choose(then) { documents.contents(album) }
    }

    private fun choose(then: String?, read: () -> List<Picked>) {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                try {
                    read()
                } catch (_: SecurityException) {
                    null
                }
            } ?: return@launch notice("没有读取这些文件的权限，请重新选择")
            if (picked.isEmpty()) return@launch notice("里面没有文件")
            if (picked.size > FILE_LIMIT) return@launch notice("里面的文件超过 $FILE_LIMIT 个")
            show(picked)
            if (then != null) send(then)
        }
    }

    fun choose(text: String) = show(listOf(Picked(Uri.EMPTY, TEXT_FILE, text.encodeToByteArray().size.toLong(), text)))

    private fun show(files: List<Picked>) = state.update {
        it.copy(files = files, transfer = it.transfer?.takeIf(Transfer::active), outcomes = emptyMap())
    }

    fun clear() {
        stopAirSend()
        state.update { it.copy(files = emptyList(), outcomes = emptyMap()) }
    }

    /** Sends the chosen files right away or after the running transfer. A second call takes them back out of the queue. */
    fun send(id: String) {
        val request = state.value
        if (request.queue.any { it.peer.id == id })
            return state.update { s -> s.copy(queue = s.queue.filter { it.peer.id != id }) }
        if (request.files.isEmpty()) return
        val peer = request.peers.firstOrNull { it.id == id } ?: return notice("对方设备已离开，请重新选择")
        val next = Queued(peer, request.files)
        if (!request.busy) return start(next)
        if (running?.let { it.peer.id == id && it.files === next.files } == true) return
        state.update { it.copy(queue = it.queue + next) }
    }

    /** What is being sent. */
    private var running: Queued? = null

    private fun proceed() {
        if (state.value.queue.isEmpty()) return
        scope.launch {
            delay(PAUSE_MILLIS)
            val next = state.value.queue.firstOrNull()
            if (state.value.busy || next == null) return@launch
            state.update { it.copy(queue = it.queue.drop(1)) }
            start(next)
        }
    }

    private val occupant = Occupant(app)
    private var consent: CompletableDeferred<Boolean>? = null

    /** The answer to whether another direct link may be cut off. */
    fun preempt(accept: Boolean) { consent?.complete(accept) }

    /** Like Huawei Share, asks before ending a link of another feature. False if the user keeps it. */
    private suspend fun clearLink(): Boolean {
        if (!occupant.present()) return true
        val answer = CompletableDeferred<Boolean>().also { consent = it }
        state.update { it.copy(conflict = true) }
        val accepted = try {
            withTimeoutOrNull(30_000) { answer.await() }
        } finally {
            state.update { it.copy(conflict = false) }
        } ?: throw IOException("无线直连正被其他功能占用，请稍后再试")
        if (accepted && !occupant.remove()) throw IOException("无法断开其他功能的无线直连，请手动关闭后再试")
        return accepted
    }

    private fun start(job: Queued) {
        val (peer, chosen) = job
        running = job
        val link = chosen.first().text?.takeIf { peer.type?.links != false }?.let(Link::of)
        state.update {
            it.copy(transfer = Transfer(true, peer.name, chosen.map(Picked::name),
                chosen.sumOf(Picked::size), Phase.PREPARING, peer.id, link = link?.url), outcomes = it.outcomes - peer.id)
        }
        syncService()
        preparing = scope.launch {
            var dir: File? = null
            try {
                if (ble.needsLink(peer.id, chosen.sumOf(Picked::size), link) && !clearLink()) {
                    state.update { it.copy(transfer = null) }
                    return@launch settle()
                }
                val (files, thumbnail) = withContext(Dispatchers.IO) {
                    val created = Files.createTempDirectory(app.cacheDir.toPath(), "send-").toFile().also { dir = it }
                    documents.stage(created, chosen) { ensureActive() }.let { it to thumbnail(it) }
                }
                change { it.copy(phase = Phase.CONNECTING, total = files.sumOf { file -> file.file.length() }) }
                ble.sendFiles(peer.id, files, thumbnail, link, Sending(dir!!))
            } catch (e: IOException) {
                discard(dir)
                fail(e.message)
                settle()
            } catch (e: SecurityException) {
                discard(dir)
                fail("没有读取这些文件的权限，请重新选择")
                settle()
            } catch (e: CancellationException) {
                discard(dir)
                state.update { it.copy(transfer = null) }
                settle()
                throw e
            }
        }
    }

    /** Notes how sending ended, as the next transfer replaces its card. */
    private fun settle() {
        val job = running!!
        running = null
        val transfer = state.value.transfer
        val outcome = if (transfer == null) "已取消" else if (transfer.phase == Phase.DONE) SENT else transfer.message
        state.update { it.copy(outcomes = it.outcomes + (job.peer.id to outcome)) }
        proceed()
        refresh()
    }

    private fun discard(dir: File?) {
        if (dir != null) scope.launch(Dispatchers.IO) { dir.deleteRecursively() }
    }

    private inner class Sending(private val dir: File) : BleController.Outgoing {
        @Volatile private var avatar: ByteArray? = null
        override fun onAvatar(data: ByteArray) { avatar = data }
        override fun onWaiting() = change { it.copy(phase = Phase.WAITING) }
        override fun onProgress(bytes: Long) = change { it.copy(phase = Phase.RUNNING, bytes = bytes) }
        override fun onFinished(error: String?) {
            discard(dir)
            when {
                error == null -> {
                    state.value.transfer?.let {
                        remember(it.peer, confirmed = false, avatar)
                        recordTransfer(it.copy(phase = Phase.DONE, bytes = it.total))
                    }
                    state.update {
                        // Other devices may still wait for the same files, and others may be chosen by now.
                        val done = it.files === running?.files && it.queue.none { next -> next.files === it.files } &&
                            it.outcomes.values.all { outcome -> outcome == SENT }
                        it.copy(files = if (done) emptyList() else it.files,
                            transfer = it.transfer?.copy(phase = Phase.DONE, bytes = it.transfer.total))
                    }
                }
                state.value.transfer?.cancelling == true -> state.update { it.copy(transfer = null) }
                else -> fail(error)
            }
            settle()
        }
    }

    fun cancel() {
        val transfer = state.value.transfer?.takeIf { it.active && !it.cancelling } ?: return
        if (transfer.phase == Phase.ASKING) return answer(false)
        change { it.copy(cancelling = true) }
        if (transfer.phase == Phase.PREPARING) preparing?.cancel() else ble.cancel()
    }

    fun copy() {
        val text = state.value.transfer?.text ?: return
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
        dismiss()
    }

    /** Stores the received text as a file, which happens only on request. */
    fun save() {
        val text = state.value.transfer?.text ?: return
        dismiss()
        store("分享的文字.txt") { it.write(text.encodeToByteArray()) }
    }

    /** Saves the log of past transfers where the user can pick it up. */
    fun exportJournal() {
        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        store("Hymony-$time.txt", Journal::export)
    }

    /** Creates a file called [name] in the downloads. */
    private fun store(name: String, write: (OutputStream) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val draft = documents.open(name)
                    try {
                        draft.out.use(write)
                        draft.publish()
                    } finally {
                        draft.discard()
                    }
                    "已存到 下载/Hymony"
                } catch (e: IOException) {
                    e.message ?: "无法保存文件"
                }
            }
            notice(result)
            loadRecent()
        }
    }

    fun answer(accept: Boolean) { decision?.complete(accept) }

    override fun onIncoming(info: Offer): Boolean {
        val (ids, key) = ble.partner
        val shared = state.value.shared
        val trusted = shared.any { it.accepts(ids, key, System.currentTimeMillis()) }
        val airAccepted = pendingAirAccept?.let { (id, until) ->
            SystemClock.elapsedRealtime() <= until && id in ids
        } == true
        if (airAccepted) {
            pendingAirAccept = null
            airWaiting?.cancel()
        }
        val autoAccept = trusted || airAccepted
        val incoming = Transfer(false, info.sender.ifBlank { "附近设备" }, info.files.map { it.fileName }, info.size,
            if (autoAccept) Phase.RUNNING else Phase.ASKING, preview = info.thumbnail?.let(::preview),
            changed = shared.any { it.differs(ids, key) }, count = info.count)
        val answer = CompletableFuture<Boolean>()
        decision = answer
        state.update {
            if (it.busy || !it.visible) it
            else it.copy(transfer = incoming, airResponding = false, airGrab = if (airAccepted) null else it.airGrab)
        }
        if (state.value.transfer !== incoming) return false
        reported = true
        documents.begin(albums = info.kind == Offer.ALBUMS)
        if (autoAccept) {
            // HarmonyOS sometimes misses a confirmation that comes right after previewOK and then waits forever.
            Thread.sleep(200)
            Journal.i(if (airAccepted) "隔空接收已确认，自动接收 ${incoming.count} 个文件" else "自动接收 ${incoming.count} 个文件")
            return true
        }
        return try {
            answer.get(30, TimeUnit.SECONDS).also { accepted ->
                if (accepted) change { it.copy(phase = Phase.RUNNING) } else state.update { it.copy(transfer = null) }
            }
        } catch (_: TimeoutException) {
            fail("30 秒内没有确认，已自动拒绝")
            false
        } catch (_: InterruptedException) {
            fail("对方已取消")
            false
        } finally {
            decision = null
        }
    }

    private val receiving get() = state.value.transfer?.sending == false

    override fun open(name: String): DtcpReceiver.Draft {
        val transfer = state.value.transfer
        if (transfer != null && transfer.names.singleOrNull() in textFiles && transfer.total <= TEXT_LIMIT) return Memo()
        val draft = documents.open(name)
        return object : DtcpReceiver.Draft {
            override val out get() = draft.out
            override fun publish() {
                val saved = draft.publish()
                change { it.copy(saved = it.saved + saved) }
            }
            override fun discard() = draft.discard()
        }
    }

    /** Collects a text, which is shown instead of being saved. */
    private inner class Memo : DtcpReceiver.Draft {
        override val out = ByteArrayOutputStream()
        override fun publish() {
            val text = out.toByteArray().decodeToString()
            change { it.copy(text = text, link = webLink(text)) }
        }
        override fun discard() = Unit
    }
    override fun onProgress(percent: Int, bytes: Long, total: Long) = change { it.copy(bytes = bytes) }
    override fun onDone(count: Int) {
        state.value.transfer?.let {
            remember(it.peer, confirmed = true)
            recordTransfer(it.copy(phase = Phase.DONE, bytes = it.total))
        }
        change { it.copy(phase = Phase.DONE, bytes = it.total) }
    }

    /** The user confirmed nothing here, so the sender does not become a known device. */
    override fun onLink(sender: String, link: Link) {
        val (ids, key) = ble.partner
        val incoming = Transfer(false, sender.ifBlank { "附近设备" }, listOf(TEXT_FILE), 0, Phase.DONE,
            changed = state.value.shared.any { it.differs(ids, key) }, text = link.text, link = link.url)
        reported = true
        state.update {
            if (it.busy || !it.visible) it
            else {
                recordTransfer(incoming)
                it.copy(transfer = incoming)
            }
        }
    }

    override fun onError(code: Int, message: String?) {
        val current = state.value.transfer
        when {
            current?.cancelling == true || code == REJECTED -> Unit
            reported -> if (receiving) fail(message)
            current?.active != true -> {
                reported = true
                state.update { it.copy(transfer = Transfer(false, "附近设备", emptyList(), 0, Phase.CONNECTING)) }
                fail(message)
            }
        }
    }

    override fun onClosed() {
        if (receiving) {
            enliven(state.value.transfer!!.saved)
            if (state.value.transfer?.cancelling == true) state.update { it.copy(transfer = null) }
            else fail("对方中断了传输")
        }
        reported = false
        loadRecent()
        proceed()
        refresh()
    }

    /** Converts live photos after the transfer, as the sender would not wait for it in between. */
    private fun enliven(files: List<Saved>) {
        val mode = state.value.live
        if (mode == LiveMode.KEEP) return
        scope.launch {
            for (old in files) {
                val new = withContext(Dispatchers.IO) {
                    try {
                        documents.enliven(old, app.cacheDir)
                    } catch (e: IOException) {
                        Journal.w("实况照片转换失败，保留原文件", e)
                        null
                    }
                } ?: continue
                state.update { s ->
                    s.copy(transfer = s.transfer?.let { t -> t.copy(saved = t.saved.map { if (it.uri == old.uri) new else it }) })
                }
                if (mode == LiveMode.CONVERT) withContext(Dispatchers.IO) { documents.remove(old) }
                Journal.i("实况照片已转为 JPEG")
            }
            loadRecent()
        }
    }
}

private val Identity.label get() = summary.decodeToString()
