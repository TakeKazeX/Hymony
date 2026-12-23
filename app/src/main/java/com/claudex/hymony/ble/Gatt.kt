@file:Suppress("MissingPermission")
package com.claudex.hymony.ble

import android.bluetooth.*
import android.bluetooth.BluetoothGattCharacteristic.*
import android.content.Context
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.CINNAMON_BUN
import android.os.Handler import com.claudex.hymony.Journal
import androidx.annotation.RequiresApi
import java.util.UUID

internal fun uuid(code: String) = UUID.fromString("0000$code-0000-1000-8000-00805f9b34fb")
private val serviceId = uuid("fe35")
private val upload = uuid("2a00")
private val download = uuid("2a01")
private val subscription = uuid("2902")
private val enabled = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE

internal interface Endpoint {
    fun connected(send: (ByteArray) -> Unit)
    fun received(value: ByteArray)
    fun disconnected(reason: String)
}

private class Queue(val endpoint: Endpoint, val submit: (ByteArray) -> Int) {
    private val pending = ArrayDeque<ByteArray>()
    var mtu = 23
    fun write(packet: ByteArray) {
        val idle = pending.isEmpty()
        val limit = minOf(mtu - 3, 512)
        for (start in packet.indices step limit) {
            pending.addLast(packet.copyOfRange(start, minOf(start + limit, packet.size)))
        }
        if (idle) next()
    }
    fun complete(status: Int) {
        if (status != 0) return endpoint.disconnected("蓝牙写入失败 $status")
        pending.removeFirst()
        next()
    }
    private fun next() {
        val result = submit(pending.firstOrNull() ?: return)
        if (result != 0) endpoint.disconnected("蓝牙提交失败 $result")
    }
}

internal class Central(private val endpoint: Endpoint) : BluetoothGattCallback() {
    private var link: BluetoothGatt? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private val queue = Queue(endpoint) {
        link!!.writeCharacteristic(tx, it, WRITE_TYPE_DEFAULT)
    }

    fun start(context: Context, device: BluetoothDevice) {
        link = if (SDK_INT >= CINNAMON_BUN) connect(context, device) else device.connectGatt(context, false, this,
            BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, Handler(context.mainLooper))
        if (link == null) endpoint.disconnected("无法连接蓝牙")
    }

    @RequiresApi(CINNAMON_BUN)
    private fun connect(context: Context, device: BluetoothDevice): BluetoothGatt? {
        val settings = BluetoothGattConnectionSettings.Builder().setTransport(BluetoothDevice.TRANSPORT_LE)
            .setAutoConnectEnabled(false).setAutomaticMtuEnabled(false).build()
        return device.connectGatt(settings, context.mainExecutor, this)
    }

    fun close() {
        link?.disconnect()
        link?.close()
        link = null
    }

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
        if (g !== link) return
        Journal.i("GATT state=$state status=$status")
        if (state != BluetoothProfile.STATE_CONNECTED || !g.discoverServices())
            endpoint.disconnected("蓝牙已断开 $status")
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
        if (g !== link) return
        Journal.i("GATT services status=$status hasFe35=${g.getService(serviceId) != null}")
        val service = g.getService(serviceId)
        tx = service?.getCharacteristic(upload) ?: return endpoint.disconnected("对方没有鸿蒙 Harmony 分享服务")
        if (!g.requestMtu(503)) subscribe(g)
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        if (g !== link) return
        if (status == 0) queue.mtu = mtu
        subscribe(g)
    }

    private fun subscribe(g: BluetoothGatt) {
        val rx = tx.service.getCharacteristic(download)
        val descriptor = rx?.getDescriptor(subscription)
        if (descriptor == null || !g.setCharacteristicNotification(rx, true) ||
            g.writeDescriptor(descriptor, enabled) != BluetoothStatusCodes.SUCCESS) endpoint.disconnected("无法订阅分享服务")
    }

    override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (g !== link) return
        Journal.i("GATT cccd status=$status mtu=${queue.mtu}")
        if (status == 0) endpoint.connected(queue::write) else endpoint.disconnected("订阅失败 $status")
    }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        if (g === link && c.uuid == download) endpoint.received(value)
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
        if (g === link) queue.complete(status)
    }
}

