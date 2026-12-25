package com.claudex.hymony

import android.annotation.SuppressLint
import android.app.*
import android.app.DownloadManager.ACTION_VIEW_DOWNLOADS
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION.SDK_INT_FULL
import android.os.Build.VERSION_CODES.BAKLAVA
import android.os.Build.VERSION_CODES_FULL
import android.text.format.Formatter
import androidx.annotation.ChecksSdkIntAtLeast
import com.claudex.hymony.addons.AlertPrompt
import com.claudex.hymony.dtcp.textFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val STATUS = 1
/** The notification with incoming requests and results. */
internal const val RESULT = 2
private const val PROGRESS = 3
private const val ALERT = 4
/** Apart from the others, so that it can be hidden without losing the progress of transfers. */
internal const val VISIBLE = "visible"
private const val ONGOING = "ongoing"
private const val EVENTS = "events"
private const val ACCEPT = "com.claudex.hymony.ACCEPT"
private const val REJECT = "com.claudex.hymony.REJECT"
private const val CANCEL = "com.claudex.hymony.CANCEL"
private const val COPY = "com.claudex.hymony.COPY"
private const val ALERT_ACTION = "com.claudex.hymony.ALERT_ACTION"

/** Counts files the way people name them: photos, videos, or just files. There can be more than the known [names]. */
internal fun amount(names: List<String>, count: Int = names.size): String {
    if (names.singleOrNull() in textFiles) return " 1 段文字"
    val kinds = names.map(::kind)
    return when {
        kinds.all { it == Kind.IMAGE } -> " $count 张照片"
        kinds.all { it == Kind.VIDEO } -> " $count 个视频"
        kinds.all { it.media } -> " $count 个照片和视频"
        else -> " $count 个文件"
    }
}

internal val Transfer.title get() = when (phase) {
    Phase.PREPARING -> "正在准备文件"
    Phase.CONNECTING -> "正在连接 $peer"
    Phase.WAITING -> "等待 $peer 确认"
    Phase.ASKING -> "$peer 想分享$content"
    Phase.RUNNING -> if (sending) "正在发送给 $peer" else "正在接收 $peer 的文件"
    Phase.DONE -> if (sending) "已发送$content" else "已收到$content"
    Phase.FAILED -> if (sending) "发送失败" else "接收失败"
}

internal fun Transfer.detail(context: Context): String {
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    return when (phase) {
        Phase.RUNNING -> "${(fraction * 100).toInt()}% · ${size(bytes)} / ${size(total)}"
        Phase.ASKING -> if (changed) "对方身份已变化，请核对后再接收" else "共 ${size(total)}"
        Phase.FAILED -> if (saved.isEmpty()) message else "$message。已保存 ${saved.size} 个文件"
        Phase.DONE -> if (sending) "对方：$peer" else text?.take(200) ?: run {
            val media = saved.count { !it.file }
            when (media) {
                saved.size -> "已存入相册"
                0 -> "已存到 下载/Hymony"
                else -> "照片和视频在相册，其余在 下载/Hymony"
            }
        }
        else -> "${content.trim()} · ${size(total)}"
    }
}

/** What the camera sends to show a new shot. Only galleries answer it, unlike a plain view request. */
private const val REVIEW = "com.android.camera.action.REVIEW"
private const val XIAOMI_GALLERY = "com.miui.gallery"

/** Photos and videos go to the app the user made the default, or else to a gallery. */
internal fun Saved.viewer(context: Context): Intent {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, context.contentResolver.getType(uri))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (!kind(name).media) return view
    val packages = context.packageManager
    fun handlers(intent: Intent) = packages.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.packageName }
    // Without a default the system answers with its own chooser, which is not among the handlers.
    val default = packages.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    if (default in handlers(view)) return view
    val review = Intent(view).setAction(REVIEW)
    val galleries = handlers(review)
    return when {
        XIAOMI_GALLERY in galleries -> review.setPackage(XIAOMI_GALLERY)
        galleries.isNotEmpty() -> review
        else -> view
    }
}

/** Photos open in the gallery, a single file opens directly, several files open the download list. */
internal val Transfer.shown get() = saved.firstOrNull { kind(it.name).media } ?: saved.singleOrNull()
internal fun viewer(context: Context, shown: Saved?) = shown?.viewer(context) ?: Intent(ACTION_VIEW_DOWNLOADS)
internal fun Transfer.viewer(context: Context) = viewer(context, shown)

