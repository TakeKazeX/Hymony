package com.claudex.hymony

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.claudex.hymony.addons.AddonPlacement
import com.claudex.hymony.ble.Radio

/** [page] is the recording of the whole window, which the menus blur. */
@Composable
internal fun SettingsPage(state: TransferState, session: Transfers, updates: Updates, activity: MainActivity, page: LayerBackdrop,
                          editAvatar: () -> Unit, rename: () -> Unit, chooseType: () -> Unit, listShared: () -> Unit,
                          ask: (Question) -> Unit, openAddon: (String) -> Unit, about: () -> Unit, back: () -> Unit) {
    val scroll = MiuixScrollBehavior()
    val content = rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    Scaffold(topBar = {
        GlassTopAppBar(title = "设置", scrollBehavior = scroll, backdrop = content, progressiveBlur = true, navigationIcon = {
            GlassIconButton(back) { Icon(Icons.Back, "返回", Modifier.size(24.dp)) }
        })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().layerBackdrop(content).nestedScroll(scroll.nestedScrollConnection),
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 12.dp)) {
            item(key = "self") {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.clip(RoundedCornerShape(20.dp)).clickable(enabled = !state.busy, onClick = editAvatar)
                        .padding(horizontal = 20.dp, vertical = 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                        TypeBadge(state.type, 88.dp, state.avatar)
                        Text(if (state.avatar == null) "设置头像" else "编辑头像", color = MiuixTheme.colorScheme.primary,
                            style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    }
                }
                Card(card) {
                    ArrowPreference(title = "名称", endActions = { Value(state.name) }, enabled = !state.busy, onClick = rename)
                    ArrowPreference(title = "设备类型", endActions = { Value(state.type.label) }, enabled = !state.busy, onClick = chooseType)
                }
            }
            val settingsAddons = session.addonEntries.filter { it.placement == AddonPlacement.SETTINGS }
            if (settingsAddons.isNotEmpty()) {
                item(key = "addons") {
                    settingsAddons.forEach { entry ->
                        SmallTitle(entry.sectionTitle)
                        Card(card) {
                            ArrowPreference(title = entry.title, summary = entry.summary(), onClick = { openAddon(entry.id) })
                        }
                    }
                }
            }
            item(key = "receive") {
                SmallTitle("接收和通知")
                Card(card) {
                    ArrowPreference(title = "分享过的设备", onClick = listShared,
                        summary = if (state.shared.isEmpty()) "传输成功后自动记录" else "管理记录和自动接收",
                        endActions = { if (state.shared.isNotEmpty()) Value("${state.shared.size} 台") })
                    GlassDropdownPreference(title = "收到的实况照片", summary = state.live.summary, backdrop = page,
                        items = LiveMode.entries.map(LiveMode::label), selectedIndex = state.live.ordinal,
                        onSelectedIndexChange = { session.select(LiveMode.entries[it]) })
                    GlassDropdownPreference(title = "通知样式", backdrop = page,
                        items = session.styles.map(Style::label), selectedIndex = session.styles.indexOf(state.style),
                        onSelectedIndexChange = { session.select(session.styles[it]) })
                }
            }
            item(key = "background") {
                val autostart = remember { activity.autostart }
                SmallTitle("后台")
                Card(card) {
                    ArrowPreference(title = "省电策略", onClick = activity::openBattery,
                        summary = if (state.unrestricted) "后台接收不受限制" else "设为无限制，避免后台收不到文件",
                        endActions = { Value(if (state.unrestricted) "无限制" else "受限制") })
                    if (autostart != null) ArrowPreference(title = "自启动", summary = "允许后，重启手机或被系统清理后自动恢复",
                        onClick = { activity.open(autostart) })
                    SwitchPreference(title = "在最近任务中隐藏", checked = state.hidden,
                        summary = "避免清理后台时被一起关闭",
                        onCheckedChange = session::setHidden)
                    ArrowPreference(title = "常驻通知", summary = "可以单独关闭，不影响接收和传输进度",
                        onClick = activity::openVisibleChannel)
                }
            }
            item(key = "identity") {
                SmallTitle("隐私")
                Card(card) {
                    SwitchPreference(title = "固定身份", checked = state.fixed, enabled = !state.busy,
                        summary = if (state.fixed) "重启后，分享过的设备仍可能认得本机" else "每次启动都换新身份，更难被追踪",
                        onCheckedChange = session::setFixed)
                    if (state.fixed) ArrowPreference(title = "重置身份", summary = "当前标识 ${state.identity}",
                        enabled = !state.busy, onClick = {
                            ask(Question("重置身份？", "分享过的设备会把本机当作新设备，需要对方重新选择“所有人可见”。", "重置") {
                                session.resetIdentity()
                            })
                        })
                }
            }
            item(key = "access") {
                val idle = !state.busy && !state.checking
                SmallTitle("高级")
                Card(card) {
                    SwitchPreference(title = "自动优化直连", checked = state.tuned, enabled = !state.busy,
                        summary = if (state.tuned) "按双方的 WLAN 选择更快的频段" else "始终使用兼容性最好的 2.4 GHz",
                        onCheckedChange = session::setTuned)
                    SwitchPreference(title = "隔空接收（Root）", checked = state.airReceive, enabled = !state.busy,
                        summary = "检测到附近设备隔空分享时显示接收按钮，需要 Root 权限",
                        onCheckedChange = session::setAirReceive)
                    SwitchPreference(title = "隔空发送（Root）", checked = state.airSend, enabled = !state.busy,
                        summary = "选好文件后广播隔空分享并等待附近设备响应，需要 Root 权限",
                        onCheckedChange = session::setAirSend)
                    SwitchPreference(title = "隔空手势（摄像头）", checked = state.airGesture, enabled = !state.busy,
                        summary = "使用前置摄像头识别抓一抓/放一放，首次启用会下载约 8 MB 的本地模型",
                        onCheckedChange = session::setAirGesture)
                    GlassDropdownPreference(title = "直连备用授权", summary = "无法获取直连地址，或与车机互传失败时使用", backdrop = page,
                        items = Access.entries.map(Access::label), selectedIndex = state.access.ordinal, enabled = idle,
                        onSelectedIndexChange = { session.select(Access.entries[it]) })
                    if (state.access != Access.SYSTEM) ArrowPreference(title = "检查授权", enabled = idle,
                        summary = if (state.checking) "正在检查…" else state.authorization.ifEmpty { "确认当前方式可用" },
                        onClick = session::checkAccess)
                    ArrowPreference(title = "导出传输日志", onClick = session::exportJournal,
                        summary = "存到 下载/Hymony，包含传输时间、文件大小和诊断信息")
                }
            }
            item(key = "updates") {
                val update by updates.state.collectAsState()
                SmallTitle("更新")
                Card(card) {
                    SwitchPreference(title = "自动检查更新", checked = update.automatic,
                        summary = "打开应用时检查，每天最多一次，安装前会询问", onCheckedChange = updates::setAutomatic)
                    GlassDropdownPreference(title = "更新渠道", summary = update.channel.summary, backdrop = page,
                        items = Channel.entries.map(Channel::label), selectedIndex = update.channel.ordinal,
                        enabled = update.progress == null, onSelectedIndexChange = { updates.select(Channel.entries[it]) })
                    ArrowPreference(title = "检查更新", enabled = !update.checking, onClick = { updates.check(asked = true) },
                        summary = if (update.checking) "正在检查…" else update.found?.let { "有新版本 ${it.name}" } ?: "当前版本 ${updates.version}")
                }
            }
            item(key = "about") {
                Card(card) { ArrowPreference(title = "关于 Hymony", summary = "版本、项目地址和开源致谢", onClick = about) }
            }
        }
    }
}