/** Several devices can connect at once. [welcome] gets the means to hang up on a new one. */
internal class Peripheral(context: Context, private val welcome: (hangUp: () -> Unit) -> Endpoint, val failed: (Int) -> Unit) :
    BluetoothGattServerCallback() {
    private val main = Handler(context.mainLooper)
    private val manager = context.getSystemService(BluetoothManager::class.java)!!
    private val notify = BluetoothGattCharacteristic(download, PROPERTY_NOTIFY or PROPERTY_INDICATE, PERMISSION_READ)
    private var server: BluetoothGattServer? = null
    private val sizes = mutableMapOf<BluetoothDevice, Int>()
    private val queues = mutableMapOf<BluetoothDevice, Queue>()

    fun open(context: Context): Boolean {
        val service = BluetoothGattService(serviceId, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(upload,
            PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE or PROPERTY_READ or PROPERTY_NOTIFY,
            PERMISSION_READ or PERMISSION_WRITE))
        notify.addDescriptor(BluetoothGattDescriptor(subscription,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(notify)
        server = manager.openGattServer(context, this)
        return server?.addService(service) == true
    }

    private fun hangUp(device: BluetoothDevice) {
        if (queues.remove(device) != null) server?.cancelConnection(device)
    }

    fun close() {
        queues.keys.toList().forEach(::hangUp)
        server?.close()
        server = null
    }

    override fun onServiceAdded(status: Int, service: BluetoothGattService) {
        if (status != 0) main.post { if (server != null) failed(status) }
    }

    override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
        if (state == BluetoothProfile.STATE_DISCONNECTED) main.post {
            sizes.remove(d)
            queues.remove(d)?.endpoint?.disconnected("对方已断开蓝牙")
        }
    }

    override fun onMtuChanged(d: BluetoothDevice, mtu: Int) {
        main.post {
            sizes[d] = mtu
            queues[d]?.mtu = mtu
        }
    }

    override fun onDescriptorWriteRequest(d: BluetoothDevice, id: Int, desc: BluetoothGattDescriptor,
        prepared: Boolean, respond: Boolean, offset: Int, value: ByteArray) {
        main.post {
            val host = server ?: return@post
            val accepted = desc.uuid == subscription && !prepared && offset == 0 && value.contentEquals(enabled)
            if (accepted && d !in queues) {
                val endpoint = welcome { hangUp(d) }
                val queue = Queue(endpoint) { host.notifyCharacteristicChanged(d, notify, false, it) }
                queue.mtu = sizes[d] ?: 23
                queues[d] = queue
                endpoint.connected(queue::write)
            }
            if (respond) host.sendResponse(d, id, if (accepted) 0 else 6, 0, null)
        }
    }

    override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic,
        prepared: Boolean, respond: Boolean, offset: Int, value: ByteArray) {
        main.post {
            val queue = queues[d]
            val accepted = queue != null && c.uuid == upload && !prepared && offset == 0
            if (respond) server?.sendResponse(d, id, if (accepted) 0 else 6, 0, null)
            if (accepted) queue.endpoint.received(value)
        }
    }

    override fun onCharacteristicReadRequest(d: BluetoothDevice, id: Int, offset: Int, c: BluetoothGattCharacteristic) {
        main.post { server?.sendResponse(d, id, 0, offset, "Hymony".toByteArray()) }
    }

    override fun onDescriptorReadRequest(d: BluetoothDevice, id: Int, offset: Int, desc: BluetoothGattDescriptor) {
        main.post { server?.sendResponse(d, id, 0, offset, if (d in queues) enabled else ByteArray(2)) }
    }

    override fun onNotificationSent(d: BluetoothDevice, status: Int) {
        main.post { queues[d]?.complete(status) }
    }
}
