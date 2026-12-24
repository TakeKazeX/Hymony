package com.claudex.hymony.dtcp

import com.claudex.hymony.DeviceType
import com.claudex.hymony.SharedDevice
import com.claudex.hymony.Trust
import com.claudex.hymony.ownerAddress
import com.claudex.hymony.p2p.P2pLink
import com.claudex.hymony.p2p.channelKey
import com.claudex.hymony.p2p.socketTag
import com.claudex.hymony.protocol.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class TransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun currentOwnerOnly() {
        val lines = listOf("isGO: true", " GO: Device: ", " deviceAddress: 22:33:44:55:66:77")
        val group = "DIRECT-12345678"
        val active = listOf("mGroup network: $group") + lines
        assertEquals("22:33:44:55:66:77", ownerAddress(active.asSequence(), group))
        assertEquals("", ownerAddress(active.asSequence(), "DIRECT-other"))
        assertEquals("", ownerAddress((listOf("mGroups network: $group") + lines).asSequence(), group))
        assertFalse(P2pLink.valid("02:00:00:00:00:00"))
        assertFalse(P2pLink.valid("ff:ff:ff:ff:ff:ff"))
        assertTrue(P2pLink.valid("BE:11:22:33:44:55"))
    }

    @Test fun socketTagIgnoresExtensions() {
        val request = numbers(3, 1, 8) + "DTCP:Cmd".toByteArray() + numbers(1)
        for (extension in listOf(byteArrayOf(), numbers(4) + byteArrayOf(1, 2, 3, 4))) {
            assertEquals("DTCP:Cmd", ByteBuffer.wrap(request + extension).socketTag())
        }
    }

    @Test fun handshakeNamesBothPeers() {
        val (left, right) = Identity() to Identity()
        val queue = ArrayDeque<Pair<Boolean, ByteArray>>()
        var ready = 0
        val a = Nearby(left, { queue += true to it }, { ready++ }, { _, _, _ -> })
        val b = Nearby(right, { queue += false to it }, { ready++ }, { _, _, _ -> })
        a.begin()
        while (queue.isNotEmpty()) queue.removeFirst().let { (toB, data) -> (if (toB) b else a).receive(data) }
        assertEquals(2, ready)
        fun hash(identity: Identity) = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(identity.keys.public.encoded))
        assertEquals(right.summary.decodeToString() to hash(right), a.peerIds.single() to a.peerKey)
        assertEquals(left.summary.decodeToString() to hash(left), b.peerIds.single() to b.peerKey)
    }

    @Test fun advertisedIdIsTakenFromTheHandshake() {
        val nearby = Nearby(Identity(), {}, {}, { _, _, _ -> })
        val hash = "a1b2c3d4e5f6".padEnd(64, '0')
        nearby.receive(Wire().encode(0, field(1, bytes(5)) + field(3, "112233445566".toByteArray() + bytes(0)) +
            field(16, "$hash&&2&&0&&FFFF&&1".toByteArray())))
        assertEquals(setOf("112233445566", "A1B2C3D4E5F6"), nearby.peerIds)
    }

    @Test fun recordsOfOneDeviceAreMerged() {
        val old = SharedDevice(setOf("A"), "old", DeviceType.PHONE, 1, "k1", Trust.WEEK, 100)
        val merged = old.update(SharedDevice(setOf("A", "B"), "new", null, 2, "k1"), confirmed = true)
        assertEquals(SharedDevice(setOf("A", "B"), "new", DeviceType.PHONE, 2, "k1", Trust.WEEK, 100), merged)
    }

    @Test fun trustNeedsTheSameKeyAndEnds() {
        val device = SharedDevice(setOf("A"), "Mate", null, 1, "k1", Trust.WEEK, 100)
        assertTrue(device.accepts(setOf("A", "B"), "k1", 99))
        assertFalse(device.accepts(setOf("A"), "k1", 100))
        assertFalse(device.accepts(setOf("A"), "k2", 99))
        assertFalse(device.accepts(setOf("B"), "k1", 99))
        assertFalse(device.copy(key = "").accepts(setOf("A"), "", 99))
        assertTrue(device.differs(setOf("A"), "k2"))
        assertFalse(device.differs(setOf("A"), "k1"))
        assertEquals(Trust.ASK, device.trust(100))
    }

    @Test fun newKeyLosesTrustOnlyOnceConfirmed() {
        val device = SharedDevice(setOf("A"), "Mate", null, 1, "k1", Trust.FOREVER, Long.MAX_VALUE)
        val next = SharedDevice(setOf("A"), "Mate", null, 2, "k2")
        assertEquals("k1" to Trust.FOREVER, device.update(next, confirmed = false).let { it.key to it.trust })
        assertEquals("k2" to Trust.ASK, device.update(next, confirmed = true).let { it.key to it.trust })
    }

    @Test fun eachProtocolHasItsOwnKey() {
        val device = SharedDevice(setOf("A"), "Mate", null, 1, "k1", Trust.FOREVER, Long.MAX_VALUE)
        val next = SharedDevice(setOf("A"), "Mate", null, 2, "ecology:k2")
        assertFalse(device.differs(setOf("A"), "ecology:k2"))
        assertFalse(device.accepts(setOf("A"), "ecology:k2", 0))
        assertEquals(device.copy(time = 2), device.update(next, confirmed = false))
        val both = device.update(next, confirmed = true)
        assertEquals(listOf("k1", "ecology:k2", Trust.ASK), listOf(both.key, both.other, both.trust))
        val trusted = both.copy(trust = Trust.WEEK, until = 100)
        assertTrue(trusted.accepts(setOf("A"), "k1", 99) && trusted.accepts(setOf("A"), "ecology:k2", 99))
        assertTrue(trusted.differs(setOf("A"), "ecology:k3"))
        assertEquals("ecology:k3", trusted.update(next.copy(key = "ecology:k3"), confirmed = true).other)
    }

    @Test fun trustIsCountedInCalendarTime() {
        val now = 1_800_000_000_000
        val day = 86_400_000L
        assertEquals(0L, Trust.ASK.until(now))
        assertEquals(7 * day, Trust.WEEK.until(now) - now)
        assertTrue((Trust.MONTH.until(now) - now) / day in 28..31)
        assertTrue((Trust.HALF.until(now) - now) / day in 180..184)
        assertEquals(Long.MAX_VALUE, Trust.FOREVER.until(now))
    }

    @Test fun linkReuseIsNotAnswered() {
        val replies = mutableListOf<ByteArray>()
        val nearby = Nearby(Identity(), replies::add, {}, { _, _, _ -> })
        val hello = field(1, bytes(4)) + field(3, "FF5465890000".toByteArray()) + field(5, bytes(2)) +
            field(16, "udid&&0&&0&&hash&&1".toByteArray())
        nearby.receive(Wire().encode(0, hello))
        Wire().consume(replies.single()) { module, data ->
            assertEquals(0, module)
            assertEquals(listOf(2, 4, 6), data.fields().map { it.first })
        }
    }

    @Test fun mediaOfferLayout() {
        val offer = Offer(listOf(Item("a.jpg", 5), Item("b.png", 7)), "K90")
        for (counts in listOf(false, true)) {
            val bytes = ByteArrayOutputStream().also { offer.write(DataOutputStream(it), byteArrayOf(1, 2, 3), counts) }
            java.io.DataInputStream(bytes.toByteArray().inputStream()).run {
                assertEquals(listOf(6, 1), List(2) { readInt() })
                assertEquals(listOf("K90", "ImageInfo", "{content:content}", "source", "a.jpg"), List(5) { readUTF() })
                assertEquals(12L, readLong())
                assertEquals(2, readInt())
                assertEquals(3, readInt())
                assertArrayEquals(byteArrayOf(1, 2, 3), readNBytes(3))
                if (counts) {
                    assertEquals(27, readInt())
                    assertEquals(listOf(1, 4, 2, 2, 4, 0, 3, 4, 0), List(3) { listOf(readByte().toInt(), readInt(), readInt()) }.flatten())
                }
                assertEquals(2, readInt())
                for ((name, size, mime) in listOf(Triple("a.jpg", 5L, "image/jpeg"), Triple("b.png", 7L, "image/png"))) {
                    assertEquals(listOf(name, "", name), List(3) { readUTF() })
                    assertEquals(size, readLong())
                    assertEquals(mime, readUTF())
                }
                assertEquals(0, available())
            }
        }
    }

    @Test fun truncatedFrame() {
        val page = byteArrayOf(12, 13, 0, 0, 0, 2, 1, 2)
        assertThrows(EOFException::class.java) {
            Pages().receive(java.io.DataInputStream(page.inputStream()), ByteArrayOutputStream(), 2)
        }
    }

    /** Mirrors a HarmonyOS sender on a link that loses, repeats and reorders datagrams. */
    @Test(timeout = 30000) fun dfileOverLossyLink() {
        val contents = listOf(700_001, 0, 1458, 5).map { size -> ByteArray(size) { (it * 31 + size).toByte() } }
        val offer = Offer(contents.mapIndexed { i, bytes -> Item("图-$i.bin", bytes.size.toLong()) })
        val published = ConcurrentHashMap<String, ByteArray>()
        val received = CompletableFuture<Any>()
        val receiver = DtcpReceiver(object : DtcpReceiver.Callback {
            override fun onIncoming(info: Offer) = info == offer
            override fun onLink(sender: String, link: Link) = fail()
            override fun open(name: String) = Draft { published[name] = it }
            override fun onDone(count: Int) { received.complete(count) }
            override fun onError(code: Int, message: String?) { received.complete(message ?: code) }
            override fun onProgress(percent: Int, bytes: Long, total: Long) {}
            override fun onClosed() {}
            override fun onLog(line: String) {}
        }, folder.root)
        val host = InetAddress.getByName("127.0.0.1")
        assertTrue(receiver.start(host, "127.0.0.1"))
        val random = Random(7)
        try {
            Socket(host, receiver.cmdPort).use { commands ->
                val lines = commands.getInputStream().bufferedReader()
                fun say(text: String) = commands.getOutputStream().write("$text\n".toByteArray())
                assertEquals("Huawei.DTCP.Version:901", lines.readLine())
                say("Huawei.DTCP.Version:900")
                val token = lines.readLine()
                val data = Socket(host, receiver.dataPort)
                DataOutputStream(data.getOutputStream()).run {
                    writeUTF(token)
                    writeLong(offer.size)
                    offer.write(this)
                }
                say("checkCapability#1#2#4")
                assertEquals("checkCapability#3", lines.readLine())
                assertEquals("previewOK", lines.readLine())
                assertEquals("confirm", lines.readLine())
                say("dfileCreateSocketServerPortReq")
                val port = lines.readLine().removePrefix("Negotiate#").toInt()
                assertEquals("DfileStartServerOk", lines.readLine())
                DatagramSocket().use { socket ->
                    socket.soTimeout = 5000
                    fun send(type: Int, transfer: Int, body: ByteArray) {
                        val bytes = DFile.frame(type, transfer, body)
                        socket.send(DatagramPacket(bytes, bytes.size, host, port))
                    }
                    fun next(): Pair<Int, ByteBuffer> {
                        val packet = DatagramPacket(ByteArray(2048), 2048)
                        socket.receive(packet)
                        val body = ByteBuffer.wrap(packet.data, 8, packet.length - 8)
                        assertEquals(body.remaining(), ByteBuffer.wrap(packet.data).getShort(6).toInt())
                        return packet.data[0].toInt() to body
                    }
                    fun block(file: Int, number: Int): ByteArray {
                        val bytes = contents[file - 1]
                        val from = number * 1458
                        return ByteBuffer.allocate(6).putShort(file.toShort()).putInt(number).array() +
                            bytes.copyOfRange(from, minOf(from + 1458, bytes.size))
                    }
                    socket.send(DatagramPacket(ByteArray(1472), 1472, host, port))
                    send(8, 0, ByteBuffer.allocate(103).putShort(1472).putShort(1).putInt(1).array())
                    val (type, setting) = next()
                    assertEquals(8 to 24, type to setting.remaining())
                    assertEquals(1472, setting.short.toInt())
                    val header = ByteArrayOutputStream()
                    DataOutputStream(header).run {
                        writeShort(contents.size)
                        offer.files.forEachIndexed { i, item ->
                            writeShort(i + 1)
                            writeLong(item.fileSize)
                            writeUTF(item.fileName)
                        }
                    }
                    send(1, 1, header.toByteArray())
                    val (confirm, ids) = next()
                    assertEquals(2, confirm)
                    assertEquals(listOf(1, 2, 3, 4), List(4) { ids.short.toInt() })
                    val blocks = contents.flatMapIndexed { i, bytes -> List((bytes.size + 1457) / 1458) { i + 1 to it } }
                    blocks.chunked(16).flatMap { it.shuffled(random) }.forEach { (file, number) ->
                        if (random.nextInt(5) > 0) send(4, 1, block(file, number))
                        if (random.nextInt(9) == 0) send(4, 1, block(file, number))
                    }
                    var requested = 0
                    while (true) {
                        val (reply, body) = next()
                        if (reply == 6) {
                            assertEquals(8, body.remaining())
                            break
                        }
                        assertEquals(5, reply)
                        body.position(body.position() + 6)
                        while (body.hasRemaining()) {
                            requested++
                            val file = body.short.toInt()
                            val number = body.int
                            if (random.nextInt(4) > 0) send(4, 1, block(file, number))
                        }
                    }
                    assertTrue(requested > 0)
                    send(7, 1, byteArrayOf())
                }
                say("DfileFinishOk")
                assertEquals(contents.size, received.get(5, TimeUnit.SECONDS))
                data.close()
            }
            contents.forEachIndexed { i, sent -> assertArrayEquals(sent, published["图-$i.bin"]) }
            assertEquals(contents.size, published.size)
        } finally {
            receiver.stop()
        }
    }

    @Test fun channelKeysAreReadFromTheReply() {
        val key = ByteArray(16) { it.toByte() }
        fun read(name: String, reply: ByteArray) = ByteBuffer.wrap(reply).channelKey(name)
        val both = field(1, numbers(2)) + field(2, key)
        assertArrayEquals(key, read("DTCP:Cmd", both))
        assertArrayEquals(key, read("DTCP:Data", both))
        val filesOnly = field(1, numbers(1)) + field(2, key)
        assertNull(read("DTCP:Cmd", filesOnly))
        assertArrayEquals(key, read("DTCP:Data", filesOnly))
        assertNull(read("DTCP:Cmd", field(1, numbers(2))))
        assertNull(read("DTCP:Cmd", byteArrayOf()))
    }

    @Test fun commandsAreEncryptedLineByLine() {
        val key = ByteArray(16) { it.toByte() }
        val line = CommandCipher(key).seal("Negotiate#1234")
        val match = Regex("""\{"CMD_IV":"([0-9A-F]{32})","CMD_CONTENT":"([0-9A-F]{60})"\}""").matchEntire(line)!!
        val (iv, content) = match.destructured.toList().map { java.util.HexFormat.of().parseHex(it) }
        val plain = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(2, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
            doFinal(content)
        }
        assertEquals("Negotiate#1234", plain.decodeToString())
        assertEquals("Negotiate#1234", CommandCipher(key).open(line.replace("}", ",\"CMD_DEVICE_VERSION\":\"4.3\"}")))
        assertThrows(java.io.IOException::class.java) { CommandCipher(key).open("Negotiate#1234") }
        assertThrows(java.io.IOException::class.java) { CommandCipher(ByteArray(16)).open(line) }
    }

    @Test fun pagesRoundTrip() {
        val content = ByteArray(20_000) { (it * 3).toByte() }
        val stream = ByteArrayOutputStream()
        val output = DataOutputStream(stream)
        val source = content.inputStream()
        var left = content.size.toLong()
        while (left > 0) left -= Pages().send(source, output, left)
        val received = ByteArrayOutputStream()
        val input = java.io.DataInputStream(stream.toByteArray().inputStream())
        while (received.size() < content.size) Pages().receive(input, received, content.size - received.size().toLong())
        assertArrayEquals(content, received.toByteArray())
    }

    @Test(timeout = 30000) fun dfileLoop() = runDFile(null)
    @Test(timeout = 30000) fun encryptedDFileLoop() = runDFile(ByteArray(16) { (it * 5).toByte() })

    /** Sends more files than fit in one transfer through a relay that loses, repeats and reorders datagrams. */
    private fun runDFile(key: ByteArray?) {
        val sizes = listOf(900_001, 0, 1430, 1458, 5) + List(500) { it % 3 }
        val files = sizes.mapIndexed { i, size ->
            folder.newFile("图-$i.bin").apply { writeBytes(ByteArray(size) { (it * 31 + size).toByte() }) }
        }
        val items = files.map { Item(it.name, it.length()) }
        val host = InetAddress.getByName("127.0.0.1")
        val random = Random(7)
        val stored = mutableListOf<ByteArray>()
        val (inner, outer, relay) = List(3) { DatagramSocket(0, host) }
        val receiving = CompletableFuture<Unit>()
        kotlin.concurrent.thread {
            var held: DatagramPacket? = null
            try {
                while (true) {
                    val packet = DatagramPacket(ByteArray(2048), 2048).also(relay::receive)
                    val target = if (packet.port == outer.localPort) inner else outer
                    if (random.nextInt(12) == 0) continue
                    packet.socketAddress = target.localSocketAddress
                    if (held == null && random.nextInt(20) == 0) {
                        held = packet
                        continue
                    }
                    relay.send(packet)
                    if (random.nextInt(20) == 0) relay.send(packet)
                    held?.let(relay::send)
                    held = null
                }
            } catch (_: java.net.SocketException) {
            }
        }
        kotlin.concurrent.thread {
            try {
                val parts = items.chunked(Offer.PART).iterator()
                DFile(inner, host, key) {}.receive({ if (parts.hasNext()) parts.next() else null }, {}, {}) { _, read ->
                    val output = ByteArrayOutputStream()
                    read(output::write)
                    stored.add(output.toByteArray())
                }
                receiving.complete(Unit)
            } catch (e: Exception) {
                receiving.completeExceptionally(e)
            }
        }
        var batches = 0
        var progress = 0L
        try {
            val peer = java.net.InetSocketAddress(host, relay.localPort)
            DFileSender(outer, peer, SingleDatagrams(outer, peer), key) {}
                .send(files.zip(items).chunked(Offer.PART), {}, { batches++ }, { progress += it })
            receiving.get(10, TimeUnit.SECONDS)
        } finally {
            listOf(inner, outer, relay).forEach(DatagramSocket::close)
        }
        assertEquals(2, batches)
        assertEquals(sizes.sum().toLong(), progress)
        assertEquals(files.size, stored.size)
        files.zip(stored).forEach { (file, bytes) -> assertArrayEquals(file.readBytes(), bytes) }
    }

    @Test(timeout = 15000) fun batch() = runTransfer(true)
    @Test(timeout = 15000) fun encryptedBatch() = runTransfer(true, encrypted = true)
    @Test(timeout = 15000) fun reject() = runTransfer(false, encrypted = true)
    @Test(timeout = 15000) fun media() = runTransfer(true, ByteArray(300_000) { it.toByte() })

    @Test(timeout = 30000) fun folderInParts() = runTransfer(true, encrypted = true, paths = List(1203) { "旅行/第${it % 3}天/$it.bin" })
    @Test(timeout = 30000) fun albumInParts() =
        runTransfer(true, ByteArray(3000) { it.toByte() }, true, List(620) { "海边/$it.bin" }, album = true)

    /** The sender must not take a file for received that could not be stored, whichever thread was at it. */
    @Test(timeout = 15000) fun fullStorage() = runTransfer(true, paths = List(40) { "旅行/$it.bin" }, broken = "旅行/39.bin")

    @Test fun pathsStayInsideTheFolder() {
        assertTrue(validPath("a.txt", false))
        assertTrue(validPath("旅行/第1天/a.txt", true))
        assertFalse(validPath("旅行/a.txt", false))
        for (path in listOf("", " ", ".", "..", "../a", "a/../b", "/a", "a/", "a//b", "a\\b", "a/\u0000"))
            assertFalse(path, validPath(path, true))
    }

    private fun runTransfer(accept: Boolean, thumbnail: ByteArray? = null, encrypted: Boolean = false, paths: List<String>? = null,
                            album: Boolean = false, broken: String? = null) {
        val files = paths?.mapIndexed { i, _ ->
            folder.newFile("$i.bin").apply { writeBytes(ByteArray(i * 7) { (it + i).toByte() }) }
        } ?: listOf(0, 8186, 8187, 1048579).map { size ->
            folder.newFile("测试-$size.bin").apply { writeBytes(ByteArray(size) { it.toByte() }) }
        }
        val names = paths ?: files.map { it.name }
        val published = ConcurrentHashMap<String, ByteArray>()
        val received = CompletableFuture<Int>()
        val sent = CompletableFuture<Int>()
        val callback = object : DtcpReceiver.Callback {
            override fun onIncoming(info: Offer): Boolean {
                assertArrayEquals(thumbnail, info.thumbnail)
                assertEquals(if (album) Offer.ALBUMS else if (paths != null) Offer.FOLDERS else Offer.FILES, info.kind)
                assertEquals(files.size to files.sumOf { it.length() }, info.count to info.size)
                return accept && info.files.map { it.fileName } == names.take(Offer.PART)
            }
            override fun onLink(sender: String, link: Link) = fail()
            override fun open(name: String) = Draft {
                if (name == broken) throw java.io.IOException("无法发布文件")
                published[name] = it
            }
            override fun onDone(count: Int) { received.complete(count) }
            override fun onError(code: Int, message: String?) { received.complete(code) }
            override fun onProgress(percent: Int, bytes: Long, total: Long) {}
            override fun onClosed() {}
            override fun onLog(line: String) {}
        }
        val avatar = ByteArray(20_000) { (it * 7).toByte() }
        val shown = CompletableFuture<ByteArray>()
        // Some receivers end the session as soon as they have everything.
        val early = CompletableFuture<Boolean>()
        val traces = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val receiver = DtcpReceiver(callback, folder.root, avatar) { traces.add(it) }
        val sender = DtcpSender(object : DtcpSender.Callback {
            override fun onAvatar(data: ByteArray) { shown.complete(data) }
            override fun onWaiting() {}
            override fun onProgress(percent: Int, bytes: Long, total: Long) {}
            override fun onDone() { sent.complete(0) }
            override fun onError(code: Int, message: String?) { sent.complete(code) }
        }, thumbnail = thumbnail) {
            traces.add(it)
            if (it == "DTCP<< EOFException") early.complete(sent.isDone)
        }
        val host = "127.0.0.1"
        val (commandKey, dataKey) = List(2) { if (encrypted) nonce(16) else null }
        receiver.commandKey = commandKey
        receiver.dataKey = dataKey
        assertTrue(receiver.start(InetAddress.getByName(host), host))
        try {
            sender.send(host, Channel(receiver.cmdPort, commandKey), { Channel(receiver.dataPort, dataKey) },
                files.zip(names) { file, name -> Outbound(file, name, album) }, 5000)
            if (broken != null) {
                assertEquals(-2001, received.get(2, TimeUnit.SECONDS))
                assertEquals(-2001, sent.get(2, TimeUnit.SECONDS))
                return
            }
            assertEquals(if (accept) files.size else -3023, received.get(2, TimeUnit.SECONDS))
            assertEquals(if (accept) 0 else -3023, sent.get(2, TimeUnit.SECONDS))
            assertTrue(traces.contains("DTCP>> len=36"))
            assertTrue(traces.contains("DTCP<< len=36"))
            assertFalse(traces.any { Regex("[0-9a-f]{8}-[0-9a-f]{4}-").containsMatchIn(it) })
            if (accept) assertTrue("done before the receiver hangs up", early.get(2, TimeUnit.SECONDS))
            if (accept) assertArrayEquals(avatar, shown.get(2, TimeUnit.SECONDS))
            if (accept) assertEquals(names.toSet(), published.keys.toSet())
            if (accept) files.zip(names).forEach { (file, name) -> assertArrayEquals(file.readBytes(), published[name]) }
            else assertTrue(published.isEmpty())
        } finally {
            receiver.stop()
        }
    }
}

/** Keeps a file in memory and hands it over when it is published. */
internal class Draft(private val published: (ByteArray) -> Unit) : DtcpReceiver.Draft {
    override val out = ByteArrayOutputStream()
    override fun publish() = published(out.toByteArray())
    override fun discard() = Unit
}