/** The current value of a setting, in front of its arrow. */
@Composable
private fun Value(text: String) = Text(text, color = MiuixTheme.colorScheme.onSurfaceVariantActions,
    fontSize = MiuixTheme.textStyles.body2.fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
internal fun AvatarSheet(show: Boolean, state: TransferState, session: Transfers, backdrop: LayerBackdrop,
                         pick: () -> Unit, ask: (Question) -> Unit, close: () -> Unit) =
    GlassBottomSheet(show = show, backdrop = backdrop, onDismissRequest = close, title = "头像") { padding ->
        Column(Modifier.fillMaxWidth().padding(padding).padding(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            TypeBadge(null, 144.dp, state.avatar)
            Text("对方向本机发送一次文件后才能看到", Modifier.padding(top = 16.dp, bottom = 24.dp), color = faint,
                style = MiuixTheme.textStyles.footnote1)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GlassDialogButton({
                    close()
                    ask(Question("移除头像？", "之后的传输不再附带头像，对方会看到设备类型图标。", "移除") { session.clearAvatar() })
                }, Modifier.weight(1f), role = GlassDialogButtonRole.Destructive) { Text("移除") }
                GlassDialogButton({
                    close()
                    pick()
                }, Modifier.weight(1f), role = GlassDialogButtonRole.Primary) { Text("更换") }
            }
        }
    }

@Composable
internal fun TypeSheet(show: Boolean, state: TransferState, session: Transfers, backdrop: LayerBackdrop, close: () -> Unit) =
    GlassBottomSheet(show = show, backdrop = backdrop, onDismissRequest = close, title = "设备类型") { padding ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(padding).padding(bottom = 24.dp)) {
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp).selectableGroup()) {
                    DeviceType.entries.chunked(4).forEach { row ->
                        Row {
                            row.forEach { type ->
                                val selected = type == state.type
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                                    .selectable(selected, enabled = !state.busy, role = Role.RadioButton) {
                                        session.select(type)
                                        close()
                                    }.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    TypeBadge(type, selected = selected)
                                    Text(type.label, Modifier.padding(top = 6.dp), maxLines = 1, style = MiuixTheme.textStyles.footnote1,
                                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface)
                                }
                            }
                            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            Text("设置头像后，部分华为设备只显示头像，不显示设备类型。设为车机时，对方可能只允许发送部分类型的文件。",
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = faint, style = MiuixTheme.textStyles.footnote1)
        }
    }

