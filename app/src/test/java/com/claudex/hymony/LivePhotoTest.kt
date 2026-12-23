package com.claudex.hymony

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class LivePhotoTest {
    @get:Rule val folder = TemporaryFolder()
    private val video = byteArrayOf(0, 0, 0, 24) + "ftypmp42".toByteArray() + ByteArray(500) { it.toByte() }
    private val picture = byteArrayOf(-1, 0xda.toByte(), 0, 2, 1, 2, 3, -1, 0xd9.toByte())

    private fun segment(marker: Int, content: ByteArray) =
        ByteBuffer.allocate(4 + content.size).putShort((0xff00 or marker).toShort()).putShort((content.size + 2).toShort()).put(content).array()
    private fun xmp(text: String) = segment(0xe1, "http://ns.adobe.com/xap/1.0/\u0000$text".toByteArray())
    private fun head(vararg segments: ByteArray) = segments.fold(byteArrayOf(-1, 0xd8.toByte())) { all, next -> all + next }

    private fun <T> read(bytes: ByteArray, block: java.nio.channels.FileChannel.() -> T): T =
        RandomAccessFile(folder.newFile().apply { writeBytes(bytes) }, "r").use { it.channel.block() }

    private fun check(head: ByteArray) {
        val trailer = harmonyTrailer(video.size.toLong(), 38, 1_399_778)
        assertEquals("v3_f38".padEnd(20) + "799:1399".padEnd(20) + "LIVE_${video.size + 20}".padEnd(20), trailer.decodeToString())
        val marked = withMotion(head, (video.size + trailer.size).toLong(), 1_399_778)
        read(marked + picture + video + trailer) {
            assertArrayEquals(marked, jpegHead())
            assertEquals(LivePhoto((marked.size + picture.size).toLong(), 1_399_000), harmonyLive())
            assertEquals(harmonyLive()!!.start, androidLive(marked)!!.start)
        }
    }

    @Test fun plainPhotoGetsBothMarks() = check(head(segment(0xe0, ByteArray(14)), segment(0xdb, ByteArray(65))))

    @Test fun foreignMetadataIsKept() {
        val before = head(xmp("""<x:xmpmeta><rdf:RDF><rdf:Description a="b"/></rdf:RDF></x:xmpmeta>"""))
        check(before)
        assertTrue("""a="b"""" in String(withMotion(before, 5, 0), Charsets.ISO_8859_1))
    }

    @Test fun gainMapStaysBeforeTheVideo() {
        val before = head(xmp("""<x:xmpmeta><rdf:RDF><rdf:Description hdrgm:Version="1.0"><Container:Directory><rdf:Seq><rdf:li>""" +
            """<Container:Item Item:Semantic="GainMap" Item:Length="77"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description>""" +
            """</rdf:RDF></x:xmpmeta>"""))
        check(before)
        val text = String(withMotion(before, 5, 0), Charsets.ISO_8859_1)
        assertTrue(text.indexOf("GainMap") in 0 until text.indexOf("Semantic=\"MotionPhoto\""))
        assertTrue("""Item:Length="77"""" in text)
    }

    @Test fun lengthIsUpdated() {
        val once = withMotion(head(), 5, 1_399_778)
        check(once)
        assertFalse("""Item:Length="5"""" in String(withMotion(once, 600, 0), Charsets.ISO_8859_1))
        check(head(xmp("""<rdf:Description GCamera:MicroVideo="1" GCamera:MicroVideoOffset="9"/>""")))
    }

    @Test fun ordinaryFilesAreNotLive() {
        read(head() + picture) { assertNull(harmonyLive()); assertNull(androidLive(jpegHead()!!)) }
        read(ByteArray(200)) { assertNull(harmonyLive()); assertNull(jpegHead()) }
        read(ByteArray(140) + "v6_f1".padEnd(20).toByteArray() + "0:1".padEnd(20).toByteArray() + "LIVE_9999".padEnd(20).toByteArray()) {
            assertNull(harmonyLive())
        }
    }

    @Test fun exifIsMadeUpright() {
        val tiff = ByteBuffer.allocate(26).put("MM".toByteArray()).putShort(42).putInt(8).putShort(1)
            .putShort(0x112).putShort(3).putInt(1).putShort(6).putShort(0).putInt(0).array()
        val result = withExif(head(segment(0xdb, ByteArray(3))), "Exif\u0000\u0000".toByteArray() + tiff)
        assertEquals(1, ByteBuffer.wrap(result).getShort(2 + 4 + 6 + 18).toInt())
        read(result + picture) { assertArrayEquals(result, jpegHead()) }
    }
}
