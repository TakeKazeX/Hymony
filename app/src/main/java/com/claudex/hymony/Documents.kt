package com.claudex.hymony

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Size
import android.webkit.MimeTypeMap
import com.claudex.hymony.dtcp.Outbound
import com.claudex.hymony.dtcp.validPath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel

enum class Kind { IMAGE, VIDEO, AUDIO, FILE }

/** An album of the gallery, shown with its newest [cover]. */
data class Album(val id: Long, val name: String, val count: Int, val cover: Picked)

/** What was received, in the gallery or, for a [file], under downloads. */
data class Saved(val uri: Uri, val name: String, val file: Boolean = !kind(name).media)

private const val ALBUM = "DCIM/Hymony"
private const val FOLDER = "Download/Hymony"

private fun mime(name: String) =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

internal fun kind(name: String) = when (mime(name)?.substringBefore('/')) {
    "image" -> Kind.IMAGE
    "video" -> Kind.VIDEO
    "audio" -> Kind.AUDIO
    else -> Kind.FILE
}

internal val Kind.media get() = this == Kind.IMAGE || this == Kind.VIDEO

private const val THUMBNAIL_LIMIT = 900_000

/** The preview sent along with photos and videos; null when the files have to be sent as plain files. */
internal fun thumbnail(files: List<Outbound>): ByteArray? {
    if (!files.all { kind(it.name).media && (it.album || '/' !in it.name) }) return null
    val first = files.first().file
    val size = Size(1110, 720)
    val image = try {
        if (kind(first.name) == Kind.VIDEO) ThumbnailUtils.createVideoThumbnail(first, size, null)
        else ThumbnailUtils.createImageThumbnail(first, size, null)
    } catch (_: IOException) {
        return null
    }
    return generateSequence(100) { it / 2 }.takeWhile { it > 0 }.map { quality ->
        ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
    }.firstOrNull { it.size <= THUMBNAIL_LIMIT }
}

private val everything = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
private val media = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
    MediaStore.Files.FileColumns.MEDIA_TYPE)

private val Kind.collection get() = when (this) {
    Kind.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    Kind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
}

class Documents(private val resolver: ContentResolver) {
    private var albums = false
    /** The names that received folders are stored under. */
    private val roots = mutableMapOf<String, String>()

    /** Starts a new set of files, whose folders do not mix with earlier ones of the same name. */
    fun begin(albums: Boolean) {
        this.albums = albums
        roots.clear()
    }

    /** Files in folders stay together under downloads, apart from the photos and videos of albums. */
    fun open(path: String): Draft {
        val name = path.substringAfterLast('/')
        val kind = kind(name)
        val folder = path.substringBeforeLast('/', "").let { if (albums) it.replace('>', '-') else it }
        val gallery = kind.media && (folder.isEmpty() || albums)
        val base = if (gallery) ALBUM else FOLDER
        val place = if (folder.isEmpty()) base else {
            val root = folder.substringBefore('/')
            "$base/" + synchronized(roots) { roots.getOrPut("$base/$root") { free(base, root) } } +
                folder.removePrefix(root)
        }
        return create(name, place, gallery)
    }

    private fun create(name: String, place: String, gallery: Boolean): Draft {
        val kind = kind(name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(name) ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, place)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(if (gallery) kind.collection else Kind.FILE.collection, values)
            ?: throw IOException("无法保存文件")
        return Draft(Saved(uri, name, !gallery))
    }

    private fun free(base: String, root: String) = generateSequence(0) { it + 1 }
        .map { if (it == 0) root else "$root ($it)" }.first { !exists("$base/$it/") }

    private fun exists(folder: String) = resolver.query(everything, arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
        arrayOf(folder.replace(Regex("""[\\%_]""")) { "\\" + it.value } + "%"), null)?.use { it.count > 0 } == true

    /** A new file, hidden from others until it is published. */
    inner class Draft internal constructor(private val saved: Saved) {
        private var published = false
        val out: OutputStream by lazy {
            resolver.openOutputStream(saved.uri)?.buffered(1 shl 20) ?: throw IOException("无法写入文件")
        }

        fun publish(): Saved {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(saved.uri, values, null, null) != 1) throw IOException("无法发布文件")
            published = true
            return saved
        }

