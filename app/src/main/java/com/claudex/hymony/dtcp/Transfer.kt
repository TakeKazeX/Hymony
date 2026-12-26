package com.claudex.hymony.dtcp

import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.concurrent.thread

/**
 * A [file] to send, and its name for the receiver, which starts with the folders it is in. For an [album] of the gallery
 * that is the name of the album.
 */
data class Outbound(val file: File, val name: String = file.name, val album: Boolean = false)

/** In folders [fileName] is a path separated by slashes. */
data class Item(val fileName: String, val fileSize: Long) {
    val mime get() = URLConnection.guessContentTypeFromName(fileName) ?: "application/octet-stream"
}
/**
 * Longer lists come in parts, of which later ones follow while files are already on their way.
 * [count] and [size] are those of all parts.
 */
data class Offer(val files: List<Item>, val sender: String = "Hymony", val thumbnail: ByteArray? = null,
                 val kind: Int = FILES, val count: Int = files.size, val size: Long = files.sumOf(Item::fileSize)) {
    companion object {
        const val FILES = 6
        /** Albums of the gallery, where the first folder is the name of the album. */
        const val ALBUMS = 7
        const val FOLDERS = 8
        /** The most files HarmonyOS puts in one part and in one DFile transfer. */
        const val PART = 500
    }

    /**
     * With a [thumbnail] the files are offered as photos and videos, which the receiver opens in its gallery.
     * The media [counts] follow it only when both sides announce version 400 or later.
     */
    fun write(out: DataOutputStream, thumbnail: ByteArray? = null, counts: Boolean = false) = with(out) {
        writeInt(kind)
        writeInt(if (thumbnail != null) 1 else 2)
        writeUTF(sender)
        writeUTF(if (thumbnail != null) "ImageInfo" else "FileInfo")
        writeUTF("{content:content}")
        writeUTF("source")
        writeUTF(files.first().fileName)
        writeLong(size)
        writeInt(count)
        if (thumbnail != null) {
            writeInt(thumbnail.size)
            write(thumbnail)
            if (counts) writeCounts()
        }
        writeInt(files.size)
        files.forEach { item ->
            writeUTF(item.fileName)
            writeUTF("")
            writeUTF(item.fileName)
            writeLong(item.fileSize)
            writeUTF(item.mime)
        }
        flush()
    }

    private fun DataOutputStream.writeCounts() {
        val videos = files.count { it.mime.startsWith("video/") }
        writeInt(27)
        listOf(files.size - videos, videos, 0).forEachIndexed { index, count ->
            writeByte(index + 1)
            writeInt(4)
            writeInt(count)
        }
    }
}

/** The media [counts] are there under the same condition as in [Offer.write]. */
private fun DataInputStream.readOffer(counts: Boolean): Offer {
    val kind = readInt()
    if (kind !in Offer.FILES..Offer.FOLDERS) throw IOException("不支持对方分享的内容")
    val preview = readInt()
    if (preview !in 0..3) throw IOException("未知预览类型")
    val sender = if (preview != 0) readUTF().also { repeat(3) { readUTF() } } else ""
    var announced = 0
    if (preview in 1..2) {
        readUTF()
        readLong()
        announced = readInt()
    }
    val thumbnail = if (preview == 1) {
        val length = readInt()
        if (length !in 0..4194304) throw IOException("缩略图过大")
        ByteArray(length).also(::readFully)
    } else null
    if (preview == 1 && counts) {
        val length = readInt()
        if (length !in 0..1024) throw IOException("预览信息无效")
        readFully(ByteArray(length))
    }
    val count = readInt()
    if (count !in 1..50_000) throw IOException("文件数量无效")
    var total = 0L
    val files = List(count) {
        readUTF()
        readUTF()
        val name = readUTF()
        val length = readLong()
        readUTF()
        if (!validPath(name, kind != Offer.FILES)) throw IOException("文件名无效")
        if (length !in 0..Long.MAX_VALUE - total) throw IOException("文件大小无效")
        total += length
        Item(name, length)
    }
    return Offer(files, sender, thumbnail, kind, maxOf(announced, count))
}

