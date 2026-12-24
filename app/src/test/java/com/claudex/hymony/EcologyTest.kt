package com.claudex.hymony

import com.claudex.hymony.ble.Radio
import com.claudex.hymony.dtcp.DtcpReceiver
import com.claudex.hymony.dtcp.Link
import com.claudex.hymony.dtcp.Offer
import com.claudex.hymony.dtcp.Outbound
import com.claudex.hymony.ecology.*
import com.claudex.hymony.protocol.Identity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

class EcologyTest {
    @get:Rule val folder = TemporaryFolder()
    private val loop = InetAddress.getByName("127.0.0.1")
    private val host = InetAddress.getByName("192.0.2.7")

    private inner class Inbox(val accepts: Boolean = true) : DtcpReceiver.Callback {
        val files = linkedMapOf<String, ByteArray>()
        var offer: Offer? = null
        var done = 0
        override fun onLog(line: String) = Unit
        override fun onIncoming(info: Offer) = accepts.also { offer = info }
        override fun onLink(sender: String, link: Link) = fail()
        override fun open(name: String) = object : DtcpReceiver.Draft {
            override val out = ByteArrayOutputStream()
            override fun publish() { files[name] = out.toByteArray() }
            override fun discard() = Unit
        }
        override fun onDone(count: Int) { done = count }
        override fun onClosed() = Unit
        override fun onError(code: Int, message: String?) = Unit
        override fun onProgress(percent: Int, bytes: Long, total: Long) = Unit
    }

    /** Sends [files] over the loopback and returns what the sender ended with. */
    private fun transfer(files: List<Outbound>, inbox: Inbox, admits: Boolean = true): Throwable? {
        val (left, right) = Identity() to Identity()
        val result = CompletableFuture<Throwable?>()
        ServerSocket(0, 1, loop).use { server ->
            thread {
                val socket = server.accept()
                val courier = Courier(socket)
                val talk = Conversation(courier, right, false) {}
                val receiver = EcologyReceiver(talk, loop, folder.root, inbox) {}
                try {
                    if (receiver.receive(courier.handshake()) {
                            assertEquals(java.util.HexFormat.of().withUpperCase().formatHex(left.fingerprint, 0, 8), talk.peerId)
                            admits
                        }) receiver.conclude()
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    socket.close()
                }
            }
            val sender = thread {
                val courier = Courier(Socket(loop, server.localPort))
                val talk = Conversation(courier, left, true) {}
                val error = runCatching {
                    EcologySender(talk, loop, "Sender", files, null, object : EcologySender.Callback {
                        override fun onMet() = Unit
                        override fun onWaiting() = Unit
                        override fun onProgress(bytes: Long) = Unit
                    }) {}.send()
                }.exceptionOrNull()
                courier.close()
                result.complete(error)
            }
            return result.get(40, TimeUnit.SECONDS).also { sender.join() }
        }
    }

    private fun file(name: String, size: Int) = File(folder.newFolder(), name).apply { writeBytes(Random(size).nextBytes(size)) }

    @Test fun batchArrivesUnchanged() {
        val files = listOf(file("a.jpg", 3_000_000), file("空.txt", 0), file("b.bin", 65_493), file("c", 65_494)).map { Outbound(it) } +
            List(120) { Outbound(file("small$it.jpg", 100 + it)) }
        val inbox = Inbox()
        assertNull(transfer(files, inbox))
        assertEquals(files.size, inbox.done)
        assertEquals("Sender", inbox.offer!!.sender)
        assertEquals(files.sumOf { it.file.length() }, inbox.offer!!.size)
        assertEquals(files.map { it.name }.toSet(), inbox.files.keys)
        files.forEach { assertArrayEquals(it.file.readBytes(), inbox.files[it.name]) }
    }

    @Test fun foldersKeepTheirPaths() {
        val inbox = Inbox()
        assertNull(transfer(listOf(Outbound(file("a.txt", 10), "docs/a.txt"), Outbound(file("b.txt", 20), "docs/sub/b.txt")), inbox))
        assertEquals(Offer.FOLDERS, inbox.offer!!.kind)
        assertEquals(setOf("docs/a.txt", "docs/sub/b.txt"), inbox.files.keys)
    }

    @Test fun textIsNamedAsText() {
        val inbox = Inbox()
        assertNull(transfer(listOf(Outbound(file("HuaweiShare_content_share.txt", 12))), inbox))
        assertEquals("Huawei Share.txt", inbox.files.keys.single())
        assertEquals("Huawei Share.txt", inbox.offer!!.files.single().fileName)
    }