internal fun home(context: Context) = PendingIntent.getActivity(context, 0,
    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

private fun action(context: Context, label: String, name: String) = Notification.Action.Builder(null, label,
    PendingIntent.getService(context, 0, Intent(context, TransferService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE)).build()

/** Whether the system can promote a notification to a Live Update. */
@ChecksSdkIntAtLeast(api = VERSION_CODES_FULL.BAKLAVA_1)
internal fun liveSupported() = SDK_INT >= BAKLAVA && SDK_INT_FULL >= VERSION_CODES_FULL.BAKLAVA_1

/** Attaches the picture, the buttons and the look chosen in settings; [plain] adds what an ordinary notification needs instead. */
private fun Notification.Builder.dress(context: Context, transfer: Transfer, style: Style,
                                       actions: List<Notification.Action>, plain: () -> Unit = {}): Notification.Builder {
    actions.forEach(::addAction)
    setLargeIcon(transfer.preview?.icon)
    when (style) {
        Style.ISLAND -> {
            plain()
            island(context, transfer, actions)
        }
        Style.LIVE -> if (liveSupported()) {
            setRequestPromotedOngoing(true).setShortCriticalText(transfer.brief)
            if (transfer.active && transfer.phase != Phase.ASKING) setStyle(Notification.ProgressStyle()
                .addProgressSegment(Notification.ProgressStyle.Segment(100))
                .setProgress((transfer.fraction * 100).toInt())
                .setProgressIndeterminate(transfer.phase != Phase.RUNNING))
        }
        Style.PLAIN -> plain()
    }
    return this
}

/** Asks about incoming files and reports results while the app is not on screen. */
class Notices(private val app: Hymony) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var seen: Transfer? = null

    fun start() {
        manager.deleteNotificationChannel("share")
        manager.createNotificationChannels(listOf(
            NotificationChannel(VISIBLE, "可被发现状态", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ONGOING, "传输状态", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(EVENTS, "接收请求和结果", NotificationManager.IMPORTANCE_HIGH)))
        CoroutineScope(Dispatchers.Main).launch {
            app.transfers.state.map { Triple(it.transfer, it.foreground, it.style) }.distinctUntilChanged()
                .collect { (transfer, foreground, style) -> show(transfer, foreground, style) }
        }
        CoroutineScope(Dispatchers.Main).launch {
            app.transfers.state.map { Triple(it.alert, it.foreground, it.style) }.distinctUntilChanged()
                .collect { (alert, foreground, style) -> showAlert(alert, foreground, style) }
        }
    }

    private fun showAlert(alert: AlertPrompt?, foreground: Boolean, style: Style) {
        if (alert == null || foreground) return manager.cancel(ALERT)
        val channel = if (style == Style.ISLAND) ONGOING else EVENTS
        val stop = action(app, alert.actionLabel, ALERT_ACTION)
        val notice = Notification.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_transfer)
            .setContentTitle(alert.title)
            .setContentText(alert.summary)
            .setContentIntent(home(app))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(stop)
        when (style) {
            Style.ISLAND -> notice.alertIsland(app, alert, stop)
            Style.LIVE -> if (liveSupported()) {
                notice.setRequestPromotedOngoing(true).setShortCriticalText(alert.badge)
            }
            Style.PLAIN -> Unit
        }
        manager.notify(ALERT, notice.build())
    }

    private fun show(transfer: Transfer?, foreground: Boolean, style: Style) {
        if (foreground) seen = transfer
        val news = transfer?.phase == Phase.ASKING || transfer?.active == false && transfer != seen
        if (transfer == null || foreground || !news) return manager.cancel(RESULT)
        manager.notify(RESULT, build(transfer, style))
    }

    private fun build(transfer: Transfer, style: Style): Notification {
        // The island opens by itself; on the alerting channel the system would add a banner with the same result.
        val quiet = style == Style.ISLAND && !transfer.active
        val notice = Notification.Builder(app, if (quiet) ONGOING else EVENTS).setSmallIcon(R.drawable.ic_transfer)
            .setContentTitle(transfer.title).setContentText(transfer.detail(app))
            .setContentIntent(home(app)).setAutoCancel(true).setOnlyAlertOnce(true).setOngoing(transfer.active || style == Style.LIVE)
        val actions = when {
            transfer.phase == Phase.ASKING -> {
                notice.setTimeoutAfter(30_000)
                listOf(action(app, "拒绝", REJECT), action(app, "接收", ACCEPT))
            }
            transfer.phase == Phase.DONE && !transfer.sending -> {
                // Text is shown by the app itself.
                val open = if (transfer.text != null) home(app) else PendingIntent.getActivity(app, 1, OpenActivity.intent(app, transfer),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                notice.setContentIntent(open)
                listOfNotNull(if (transfer.text != null) action(app, "复制", COPY) else null,
                    Notification.Action.Builder(null, "查看", open).build())
            }
            else -> emptyList()
        }
        return notice.dress(app, transfer, style, actions) {
            transfer.preview?.let { notice.setStyle(Notification.BigPictureStyle().bigPicture(it.image).bigLargeIcon(null as Icon?)) }
        }.build()
    }
}

/** Makes the device discoverable again after a restart of the phone or an update of the app. */
@SuppressLint("UnsafeProtectedBroadcastReceiver") // Not exported, so only the system reaches it.
class Revival : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as Hymony).transfers.refresh(startable = true)
}