/** Whether [name] stays inside the folder that files are stored in. */
internal fun validPath(name: String, folders: Boolean): Boolean {
    val parts = name.split('/')
    return (folders || parts.size == 1) &&
        parts.all { part -> part.isNotBlank() && part != "." && part != ".." && part.none { it in "\\\u0000" } }
}

private class Control(val socket: Socket, timeout: Int, key: ByteArray?, private val trace: (String) -> Unit) {
    private val cipher = key?.let(::CommandCipher)
    private val input = socket.getInputStream().bufferedReader()
    private val output = socket.getOutputStream().bufferedWriter()
    private var said = 0L
    init {
        socket.tcpNoDelay = true
        socket.soTimeout = timeout
    }
    fun line(): String {
        val result = StringBuilder()
        while (result.length < 4096) {
            when (val char = input.read()) {
                -1 -> throw EOFException("命令连接已关闭")
                10 -> {
                    val text = result.toString().removeSuffix("\r")
                    return (cipher?.open(text) ?: text).also { trace("DTCP<< len=${it.length}") }
                }
                else -> result.append(char.toChar())
            }
        }
        throw IOException("命令过长")
    }
    /** HarmonyOS loses an encrypted command that arrives together with the one before it. */
    @Synchronized fun say(text: String) {
        val pause = said + COMMAND_GAP - System.nanoTime() / 1000000
        if (pause in 1..COMMAND_GAP) Thread.sleep(pause)
        trace("DTCP>> len=${text.length}")
        output.write((cipher?.seal(text) ?: text) + "\n")
        output.flush()
        said = System.nanoTime() / 1000000
    }
    /** Shows the sender how far this side is, unless a command went out just before. */
    fun report(percent: Int) {
        if (System.nanoTime() / 1000000 - said >= COMMAND_GAP) say("$PERCENT$percent")
    }
    /** Reads until [last] or the peer closes the channel, for at most three seconds of silence. */
    fun drain(last: String? = null) {
        socket.soTimeout = 3000
        try {
            do { val command = line() } while (command != last)
        } catch (e: IOException) {
            trace("DTCP<< ${e.javaClass.simpleName}")
        }
    }
    /** Tells the peer to stop; the session closes right after, so a dead connection needs no handling. */
    fun abort() {
        try {
            say("cancel")
        } catch (e: IOException) {
            trace("DTCP!! ${e.javaClass.simpleName}")
        }
    }
    /** The next command if one has arrived, after handling those that end the transfer. */
    fun poll(): String? = if (input.ready()) next() else null
    /** Like [poll], but waits for the command. */
    fun next(): String = line().also(::check)
    /** The version of the peer and whether it is about to send bytes instead of files. */
    fun version(): Pair<Int, Boolean> {
        val parts = line().split(':')
        if (parts.first() != "Huawei.DTCP.Version") throw IOException("未知传输协议")
        val version = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 100..999 } ?: throw IOException("版本错误")
        return version to (parts.getOrNull(2) == BYTES)
    }
    /** The first command that starts with [expected]. */
    fun await(expected: String): String {
        while (true) {
            val command = line()
            if (command.startsWith(expected)) return command
            check(command)
        }
    }
    private fun check(command: String) {
        when (command) {
            "cancel" -> {
                say("cancelOK")
                throw IOException("对方取消")
            }
            "reject" -> throw Rejected()
            "notEnoughSpace" -> {
                say("spaceOK")
                throw IOException("对方空间不足")
            }
        }
    }
}

private const val VERSION = "Huawei.DTCP.Version:"
/** Milliseconds between two commands. */
private const val COMMAND_GAP = 100L
/** Precedes how much the receiver has. */
private const val PERCENT = "DfilePercent#"
/** Precedes the DFile port of the receiver. */
private const val NEGOTIATE = "Negotiate#"
/** Says that the next part of the file list is on the data channel. */
private const val REST = "SendPreviewRest"
/** Files up to this size are kept in memory until they are stored. */
private const val SMALL = 4L shl 20
/** How many of them may be kept at once. */
private const val WAITING = 12
/** What HarmonyOS 4.3 announces. Some kinds of links are only offered to receivers of this version. Files go over DFile. */
private const val CURRENT_VERSION = 901
/** Announced to receivers that cannot name their DFile port. They open media by themselves, and get the page stream. */
private const val PAGES_VERSION = 400
/** The first version whose DFile port is negotiated. */
private const val DFILE_VERSION = 801
/** Marks a session that carries bytes instead of files. */
private const val BYTES = "sendBytesData"
/**
 * Only names 3, which means nothing without 1, DFile over TCP. The others are that our name comes as JSON (2), where
 * receivers show "sender" when they cannot read it, and keys of a shared Huawei account (4).
 */
