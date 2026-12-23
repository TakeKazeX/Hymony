package com.claudex.hymony.dtcp

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructCmsghdr
import android.system.StructMsghdr
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/** Sends many datagrams of [send]'s size at once, of which only the last may be shorter. */
interface Bursts : Closeable {
    fun send(datagrams: ByteBuffer, size: Int)

    companion object {
        /** What one call takes: 64 KiB with headers, in at most 64 datagrams. */
        const val COUNT = 44
    }
}

internal class SingleDatagrams(private val socket: DatagramSocket, private val peer: InetSocketAddress) : Bursts {
    override fun send(datagrams: ByteBuffer, size: Int) {
        while (datagrams.hasRemaining()) {
            val bytes = ByteArray(minOf(size, datagrams.remaining())).also(datagrams::get)
            socket.send(DatagramPacket(bytes, bytes.size, peer))
        }
    }

    override fun close() {}
}

/** Leaves cutting the data into datagrams to the kernel, which saves most of the cost of sending them. */
internal class SegmentedDatagrams(socket: DatagramSocket, private val peer: InetSocketAddress) : Bursts {
    private val descriptor = ParcelFileDescriptor.fromDatagramSocket(socket)

    override fun send(datagrams: ByteBuffer, size: Int) {
        val segment = StructCmsghdr(OsConstants.SOL_UDP, OsConstants.UDP_SEGMENT, size.toShort())
        try {
            Os.sendmsg(descriptor.fileDescriptor, StructMsghdr(peer, arrayOf(datagrams), arrayOf(segment), 0), 0)
        } catch (e: ErrnoException) {
            throw IOException("发送文件数据失败", e)
        }
    }

    override fun close() = descriptor.close()
}
