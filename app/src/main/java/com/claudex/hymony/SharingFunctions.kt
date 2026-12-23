package com.claudex.hymony

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.appfunctions.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal const val FUNCTION_ACTIVITY = "com.claudex.hymony.FunctionActivity"
internal const val PICK_CONTENT = "com.claudex.hymony.PICK_CONTENT"
internal const val RECEIVE_MODE = "com.claudex.hymony.RECEIVE_MODE"

/** 本机互传状态，不含文件内容或设备标识。 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SharingStatus(
    /** 当前需要处理的问题，正常时为空。 */
    val blocker: String?,
    /** 已设置的接收范围，不代表正在广播。 */
    val receiveMode: String,
    /** 临时允许所有人发现的截止时间，Unix 毫秒，其他模式为空。 */
    val visibleUntil: Long?,
    /** 是否正在运行互传前台服务。 */
    val serviceRunning: Boolean,
    /** 当前或最近一次传输阶段，没有传输记录时为空。 */
    val phase: String?,
    /** 传输方向，发送或接收。 */
    val direction: String?,
    /** 传输进度百分比，总大小未知时为空。 */
    val progressPercent: Int?,
    /** 等待发送的设备数，不含当前传输。 */
    val queuedCount: Int
)

internal fun TransferState.sharingStatus(blocker: Blocker?) = SharingStatus(
    blocker = when (blocker) {
        Blocker.PERMISSION -> "需要附近设备权限"
        Blocker.BLUETOOTH -> "蓝牙已关闭"
        Blocker.WIFI -> "WLAN 已关闭"
        null -> null
    },
    receiveMode = audience.label,
    visibleUntil = until.takeIf { audience == Audience.SHORT },
    serviceRunning = serving,
    phase = when (transfer?.phase) {
        Phase.PREPARING -> "准备中"
        Phase.CONNECTING -> "连接中"
        Phase.WAITING -> "等待对方确认"
        Phase.ASKING -> "等待本机确认"
        Phase.RUNNING -> "传输中"
        Phase.DONE -> "已完成"
        Phase.FAILED -> "失败"
        null -> null
    },
    direction = transfer?.let { if (it.sending) "发送" else "接收" },
    progressPercent = transfer?.takeIf { it.total > 0 }?.let { (it.fraction * 100).toInt() },
    queuedCount = queue.size
)

/** 附近的鸿蒙分享设备。 */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class NearbyDevices(
    /** 为 false 时未在搜索，不能据此判断附近没有设备。 */
    val scanning: Boolean,
    /** 当前搜索到的显示名称，可能重名。 */
    val names: List<String>,
    /** 打开 Hymony 首页，按提示授权并搜索设备。 */
    val openScanner: PendingIntent
)

@RequiresApi(36)
@AppFunctionServiceEntryPoint(serviceName = "SharingFunctionService", appFunctionXmlFileName = "sharing_functions")
abstract class SharingFunctions : AppFunctionService() {
    private val session get() = (application as Hymony).transfers

    /** 查询 Hymony 互传的接收范围、权限或无线连接问题、传输进度和排队数量。不会启动搜索。 */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getSharingStatus(): SharingStatus = withContext(Dispatchers.Main.immediate) {
        session.state.value.sharingStatus(session.blocker())
    }

    /** 查看正在搜索的附近设备。没有搜索时请打开 openScanner，在前台搜索后再查询。 */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listNearbyDevices(): NearbyDevices = withContext(Dispatchers.Main.immediate) {
        val scanning = session.scanning && session.granted()
        val names = if (scanning) session.state.value.peers.map(Peer::name) else emptyList()
        NearbyDevices(scanning, names, launch(Intent.ACTION_MAIN))
    }

    /**
     * 准备通过鸿蒙分享发送文字或链接。打开返回的操作后，由用户核对内容并选择设备发送。
     * @param text 用户要发送的原文或网址，不能为空，最多 100000 个字符。
     * @return 打开分享预览的操作，尚未发送。
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    fun prepareTextShare(text: String): PendingIntent {
        if (text.isBlank() || text.length > 100_000)
            throw AppFunctionInvalidArgumentException("请输入 1 至 100000 个字符的非空文字或链接")
        return launch(Intent.ACTION_SEND, text)
    }

    /**
     * 用 Hymony 分享本机内容。打开返回的操作后，用户选择内容，再选择设备发送。
     * @param source MEDIA 为照片和视频，ALBUM 为整个相册，FILES 为文件，FOLDER 为文件夹。
     * @return 打开选择器的操作，尚未发送。
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    fun pickForSharing(
        @AppFunctionStringValueConstraint(enumValues = ["MEDIA", "ALBUM", "FILES", "FOLDER"]) source: String
    ): PendingIntent {
        if (Source.entries.none { it.name == source }) throw AppFunctionInvalidArgumentException("不支持的分享来源")
        return launch(PICK_CONTENT, source)
    }

    /**
     * 请求更改鸿蒙分享的接收范围。打开返回的操作并由用户确认后才生效。不会自动接受文件。
     * @param mode NOBODY 关闭接收，SHARED 仅分享过的设备，SHORT 所有人十分钟，EVERYONE 所有人不限时。
     * @return 打开接收范围确认框的操作，尚未更改设置。
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    fun requestReceiveMode(
        @AppFunctionStringValueConstraint(enumValues = ["NOBODY", "SHARED", "SHORT", "EVERYONE"]) mode: String
    ): PendingIntent {
        if (Audience.entries.none { it.name == mode }) throw AppFunctionInvalidArgumentException("不支持的接收范围")
        return launch(RECEIVE_MODE, mode)
    }

    private fun launch(action: String, value: String? = null): PendingIntent {
        // Extras do not distinguish PendingIntents. Each preview must retain its own content.
        val intent = Intent(action).setClassName(this, FUNCTION_ACTIVITY)
            .setIdentifier(UUID.randomUUID().toString()).putExtra(Intent.EXTRA_TEXT, value)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }
}