private const val CAPABILITIES = "checkCapability#3"
/** The kind of bytes we send. Others are app services (0) and service cards (2). */
private const val LINK = 1

/** Whether a receiver of this version takes bytes, decided as Huawei Share does. */
private fun takesBytes(version: Int) = version >= 800 || version in setOf(201, 501, 601, 701)
/** The largest picture of a receiver that Huawei Share reads. */
private const val AVATAR_LIMIT = 4194304

/** What [DtcpReceiver.Callback.onError] and its counterpart report when the receiver declined, and for everything else. */
internal const val REJECTED = -3023
internal const val BROKEN = -2001

private class Rejected : IOException("已拒绝")

private class Progress(val total: Long, val update: (Int, Long, Long) -> Unit) {
    private var current = 0L
    private var last = -1
    fun copy(size: Long, page: (Long) -> Int) {
        var left = size
        while (left > 0) {
            val amount = page(left)
            left -= amount
            add(amount)
        }
    }
    fun add(amount: Int) {
        current += amount
        val percent = (100.0 * current / total).toInt()
        if (percent != last) update(percent, current, total)
        last = percent
    }
}

class DtcpSender(private val callback: Callback, private val name: String = "Hymony",
                 private val thumbnail: ByteArray? = null,
                 /** Sent instead of the files if the receiver can take it. */
                 private val link: Link? = null,
                 private val bursts: (DatagramSocket, InetSocketAddress) -> Bursts = ::SingleDatagrams,
                 private val trace: (String) -> Unit = {}) {
    interface Callback {
        fun onAvatar(data: ByteArray)
        fun onWaiting()
        fun onProgress(percent: Int, bytes: Long, total: Long)
        fun onDone()
        fun onError(code: Int, message: String?)
    }

    private val commands = Socket()
    private val stream = Socket()
    @Volatile private var control: Control? = null

    fun abort() { control?.abort() }

    fun cancel() {
        commands.close()
        stream.close()
    }

    /** The receiver answers the offer with its picture. Reading it aside keeps a slow or missing one from holding up the files. */
    private fun readAvatar() = thread(name = "DTCP avatar") {
        try {
            val input = DataInputStream(stream.getInputStream())
            val size = input.readInt()
            trace("DTCP<< avatar $size")
            if (size in 0..AVATAR_LIMIT) callback.onAvatar(ByteArray(size).also(input::readFully))
        } catch (e: IOException) {
            trace("DTCP<< avatar ${e.javaClass.simpleName}")
        }
    }

    /** Asks for the [data] channel once the receiver has named the session. */
    fun send(host: String, command: Channel, data: Callable<Channel>, files: List<Outbound>, timeout: Int,
             local: InetAddress? = null) {
        try {
            if (local != null) {
                commands.bind(InetSocketAddress(local, 0))
                stream.bind(InetSocketAddress(local, 0))
            }
            commands.connect(InetSocketAddress(host, command.port), timeout)
            val control = Control(commands, timeout, command.key, trace).also { this.control = it }
            val (version) = control.version()
            val bytes = link?.takeIf { takesBytes(version) }?.encode(name)
            val datagrams = version >= DFILE_VERSION
            control.say(if (bytes != null) "$VERSION$CURRENT_VERSION:$BYTES"
                else VERSION + if (datagrams) CURRENT_VERSION else PAGES_VERSION)
            val token = control.line()
            if (token.isEmpty()) throw IOException("缺少会话标识")
            if (bytes != null || datagrams) control.say(CAPABILITIES)
            val channel = data.call()
            stream.connect(InetSocketAddress(host, channel.port), timeout)
            val output = DataOutputStream(stream.getOutputStream().buffered(65536))
            output.writeUTF(token)
            if (bytes != null) {
                output.writeUTF(name)
                output.writeInt(LINK)
                output.writeInt(bytes.size)
                output.write(bytes)
                output.flush()
                readAvatar()
                return complete(control)
            }
            // Older receivers only know plain files, so they get those of a folder side by side.
            val folders = datagrams && files.any { '/' in it.name }
            val items = files.map { Item(if (folders) it.name else it.name.substringAfterLast('/'), it.file.length()) }
            val kind = when {
                !folders -> Offer.FILES
                files.first().album -> Offer.ALBUMS
                else -> Offer.FOLDERS
            }
            val offer = Offer(items, name, kind = kind)
            fun offer(part: List<Item>) {
                output.writeLong(offer.size)
                offer.copy(files = part).write(output, thumbnail, version >= 400)
                output.flush()
            }
            val parts = if (datagrams) items.chunked(Offer.PART) else listOf(items)
            offer(parts.first())
            readAvatar()
            callback.onWaiting()
            control.await("confirm")
            if (datagrams) {
                sendDatagrams(control, host, channel.key, files.map(Outbound::file).zip(items), parts, ::offer)
                return hangUp(control)
            }
            val pages = Pages()
            Pages.start(output)
            val progress = Progress(offer.size, callback::onProgress)
            files.zip(items).forEach { (outbound, item) ->
                outbound.file.inputStream().use { source ->
                    progress.copy(item.fileSize) { pages.send(source, output, it) }
                }
            }
            output.flush()
            complete(control)
        } catch (e: Exception) {
            trace("DTCP!! ${e.javaClass.simpleName}")
            callback.onError(if (e is Rejected) REJECTED else BROKEN, e.message)
        } finally {
            cancel()
        }
    }

    /** Like HarmonyOS, offers the next part right before the files of the current one start. */
    private fun sendDatagrams(control: Control, host: String, key: ByteArray?, files: List<Pair<File, Item>>,
                              parts: List<List<Item>>, offer: (List<Item>) -> Unit) {
        control.say("dfileCreateSocketServerPortReq")
        val port = control.await(NEGOTIATE).removePrefix(NEGOTIATE).toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw IOException("对方的文件端口无效")
        control.await("DfileStartServerOk")
        val progress = Progress(files.sumOf { it.second.fileSize }, callback::onProgress)
        var read = 0
        fun note(command: String?) {
            if (command == "previewOK") read++
        }
        fun begin(part: Int) {
            if (part > 0) {
                control.say("DfileBatchFinishOk")
                while (read < part) note(control.next())
            }
            if (part < parts.lastIndex) {
                offer(parts[part + 1])
                control.say(REST)
            }
        }
        DatagramSocket(InetSocketAddress(commands.localAddress, 0)).use { socket ->
            // The default holds too little for Wi-Fi to fill its aggregated frames.
            socket.sendBufferSize = 4194304
            val peer = InetSocketAddress(host, port)
            bursts(socket, peer).use {
                DFileSender(socket, peer, it, key, trace)
                    .send(files.chunked(Offer.PART), { note(control.poll()) }, ::begin, progress::add)
            }
        }
        control.say("DfileFinishOk")
    }

    private fun complete(control: Control) {
        commands.soTimeout = 10000
        control.await("finish")
        control.say("finishOK")
        hangUp(control)
    }

    private fun hangUp(control: Control) {
        // The receiver has everything, and may end the session before the rest is over.
        callback.onDone()
        commands.shutdownOutput()
        // The receiver fails the transfer if the group disappears before it handles the last command.
        control.drain()
    }
}

