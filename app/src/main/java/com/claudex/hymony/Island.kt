package com.claudex.hymony

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import android.provider.Settings
import com.claudex.hymony.addons.AlertPrompt
import org.json.JSONArray
import org.json.JSONObject

private const val APP = "miui.focus.pic_app"
private const val GLYPH = "miui.focus.pic_glyph"
private const val DONE = "miui.focus.pic_done"
private const val ACCENT = "#3482FF"
/** SystemUI draws its own close button for this key. */
private const val CLOSE = "action_close"

/** HyperOS 3 and later report focus protocol 3, the first one with the island. */
internal fun islandSupported(context: Context) =
    Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) >= 3

private fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } }
private fun pic(key: String) = json("type" to 1, "pic" to key, "picDark" to key)
private fun text(value: String) = json("title" to value, "showHighlightColor" to false)

/** The few characters that fit beside the camera. */
internal val Transfer.brief get() = when (phase) {
    Phase.PREPARING -> "准备中"
    Phase.CONNECTING -> "连接中"
    Phase.WAITING -> "等待确认"
    Phase.ASKING -> content.trim()
    Phase.RUNNING -> "${(fraction * 100).toInt()}%"
    Phase.DONE -> if (sending) "已发送" else "已收到"
    Phase.FAILED -> if (sending) "发送失败" else "接收失败"
}

/** The card is narrow, so the device name goes to the second line instead of [title]. */
private fun Transfer.headline() = when (phase) {
    Phase.CONNECTING -> "正在连接对方设备"
    Phase.WAITING -> "等待对方确认"
    Phase.ASKING -> "想分享$content"
    Phase.RUNNING -> (if (sending) "正在发送" else "正在接收") + content
    else -> title
}

private fun Transfer.subline(context: Context) = when (phase) {
    Phase.CONNECTING, Phase.WAITING, Phase.ASKING -> "$peer · ${detail(context)}"
    else -> detail(context)
}

/** Fills the HyperOS island and focus card templates; [actions] are the buttons already on the notification. */
internal fun Notification.Builder.island(context: Context, transfer: Transfer, actions: List<Notification.Action>) {
    val progress = (transfer.fraction * 100).toInt()
    val running = transfer.phase == Phase.RUNNING
    val asking = transfer.phase == Phase.ASKING
    /** Questions and results open by themselves and carry labelled buttons; progress only has a cross. */
    val prompt = asking || !transfer.active
    val title = transfer.headline()
    val content = transfer.subline(context)
    val glyph = if (transfer.phase == Phase.DONE) DONE else GLYPH
    val ring = json("progress" to progress, "colorReach" to ACCENT, "colorUnReach" to "#33FFFFFF", "isCCW" to true)

    val keys = actions.indices.map { if (prompt) "miui.focus.action_$it" else CLOSE }
    val big = json("imageTextInfoLeft" to json("type" to 1, "picInfo" to pic(glyph)))
    if (running) big.put("progressTextInfo", json("progressInfo" to ring, "textInfo" to text(transfer.brief)))
    else big.put("textInfo", text(transfer.brief))
    val small = if (running) json("combinePicInfo" to json("picInfo" to pic(glyph), "progressInfo" to ring))
    else json("picInfo" to pic(glyph))

    val param = json("protocol" to 1, "business" to "file_share", "updatable" to transfer.active, "reopen" to "reopen",
        "islandFirstFloat" to prompt, "enableFloat" to prompt,
        "ticker" to title, "tickerPic" to glyph, "aodTitle" to title, "aodPic" to glyph,
        "param_island" to json("islandProperty" to 1, "islandTimeout" to 3600,
            "bigIslandArea" to big, "smallIslandArea" to small))
    if (prompt) {
        param.put("iconTextInfo", json("title" to title, "content" to content,
            "animIconInfo" to json("type" to 0, "src" to APP, "srcDark" to APP)))
        if (actions.isNotEmpty()) param.put("textButton", JSONArray(actions.mapIndexed { index, action ->
            json("action" to keys[index], "actionTitle" to action.title.toString()).apply {
                if (index == actions.lastIndex) put("actionBgColor", ACCENT).put("actionBgColorDark", ACCENT)
                    .put("actionTitleColor", "#FFFFFF").put("actionTitleColorDark", "#FFFFFF")
            }
        }))
    } else {
        param.put("chatInfo", json("picProfile" to APP, "picProfileDark" to APP,
            "title" to title, "content" to content))
        if (running) param.put("progressInfo", json("progress" to progress, "colorProgress" to ACCENT, "colorProgressEnd" to ACCENT))
        param.put("actions", JSONArray(actions.map {
            json("action" to CLOSE, "actionTitle" to it.title.toString(), "actionIcon" to CLOSE, "actionIconDark" to CLOSE, "type" to 0)
        }))
    }

    extras.putString("miui.focus.param", json("param_v2" to param).toString())
    extras.putBundle("miui.focus.pics", Bundle().apply {
        putParcelable(APP, transfer.preview?.icon ?: Icon.createWithResource(context, R.drawable.ic_launcher))
        putParcelable(GLYPH, Icon.createWithResource(context, R.drawable.ic_transfer))
        putParcelable(DONE, Icon.createWithResource(context, R.drawable.ic_done))
    })
    extras.putBundle("miui.focus.actions", Bundle().apply {
        actions.forEachIndexed { index, action -> putParcelable(keys[index], action) }
    })
}

/** Fills the HyperOS island and focus card templates for an ongoing high-priority [alert]. */
internal fun Notification.Builder.alertIsland(context: Context, alert: AlertPrompt, stopAction: Notification.Action) {
    val actionKey = "miui.focus.action_0"
    val big = json(
        "imageTextInfoLeft" to json("type" to 1, "picInfo" to pic(GLYPH)),
        "textInfo" to text(alert.badge),
    )
    val small = json("picInfo" to pic(GLYPH))
    val param = json(
        "protocol" to 1,
        "business" to "dual_alert",
        "updatable" to true,
        "reopen" to "reopen",
        "islandFirstFloat" to true,
        "enableFloat" to true,
        "ticker" to alert.title,
        "tickerPic" to GLYPH,
        "aodTitle" to alert.title,
        "aodPic" to GLYPH,
        "param_island" to json(
            "islandProperty" to 1,
            "islandTimeout" to 3600,
            "bigIslandArea" to big,
            "smallIslandArea" to small,
        ),
        "iconTextInfo" to json(
            "title" to alert.title,
            "content" to alert.summary,
            "animIconInfo" to json("type" to 0, "src" to APP, "srcDark" to APP),
        ),
        "textButton" to JSONArray(
            listOf(
                json(
                    "action" to actionKey,
                    "actionTitle" to stopAction.title.toString(),
                    "actionBgColor" to ACCENT,
                    "actionBgColorDark" to ACCENT,
                    "actionTitleColor" to "#FFFFFF",
                    "actionTitleColorDark" to "#FFFFFF",
                )
            )
        ),
    )
    extras.putString("miui.focus.param", json("param_v2" to param).toString())
    extras.putBundle("miui.focus.pics", Bundle().apply {
        putParcelable(APP, Icon.createWithResource(context, R.drawable.ic_launcher))
        putParcelable(GLYPH, Icon.createWithResource(context, R.drawable.ic_transfer))
    })
    extras.putBundle("miui.focus.actions", Bundle().apply {
        putParcelable(actionKey, stopAction)
    })
}
