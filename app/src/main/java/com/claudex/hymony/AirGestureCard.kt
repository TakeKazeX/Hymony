package com.claudex.hymony

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.claudex.hymony.gesture.*
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.util.concurrent.Executors

private val handConnections = arrayOf(
    0 to 1, 1 to 2, 2 to 3, 3 to 4,
    0 to 5, 5 to 6, 6 to 7, 7 to 8,
    5 to 9, 9 to 10, 10 to 11, 11 to 12,
    9 to 13, 13 to 14, 14 to 15, 15 to 16,
    13 to 17, 17 to 18, 18 to 19, 19 to 20,
    0 to 17,
)

@Composable
internal fun AirGestureCard(
    mode: AirGestureMode,
    grabTag: String?,
    onGrab: () -> Unit,
    onPreAccept: () -> Unit,
    onRelease: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val latestGrab by rememberUpdatedState(onGrab)
    val latestPreAccept by rememberUpdatedState(onPreAccept)
    val latestRelease by rememberUpdatedState(onRelease)

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    var modelFile by remember {
        mutableStateOf(GestureModelStore.file(context).takeIf { GestureModelStore.isReady(context) })
    }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var snapshot by remember {
        mutableStateOf(
            AirGestureSnapshot(
                phase = if (mode == AirGestureMode.RECEIVE) AirGesturePhase.WAIT_FIST else AirGesturePhase.IDLE,
                pose = HandPose.NONE,
                holdProgress = 0f,
                handDetected = false,
                inRange = false,
            )
        )
    }

    val machine = remember { AirGestureMachine() }
    LaunchedEffect(mode, grabTag) {
        machine.reset(mode)
        snapshot = AirGestureSnapshot(
            phase = machine.phase,
            pose = HandPose.NONE,
            holdProgress = 0f,
            handDetected = false,
            inRange = false,
        )
    }

    fun startDownload() {
        if (downloading) return
        downloading = true
        errorMessage = null
        downloadProgress = 0f
        scope.launch {
            try {
                modelFile = GestureModelStore.ensureDownloaded(context) { progress ->
                    mainHandler.post { downloadProgress = progress }
                }
            } catch (e: Exception) {
                Journal.w("下载手势模型失败", e)
                errorMessage = e.message ?: "下载手势模型失败"
            } finally {
                downloading = false
            }
        }
    }

    LaunchedEffect(hasCameraPermission, modelFile) {
        if (hasCameraPermission && modelFile == null && !downloading && errorMessage == null) {
            startDownload()
        }
    }

    val activeFile = modelFile
    if (hasCameraPermission && activeFile != null && errorMessage == null) {
        CameraGestureAnalysis(
            modelFile = activeFile,
            machine = machine,
            lifecycleOwner = lifecycleOwner,
            onError = { message -> mainHandler.post { errorMessage = message } },
            onSnapshot = { next ->
                mainHandler.post {
                    snapshot = next
                    when (next.event) {
                        AirGestureEvent.GRAB -> latestGrab()
                        AirGestureEvent.PRE_ACCEPT -> latestPreAccept()
                        AirGestureEvent.RELEASE -> latestRelease()
                        AirGestureEvent.NONE -> Unit
                    }
                }
            },
        )
    }

    Card(card) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (hasCameraPermission && activeFile != null && errorMessage == null) {
                    HandSkeletonCanvas(snapshot, Modifier.fillMaxSize().padding(8.dp))
                } else {
                    Text(
                        text = if (!hasCameraPermission) "相机" else "模型",
                        color = faint,
                        style = MiuixTheme.textStyles.footnote1,
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val (title, summary) = when {
                    !hasCameraPermission -> "需要摄像头权限" to "仅在前台中心区域识别手势，不显示预览画面"
                    errorMessage != null -> "隔空手势不可用" to errorMessage.orEmpty()
                    downloading -> {
                        val pct = downloadProgress?.let { "${(it * 100).toInt()}%" } ?: "…"
                        "正在下载手势模型" to "本地离线推理模型，进度 $pct"
                    }
                    activeFile == null -> "准备手势模型" to "首次使用需要下载约 8 MB 模型"
                    else -> gesturePrompt(mode, snapshot)
                }
                Text(title, fontWeight = FontWeight.Medium, style = MiuixTheme.textStyles.main)
                Text(summary, color = faint, style = MiuixTheme.textStyles.footnote1)
                if (hasCameraPermission && activeFile != null && errorMessage == null) {
                    LinearProgressIndicator(
                        progress = if (downloading) downloadProgress ?: 0f else snapshot.holdProgress,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                } else if (downloading && downloadProgress != null) {
                    LinearProgressIndicator(
                        progress = downloadProgress ?: 0f,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
            }

            when {
                !hasCameraPermission -> TextButton(
                    text = "授权",
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                errorMessage != null -> TextButton(
                    text = "重试",
                    onClick = {
                        errorMessage = null
                        if (modelFile == null) startDownload()
                    },
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

@Composable
private fun HandSkeletonCanvas(snapshot: AirGestureSnapshot, modifier: Modifier = Modifier) {
    val primary = MiuixTheme.colorScheme.primary
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val surface = MiuixTheme.colorScheme.surface
    val boneColor = when {
        !snapshot.inRange -> muted.copy(alpha = 0.55f)
        snapshot.phase == AirGesturePhase.GRABBED || snapshot.phase == AirGesturePhase.WAIT_RELEASE -> Color(0xFFF59E0B)
        snapshot.pose == HandPose.FIST -> Color(0xFFF59E0B)
        else -> primary
    }

    Canvas(modifier) {
        val points = snapshot.landmarks
        if (points.size < 21) {
            // Subtle center reticle indicating the restricted active zone.
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = minOf(size.width, size.height) * 0.28f
            val guide = muted.copy(alpha = 0.30f)
            drawCircle(guide, r, Offset(cx, cy), style = Stroke(width = 1.5.dp.toPx()))
            drawLine(guide, Offset(cx - r * 0.45f, cy), Offset(cx + r * 0.45f, cy), 1.5.dp.toPx(), StrokeCap.Round)
            drawLine(guide, Offset(cx, cy - r * 0.45f), Offset(cx, cy + r * 0.45f), 1.5.dp.toPx(), StrokeCap.Round)
            return@Canvas
        }

        val lineW = 2.2.dp.toPx()
        for ((a, b) in handConnections) {
            val pa = Offset(points[a].x * size.width, points[a].y * size.height)
            val pb = Offset(points[b].x * size.width, points[b].y * size.height)
            drawLine(boneColor, pa, pb, strokeWidth = lineW, cap = StrokeCap.Round)
        }
        for (i in 0 until 21) {
            val p = Offset(points[i].x * size.width, points[i].y * size.height)
            val tip = i == 0 || i % 4 == 0
            drawCircle(
                color = if (tip) surface else boneColor,
                radius = (if (tip) 3.2.dp else 1.9.dp).toPx(),
                center = p,
            )
            if (tip) {
                drawCircle(
                    color = boneColor,
                    radius = 3.2.dp.toPx(),
                    center = p,
                    style = Stroke(width = 1.4.dp.toPx()),
                )
            }
        }
    }
}

private fun gesturePrompt(mode: AirGestureMode, s: AirGestureSnapshot): Pair<String, String> = when {
    !s.handDetected -> if (mode == AirGestureMode.SEND) {
        "隔空发送 · 抓一抓" to "将手掌放在镜头前中央区域"
    } else {
        "隔空接收 · 放一放" to "握拳准备，再张开五指确认接收"
    }
    !s.inRange -> "手离镜头太远" to "把手靠近中心区域（约 25–45 cm）"
    else -> when (s.phase) {
        AirGesturePhase.IDLE -> "准备就绪" to "五指张开保持片刻"
        AirGesturePhase.PALM_READY -> "已张开" to "握拳触发隔空发送"
        AirGesturePhase.GRABBED -> "已抓起" to "正在广播，等待对方放一放"
        AirGesturePhase.WAIT_FIST -> "等待握拳" to "握拳进入接收预备状态"
        AirGesturePhase.WAIT_RELEASE -> "握拳中 · 预响应已发" to "张开五指松手确认接收"
        AirGesturePhase.RELEASED -> "已释放" to "正在连接并接收文件…"
    }
}

@Composable
private fun CameraGestureAnalysis(
    modelFile: File,
    machine: AirGestureMachine,
    lifecycleOwner: LifecycleOwner,
    onSnapshot: (AirGestureSnapshot) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val latestOnSnapshot by rememberUpdatedState(onSnapshot)
    val latestOnError by rememberUpdatedState(onError)

    DisposableEffect(modelFile, lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        var analyzer: AirGestureAnalyzer? = null
        var cameraProvider: ProcessCameraProvider? = null
        var disposed = false

        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (disposed) return@addListener
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val engine = AirGestureAnalyzer(context, modelFile, machine) { snap ->
                    latestOnSnapshot(snap)
                }
                analyzer = engine

                val resolution = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolution)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(executor, engine::analyze) }

                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    analysis,
                )
            } catch (e: Exception) {
                Journal.w("启动隔空手势相机失败", e)
                latestOnError(e.message ?: "无法启动前置摄像头")
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            disposed = true
            cameraProvider?.unbindAll()
            executor.execute {
                analyzer?.close()
                analyzer = null
            }
            executor.shutdown()
        }
    }
}