        /** Does nothing to a published file. */
        fun discard() { if (!published) resolver.delete(saved.uri, null, null) }
    }

    /** The newest files this app saved; the system hides everyone else's. */
    fun recent(): List<Saved> {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        return resolver.query(everything, columns, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$ALBUM/%", "$FOLDER/%"),
            "${MediaStore.MediaColumns._ID} DESC")?.use {
            buildList {
                while (size < 12 && it.moveToNext()) {
                    val name = it.getString(1)
                    add(Saved(ContentUris.withAppendedId(kind(name).collection, it.getLong(0)), name))
                }
            }
        }.orEmpty()
    }

    /**
     * Marks a received live photo of HarmonyOS as one for Android galleries, which know them only as JPEG. Other formats
     * are converted into a new entry, which is returned for the caller to [remove] the old one.
     */
    fun enliven(saved: Saved, dir: File): Saved? {
        if (kind(saved.name) != Kind.IMAGE) return null
        val temporary = File.createTempFile("live-", null, dir)
        try {
            val converted = resolver.openFileDescriptor(saved.uri, "r")!!.use { descriptor ->
                val source = FileInputStream(descriptor.fileDescriptor).channel
                val live = source.harmonyLive() ?: return null
                val length = source.size() - live.start
                val head = source.jpegHead()
                FileOutputStream(temporary).use { out ->
                    if (head != null) {
                        out.write(withMotion(head, length, live.coverMicros))
                        source.copy(head.size.toLong(), out)
                    } else {
                        val image = File.createTempFile("live-", null, dir)
                        try {
                            image.outputStream().use { upright(saved.uri).compress(Bitmap.CompressFormat.JPEG, 95, it) }
                            FileInputStream(image).channel.use {
                                val plain = it.jpegHead()!!
                                val exif = exif(source)
                                out.write(withMotion(if (exif != null) withExif(plain, exif) else plain, length, live.coverMicros))
                                it.copy(plain.size.toLong(), out)
                            }
                        } finally {
                            image.delete()
                        }
                        source.copy(live.start, out)
                    }
                }
                head == null
            }
            if (!converted) {
                resolver.openOutputStream(saved.uri, "rwt")!!.use { out -> temporary.inputStream().use { it.copyTo(out) } }
                return null
            }
            val place = resolver.query(saved.uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)!!.use {
                it.moveToFirst()
                it.getString(0)
            }
            val name = saved.name.substringBeforeLast('.') + ".jpg"
            val target = create(name, place, !saved.file)
            try {
                target.out.use { out -> temporary.inputStream().use { it.copyTo(out) } }
                return target.publish()
            } finally {
                target.discard()
            }
        } finally {
            temporary.delete()
        }
    }

    fun remove(saved: Saved) { resolver.delete(saved.uri, null, null) }

    /** Hardware bitmaps cannot be compressed with their gain map. */
    private fun upright(uri: Uri) = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    fun describe(uri: Uri, index: Int): Picked {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val fallback = "文件${index + 1}"
        return resolver.query(uri, columns, null, null, null)?.use {
            if (it.moveToFirst()) Picked(uri, it.getString(0) ?: fallback, it.getLong(1)) else null
        } ?: Picked(uri, fallback, 0)
    }

    private fun <T> gallery(where: String, columns: Array<String>, read: (Cursor) -> T): List<T> =
        resolver.query(everything, columns, "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (" +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})$where", null,
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { buildList { while (it.moveToNext()) add(read(it)) } }.orEmpty()

    private fun picked(row: Cursor, folder: String = ""): Picked {
        val name = row.getString(1)
        // Previews and photo metadata are only available through the collection of the type.
        val collection = if (row.getInt(3) == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) Kind.IMAGE.collection else Kind.VIDEO.collection
        return Picked(ContentUris.withAppendedId(collection, row.getLong(0)), folder + name, row.getLong(2), album = folder.isNotEmpty())
    }

    /** The albums of the gallery, the most recently changed first. */
    fun albums(): List<Album> = gallery(" AND ${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} IS NOT NULL",
        media + MediaStore.MediaColumns.BUCKET_ID + MediaStore.MediaColumns.BUCKET_DISPLAY_NAME) {
        Triple(it.getLong(4), it.getString(5), picked(it))
    }.groupBy { it.first }.map { (id, rows) -> Album(id, rows.first().second, rows.size, rows.first().third) }

    fun contents(album: Album): List<Picked> =
        gallery(" AND ${MediaStore.MediaColumns.BUCKET_ID} = ${album.id}", media) { picked(it, "${album.name}/") }

    /** The files in a folder the user chose, at most [limit] and one more. Empty folders are left out, as HarmonyOS does. */
    fun contents(tree: Uri, limit: Int): List<Picked> = buildList {
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        fun visit(id: String, path: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val folders = mutableListOf<Pair<String, String>>()
            resolver.query(children, columns, null, null, null)?.use {
                while (size <= limit && it.moveToNext()) {
                    val name = "$path/${it.getString(1)}"
                    if (it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) folders.add(it.getString(0) to name)
                    else add(Picked(DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)), name, it.getLong(3)))
                }
            }
            folders.forEach { (id, name) -> visit(id, name) }
        }
        val root = DocumentsContract.getTreeDocumentId(tree)
        val name = resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, root), columns, null, null, null)?.use {
            if (it.moveToFirst()) it.getString(1) else null
        }
        visit(root, name ?: "文件夹")
    }

    fun stage(dir: File, files: List<Picked>, check: () -> Unit): List<Outbound> = files.mapIndexed { index, (uri, name, _, text, album) ->
        if (!validPath(name, true)) throw IOException("文件名无效")
        val parent = File(dir, index.toString())
        if (!parent.mkdir()) throw IOException("无法创建暂存目录")
        val target = File(parent, name.substringAfterLast('/'))
        if (text != null) return@mapIndexed Outbound(target.apply { writeText(text) })
        val input = resolver.openInputStream(uri) ?: throw IOException("无法打开文件")
        input.use { source ->
            target.outputStream().use { out ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    check()
                    val count = source.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
            }
        }
        if (kind(target.name) == Kind.IMAGE) {
            try {
                mark(target)
            } catch (e: IOException) {
                Journal.w("实况照片无法识别，按原样发送", e)
            }
        }
        Outbound(target, name, album)
    }
}

