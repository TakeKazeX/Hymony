package com.claudex.hymony

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.media.ThumbnailUtils
import java.io.IOException
import java.nio.ByteBuffer

private const val LIMIT = 1280
private const val ICON = 320

/** The picture a sender attaches to photos and videos. */
class Preview(val image: Bitmap) {
    /** Cut to a square for notifications, once, so that progress updates do not reload it. */
    val icon: Icon by lazy { Icon.createWithBitmap(ThumbnailUtils.extractThumbnail(image, ICON, ICON)) }
}

/** Null when the peer sent something that is not an image; the transfer works without it. */
internal fun preview(data: ByteArray): Preview? = try {
    Preview(decode(ImageDecoder.createSource(ByteBuffer.wrap(data))))
} catch (_: IOException) {
    null
}

/** Pictures come from other apps and devices, so their size is limited while decoding. */
internal fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) + LIMIT - 1) / LIMIT)
}
