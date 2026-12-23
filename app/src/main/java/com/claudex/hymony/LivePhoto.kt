package com.claudex.hymony

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A photo followed by a video from [start] on. HarmonyOS marks such a file with a trailer, and Android with XMP at its
 * front, so files that carry both are live photos on either side. [cover] is the moment of the photo in the video.
 */
internal data class LivePhoto(val start: Long, val coverMicros: Long)

private const val TRAILER = 60
private const val XMP = "http://ns.adobe.com/xap/1.0/\u0000"
private const val EXIF = "Exif\u0000\u0000"
private val markedLength = Regex("""LIVE_(\d{1,15}) *""")
private val playedRange = Regex("""\d{1,9}:(\d{1,9}) *""")
private val motionItem = Regex("""<Container:Item\b[^>]*Item:Semantic="MotionPhoto"[^>]*>""")
private val itemLength = Regex("""Item:Length="(\d{1,15})"""")
private val oldLength = Regex("""GCamera:MicroVideoOffset="(\d{1,15})"""")
private val coverTime = Regex("""GCamera:(?:MotionPhoto|MicroVideo)PresentationTimestampUs="(\d{1,15})"""")

private fun FileChannel.bytes(from: Long, count: Int): ByteArray {
    val buffer = ByteBuffer.allocate(count)
    while (buffer.hasRemaining()) if (read(buffer, from + buffer.position()) < 0) throw EOFException()
    return buffer.array()
}

private fun FileChannel.videoAt(start: Long) =
    start > 0 && start + 8 <= size() && String(bytes(start + 4, 4), Charsets.ISO_8859_1) == "ftyp"

/** Reads the trailer: version and frame of the cover, the part to play in milliseconds, and the length, 20 bytes each. */
internal fun FileChannel.harmonyLive(): LivePhoto? {
    if (size() <= TRAILER) return null
    val trailer = String(bytes(size() - TRAILER, TRAILER), Charsets.ISO_8859_1)
    val length = markedLength.matchEntire(trailer.substring(40)) ?: return null
    // The length covers the video and the first field.
    val start = size() - 40 - length.groupValues[1].toLong()
    if (!videoAt(start)) return null
    val cover = playedRange.matchEntire(trailer.substring(20, 40))?.groupValues?.get(1)?.toLong() ?: 0
    return LivePhoto(start, cover * 1000)
}

/** Recognizes the live photos of Android by the XMP in the [head] of a JPEG. */
internal fun FileChannel.androidLive(head: ByteArray): LivePhoto? {
    val xmp = xmp(head)?.second ?: return null
    val length = motionItem.find(xmp)?.let { itemLength.find(it.value) } ?: oldLength.find(xmp) ?: return null
    val start = size() - length.groupValues[1].toLong()
    if (!videoAt(start)) return null
    return LivePhoto(start, coverTime.find(xmp)?.groupValues?.get(1)?.toLong() ?: 0)
}

/** What HarmonyOS appends to a video of [length] bytes, in which the cover is [frame]. */
internal fun harmonyTrailer(length: Long, frame: Int, coverMicros: Long): ByteArray {
    val cover = coverMicros / 1000
    return listOf("v3_f$frame", "${maxOf(0, cover - 600)}:$cover", "LIVE_${length + 20}")
        .joinToString("") { it.padEnd(20) }.toByteArray(Charsets.ISO_8859_1)
}

/** Everything before the image data of a JPEG, or null for other files. */
internal fun FileChannel.jpegHead(): ByteArray? {
    if (size() < 4 || !bytes(0, 2).contentEquals(byteArrayOf(-1, 0xd8.toByte()))) return null
    var at = 2L
    while (at + 4 <= size()) {
        val segment = ByteBuffer.wrap(bytes(at, 4))
        if (segment.get() != 0xff.toByte()) return null
        if (segment.get() == 0xda.toByte()) return bytes(0, at.toInt())
        at += 2 + (segment.short.toInt() and 0xffff)
    }
    return null
}

private class Segment(val from: Int, val to: Int, val marker: Int, val name: String)

private fun segments(head: ByteArray) = buildList {
    var at = 2
    while (at < head.size) {
        val end = at + 2 + (ByteBuffer.wrap(head).getShort(at + 2).toInt() and 0xffff)
        val name = String(head, at + 4, minOf(XMP.length, end - at - 4), Charsets.ISO_8859_1)
        add(Segment(at, end, head[at + 1].toInt() and 0xff, name))
        at = end
    }
}

private fun xmp(head: ByteArray): Pair<Segment, String>? {
    val segment = segments(head).firstOrNull { it.marker == 0xe1 && it.name == XMP } ?: return null
    return segment to String(head, segment.from + 4 + XMP.length, segment.to - segment.from - 4 - XMP.length)
}

private fun app1(name: String, content: ByteArray): ByteArray = ByteArrayOutputStream().also {
    DataOutputStream(it).run {
        writeShort(0xffe1)
        writeShort(2 + name.length + content.size)
        writeBytes(name)
        write(content)
    }
}.toByteArray()

private const val NAMESPACES = """xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" """
private const val CONTAINER = """xmlns:Container="http://ns.google.com/photos/1.0/container/" """ +
    """xmlns:Item="http://ns.google.com/photos/1.0/container/item/" """

/** The [head] of a JPEG that tells Android about a video in the last [length] bytes. A gain map stays listed before it. */
internal fun withMotion(head: ByteArray, length: Long, coverMicros: Long): ByteArray {
    val item = """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" """ +
        """Item:Length="$length" Item:Padding="0"/></rdf:li>"""
    val marks = """GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" """ +
        """GCamera:MotionPhotoPresentationTimestampUs="$coverMicros" """
    val description = """<rdf:Description rdf:about="" $NAMESPACES$CONTAINER$marks><Container:Directory><rdf:Seq>""" +
        """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/></rdf:li>""" +
        """$item</rdf:Seq></Container:Directory></rdf:Description>"""
    val old = xmp(head)
    val known = old?.second
    val text = when {
        known == null -> """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            "$description</rdf:RDF></x:xmpmeta>"
        motionItem in known -> motionItem.replace(known) { it.value.replace(itemLength, """Item:Length="$length"""") }
        oldLength in known -> oldLength.replace(known, """GCamera:MicroVideoOffset="$length"""")
        "<Container:Directory>" in known -> known.replaceFirst("<rdf:Description", "<rdf:Description $NAMESPACES$marks")
            .replaceFirst(Regex("""</rdf:Seq>\s*</Container:Directory>"""), "$item</rdf:Seq></Container:Directory>")
        else -> known.replaceFirst("</rdf:RDF>", "$description</rdf:RDF>")
    }
    val segment = app1(XMP, text.toByteArray())
    if (old != null) return head.copyOf(old.first.from) + segment + head.copyOfRange(old.first.to, head.size)
    val place = segments(head).takeWhile { it.marker == 0xe0 || it.name.startsWith(EXIF) }.lastOrNull()?.to ?: 2
    return head.copyOf(place) + segment + head.copyOfRange(place, head.size)
}

/** Puts [exif], which starts with its name, into a [head] without any. The pixels are already upright. */
internal fun withExif(head: ByteArray, exif: ByteArray): ByteArray {
    val tiff = ByteBuffer.wrap(exif, EXIF.length, exif.size - EXIF.length).slice()
    if (tiff.get(0) == 'I'.code.toByte()) tiff.order(java.nio.ByteOrder.LITTLE_ENDIAN)
    val directory = tiff.getInt(4)
    repeat(tiff.getShort(directory).toInt()) {
        val entry = directory + 2 + it * 12
        if (tiff.getShort(entry).toInt() == 0x112) tiff.putShort(entry + 8, 1)
    }
    return head.copyOf(2) + app1(EXIF, exif.copyOfRange(EXIF.length, exif.size)) + head.copyOfRange(2, head.size)
}
