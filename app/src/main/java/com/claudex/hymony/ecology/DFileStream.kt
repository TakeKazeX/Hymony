package com.claudex.hymony.ecology

import com.claudex.hymony.dtcp.DFile
import com.claudex.hymony.dtcp.DtcpReceiver
import com.claudex.hymony.dtcp.Item
import com.claudex.hymony.dtcp.Outbound
import com.claudex.hymony.dtcp.validPath
import com.claudex.hymony.protocol.nonce
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val SIZE = 65535
private const val RESET = 9
private const val TAG = 16
private const val NONCE = 12
private const val ADDED = TAG + NONCE
private const val IDLE = 20_000L
/** The most files HarmonyOS puts into one transfer here. */
internal const val BATCH = 100
/** Receivers take header frames of the size of a datagram. */
private const val NAMES = 1400
/** How much may wait for blocks before it. */
private const val EARLY = 64L shl 20

private fun now() = System.nanoTime() / 1_000_000
private fun ByteBuffer.word() = short.toInt() and 0xffff

/** Takes ChaCha20 for the blocks and leaves the other frames in the clear, as both can be chosen. */
private val setting: ByteArray = ByteBuffer.allocate(100).putShort(1472).putShort(2).putInt(1).putLong(0).putInt(SIZE).putInt(0)
    .putInt(96, 3).array()

/** The frames of nStackX DFile over TCP: those of [DFile], but up to 64 KB long. Nothing gets lost, so there is no pacing. */
internal class Frames(private val socket: Socket) {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val buffer = ByteArray(1 shl 20)
    private var begin = 0
    private var end = 0

    init { socket.tcpNoDelay = true }

    fun write(data: ByteArray, size: Int = data.size) = output.write(data, 0, size)
    fun send(type: Int, transfer: Int, body: ByteArray) = write(DFile.frame(type, transfer, body))

    /** The next frame if it arrives within the time. Its body is only valid until the next call. */
    fun receive(millis: Int): DFile.Frame? {
        while (true) {
            if (end - begin >= 8) {
                val size = 8 + (ByteBuffer.wrap(buffer).getShort(begin + 6).toInt() and 0xffff)
                if (end - begin >= size) {
                    val frame = ByteBuffer.wrap(buffer, begin, size)
                    begin += size
                    val type = frame.get().toInt()
                    if (type == RESET) throw IOException("对方中止了文件传输")
                    frame.position(frame.position() + 3)
                    val transfer = frame.word()
                    frame.short
                    return DFile.Frame(type, transfer, frame)
                }
            }
            if (millis == 0 && input.available() == 0) return null
            if (buffer.size - begin <= SIZE + 8) {
                buffer.copyInto(buffer, 0, begin, end)
                end -= begin
                begin = 0
            }
            socket.soTimeout = millis.coerceAtLeast(1)
            val count = try {
                input.read(buffer, end, buffer.size - end)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (count < 0) throw IOException("对方关闭了文件通道")
            end += count
        }
    }
}

private class Blocks(key: ByteArray) {
    private val key = SecretKeySpec(key, "ChaCha20")
    private val cipher = Cipher.getInstance("ChaCha20-Poly1305")
    private val associated = ByteArray(64) { 'A'.code.toByte() }

    /** Puts ciphertext, tag and nonce at [offset] of [target] and returns their size. */
    fun seal(source: ByteArray, size: Int, target: ByteArray, offset: Int): Int {
        val nonce = nonce(NONCE)
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(nonce))
        cipher.updateAAD(associated)
        cipher.doFinal(source, 0, size, target, offset)
        nonce.copyInto(target, offset + size + TAG)
        return size + ADDED
    }

    fun open(source: ByteBuffer): ByteArray {
        val start = source.arrayOffset() + source.position()
        val sealed = source.remaining() - NONCE
        cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(source.array(), start + sealed, NONCE))
        cipher.updateAAD(associated)
        return cipher.doFinal(source.array(), start, sealed)
    }
}

/** The sending side. */
internal class DFileStreamSender(socket: Socket, key: ByteArray, private val trace: (String) -> Unit) {
    private companion object { const val BLOCK = SIZE - DFile.OVERHEAD - ADDED }

    private val frames = Frames(socket)
    private val blocks = Blocks(key)
    private val plain = ByteArray(BLOCK)
    private val frame = ByteArray(8 + SIZE)

