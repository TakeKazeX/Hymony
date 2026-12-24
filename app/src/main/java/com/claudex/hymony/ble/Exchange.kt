package com.claudex.hymony.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import com.claudex.hymony.Journal
import com.claudex.hymony.dtcp.*
import com.claudex.hymony.p2p.*
import com.claudex.hymony.protocol.*
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.concurrent.thread

/** The port Huawei Share names when it has none; whoever asks to reuse a group connects, so nobody uses it. */
private const val NO_PORT = 4005

private const val TIMEOUT_MILLIS = 25_000L
/** Gives the receiver time to give up on the last connection. */
private const val RESTART_MILLIS = 3000L

private const val NEEDS_ROOT = "对方不接受本机的直连地址，请在设置的“直连备用授权”中选择 Root 后再试"

/** One transfer, whatever way it takes. */
internal interface Session {
    val sending: Boolean
    /** The user gave up. */
    fun cancel()
    /** Ends the session, with a [reason] if it failed. */
    fun finish(reason: String? = null)
}

/** What goes to [device], and who wants to know how that goes. */
internal class Parcel(
    val files: List<Outbound>,
    val thumbnail: ByteArray?,
    val link: Link?,
    val outgoing: BleController.Outgoing,
    /** The advertised id of the device. */
    val beacon: String,
    /** Null for a device that is only known from the local network. */
    val device: BluetoothDevice?
)

