package com.claudex.hymony.dtcp

import com.huawei.android.hwshare.file.DirectArrivalUriInfo
import com.huawei.android.hwshare.file.ServiceInfo
import com.huawei.android.hwshare.file.ShareFaInfo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.OutputStream
import java.io.Serializable
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class LinkTest {
    @get:Rule val folder = TemporaryFolder()
    private val local = InetAddress.getByName("127.0.0.1")

    private fun serialize(value: Serializable) =
        ByteArrayOutputStream().also { ObjectOutputStream(it).writeObject(value) }.toByteArray()

    @Test fun addressIsFoundInText() {
        assertEquals("https://a.cn/x?y=1&z=%20", webLink("看这个：https://a.cn/x?y=1&z=%20，复制打开"))
        assertEquals("http://b.com/c", webLink("see http://b.com/c."))
        assertNull(webLink("没有链接 ftp://a.cn"))
        assertNull(Link.of("https://a.cn " + "长".repeat(2000)))
    }

    @Test fun javaReadsOurLink() {
        val info = ObjectInputStream(Link("标题 https://a.cn", "https://a.cn").encode("K90").inputStream()).readObject() as DirectArrivalUriInfo
        assertEquals(listOf(1, "K90", "com.claudex.hymony", "https://a.cn", "标题 https://a.cn", null),
            listOf(info.mSendDirectArrivalType, info.mSenderName, info.mSenderPkgName, info.mSharingContentInfo, info.mSharingDescription, info.mSharingPicture))
    }

    @Test fun weReadJavaLinks() {
        val info = DirectArrivalUriInfo().apply {
            mSharingContentInfo = "app://detail?id=1"
            mSharingExtraInfo2 = "https://a.cn/1"
            mSharingDescription = "标题"
            // Shared instances are written as references.
            mSenderAppName = mSharingDescription
            mSenderAppIcon = ByteArray(3000)
            mSharingPicture = ByteArray(9000)
        }
        assertEquals(Link("标题\napp://detail?id=1", "https://a.cn/1"), Link.decode(serialize(info)))
        val plain = Link("标题 https://a.cn", "https://a.cn")
        assertEquals(plain, Link.decode(plain.encode("K90")))
    }

    @Test fun servicesAreReadForTheirLinks() {
        val card = ServiceInfo().apply {
            mAbilityIcon = ByteArray(300)
            mPreviewTitle = "标题"
            mLink = "https://a.cn/2"
        }
        assertEquals(Link("标题\nhttps://a.cn/2", "https://a.cn/2"), Link.decode(serialize(card)))
        val service = ShareFaInfo().apply { mSharingContentInfo = "看 https://a.cn/3" }
        assertEquals(Link("https://a.cn/3", "https://a.cn/3"), Link.decode(serialize(service)))
        service.mSharingContentInfo = "服务"
        assertThrows(IOException::class.java) { Link.decode(serialize(service)) }
    }

    @Test fun otherObjectsAreRefused() {
        assertThrows(IOException::class.java) { Link.decode(serialize(arrayListOf("https://a.cn"))) }
        val good = serialize(DirectArrivalUriInfo().apply { mSharingContentInfo = "https://a.cn"; mSharingPicture = ByteArray(5) })
        for (length in 0 until good.size) assertThrows(IOException::class.java) { Link.decode(good.copyOf(length)) }
        // The length of the picture, which would otherwise be allocated before it is read.
        val huge = good.copyOf().also { it[it.size - 9] = 0x7f }
        assertThrows(IOException::class.java) { Link.decode(huge) }
    }

    private class Result(val received: CompletableFuture<Any> = CompletableFuture(), val sent: CompletableFuture<Any> = CompletableFuture())

    private fun Result.receiver(storage: File) = DtcpReceiver(object : DtcpReceiver.Callback {
        override fun onIncoming(info: Offer) = true
        override fun onLink(sender: String, link: Link) { received.complete(sender to link) }
        override fun open(name: String) = Draft { received.complete(it.decodeToString()) }
        override fun onDone(count: Int) {}
        override fun onError(code: Int, message: String?) { received.complete(message ?: code) }
        override fun onProgress(percent: Int, bytes: Long, total: Long) {}
        override fun onClosed() {}
        override fun onLog(line: String) {}
    }, storage)

    private fun Result.sender(link: Link?) = DtcpSender(object : DtcpSender.Callback {
        override fun onAvatar(data: ByteArray) {}
        override fun onWaiting() {}
        override fun onProgress(percent: Int, bytes: Long, total: Long) {}
        override fun onDone() { sent.complete("done") }
        override fun onError(code: Int, message: String?) { sent.complete(message ?: code) }
    }, "K90", link = link)

    private fun transfer(link: Link?, storage: File = folder.root): Pair<Any, Any> {
        val text = folder.newFile(TEXT_FILE).apply { writeText("标题 https://a.cn") }
        val result = Result()
        val receiver = result.receiver(storage)
        assertTrue(receiver.start(local, "127.0.0.1"))
        try {
            result.sender(link).send("127.0.0.1", Channel(receiver.cmdPort), { Channel(receiver.dataPort) }, listOf(Outbound(text)), 5000)
            return result.sent.get(5, TimeUnit.SECONDS) to result.received.get(5, TimeUnit.SECONDS)
        } finally {
            receiver.stop()
        }
    }

    @Test(timeout = 15000) fun linkTravelsAsBytes() {
        val link = Link.of("标题 https://a.cn")
        assertEquals("done" to ("K90" to link), transfer(link))
    }

    @Test(timeout = 15000) fun textTravelsAsFile() = assertEquals("done" to "标题 https://a.cn", transfer(null))

    @Test(timeout = 15000) fun missingSpaceIsReported() {
        val full = object : File(folder.root.path) { override fun getUsableSpace() = 1L }
        assertEquals("对方空间不足" to "本机空间不足，无法接收 K90 的文件", transfer(null, full))
    }

    /** Old receivers would wait for a file list, so they get the text as a file. */
    @Test(timeout = 15000) fun oldReceiversGetNoBytes() {
        for ((version, reply) in listOf("200" to "Huawei.DTCP.Version:400", "900" to "Huawei.DTCP.Version:901:sendBytesData")) {
            java.net.ServerSocket(0, 1, local).use { server ->
                val sender = Result().sender(Link.of("https://a.cn"))
                val file = folder.newFile().apply { writeText("https://a.cn") }
                val worker = kotlin.concurrent.thread { sender.send("127.0.0.1", Channel(server.localPort), { Channel(1) }, listOf(Outbound(file)), 5000) }
                server.accept().use { peer: Socket ->
                    peer.getOutputStream().write("Huawei.DTCP.Version:$version\n".toByteArray())
                    assertEquals(reply, peer.getInputStream().bufferedReader().readLine())
                }
                worker.join()
            }
        }
    }
}