@Composable
internal fun SharedSheet(show: Boolean, state: TransferState, session: Transfers, backdrop: LayerBackdrop,
                         ask: (Question) -> Unit, close: () -> Unit) {
    val levels = rememberLevels<SharedDevice>()
    val now = System.currentTimeMillis()
    GlassBottomSheet(show = show, backdrop = backdrop, onDismissRequest = close, onDismissFinished = levels::reset,
        startAction = {
            LevelsHeader(levels, "分享过的设备", { "自动接收 ${it.name}" })
        }) { padding ->
        LevelsLayout(levels, list = { SharedList(state, session, now, padding, ask, levels::open) }) { device ->
            val current = state.shared.find { it.ids.first() == device.ids.first() } ?: device
            TrustChoices(current.trust(now), padding) {
                session.trust(current, it)
                levels.back()
            }
        }
    }
}

@Composable
private fun SharedList(state: TransferState, session: Transfers, now: Long, padding: PaddingValues,
                       ask: (Question) -> Unit, choose: (SharedDevice) -> Unit) =
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(padding).padding(bottom = 24.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            if (state.shared.isEmpty()) BasicComponent(title = "还没有记录", summary = "和对方成功传输一次后会出现在这里")
            state.shared.forEach { device ->
                BasicComponent(title = device.name, startAction = { TypeBadge(device.type, 44.dp, state.avatar(device)) },
                    summary = device.status(LocalContext.current, now),
                    onClick = { choose(device) }.takeIf { device.key.isNotEmpty() },
                    endActions = {
                        IconButton({
                            ask(Question("删除这台设备？", "“${device.name}”的记录和自动接收设置会一起删除，下次传输时重新记录。", "删除") {
                                session.forget(device)
                            })
                        }, enabled = !state.busy) {
                            Icon(Icons.Delete, "删除 ${device.name}", Modifier.size(22.dp), faint)
                        }
                    })
            }
        }
    }