    @Test fun refusalReachesTheSender() {
        val inbox = Inbox(accepts = false)
        assertTrue((transfer(listOf(Outbound(file("a.jpg", 10))), inbox) as Declined).instant)
        assertTrue(inbox.files.isEmpty())
    }

    @Test fun strangersAreNotAskedFor() {
        val inbox = Inbox()
        assertNotNull(transfer(listOf(Outbound(file("a.jpg", 10))), inbox, admits = false))
        assertNull(inbox.offer)
    }

    /** The introductions with how long each side waits for the other one to begin. */
    private fun introduce(sender: Int, receiver: Int) {
        ServerSocket(0, 1, loop).use { server ->
            val result = CompletableFuture<Throwable?>()
            thread {
                result.complete(runCatching {
                    server.accept().use {
                        val courier = Courier(it)
                        val talk = Conversation(courier, Identity(), false) {}
                        talk.welcome(courier.handshake())
                        talk.introduce(receiver)
                        courier.drain()
                    }
                }.exceptionOrNull())
            }
            Socket(loop, server.localPort).use {
                val talk = Conversation(Courier(it), Identity(), true) {}
                talk.greet()
                talk.introduce(sender)
            }
            assertNull(result.get(20, TimeUnit.SECONDS))
        }
    }

    @Test fun anySideMayBeginTheIntroduction() {
        introduce(sender = 60_000, receiver = 100)
        introduce(sender = 100, receiver = 60_000)
        introduce(sender = 100, receiver = 100)
    }

    @Test fun answersFitWhoeverSearches() {
        val identity = Identity()
        fun message(answers: Boolean, foreign: Boolean) =
            Discovery.encode(identity, "测试", DeviceType.PHONE, "192.0.2.7", "192.0.2.255", 4321, 7, answers, foreign)
        val search = Discovery.parse(message(answers = false, foreign = false), host)!!
        assertTrue(search.searches && search.foreign)
        assertNull(Discovery.confirmation(message(answers = false, foreign = false)))
        assertEquals(Neighbor(Discovery.id(identity), "测试", DeviceType.PHONE, host, 4321), search.neighbor)
        val answer = message(answers = true, foreign = true)
        assertFalse("osType" in answer.decodeToString())
        assertTrue("OH:1" in answer.decodeToString())
        assertArrayEquals(byteArrayOf(0x60, 0, 0, 7), Discovery.confirmation(answer))
        assertFalse(Discovery.parse(answer, host)!!.searches)
    }

    @Test fun harmonyIsKnownByTheHashOfItsId() {
        val body = """{"deviceId":"{\"UDID\":\"0badc0de000e\"}","devicename":"Mate","extendServiceData":"nbVer:9,OH:1,abl:31",""" +
            """"serviceData":"port:45091,","type":14}"""
        val heard = Discovery.parse(byteArrayOf(0x40, 2, 0, 1, -1) + body.toByteArray() + 0, host)!!
        assertEquals(Neighbor("0141e1b42bb8", "Mate", DeviceType.PHONE, host, 45091), heard.neighbor)
        assertFalse(heard.foreign)
        assertNull(Discovery.parse(byteArrayOf(1, 2, 3), host))
        assertNull(Discovery.parse(byteArrayOf(0x40, 2, 0, 1, -1) + "no json".toByteArray(), host))
    }

    @Test fun harmonyIsAnsweredOnlyWhereBluetoothDoesNotReach() {
        var now = 0L
        val seekers = Seekers { now }
        fun search(from: Long, to: Long) = (from..to step 500).map { now = it; seekers.answers("A") }
        assertEquals(List(8) { false } + true, search(0, 4000))
        seekers.heard("A")
        assertFalse(search(4500, 20_000).any { it })
        // Out of reach again, a new search waits once more.
        assertEquals(List(8) { false } + true, search(100_000, 104_000))
    }

    @Test fun bluetoothAndNetworkNameOneDevice() {
        val identity = Identity()
        val beacon = Radio.parse(Radio.announce(identity, DeviceType.PHONE, search = true, receive = true), null)!!
        assertEquals(Discovery.id(identity), beacon.id)
        assertEquals(beacon.id, java.util.HexFormat.of().formatHex(Radio.special(identity), 4, 10))
    }
}