private fun FileChannel.copy(from: Long, out: FileOutputStream) {
    var at = from
    while (at < size()) at += transferTo(at, size() - at, out.channel)
}

/** The Exif block of a HEIC, starting with its name, if it fits into a JPEG. */
private fun exif(source: FileChannel): ByteArray? {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(Part(source, 0))
        val offset = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_EXIF_OFFSET)?.toLong() ?: return null
        val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_EXIF_LENGTH)!!.toInt()
        if (length > 65533) return null
        return ByteArray(length).also { Channels.newInputStream(source.position(offset)).readNBytes(it, 0, length) }
    } finally {
        retriever.release()
    }
}

/** Adds the trailer HarmonyOS knows live photos by to a [photo] from an Android camera. */
private fun mark(photo: File): Unit = RandomAccessFile(photo, "rw").use { file ->
    val source = file.channel
    if (source.harmonyLive() != null) return
    val head = source.jpegHead() ?: return
    val live = source.androidLive(head) ?: return
    val length = source.size() - live.start
    val trailer = harmonyTrailer(length, frame(source, live), live.coverMicros)
    // The video is found from the end of the file, which the trailer moves.
    val marked = File(photo.parentFile, "marked")
    FileOutputStream(marked).use {
        it.write(withMotion(head, length + trailer.size, live.coverMicros))
        source.copy(head.size.toLong(), it)
        it.write(trailer)
    }
    if (!marked.renameTo(photo)) throw IOException("无法暂存文件")
}

/** The number of the cover among the frames of the video. */
private fun frame(source: FileChannel, live: LivePhoto): Int {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(Part(source, live.start))
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
        } ?: return 0
        extractor.selectTrack(track)
        var count = 0
        while (extractor.sampleTime >= 0) {
            if (extractor.sampleTime < live.coverMicros) count++
            extractor.advance()
        }
        return count
    } finally {
        extractor.release()
    }
}

private class Part(private val source: FileChannel, private val start: Long) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
        if (size == 0) 0 else source.read(ByteBuffer.wrap(buffer, offset, size), start + position)
    override fun getSize() = source.size() - start
    override fun close() {}
}
