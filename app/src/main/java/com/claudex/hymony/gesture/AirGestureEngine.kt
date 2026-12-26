package com.claudex.hymony.gesture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.core.graphics.createBitmap
import com.claudex.hymony.Journal
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min

internal object GestureModelStore {
    private const val MODEL_URL =
        "https://storage.googleapis.com/mediapipe-models/gesture_recognizer/gesture_recognizer/float16/1/gesture_recognizer.task"
    private const val MODEL_FILE = "gesture_recognizer.task"
    private const val MIN_MODEL_BYTES = 1_000_000L

    fun file(context: Context): File = File(File(context.filesDir, "models"), MODEL_FILE)

    fun isReady(context: Context): Boolean {
        val target = file(context)
        return target.isFile && target.length() >= MIN_MODEL_BYTES
    }

    suspend fun ensureDownloaded(context: Context, onProgress: (Float?) -> Unit): File = withContext(Dispatchers.IO) {
        val target = file(context)
        if (target.isFile && target.length() >= MIN_MODEL_BYTES) return@withContext target
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "$MODEL_FILE.tmp")
        temp.delete()
        val conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("下载模型失败（HTTP $code）")
            val total = conn.contentLengthLong
            var received = 0L
            var lastReported = -1
            conn.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        received += read
                        if (total > 0) {
                            val pct = ((received * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress(pct / 100f)
                            }
                        } else if (lastReported != 0) {
                            lastReported = 0
                            onProgress(null)
                        }
                    }
                }
            }
            if (received < MIN_MODEL_BYTES) throw IOException("模型文件不完整（$received 字节）")
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) throw IOException("保存手势模型失败")
            Journal.i("手势模型下载完成 (${received / 1024} KB)")
            target
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }
}

internal class AirGestureAnalyzer(
    context: Context,
    modelFile: File,
    private val machine: AirGestureMachine,
    private val onSnapshot: (AirGestureSnapshot) -> Unit,
) : AutoCloseable {
    companion object {
        /** Center square crop ratio to narrow ultrawide front-camera FOV. */
        private const val ROI_FRACTION = 0.58f
    }

    private val recognizer: GestureRecognizer
    private var lastTimestampMs = 0L

    init {
        recognizer = createRecognizer(context, modelFile, Delegate.GPU)
            ?: createRecognizer(context, modelFile, Delegate.CPU)
            ?: throw IOException("无法初始化手势识别器")
    }

    private fun createRecognizer(context: Context, modelFile: File, delegate: Delegate): GestureRecognizer? =
        try {
            val base = BaseOptions.builder()
                .setModelAssetPath(modelFile.absolutePath)
                .setDelegate(delegate)
                .build()
            val options = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .build()
            GestureRecognizer.createFromOptions(context, options).also {
                Journal.i("隔空手势识别器已启动 delegate=$delegate")
            }
        } catch (e: RuntimeException) {
            Journal.w("手势识别器 delegate=$delegate 初始化失败: ${e.message}")
            null
        }

    fun analyze(imageProxy: ImageProxy) {
        var roi: Bitmap? = null
        try {
            val src = imageProxy.toBitmap()
            val rotation = imageProxy.imageInfo.rotationDegrees
            roi = cropUprightMirroredSquare(src, rotation)
            src.recycle()

            val mpImage = BitmapImageBuilder(roi).build()
            val now = SystemClock.uptimeMillis()
            val ts = if (now <= lastTimestampMs) lastTimestampMs + 1 else now
            lastTimestampMs = ts

            val result = recognizer.recognizeForVideo(mpImage, ts)
            val landmarks = result.landmarks().firstOrNull()
            val points = if (landmarks != null && landmarks.size >= 21) {
                landmarks.map { HandPoint(it.x(), it.y(), it.z()) }
            } else emptyList()
            val sample = if (points.isNotEmpty()) {
                val categories = result.gestures().firstOrNull().orEmpty()
                val openScore = categories.firstOrNull { it.categoryName() == "Open_Palm" }?.score() ?: 0f
                val fistScore = categories.firstOrNull { it.categoryName() == "Closed_Fist" }?.score() ?: 0f
                HandSample(
                    openScore = openScore,
                    fistScore = fistScore,
                    curlRatio = HandGeometry.curlRatio(points),
                    boxRatio = HandGeometry.boxRatio(points),
                    timestampMs = ts,
                )
            } else null

            onSnapshot(machine.update(sample, points))
        } finally {
            roi?.recycle()
            imageProxy.close()
        }
    }

    private fun cropUprightMirroredSquare(src: Bitmap, rotationDegrees: Int): Bitmap {
        val swapped = (rotationDegrees % 180) != 0
        val rotW = if (swapped) src.height else src.width
        val rotH = if (swapped) src.width else src.height
        val minEdge = min(rotW, rotH)
        val side = (minEdge * ROI_FRACTION).toInt().coerceIn(1, minEdge)

        val out = createBitmap(side, side)
        val matrix = Matrix().apply {
            postTranslate(-src.width / 2f, -src.height / 2f)
            postRotate(rotationDegrees.toFloat())
            postScale(-1f, 1f)
            postTranslate(side / 2f, side / 2f)
        }
        Canvas(out).drawBitmap(src, matrix, null)
        return out
    }

    override fun close() {
        recognizer.close()
    }
}
