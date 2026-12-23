package com.claudex.hymony.dtcp

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Sending side of nStackX DFile. The [bursts] block when the link is busy, which sets the pace. */
internal class DFileSender(private val socket: DatagramSocket, private val peer: InetSocketAddress,
                           private val bursts: Bursts, private val key: ByteArray?, private val trace: (String) -> Unit) {
    private companion object {
        const val CONNECTION_P2P: Short = 1
        const val RESET = 9
        const val START_FLAG = 0
        const val CONTINUE_FLAG = 1
        const val END_FLAG = 3
        const val REPEAT_FLAG = 4
        const val RETRY = 500L
        const val TICK = 100L
        const val IDLE = 10000L
        /** Requests are repeated until the block arrives, so one that was just answered is skipped. */
        const val ANSWERED = 100L
        const val WORKERS = 3
        const val SLOTS = 8
        /** The fewest blocks per [TICK], about 6 MB/s. */
        const val SLOWEST = 400L
        /** Where it starts, about 140 MB/s: a faster start could run out of the window of the receiver. */
        const val INITIAL = 10000L

        fun now() = System.nanoTime() / 1000000
    }

    private class Entry(val id: Int, val file: File, val size: Long, val first: Long, val blocks: Long)

    private val added = if (key != null) BlockCipher.ADDED else 0
    private val blockSize = DFile.MTU - DFile.OVERHEAD - added
    private val arrived = LinkedBlockingQueue<DFile.Frame>()
    private val workers = Executors.newFixedThreadPool(WORKERS)
    private val free = ArrayDeque(List(SLOTS) { Slot() })
    /** For blocks that are sent again. */
    private val single = Slot()

    /** Calls [begin] with the number of each part before its files. */
    fun send(parts: List<List<Pair<File, Item>>>, poll: () -> Unit, begin: (Int) -> Unit, progress: (Int) -> Unit) {
        try {
            transfer(parts, poll, begin, progress)
        } finally {
            workers.shutdownNow()
        }
    }

    private fun transfer(parts: List<List<Pair<File, Item>>>, poll: () -> Unit, begin: (Int) -> Unit,
                         progress: (Int) -> Unit) {
        thread(name = "DFile replies") {
            val packet = DatagramPacket(ByteArray(DFile.MTU), DFile.MTU)
            try {
                while (true) {
                    packet.length = packet.data.size
                    socket.receive(packet)
                    if (packet.socketAddress == peer) DFile.parse(packet.data.copyOf(packet.length))?.let(arrived::add)
                }
            } catch (e: IOException) {
                trace("DFILE<< ${e.javaClass.simpleName}")
            }
        }
        connect(poll)
        parts.forEachIndexed { index, part ->
            begin(index)
            var first = 0L
            val entries = part.mapIndexed { i, (file, item) ->
                val blocks = (item.fileSize + blockSize - 1) / blockSize
                Entry(i + 1, file, item.fileSize, first, blocks).also { first += blocks }
            }
            announce(index + 1, part.map { it.second }, poll)
            Blocks(index + 1, entries, first, poll, progress).use(Blocks::send)
        }
    }

    private fun send(frame: ByteArray) = socket.send(DatagramPacket(frame, frame.size, peer))

    /** Repeats [frames] until [answered] accepts a reply. */
    private fun request(poll: () -> Unit, frames: () -> List<ByteArray>, answered: (DFile.Frame) -> Boolean) {
        val deadline = now() + IDLE
        while (now() < deadline) {
            poll()
            frames().forEach(::send)
            val retry = now() + RETRY
            while (now() < retry) {
                val frame = arrived.poll(RETRY, TimeUnit.MILLISECONDS) ?: break
                if (answered(frame)) return
            }
        }
        throw IOException("等待对方接收文件超时")
    }

    /** Offers no optional capabilities, which selects plain acknowledgements and frames. */
    private fun connect(poll: () -> Unit) {
        val setting = DFile.frame(DFile.SETTING, 0, ByteBuffer.allocate(24).putShort(DFile.MTU.toShort())
            .putShort(CONNECTION_P2P).putInt(1).putInt(0).putInt(0).putInt(DFile.MTU).putInt(0).array())
        request(poll, { listOf(setting) }) { it.type == DFile.SETTING }
        trace("DFILE<< setting")
    }

    private fun announce(id: Int, items: List<Item>, poll: () -> Unit) {
        val waiting = items.indices.map { it + 1 }.toMutableSet()
        request(poll, {
            val units = waiting.map { file ->
                val name = items[file - 1].fileName.toByteArray()
                ByteBuffer.allocate(12 + name.size).putShort(file.toShort()).putLong(items[file - 1].fileSize)
                    .putShort(name.size.toShort()).put(name).array()
            }
            val lists = mutableListOf(mutableListOf<ByteArray>())
            for (unit in units) {
                if (lists.last().sumOf { it.size } + unit.size > DFile.MTU - 10) lists.add(mutableListOf())
                lists.last().add(unit)
            }
            lists.map { list ->
                val body = ByteBuffer.allocate(2 + list.sumOf { it.size }).putShort(items.size.toShort())
                list.forEach(body::put)
                DFile.frame(DFile.HEADER, id, body.array())
            }
        }) { frame ->
            check(frame, id)
            if (frame.type == DFile.HEADER_CONFIRM && frame.transfer == id) {
                while (frame.body.remaining() >= 2) waiting.remove(frame.body.short.toInt())
            }
            waiting.isEmpty()
        }
        trace("DFILE>> transfer=$id files=${items.size} confirmed")
    }

    /** Also repeats the last word on an [id] before this one, which the receiver waits for. */
    private fun check(frame: DFile.Frame, id: Int) {
        if (frame.type == RESET && frame.transfer == id) throw IOException("对方中止了文件传输")
        if (frame.type == DFile.DONE && frame.transfer < id) send(DFile.frame(DFile.DONE_ACK, frame.transfer, byteArrayOf()))
    }

    /**
     * Slows down when the receiver misses many blocks and speeds up again while it does not.
     * The link itself holds back what it cannot take, so the limit only grows while it is reached.
     */
    private class Pace {
        private var limit = INITIAL
        private var started = now()
        private var slowed = 0L
        private var sent = 0L
        private var lost = 0L

        fun sent(blocks: Int) {
            sent += blocks
        }

        fun lost() {
            lost++
        }

        /** Whether more blocks may go out now. */
        fun allows(): Boolean {
            val time = now()
            val elapsed = time - started
            if (elapsed >= TICK) {
                // Requests lag behind the loss, so each reduction gets time to show.
                if (lost > sent / 20 && time - slowed >= 3 * TICK) {
                    limit = maxOf(sent * TICK / elapsed * 3 / 4, SLOWEST)
                    slowed = time
                } else if (lost <= sent / 100 && sent >= limit * 4 / 5) limit += limit / 20
                started = time
                sent = 0
                lost = 0
                return true
            }
            return sent <= limit * elapsed / TICK
        }
    }

    /** A burst of new blocks, made ready ahead of time by the workers. */
    private inner class Slot {
        private val cipher = key?.let(::BlockCipher)
        private val content = ByteBuffer.allocateDirect(Bursts.COUNT * blockSize)
        val frames: ByteBuffer = ByteBuffer.allocateDirect(Bursts.COUNT * DFile.MTU)

        fun fill(id: Int, entry: Entry, source: FileChannel, number: Long, count: Int, flags: Int) {
            val offset = number * blockSize
            val size = minOf(count.toLong() * blockSize, entry.size - offset).toInt()
            content.clear().limit(size)
            while (content.hasRemaining()) {
                if (source.read(content, offset + content.position()) < 0) throw IOException("暂存文件不完整")
            }
            frames.clear()
            for (i in 0 until count) {
                val block = number + i
                content.limit(minOf((i + 1) * blockSize, size)).position(i * blockSize)
                val place = when (block) {
                    entry.blocks - 1 -> END_FLAG
                    0L -> START_FLAG
                    else -> CONTINUE_FLAG
                }
                frames.put(DFile.DATA.toByte()).put((flags or place).toByte()).putShort(0).putShort(id.toShort())
                    .putShort((6 + content.remaining() + added).toShort()).putShort(entry.id.toShort()).putInt(block.toInt())
                if (cipher != null) cipher.seal(content, frames) else frames.put(content)
            }
            frames.flip()
        }
    }

    private class Job(val slot: Slot, val source: FileChannel, val count: Int, val size: Int, val last: Boolean,
                      val ready: Future<*>)

    private inner class Blocks(private val id: Int, private val entries: List<Entry>, private val total: Long,
                               private val poll: () -> Unit, private val progress: (Int) -> Unit) : Closeable {
        private val requested = LinkedHashSet<Long>()
        private val answered = HashMap<Long, Long>()
        private val pace = Pace()
        private val jobs = ArrayDeque<Job>()
        private var next = 0L
        private var planned = 0L
        private var file: Entry? = null
        private var source: FileChannel? = null
        private var repeated: Entry? = null
        private var repeatedSource: FileChannel? = null

        fun send() {
            var heard = now()
            var ticked = 0L
            var sent = now()
            val started = now()
            while (true) {
                val time = now()
                if (time - ticked >= TICK) {
                    poll()
                    ticked = time
                }
                val busy = requested.isNotEmpty() || next < total
                val held = busy && !pace.allows()
                val frame = if (busy && !held) arrived.poll() else arrived.poll(if (held) 1 else TICK, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    check(frame, id)
                    if (frame.transfer != id) continue
                    heard = time
                    if (frame.type == DFile.DATA_ACK) accept(frame.body)
                    if (frame.type == DFile.DONE) break
                    continue
                }
                if (time - heard >= IDLE) throw IOException("对方停止响应")
                if (held) continue
                if (requested.isNotEmpty()) {
                    val index = requested.first()
                    requested.remove(index)
                    answered[index] = time
                    repeat(index)
                } else if (next < total) {
                    plan()
                    advance(jobs.removeFirst())
                } else if (total > 0 && time - sent >= RETRY) {
                    // The receiver may not know of blocks after the last one it got.
                    repeat(total - 1)
                } else continue
                sent = time
            }
            repeat(3) { send(DFile.frame(DFile.DONE_ACK, id, byteArrayOf())) }
            trace("DFILE>> transfer=$id done blocks=$total repeated=${answered.size} ms=${now() - started}")
        }

        /** Reads the requested blocks, which follow the receiving rate and their number. */
        private fun accept(body: ByteBuffer) {
            if (body.remaining() < 6) return
            body.position(body.position() + 6)
            val time = now()
            while (body.remaining() >= 6) {
                val entry = entries.getOrNull(body.short.toInt() - 1)
                val block = body.int.toLong() and 0xffffffffL
                if (entry == null || block >= entry.blocks) throw IOException("对方请求了无效的数据块")
                val index = entry.first + block
                if (index < next && time - (answered[index] ?: 0) >= ANSWERED && requested.add(index)) pace.lost()
            }
        }

        private fun entryOf(index: Long) = entries.last { it.first <= index && it.blocks > 0 }

        /** Gives every free slot the next blocks of a single file. */
        private fun plan() {
            while (free.isNotEmpty() && planned < total) {
                val entry = file?.takeIf { planned < it.first + it.blocks } ?: entryOf(planned).also {
                    file = it
                    source = FileChannel.open(it.file.toPath())
                }
                val slot = free.removeFirst()
                val channel = source!!
                val number = planned - entry.first
                val count = minOf(Bursts.COUNT.toLong(), entry.blocks - number).toInt()
                val last = number + count == entry.blocks
                val size = if (last) (entry.size - number * blockSize).toInt() else count * blockSize
                val ready = workers.submit { slot.fill(id, entry, channel, number, count, 0) }
                jobs.add(Job(slot, channel, count, size, last, ready))
                if (last) source = null
                planned += count
            }
        }

        private fun advance(job: Job) {
            try {
                job.ready.get()
            } catch (e: ExecutionException) {
                throw e.cause!!
            } finally {
                if (job.last) job.source.close()
            }
            bursts.send(job.slot.frames, DFile.MTU)
            pace.sent(job.count)
            free.add(job.slot)
            next += job.count
            progress(job.size)
        }

        private fun repeat(index: Long) {
            val entry = repeated?.takeIf { index in it.first until it.first + it.blocks } ?: entryOf(index).also {
                repeatedSource?.close()
                repeated = it
                repeatedSource = FileChannel.open(it.file.toPath())
            }
            single.fill(id, entry, repeatedSource!!, index - entry.first, 1, REPEAT_FLAG)
            bursts.send(single.frames, DFile.MTU)
            pace.sent(1)
        }

        override fun close() {
            jobs.forEach { it.source.close() }
            source?.close()
            repeatedSource?.close()
        }
    }
}