/** One transfer from the first Bluetooth message to the last file. It sends [parcel], or receives when that is null. */
internal class Exchange(
    private val context: Context,
    private val host: Host,
    private val parcel: Parcel? = null,
    /** How often sending may start over with what it learned about the group of the receiver. */
    private val retries: Int = 2,
    private val hangUp: () -> Unit = {}
) : Session, Endpoint, P2pLink.Listener, DtcpSender.Callback {
    /** What an exchange needs from the device it runs on. */
    interface Host {
        /** The only session that goes on; the others do nothing any more. */
        var active: Session?
        val identity: Identity
        val name: String
        val avatar: ByteArray
        /** Whether both devices agree on the channel of the group, instead of always using the basic one. */
        val tuned: Boolean
        val addresses: P2pLink.AddressResolver
        val memberships: Memberships
        val callback: DtcpReceiver.Callback
        /** Whether [assign] works. */
        val assignable: Boolean
        /** Gives the network interface an address, and tells whether that was possible. */
        fun assign(link: String, address: String): Boolean
        /** Whether a device that calls itself [ids] may send. */
        fun admits(ids: Set<String>): Boolean
        /** Notes the ids and the key hash of the device on the other side. */
        fun met(ids: Set<String>, key: String)
    }

    /** What the exchange waits for. */
    private enum class Step {
        /** The sender asks for a channel. */
        REQUEST,
        /** The receiver answers that. */
        ANSWER,
        /** The sender confirms the answer. */
        CONFIRMATION,
        /** The peer says with which hardware address it will join. */
        CLIENT_ADDRESS,
        /** The group of this device opens. */
        OPENING,
        /** The peer asks for the hardware address of this device and invites it to its group. */
        INVITATION,
        /** This device joins the group it was invited to. */
        JOINING,
        /** The peer says where it is in the group both are in. */
        CONTACT
    }

    override val sending = parcel != null
    /** Stays the same for the whole session, even when the device takes a new one. */
    private val identity = host.identity
    private val main = Handler(context.mainLooper)
    private val central = if (sending) Central(this) else null
    private val group = P2pLink(context, host.addresses, this)
    /** Next to its hotspot this device cannot open a group, but join the one of the peer like any Wi-Fi network. */
    private val hotspot = hotspot(context)
    private var direct: DirectSession? = null
    private lateinit var channel: Nearby
    private var step = if (sending) Step.ANSWER else Step.REQUEST
    /** Without channels of its own this device only agrees to the basic one. */
    private val band = if (host.tuned) Band.local(context) else Band()
    private var frequency = BASIC
    private var sent = false
    private var failure: String? = null
    private var cancelled = false
    /** The hardware address the peer was told. */
    private var mac = ""
    /** The group of the peer, as told in this session. */
    private var invitation: Invitation? = null
    /**
     * The group of the peer, known from an earlier session. An owner drops connections from any other address
     * than the one it reserved, but takes the address that a device already in the group names itself.
     */
    private var member: Membership? = null
    private var local: InetAddress? = null
    private var contact: Contact? = null
    private val timeout = Runnable { finish(if (member == null) "等待对方连接超时" else NEEDS_ROOT) }
    private val active get() = host.active === this

    init {
        main.postDelayed(timeout, TIMEOUT_MILLIS)
        Journal.i("会话开始: sending=$sending root=${host.assignable} retries=$retries hotspot=$hotspot")
    }

    // Bluetooth

    /** Connects to the device the parcel goes to. */
    fun start() = central!!.start(context, parcel!!.device!!)

    override fun connected(send: (ByteArray) -> Unit) {
        channel = Nearby(identity, send, ::ready, ::handle, Journal::i)
        if (sending) channel.begin()
    }

    override fun received(value: ByteArray) {
        try {
            channel.receive(value)
        } catch (e: Exception) {
            Journal.w("握手失败", e)
            finish("对方的分享握手不兼容")
        }
    }

    override fun disconnected(reason: String) {
        val linked = direct?.hasPeer == true
        Journal.i("BLE 断开: tcp=$linked")
        // Harmony devices also connect just to look around; that is not a failed transfer.
        if (!linked) finish(reason.takeIf { step != Step.REQUEST })
    }

    private fun ready() {
        if (!sending && !host.admits(channel.peerIds)) {
            Journal.i("拒绝没有分享过的设备")
            return finish()
        }
        val ids = channel.peerIds + listOfNotNull(parcel?.beacon?.take(12)?.uppercase())
        host.met(ids, channel.peerKey)
        Journal.i("BLE CCMP 已建立")
        if (sending) {
            val past = host.memberships[channel.peerKey]
            if (past == null || host.assignable || hotspot) propose() else enter(past)
        }
    }

    // Negotiation

    private fun handle(module: Int, tag: Int, data: ByteArray) {
        Journal.i("协商 $module/$tag len=${data.size}")
        when (module) {
            CHANNEL -> when {
                tag == 1 && step == Step.REQUEST -> answer(Request.parse(data))
                tag == 2 && step == Step.ANSWER -> follow(Answer.parse(data))
                tag == 7 && step == Step.CONFIRMATION -> {
                    require(data.contentEquals(Answer.Accepted(CLIENT, frequency).encode()))
                    askAddress()
                }
            }
            GROUP -> when {
                tag == 1 && step == Step.INVITATION -> tellAddress()
                tag == 2 && step == Step.CLIENT_ADDRESS -> {
                    require(BluetoothAdapter.checkBluetoothAddress(data.decodeToString().uppercase()))
                    step = Step.OPENING
                    group.createGroup(frequency)
                }
                tag == 3 -> accept(Invitation.parse(data) ?: return finish("对方直连参数无效"))
                tag == (if (sending) REUSE_REPLY else REUSE_REQUEST) && step == Step.CONTACT -> locate(data)
            }
        }
    }

    private fun propose() = channel.send(CHANNEL, 1, Request.encode(band, member, opens = !hotspot))

    /** Decides who owns the group, which this device does unless the peer has one. */
    private fun answer(request: Request) {
        Journal.i("4/1 对端能力: owner=${request.owner}")
        val past = host.memberships[channel.peerKey]
        if (request.owner && past != null && past.mark == request.mark && !host.assignable && !hotspot) {
            step = Step.CONTACT
            channel.send(CHANNEL, 2, Answer.Reuse.encode())
            enter(past)
        } else if (request.owner) {
            step = Step.INVITATION
            channel.send(CHANNEL, 2, Answer.Accepted(CLIENT, frequency).encode())
        } else if (hotspot) {
            if (!request.opens) return finish("对方无法建立直连，请关闭个人热点后再试")
            step = Step.INVITATION
            frequency = band.choose(request.band)
            Journal.i("热点已开启，由对方建组 频率 $frequency")
            channel.send(CHANNEL, 2, Answer.Accepted(CLIENT, frequency).encode())
        } else {
            step = Step.CONFIRMATION
            val peer = request.band
            frequency = band.choose(peer)
            Journal.i("直连频率 $frequency 本机=${band.channels}/${band.station} 对方=${peer.channels}/${peer.station}")
            channel.send(CHANNEL, 2, Answer.Accepted(OWNER, frequency).encode())
        }
    }

    /** Takes the role the receiver leaves to this device. */
    private fun follow(answer: Answer) {
        Journal.i("4/2 响应: $answer")
        if (answer == Answer.Busy) return finish("对方正忙，请稍后再试")
        if (member != null) {
            if (answer != Answer.Reuse) {
                host.memberships.remove(channel.peerKey)
                return restart("对方没有复用直连组，请重试")
            }
            step = Step.CONTACT
            return introduce(REUSE_REQUEST, NO_PORT)
        }
        if (answer !is Answer.Accepted) return finish("对方无法建立直连，请让对方关闭个人热点后再试")
        if (answer.role == OWNER) {
            step = Step.INVITATION
            channel.send(CHANNEL, 7, Answer.Accepted(CLIENT, frequency).encode())
            return
        }
        if (host.tuned) frequency = band.accept(answer.frequency)
        Journal.i("直连频率 $frequency 对方选择=${answer.frequency} 本机=${band.channels}/${band.station}")
        channel.send(CHANNEL, 7, Answer.Accepted(OWNER, frequency).encode())
        askAddress()
    }

    private fun askAddress() {
        step = Step.CLIENT_ADDRESS
        channel.send(GROUP, 1)
    }

    private fun tellAddress() {
        if (hotspot) return channel.send(GROUP, 2, stationAddress(identity.id).toByteArray())
        group.readAddress { address ->
            mac = address.lowercase()
            if (active) channel.send(GROUP, 2, mac.toByteArray())
        }
    }

    private fun accept(invitation: Invitation) {
        Journal.i("P2P<< 33/3 freq=${invitation.frequency}")
        this.invitation = invitation
        step = Step.JOINING
        if (hotspot) group.joinAsStation(invitation.ssid, invitation.passphrase, invitation.bssid, invitation.frequency)
        else group.joinGroup(invitation.ssid, invitation.passphrase, invitation.frequency)
    }

    // Reusing a group

    /** Joins a group that is already known, to reuse it. */
    private fun enter(past: Membership) {
        Journal.i("加入已知的直连组")
        member = past
        group.joinGroup(past.ssid, past.passphrase, past.frequency)
    }

    /** Tells the peer where this device is in the group both are in. */
    private fun introduce(tag: Int, port: Int) {
        val own = Contact(member!!.mac, local!!.hostAddress!!, port)
        Journal.i("P2P>> 33/$tag")
        channel.send(GROUP, tag, own.encode())
    }

    private fun locate(data: ByteArray) {
        Journal.i("P2P<< 33 len=${data.size}")
        val peer = Contact.parse(data)?.takeIf { !sending || it.port > 0 } ?: return finish("对方正忙，请稍后再试")
        contact = peer
        if (sending) join(InetAddress.getByName(peer.address), local!!, peer.port) else welcome()
    }

    /** Listens for the peer once this device is in the group and the peer said where it is. */
    private fun welcome() {
        val local = local ?: return
        val contact = contact ?: return
        open(local, contact.address).start { port ->
            main.post { if (active) introduce(REUSE_REPLY, port) }
        }
    }

    // The direct link

    override fun onGroupReady(group: P2pLink.GroupInfo, owner: InetAddress) {
        val client = owner.hostAddress!!.substringBeforeLast('.') + ".2"
        open(owner, client).start { port ->
            main.post {
                if (active) {
                    val own = Invitation(client, group.ssid, group.bssid, group.passphrase, group.frequency, port)
                    Journal.i("P2P>> 33/3 ver=${channel.peerVersion}")
                    channel.send(GROUP, 3, own.encode())
                }
            }
        }
    }

    override fun onJoined(owner: InetAddress, link: String) {
        val address = invitation?.let { reserved(it.address, owner.hostAddress!!) }
        Journal.i("P2P<< joined")
        thread(name = "Group address") {
            try {
                val assigned = address != null && host.assign(link, address)
                val local = if (assigned) InetAddress.getByName(address) else
                    NetworkInterface.getByName(link).inetAddresses.asSequence().first { it is Inet4Address }
                Journal.i("直连地址 assigned=$assigned")
                main.post {
                    if (!active) return@post
                    this.local = local
                    if (member == null) join(owner, local, invitation!!.port)
                    else if (sending) propose()
                    else welcome()
                }
            } catch (e: Exception) {
                Journal.w("设置直连地址失败", e)
                main.post { finish("无法使用对方指定的直连地址") }
            }
        }
    }

    override fun onFailure(reason: String) {
        if (member == null || !sending) return finish(reason)
        host.memberships.remove(channel.peerKey)
        restart(reason)
    }

    private fun open(local: InetAddress, client: String): DirectSession {
        main.removeCallbacks(timeout)
        val receiver = DtcpReceiver(host.callback, context.filesDir, host.avatar, Journal::i)
        val sender = parcel?.let {
            DtcpSender(this, host.name, it.thumbnail, it.link, ::SegmentedDatagrams, Journal::i)
        }
        return DirectSession(local, client, identity, receiver, sender, parcel?.files.orEmpty(), { error ->
            main.post { ended(error) }
        }, Journal::i).also { direct = it }
    }

    private fun join(owner: InetAddress, local: InetAddress, port: Int) {
        open(local, owner.hostAddress!!).connect(owner, port)
    }

    /** An owner that ignores this device for its address leaves it without an answer; the known group helps next time. */
    private fun ended(error: String?) {
        if (!active) return
        if (cancelled || direct!!.heard || host.assignable || hotspot) return finish(error)
        if (member != null) return finish(NEEDS_ROOT)
        val past = invitation?.let { Membership(it.ssid, it.passphrase, it.frequency, mac) } ?: return finish(error)
        Journal.i("对方没有回应，记住直连组")
        host.memberships[channel.peerKey] = past
        if (sending) restart(NEEDS_ROOT) else finish("已记住对方的直连组，请在对方设备上再发送一次")
    }

    // Sending

    override fun onAvatar(data: ByteArray) { parcel?.outgoing?.onAvatar(data) }
    override fun onWaiting() { parcel?.outgoing?.onWaiting() }
    override fun onProgress(percent: Int, bytes: Long, total: Long) { parcel?.outgoing?.onProgress(bytes) }
    override fun onDone() { main.post { sent = true } }
    override fun onError(code: Int, message: String?) {
        main.post { failure = if (code == REJECTED) "对方拒绝了接收" else message }
    }

    // The end

    override fun cancel() {
        val session = direct ?: return finish("已取消")
        cancelled = true
        thread(name = "DTCP cancel") { session.abort() }
        main.postDelayed({ finish("已取消") }, 500)
    }

    /** Sends again over a new connection, or fails with [reason] after too many times. */
    private fun restart(reason: String) {
        if (!active) return
        if (retries == 0) return finish(reason)
        Journal.i("重新连接对方")
        val next = Exchange(context, host, parcel, retries - 1)
        host.active = next
        release()
        main.postDelayed({ if (next.active) next.start() }, RESTART_MILLIS)
    }

    private fun release() {
        main.removeCallbacks(timeout)
        direct?.close()
        group.removeGroup()
        central?.close()
    }

    override fun finish(reason: String?) {
        if (!active) return
        Journal.i("会话结束: sent=$sent failed=${failure != null || reason != null}")
        host.active = null
        release()
        if (parcel != null) {
            parcel.outgoing.onFinished(if (sent) null else failure ?: reason ?: "连接中断")
        } else {
            hangUp()
            if (reason != null) host.callback.onError(-1, reason)
            host.callback.onClosed()
        }
    }
}