class DtcpReceiver(private val callback: Callback, private val storage: File,
                   private val avatar: ByteArray = byteArrayOf(),
                   private val trace: (String) -> Unit = {}) {
    /** A file that nobody else sees until it is published. */
    interface Draft {
        val out: OutputStream
        fun publish()
        fun discard()
    }
    interface Callback {
        fun onLog(line: String)
        fun onIncoming(info: Offer): Boolean
        /** A link arrives without a question, as in Huawei Share, and must not be opened by itself. */
        fun onLink(sender: String, link: Link)
        /** In folders and albums [name] is a path. Several files may be open at once, on different threads. */
        fun open(name: String): Draft
        fun onDone(count: Int)
        fun onClosed()
        fun onError(code: Int, message: String?)
        fun onProgress(percent: Int, bytes: Long, total: Long)
    }

    private val commands = ServerSocket()
    private val data = ServerSocket()
    val cmdPort get() = commands.localPort
    val dataPort get() = data.localPort
    /** The keys given to the sender for each channel, which are there before it connects. */
    @Volatile var commandKey: ByteArray? = null
    @Volatile var dataKey: ByteArray? = null
    private var worker: Thread? = null
    @Volatile private var control: Control? = null

    fun abort() { control?.abort() }

    private val sockets = mutableListOf<Closeable>()

    @Synchronized fun stop() {
        commands.close()
        data.close()
        sockets.forEach(Closeable::close)
        worker?.interrupt()
    }

    private fun accept(server: ServerSocket, client: String): Socket {
        server.soTimeout = 15000
        val socket = server.accept()
        synchronized(this) {
            if (server.isClosed || socket.inetAddress.hostAddress != client) {
                socket.close()
                throw IOException("连接来源无效")
            }
            sockets.add(socket)
        }
        socket.soTimeout = 30000
        return socket
    }

    /** Calls [settled] once the sender knows that everything arrived, as HarmonyOS itself only hangs up half a second later. */
    fun start(owner: InetAddress, client: String, settled: () -> Unit = {}): Boolean {
        try {
            listOf(commands, data).forEach { it.bind(InetSocketAddress(owner, 0), 1) }
        } catch (e: IOException) {
            stop()
            callback.onError(BROKEN, e.message)
            return false
        }
        worker = thread(name = "DTCP receive") {
            try {
                if (receive(client)) settled()
            } catch (e: Exception) {
                trace("DTCP!! ${e.javaClass.simpleName}")
                if (!commands.isClosed) callback.onError(if (e is Rejected) REJECTED else BROKEN, e.message)
            } finally {
                stop()
            }
        }
        return true
    }

    /** Whether the files came over DFile, where the sender has the last word. */
    private fun receive(client: String): Boolean {
        val control = Control(accept(commands, client), 30000, commandKey, trace).also { this.control = it }
        control.say("$VERSION$CURRENT_VERSION")
        val (version, bytes) = control.version()
        val token = UUID.randomUUID().toString()
        control.say(token)
        val stream = accept(data, client)
        val input = DataInputStream(stream.getInputStream().buffered(65536))
        if (input.readUTF() != token) throw IOException("会话不匹配")
        if (bytes) {
            receiveBytes(control, stream, input)
            return false
        }
        val total = if (version >= 400) input.readLong() else null
        val part = input.readOffer(version >= 400)
        if (total != null && total < part.size) throw IOException("文件清单大小不匹配")
        val offer = part.copy(size = total ?: part.size)
        sendAvatar(stream)
        if (version >= 900) {
            if (!control.line().startsWith("checkCapability")) throw IOException("设备能力请求无效")
            control.say(CAPABILITIES)
        }
        if (version >= 400) control.say("previewOK")
        // Allocatable space counts caches the system would first have to clear, which storing through MediaStore does not ask for.
        //noinspection UsableSpace
        if (offer.size > storage.usableSpace) {
            // HarmonyOS sometimes misses an answer that comes right after previewOK.
            Thread.sleep(200)
            control.say("notEnoughSpace")
            control.drain("spaceOK")
            throw IOException("本机空间不足，无法接收 ${offer.sender} 的文件")
        }
        if (!callback.onIncoming(offer)) {
            control.say("reject")
            throw Rejected()
        }
        control.say("confirm")
        val datagrams = requestsDFile(control, input)
        val progress = Progress(offer.size) { percent, bytes, total ->
            callback.onProgress(percent, bytes, total)
            if (datagrams && percent < 100) control.report(percent)
        }
        if (datagrams) {
            receiveDatagrams(control, stream, input, offer, progress)
        } else {
            if (part.size != offer.size) throw IOException("文件清单大小不匹配")
            Pages.verify(input)
            val pages = Pages()
            offer.files.forEach { item ->
                store(item) { out -> progress.copy(item.fileSize) { pages.receive(input, out, it) } }
            }
            control.say("finish")
            control.await("finishOK")
        }
        callback.onDone(offer.count)
        return datagrams
    }

    private fun sendAvatar(stream: Socket) = DataOutputStream(stream.getOutputStream().buffered()).run {
        writeInt(avatar.size)
        write(avatar)
        flush()
    }

    private fun receiveBytes(control: Control, stream: Socket, input: DataInputStream) {
        val sender = input.readUTF()
        val kind = input.readInt()
        val size = input.readInt()
        if (size !in 1..Link.LIMIT) throw IOException("链接内容过大")
        val content = ByteArray(size).also(input::readFully)
        sendAvatar(stream)
        trace("DTCP<< bytes kind=$kind size=$size")
        val link = try {
            Link.decode(content, trace)
        } catch (e: IOException) {
            control.abort()
            throw e
        }
        control.say("finish")
        control.await("finishOK")
        callback.onLink(sender, link)
    }

    /** HarmonyOS asks for DFile whatever version we announce; older senders start the page stream. */
    private fun requestsDFile(control: Control, input: DataInputStream): Boolean {
        val deadline = System.nanoTime() + 30_000_000_000
        while (System.nanoTime() < deadline) {
            if (input.available() > 0) return false
            if (control.poll()?.startsWith("dfileCreateSocketServer") == true) return true
            Thread.sleep(10)
        }
        throw IOException("等待对方发送文件超时")
    }

    private fun receiveDatagrams(control: Control, stream: Socket, input: DataInputStream, offer: Offer, progress: Progress) {
        val socket = DatagramSocket(InetSocketAddress(stream.localAddress, 0))
        synchronized(this) {
            sockets.add(socket)
            if (commands.isClosed) socket.close()
        }
        socket.receiveBufferSize = 4194304
        val parts = ArrayDeque(listOf(offer.files))
        var listed = offer.files.size
        var size = offer.files.sumOf(Item::fileSize)
        var finished = false
        fun handle(command: String?) {
            if (command == "DfileFinishOk") finished = true
            if (command != REST) return
            if (input.readLong() != offer.size) throw IOException("文件清单大小不匹配")
            val rest = input.readOffer(true)
            if (rest.kind != offer.kind) throw IOException("文件清单类型不匹配")
            listed += rest.files.size
            size += rest.size
            if (size > offer.size) throw IOException("文件清单大小不匹配")
            parts.add(rest.files)
            control.say("previewOK")
        }
        // The sender says after each part whether it was the last one.
        fun next(): List<Item>? {
            while (parts.isEmpty() && !finished && (listed < offer.count || size < offer.size)) handle(control.next())
            return parts.removeFirstOrNull()
        }
        control.say("$NEGOTIATE${socket.localPort}")
        control.say("DfileStartServerOk")
        Shelf().use { shelf ->
            DFile(socket, stream.inetAddress, dataKey, trace).receive(::next, { handle(control.poll()) }, shelf::settle) { item, read ->
                shelf.store(item) { out ->
                    read { block ->
                        out.write(block)
                        progress.add(block.size)
                    }
                }
            }
        }
        if (size != offer.size) throw IOException("对方没有发完所有文件")
        if (!finished) control.drain("DfileFinishOk")
    }

    private fun store(item: Item, write: (OutputStream) -> Unit) {
        val draft = callback.open(item.fileName)
        try {
            draft.out.use(write)
            draft.publish()
        } finally {
            draft.discard()
        }
    }

    /**
     * Stores small files side by side while more of them arrive: the media library needs longer for each than the link
     * does, and blocks that nobody takes meanwhile are lost.
     */
    private inner class Shelf : AutoCloseable {
        private val pool = Executors.newFixedThreadPool(4)
        private val waiting = ArrayDeque<Future<*>>()

        fun store(item: Item, write: (OutputStream) -> Unit) {
            if (item.fileSize > SMALL) return this@DtcpReceiver.store(item, write)
            val content = ByteArrayOutputStream(item.fileSize.toInt()).also(write)
            if (waiting.size == WAITING) finish()
            waiting.add(pool.submit { this@DtcpReceiver.store(item, content::writeTo) })
        }

        fun settle() { while (waiting.isNotEmpty()) finish() }

        private fun finish() = try {
            waiting.removeFirst().get()
        } catch (e: ExecutionException) {
            throw e.cause!!
        }

        /** After a failure, files not begun yet are dropped. */
        override fun close() {
            waiting.forEach { it.cancel(false) }
            pool.shutdown()
        }
    }
}