    /** [poll] is called between blocks and while waiting, and [begin] with the files of each transfer before it. */
    fun send(files: List<Pair<Outbound, Item>>, poll: () -> Unit, begin: (Int, List<Item>) -> Unit, progress: (Int) -> Unit) {
        frames.send(DFile.SETTING, 0, setting)
        wait(0, poll) { it.type == DFile.SETTING }
        files.chunked(BATCH).forEachIndexed { index, part ->
            begin(index, part.map { it.second })
            announce(index + 1, part.map { it.second }, poll)
            transmit(index + 1, part, poll, progress)
        }
    }

    private fun wait(transfer: Int, poll: () -> Unit, accept: (DFile.Frame) -> Boolean) {
        var heard = now()
        while (now() - heard < IDLE) {
            poll()
            val next = frames.receive(100) ?: continue
            heard = now()
            if (next.transfer == transfer && accept(next)) return
        }
        throw IOException("等待对方接收文件超时")
    }

    private fun announce(id: Int, items: List<Item>, poll: () -> Unit) {
        val body = ByteBuffer.allocate(SIZE)
        fun flush() = frames.send(DFile.HEADER, id, body.array().copyOf(body.position()))
        body.putShort(items.size.toShort())
        items.forEachIndexed { index, item ->
            val name = item.fileName.toByteArray()
            if (body.position() > 2 && body.position() + 12 + name.size > NAMES) {
                flush()
                body.clear()
                body.putShort(items.size.toShort())
            }
            body.putShort((index + 1).toShort()).putLong(item.fileSize).putShort(name.size.toShort()).put(name)
        }
        flush()
        val waiting = (1..items.size).toMutableSet()
        wait(id, poll) { answer ->
            if (answer.type == DFile.HEADER_CONFIRM) while (answer.body.remaining() >= 2) waiting.remove(answer.body.word())
            waiting.isEmpty()
        }
    }

    private fun transmit(id: Int, files: List<Pair<Outbound, Item>>, poll: () -> Unit, progress: (Int) -> Unit) {
        val started = now()
        var done = false
        files.forEachIndexed { index, (outbound, item) ->
            outbound.file.inputStream().use { source ->
                val count = (item.fileSize + BLOCK - 1) / BLOCK
                for (number in 0 until count) {
                    poll()
                    // The receiver reports ten times a second, which would fill the connection in the end.
                    while (true) {
                        val next = frames.receive(0) ?: break
                        if (next.type == DFile.DONE && next.transfer == id) done = true
                    }
                    val size = minOf(BLOCK.toLong(), item.fileSize - number * BLOCK).toInt()
                    if (source.readNBytes(plain, 0, size) != size) throw IOException("文件在发送时改变了")
                    val sealed = blocks.seal(plain, size, frame, DFile.OVERHEAD)
                    ByteBuffer.wrap(frame).put(DFile.DATA.toByte())
                        .put((if (number == count - 1) 3 else if (number == 0L) 0 else 1).toByte()).putShort(0)
                        .putShort(id.toShort()).putShort((6 + sealed).toShort())
                        .putShort((index + 1).toShort()).putInt(number.toInt())
                    frames.write(frame, DFile.OVERHEAD + sealed)
                    progress(size)
                }
            }
        }
        if (!done) wait(id, poll) { it.type == DFile.DONE }
        frames.send(DFile.DONE_ACK, id, byteArrayOf())
        trace("DFILE>> transfer=$id files=${files.size} ms=${now() - started}")
    }
}

/** The receiving side. */
internal class DFileStreamReceiver(socket: Socket, key: ByteArray, private val trace: (String) -> Unit) {
    /** A file that gets its blocks in order, whatever order they arrive in. */
    private inner class Entry(val name: String, val size: Long) {
        val blocks = (size + block - 1) / block
        var position = 0L
        val early = HashMap<Long, ByteArray>()
        var draft: DtcpReceiver.Draft? = null
        val complete get() = position == blocks
    }

    private val frames = Frames(socket)
    private val blocks = Blocks(key)
    private var block = SIZE - DFile.OVERHEAD - ADDED
    private var beat = 0L
    private var held = 0L

    /** Takes transfers until [total] bytes have arrived. Names have a path only if [folders] may. */
    fun receive(total: Long, folders: Boolean, poll: () -> Unit, open: (String) -> DtcpReceiver.Draft, progress: (Int) -> Unit) {
        wait(poll) {
            if (it.type != DFile.SETTING || it.body.remaining() < 20) return@wait false
            val size = it.body.getInt(it.body.position() + 16)
            block = minOf(SIZE, size) - DFile.OVERHEAD - ADDED
            if (block <= 0) throw IOException("DFile 分块大小无效")
            frames.send(DFile.SETTING, 0, setting)
            true
        }
        var received = 0L
        do received += transfer(total - received, folders, poll, open, progress) while (received < total)
    }