private fun SharedDevice.status(context: Context, now: Long) = when {
    key.isEmpty() -> "再接收一次后可以设置自动接收"
    trust(now) == Trust.ASK -> "每次询问"
    trust == Trust.FOREVER -> "一直自动接收"
    else -> "自动接收至 ${DateUtils.formatDateTime(context, until, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)}"
}

@Composable
private fun TrustChoices(current: Trust, padding: PaddingValues, choose: (Trust) -> Unit) =
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(padding).padding(bottom = 24.dp)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Trust.entries.forEach { trust ->
                RadioButtonPreference(title = trust.label, selected = trust == current,
                    radioButtonLocation = RadioButtonLocation.End, onClick = { choose(trust) })
            }
        }
        Text("从现在算起，到期后恢复询问。只对这台设备有效，它的身份变化时也会重新询问。",
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = faint, style = MiuixTheme.textStyles.footnote1)
    }

internal class Question(val title: String, val summary: String, val action: String,
                        val role: GlassDialogButtonRole = GlassDialogButtonRole.Destructive, val run: () -> Unit)

@Composable
internal fun QuestionDialog(question: Question?, backdrop: LayerBackdrop, close: () -> Unit) {
    // Keeps the text in place while the dialog leaves.
    var shown by remember { mutableStateOf(question) }
    if (question != null) shown = question
    GlassDialog(show = question != null, backdrop = backdrop, onDismissRequest = close, title = shown?.title, summary = shown?.summary) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(close, Modifier.weight(1f)) { Text("取消") }
            GlassDialogButton({
                question?.run?.invoke()
                close()
            }, Modifier.weight(1f), role = shown?.role ?: GlassDialogButtonRole.Destructive) { Text(shown?.action.orEmpty()) }
        }
    }
}

@Composable
internal fun UpdateDialog(state: UpdateState, updates: Updates, backdrop: LayerBackdrop) {
    // Keeps the text in place while the dialog leaves.
    var last by remember { mutableStateOf(state.found) }
    if (state.found != null) last = state.found
    val context = LocalContext.current
    GlassDialog(show = state.shown && state.found != null, backdrop = backdrop, onDismissRequest = updates::dismiss, title = "有新版本",
        summary = last?.let { "${it.name} · ${Formatter.formatFileSize(context, it.size)}\n当前版本 ${updates.version}" }) {
        state.progress?.let { LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 16.dp), it) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(updates::dismiss, Modifier.weight(1f)) { Text("取消") }
            GlassDialogButton(updates::install, Modifier.weight(1f), enabled = state.progress == null,
                role = GlassDialogButtonRole.Primary) { Text(if (state.progress == null) "更新" else "正在下载") }
        }
    }
}

@Composable
internal fun NameDialog(show: Boolean, state: TransferState, session: Transfers, backdrop: LayerBackdrop, close: () -> Unit) =
    GlassDialog(show = show, backdrop = backdrop, onDismissRequest = close, title = "名称",
        summary = "对方在附近设备中看到的名称，留空则使用系统名称。") {
        // The name of the system is only hinted at, so the field holds nothing but an own one.
        val text = rememberTextFieldState(if (state.name == state.systemName) "" else state.name)
        GlassTextField(state = text, modifier = Modifier.fillMaxWidth(), label = state.systemName, useLabelAsPlaceholder = true,
            lineLimits = TextFieldLineLimits.SingleLine)
        val typed = text.text.toString().trim()
        val label = Radio.label(typed)
        Text(if (label == typed) "" else "名称较长，附近设备中只显示“$label”",
            Modifier.padding(horizontal = 4.dp, vertical = 8.dp), color = faint, style = MiuixTheme.textStyles.footnote1)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(close, Modifier.weight(1f)) { Text("取消") }
            GlassDialogButton({
                session.rename(typed)
                close()
            }, Modifier.weight(1f), role = GlassDialogButtonRole.Primary) { Text("确定") }
        }
    }