/** Keeps the process and its radios alive while the device is visible or transferring. */
class TransferService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val transfers get() = (application as Hymony).transfers
    private var lastStart = 0
    override fun onBind(intent: Intent) = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            transfers.state.map { it.serving }.distinctUntilChanged().collect { if (!it) stopSelf(lastStart) }
        }
        scope.launch {
            transfers.state.map { listOf(it.transfer, it.blocker, it.name, it.style, it.audience, it.until) to it }
                .distinctUntilChanged { old, new -> old.first == new.first }
                .collect { (_, state) ->
                    if (state.serving) show(state)
                    // The system drops updates that come too fast, which could lose the final one.
                    delay(500)
                }
        }
    }

    /**
     * A transfer gets its own notification, which replaces the usual one. HyperOS keeps the icon of a live update in its
     * status bar chip, and SystemUI crashes when the same notification then turns into an ordinary one.
     */
    private fun show(state: TransferState) {
        val transfer = state.transfer?.takeIf { it.active && it.phase != Phase.ASKING }
        startForeground(if (transfer != null) PROGRESS else STATUS, build(state, transfer))
    }

    private fun build(state: TransferState, transfer: Transfer?): Notification {
        val notice = Notification.Builder(this, if (transfer != null) ONGOING else VISIBLE)
            .setSmallIcon(R.drawable.ic_transfer)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(home(this))
        if (transfer != null) {
            notice.setContentTitle(transfer.title).setContentText(transfer.detail(this))
                .dress(this, transfer, state.style, listOf(action(this, "取消", CANCEL))) {
                    notice.setProgress(100, (transfer.fraction * 100).toInt(), transfer.phase != Phase.RUNNING)
                }
        } else when (state.blocker) {
            null -> notice.setContentTitle(if (state.audience == Audience.SHARED) "分享过的设备可以发现本机" else "附近设备可以发现本机")
                .setContentText("本机名称：${state.name}" + state.closing(this)?.let { " · $it 自动关闭" }.orEmpty())
            Blocker.PERMISSION -> notice.setContentTitle("接收已暂停").setContentText("缺少附近设备权限")
            Blocker.BLUETOOTH -> notice.setContentTitle("接收已暂停").setContentText("打开蓝牙后自动恢复")
            Blocker.WIFI -> notice.setContentTitle("接收已暂停").setContentText("打开 WLAN 后才能接收文件")
        }
        return notice.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        // The system started the service again after it had ended the process.
        if (intent == null) transfers.refresh(startable = true)
        show(transfers.state.value)
        if (!transfers.state.value.serving) stopSelf(startId)
        when (intent?.action) {
            ACCEPT -> transfers.answer(true)
            REJECT -> transfers.answer(false)
            CANCEL -> transfers.cancel()
            COPY -> transfers.copy()
            ALERT_ACTION -> transfers.triggerAlertAction()
        }
        // Without the exemption the system would not let a service it starts again go to the foreground.
        return if (transfers.state.value.unrestricted) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