    private fun wait(poll: () -> Unit, accept: (DFile.Frame) -> Boolean) {
        var heard = now()
        while (now() - heard < IDLE) {
            poll()
            val next = frames.receive(50) ?: continue
            heard = now()
            if (accept(next)) return
        }
        throw IOException("接收文件数据超时")
    }

    private fun transfer(left: Long, folders: Boolean, poll: () -> Unit, open: (String) -> DtcpReceiver.Draft, progress: (Int) -> Unit): Long {
        val started = now()
        val entries = sortedMapOf<Int, Entry>()
        var id = 0
        var count = 0
        var size = 0L
        var complete = 0
        fun settle(entry: Entry) {
            val draft = entry.draft!!
            draft.out.close()
            draft.publish()
            entry.draft = null
            draft.discard()
            complete++
        }
        try {
            wait({
                poll()
                if (id > 0) answer(id)
            }) { frame ->
                val body = frame.body
                if (frame.type == DFile.HEADER) {
                    if (id == 0) id = frame.transfer
                    if (frame.transfer != id) return@wait false
                    count = body.word()
                    if (count == 0) throw IOException("DFile 文件清单无效")
                    val listed = ByteBuffer.allocate(body.remaining())
                    while (body.hasRemaining()) {
                        val number = body.word()
                        val length = body.long
                        val name = ByteArray(body.word()).also(body::get).decodeToString()
                        listed.putShort(number.toShort())
                        if (number == 0 || number in entries) continue
                        if (number > count || !validPath(name, folders)) throw IOException("文件名无效")
                        if (length !in 0..left - size) throw IOException("文件大小无效")
                        size += length
                        val entry = Entry(name, length)
                        entries[number] = entry
                        if (entry.complete) {
                            entry.draft = open(name)
                            settle(entry)
                        }
                    }
                    frames.send(DFile.HEADER_CONFIRM, id, listed.array().copyOf(listed.position()))
                } else if (frame.type == DFile.DATA && frame.transfer == id) {
                    if (body.remaining() <= 6 + ADDED) throw IOException("DFile 数据块过短")
                    val entry = entries[body.word()]
                    val number = body.int.toLong() and 0xffffffffL
                    if (entry == null || number >= entry.blocks) throw IOException("DFile 数据块编号无效")
                    if (number >= entry.position && number !in entry.early) {
                        val content = blocks.open(body)
                        if (content.size.toLong() != minOf(block.toLong(), entry.size - number * block)) throw IOException("DFile 数据块长度不符")
                        store(entry, number, content, open)
                        progress(content.size)
                        if (entry.complete) settle(entry)
                    }
                }
                count > 0 && complete == count
            }
        } finally {
            entries.values.forEach { entry ->
                entry.draft?.run {
                    out.close()
                    discard()
                }
            }
        }
        trace("DFILE<< transfer=$id files=$count bytes=$size ms=${now() - started}")
        finish(id, entries.keys, poll)
        return size
    }

    private fun store(entry: Entry, number: Long, content: ByteArray, open: (String) -> DtcpReceiver.Draft) {
        if (number > entry.position) {
            held += content.size
            if (held > EARLY) throw IOException("DFile 数据块顺序错误")
            entry.early[number] = content
            return
        }
        val out = (entry.draft ?: open(entry.name).also { entry.draft = it }).out
        out.write(content)
        entry.position++
        while (true) {
            val next = entry.early.remove(entry.position) ?: break
            held -= next.size
            out.write(next)
            entry.position++
        }
    }

    /** Tells the sender from time to time that this side is there and misses nothing. */
    private fun answer(id: Int) {
        if (now() - beat < 100) return
        beat = now()
        frames.send(DFile.DATA_ACK, id, ByteArray(6))
    }

    private fun finish(id: Int, files: Set<Int>, poll: () -> Unit) {
        frames.send(DFile.DONE, id, ByteBuffer.allocate(files.size * 2).apply { files.forEach { putShort(it.toShort()) } }.array())
        // Every file is here already, so a missing answer does not fail the transfer, and the sender may leave at once.
        val deadline = now() + 3000
        try {
            while (now() < deadline) {
                poll()
                val frame = frames.receive(50) ?: continue
                if (frame.type == DFile.DONE_ACK && frame.transfer == id) return
            }
        } catch (e: IOException) {
            trace("DFILE<< ${e.javaClass.simpleName}")
        }
    }
}
