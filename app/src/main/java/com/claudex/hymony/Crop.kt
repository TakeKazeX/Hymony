package com.claudex.hymony

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.IOException

private const val ZOOM = 5f

/** The square of [side] around [center] cut from a picture, all in pixels of the picture. It never leaves the picture. */
internal data class Crop(val width: Int, val height: Int, val side: Float = minOf(width, height).toFloat(),
                         val center: Offset = Offset(width / 2f, height / 2f)) {
    val left get() = center.x - side / 2
    val top get() = center.y - side / 2

    /** Keeps the point under the fingers there. [focus] is their distance from the middle of the mask of [diameter]. */
    fun move(focus: Offset, pan: Offset, zoom: Float, diameter: Float): Crop {
        val full = minOf(width, height).toFloat()
        val next = (side / zoom).coerceIn(full / ZOOM, full)
        val point = center + (focus - pan) * (side / diameter)
        val moved = point - focus * (next / diameter)
        return copy(side = next, center = Offset(moved.x.coerceIn(next / 2, width - next / 2),
            moved.y.coerceIn(next / 2, height - next / 2)))
    }
}

/** Lets the user move and zoom the picture at [uri] below the round shape avatars are shown in. */
@Composable
internal fun CropPage(uri: Uri, session: Transfers, back: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<Bitmap?>(null, uri) {
        val loaded = withContext(Dispatchers.IO) {
            try {
                decode(ImageDecoder.createSource(resolver, uri))
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                // The access to a picked picture ends with the process, while this page is restored.
                null
            }
        }
        if (loaded == null) {
            session.notice("无法读取这张图片，请重新选择")
            back()
        }
        value = loaded
    }
    var crop by remember(image) { mutableStateOf(image?.let { Crop(it.width, it.height) }) }
    Scaffold(topBar = {
        SmallTopAppBar(title = "调整头像", navigationIcon = {
            IconButton(back) { Icon(Icons.Back, "返回", Modifier.size(24.dp)) }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                image?.let { bitmap -> CropArea(bitmap, crop!!) { edit -> crop = crop?.let(edit) } }
            }
            Text("拖动和缩放图片，圆圈内是显示的部分", Modifier.fillMaxWidth().padding(16.dp), color = faint,
                textAlign = TextAlign.Center, style = MiuixTheme.textStyles.footnote1)
            Row(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp), Arrangement.spacedBy(12.dp)) {
                TextButton("取消", back, Modifier.weight(1f))
                TextButton("确定", {
                    session.setAvatar(image!!, crop!!)
                    back()
                }, Modifier.weight(1f), enabled = image != null, colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

@Composable
private fun CropArea(bitmap: Bitmap, crop: Crop, change: ((Crop) -> Crop) -> Unit) {
    val picture = remember(bitmap) { bitmap.asImageBitmap() }
    val shade = MiuixTheme.colorScheme.surface.copy(alpha = 0.72f)
    val ring = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f)
    val margin = 24.dp
    Canvas(Modifier.fillMaxSize().clipToBounds().pointerInput(bitmap) {
        detectTransformGestures { centroid, pan, zoom, _ ->
            val middle = Offset(size.width / 2f, size.height / 2f)
            val diameter = minOf(size.width, size.height) - 2 * margin.toPx()
            change { it.move(centroid - middle, pan, zoom, diameter) }
        }
    }) {
        val diameter = size.minDimension - 2 * margin.toPx()
        val scale = diameter / crop.side
        withTransform({
            translate(center.x, center.y)
            scale(scale, scale, Offset.Zero)
            translate(-crop.center.x, -crop.center.y)
        }) { drawImage(picture) }
        drawPath(Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addOval(Rect(center, diameter / 2))
        }, shade)
        drawCircle(ring, diameter / 2, style = Stroke(1.5.dp.toPx()))
    }
}
