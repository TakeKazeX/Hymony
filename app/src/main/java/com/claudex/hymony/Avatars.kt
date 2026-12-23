package com.claudex.hymony

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import androidx.core.graphics.createBitmap
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

private const val SIZE = 256

/** The key of this device's own picture; the others are kept under the first id of their record. */
internal const val OWN = "own"

/** Small square pictures of this device and of the devices shared with. */
internal class Avatars(context: Context) {
    private val dir = File(context.filesDir, "avatars")

    /** What peers get, empty without a picture. */
    val own: ByteArray get() = File(dir, OWN).run { if (exists()) readBytes() else byteArrayOf() }

    fun all(): Map<String, Bitmap> = dir.listFiles().orEmpty().associate { it.name to BitmapFactory.decodeFile(it.path) }

    fun choose(image: Bitmap, crop: Crop) {
        val side = crop.side.toInt()
        save(OWN, Bitmap.createBitmap(image, crop.left.toInt(), crop.top.toInt(), side, side))
    }

    @Throws(IOException::class)
    fun save(id: String, data: ByteArray) = save(id, decode(ImageDecoder.createSource(ByteBuffer.wrap(data))))

    fun remove(id: String) { File(dir, id).delete() }

    private fun save(id: String, image: Bitmap) {
        val square = ThumbnailUtils.extractThumbnail(image, SIZE, SIZE)
        // JPEG is the one format every Harmony version reads, and it has no transparency.
        val flat = createBitmap(SIZE, SIZE)
        Canvas(flat).run {
            drawColor(Color.WHITE)
            drawBitmap(square, 0f, 0f, null)
        }
        dir.mkdirs()
        File(dir, id).outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }
}
