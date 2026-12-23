package com.claudex.hymony.dtcp

import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Receiving side of nStackX DFile, the UDP transfer HarmonyOS senders use.
 * Frames are `type, flag, session(2), transfer(2), length(2)` followed by the payload, big endian.
 * One thread empties the socket and others decrypt, so that storing the files does not make it overflow.
 */
internal class DFile(private val socket: DatagramSocket, private val peer: InetAddress, private val key: ByteArray?,
                     private val trace: (String) -> Unit) {
    companion object {
        const val HEADER = 1
        const val HEADER_CONFIRM = 2
        const val DATA = 4
        const val DATA_ACK = 5
        const val DONE = 6
        const val DONE_ACK = 7
        const val SETTING = 8

        const val MTU = 1472
        /** Frame header, file id and block number. */
        const val OVERHEAD = 14
        private const val WINDOW = 32768L
        private const val TICK = 100L
        private const val QUIET = 300L
        private const val IDLE = 10000L
        private const val ENTRIES = (MTU - OVERHEAD) / 6
        /** The sender slows down only when told of 3000 missing blocks, and at the end sends nothing but requested ones. */
        private const val REQUESTS = 64
        private const val QUEUE = 8192
        private const val WORKERS = 3
        private const val SHARE = 32

        fun frame(type: Int, transfer: Int, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + payload.size).put(type.toByte()).put(0).putShort(0)
                .putShort(transfer.toShort()).putShort(payload.size.toShort()).put(payload).array()

        /** The frame in [bytes], or null if its length is wrong. */
        fun parse(bytes: ByteArray, size: Int = bytes.size): Frame? {
            if (size < 8) return null
            val body = ByteBuffer.wrap(bytes, 0, size)
            val type = body.get().toInt()
            body.get()
            body.short
            val transfer = body.word()
            return if (body.word() == body.remaining()) Frame(type, transfer, body) else null
        }

        private fun ids(values: Collection<Int>): ByteArray =
            ByteBuffer.allocate(values.size * 2).apply { values.forEach { putShort(it.toShort()) } }.array()

        private fun ByteBuffer.word() = short.toInt() and 0xffff
        private fun now() = System.nanoTime() / 1000000
    }

    class Frame(val type: Int, val transfer: Int, val body: ByteBuffer)
    private class Entry(val item: Item, val first: Long, val blocks: Long)
    /** What came from [sender], or the [error] that ended receiving. */
    private class Arrival(val sender: SocketAddress?, val frame: Frame?, val error: IOException? = null)

    private val added = if (key != null) BlockCipher.ADDED else 0
    private val sealed = ArrayBlockingQueue<Arrival>(QUEUE)
    private val opened = ArrayBlockingQueue<Arrival>(QUEUE)
    private val ready = ArrayDeque<Arrival>()
    private var target: SocketAddress? = null
    private var blockSize = MTU - OVERHEAD - added
    private val finished = mutableSetOf<Int>()

    /**
     * Every part of the list arrives as transfers of its own, each numbering its files from 1. [settle] waits until all
     * files given to [store] are really stored, before the sender is told so. Closes the socket.
     */
    fun receive(parts: () -> List<Item>?, poll: () -> Unit, settle: () -> Unit,
                store: (Item, (write: (ByteArray) -> Unit) -> Unit) -> Unit) {
        val threads = List(if (key != null) WORKERS else 0) { thread(name = "DFile decryption") { open(BlockCipher(key!!)) } } +
            thread(name = "DFile datagrams") { read(if (key != null) sealed else opened) }
        try {
            while (true) {
                val files = parts() ?: break
                var done = 0
                while (done < files.size) done += transfer(files.drop(done), poll, settle, store)
            }
        } finally {
            socket.close()
            threads.forEach(Thread::interrupt)
        }
    }

    private fun read(queue: ArrayBlockingQueue<Arrival>) {
        val packet = DatagramPacket(ByteArray(65536), 65536)
        try {
            while (true) {
                packet.length = packet.data.size
                socket.receive(packet)
                if (packet.address != peer) continue
                val frame = parse(packet.data.copyOf(packet.length)) ?: continue
                queue.put(Arrival(packet.socketAddress, frame))
            }
        } catch (e: IOException) {
            opened.offer(Arrival(null, null, e))
        } catch (_: InterruptedException) {
        }
    }

    private fun open(cipher: BlockCipher) {
        val share = ArrayList<Arrival>(SHARE)
        try {
            while (true) {
                share.add(sealed.take())
                sealed.drainTo(share, SHARE - 1)
                for (arrival in share) opened.put(open(cipher, arrival))
                share.clear()
            }
        } catch (_: InterruptedException) {
        }
    }

    /** Puts the plain content of a data frame in place of the encrypted one. */
    private fun open(cipher: BlockCipher, arrival: Arrival): Arrival {
        val frame = arrival.frame!!
        val body = frame.body
        if (frame.type != DATA || body.remaining() <= 6 + added) return arrival
        val start = body.position()
        return try {
            val content = cipher.open(body.array(), start + 6, body.remaining() - 6)
            Arrival(arrival.sender, Frame(DATA, frame.transfer,
                ByteBuffer.allocate(6 + content.size).put(body.array(), start, 6).put(content).apply { flip() }))
        } catch (e: IOException) {
            Arrival(null, null, e)
        }
    }

    private fun send(type: Int, transfer: Int, payload: ByteArray) {
        val bytes = frame(type, transfer, payload)
        socket.send(DatagramPacket(bytes, bytes.size, target))
    }

    private fun next(): Frame? {
        if (ready.isEmpty()) {
            ready.add(opened.poll(50, TimeUnit.MILLISECONDS) ?: return null)
            opened.drainTo(ready, SHARE)
        }
        val arrival = ready.removeFirst()
        arrival.error?.let { throw it }
        val frame = arrival.frame!!
        if (frame.type != SETTING) return frame.takeIf { target != null }
        if (frame.body.remaining() >= 4) setting(frame.body, arrival.sender!!)
        return null
    }

    /** Answers without optional capabilities, which selects plain acknowledgements and frames. */
    private fun setting(body: ByteBuffer, sender: SocketAddress) {
        trace("DFILE<< setting len=${body.remaining()}")
        val mtu = minOf(body.word(), MTU)
        if (mtu <= OVERHEAD + added) throw IOException("DFile 分块大小无效")
        val connection = body.short
        blockSize = mtu - OVERHEAD - added
        target = sender
        send(SETTING, 0, ByteBuffer.allocate(24).putShort(MTU.toShort()).putShort(connection)
            .putInt(1).putInt(0).putInt(0).putInt(mtu).putInt(0).array())
    }

    private fun transfer(files: List<Item>, poll: () -> Unit, settle: () -> Unit,
                         store: (Item, (write: (ByteArray) -> Unit) -> Unit) -> Unit): Int {
        val (id, count) = names(files, poll)
        val started = now()
        var first = 0L
        val entries = files.take(count).map { item ->
            val blocks = (item.fileSize + blockSize - 1) / blockSize
            Entry(item, first, blocks).also { first += blocks }
        }
        val blocks = Blocks(id, entries, first, poll)
        entries.forEach { entry ->
            store(entry.item) { write ->
                repeat(entry.blocks) { write(blocks.take()) }
            }
        }
        settle()
        trace("DFILE<< transfer=$id done blocks=$first requested=${blocks.requested} ms=${now() - started}")
        finish(id, count)
        return count
    }

    private inline fun repeat(times: Long, action: () -> Unit) {
        for (i in 0 until times) action()
    }

    /** Collects the file list and returns the transfer id with its number of files. */
    private fun names(files: List<Item>, poll: () -> Unit): Pair<Int, Int> {
        val seen = sortedSetOf<Int>()
        var current = 0
        var deadline = now() + IDLE
        while (now() < deadline) {
            poll()
            val frame = next() ?: continue
            if (frame.type != HEADER || frame.transfer in finished) continue
            if (current == 0) current = frame.transfer
            if (frame.transfer != current) continue
            deadline = now() + IDLE
            val body = frame.body
            val count = body.word()
            if (count !in 1..files.size) throw IOException("DFile 文件数量不匹配（$count/${files.size}）")
            while (body.hasRemaining()) {
                val file = body.word()
                val size = body.long
                val nameLength = body.word()
                body.position(body.position() + nameLength)
                trace("DFILE<< transfer=$current file=$file/$count size=$size")
                if (file > count || file > 0 && files[file - 1].fileSize != size) throw IOException("DFile 文件清单不匹配")
                seen.add(file)
            }
            send(HEADER_CONFIRM, current, ids(seen))
            if (seen.count { it > 0 } == count) return current to count
        }
        throw IOException("等待 DFile 文件清单超时")
    }

    private fun finish(id: Int, count: Int) {
        finished.add(id)
        kotlin.repeat(20) {
            send(DONE, id, ids((1..count).toList()))
            val deadline = now() + 200
            while (now() < deadline) {
                val frame = next() ?: continue
                if (frame.type == DONE_ACK && frame.transfer == id) return trace("DFILE<< transfer=$id acknowledged")
            }
        }
        // Every file is already stored, so a lost acknowledgement does not fail the transfer.
        trace("DFILE<< transfer=$id not acknowledged")
    }

    /** Puts the data blocks of one transfer back in order and requests the missing ones. */
    private inner class Blocks(private val id: Int, private val entries: List<Entry>, private val total: Long,
                               private val poll: () -> Unit) {
        private val waiting = HashMap<Long, ByteArray>()
        private var position = 0L
        private var seen = -1L
        private var settled = -1L
        private var frames = 0
        var requested = 0L
            private set
        private var arrived = now()
        private var ticked = now()

        fun take(): ByteArray {
            while (true) {
                if (now() - ticked >= TICK) tick()
                waiting.remove(position)?.let {
                    position++
                    return it
                }
                if (now() - arrived >= IDLE) throw IOException("接收文件数据超时")
                next()?.let(::accept)
            }
        }

        private fun accept(frame: Frame) {
            if (frame.transfer != id) return
            // The sender repeats the file list when our confirmation is lost.
            if (frame.type == HEADER) return send(HEADER_CONFIRM, id, confirmation(frame.body))
            if (frame.type != DATA || frame.body.remaining() <= 6) return
            val file = frame.body.word()
            val block = frame.body.int.toLong() and 0xffffffffL
            val entry = entries.getOrNull(file - 1)
            if (entry == null || block >= entry.blocks) throw IOException("DFile 数据块编号无效")
            val size = minOf(blockSize.toLong(), entry.item.fileSize - block * blockSize).toInt()
            if (frame.body.remaining() != size)
                throw IOException("DFile 数据块长度不符（${frame.body.remaining()}/$size）")
            arrived = now()
            frames++
            val index = entry.first + block
            seen = maxOf(seen, index)
            if (index < position || index >= position + WINDOW || index in waiting) return
            waiting[index] = ByteArray(size).also(frame.body::get)
        }

        private fun confirmation(body: ByteBuffer): ByteArray {
            body.short
            val listed = mutableListOf<Int>()
            while (body.hasRemaining()) {
                listed.add(body.word())
                body.long
                val length = body.word()
                body.position(body.position() + length)
            }
            return ids(listed)
        }

        /** The acknowledgement is also the sender's heartbeat, so it goes out without gaps too. */
        private fun tick() {
            poll()
            val time = now()
            val quiet = time - arrived >= QUIET
            val end = minOf(if (quiet) total else settled, position + WINDOW)
            val missing = (position until end).asSequence().filter { it !in waiting }.take(ENTRIES * REQUESTS).toList()
            requested += missing.size
            val rate = (frames * 5 / (time - ticked)).toInt()
            val chunks = missing.chunked(ENTRIES).ifEmpty { listOf(emptyList()) }
            chunks.forEach { chunk ->
                val payload = ByteBuffer.allocate(6 + chunk.size * 6).putShort(rate.toShort()).putInt(missing.size)
                chunk.forEach { index ->
                    val file = entries.indexOfLast { it.first <= index && it.blocks > 0 }
                    payload.putShort((file + 1).toShort()).putInt((index - entries[file].first).toInt())
                }
                send(DATA_ACK, id, payload.array())
            }
            settled = seen
            frames = 0
            ticked = time
        }
    }
}
