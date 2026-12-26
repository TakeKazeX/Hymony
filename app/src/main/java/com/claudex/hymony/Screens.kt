package com.claudex.hymony

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.claudex.hymony.addons.AddonPlacement
import com.claudex.hymony.ble.AirGrab
import com.claudex.hymony.dtcp.textFiles
import com.claudex.hymony.gesture.AirGestureMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.*
import top.yukonga.miuix.kmp.nav.core.*
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

internal object Icons {
    val Back by lazy { MiuixIcons.Symbol.Back.toImageVector() }
    val Settings by lazy { MiuixIcons.Symbol.Settings.toImageVector() }
    val Close by lazy { MiuixIcons.Symbol.Close1.toImageVector() }
    val Delete by lazy { MiuixIcons.Symbol.Delete.toImageVector() }
    val Done by lazy { MiuixIcons.Symbol.Ok.toImageVector() }
    val Search by lazy { MiuixIcons.Symbol.SearchDevice.toImageVector() }
    val Photos by lazy { MiuixIcons.Symbol.Photos.toImageVector() }
    val Video by lazy { MiuixIcons.Symbol.Video.toImageVector() }
    val Music by lazy { MiuixIcons.Symbol.Music1.toImageVector() }
    val Folder by lazy { MiuixIcons.Symbol.Folder.toImageVector() }
    val File by lazy { MiuixIcons.Symbol.File.toImageVector() }
    val Album by lazy { MiuixIcons.Symbol.Album1.toImageVector() }
    val Share by lazy { MiuixIcons.Symbol.Share.toImageVector() }
    val Connections by lazy { MiuixIcons.Symbol.MoreConnections.toImageVector() }
    val Recent by lazy { MiuixIcons.Symbol.Recent.toImageVector() }
    val Link by lazy { MiuixIcons.Symbol.Link.toImageVector() }
    val Copy by lazy { MiuixIcons.Symbol.Copy.toImageVector() }
    val Paste by lazy { MiuixIcons.Symbol.Paste.toImageVector() }
    val Device by lazy { MiuixIcons.Symbol.Device.toImageVector() }
}

private fun conflict(session: Transfers) = Question("断开现有的直连？", "无线直连正被投屏等其他功能占用，继续会中断本机与其他设备之间的互联服务。", "继续") {
    session.preempt(true)
}

internal val card = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)
internal val faint @Composable get() = MiuixTheme.colorScheme.onSurfaceVariantSummary

@Composable
private fun Line(text: String, modifier: Modifier = Modifier, small: Boolean = false, color: Color = Color.Unspecified,
                 weight: FontWeight? = null, align: TextAlign? = null, lines: Int = 1) =
    Text(text, modifier, color = color, fontWeight = weight, textAlign = align, maxLines = lines, overflow = TextOverflow.Ellipsis,
        style = if (small) MiuixTheme.textStyles.footnote1 else MiuixTheme.textStyles.main)

@Composable
private fun Badge(icon: ImageVector, size: Dp = 56.dp, fill: Color = MiuixTheme.colorScheme.primary.copy(alpha = 0.12f),
                  tint: Color = MiuixTheme.colorScheme.primary) =
    Box(Modifier.size(size).clip(CircleShape).background(fill), Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.46f), tint)
    }

/**
 * The picture of a device marked with its type if that is known, or else just the icon of its type. The icons are drawn
 * with a margin, so they fill more of the badge.
 */
@Composable
internal fun TypeBadge(type: DeviceType?, size: Dp = 56.dp, avatar: Bitmap? = null, selected: Boolean = false) {
    if (avatar != null) return Portrait(avatar, type, size)
    val primary = MiuixTheme.colorScheme.primary
    Box(Modifier.size(size).clip(CircleShape).background(if (selected) primary else primary.copy(alpha = 0.12f)), Alignment.Center) {
        Icon(painterResource((type ?: DeviceType.PHONE).icon), null, Modifier.size(size * 0.86f),
            if (selected) MiuixTheme.colorScheme.onPrimary else primary)
    }
}

@Composable
private fun Portrait(avatar: Bitmap, type: DeviceType?, size: Dp) = Box(Modifier.size(size)) {
    val mark = minOf(size * 0.38f, 28.dp)
    val overhang = 2.dp
    // The gap is cut out of the picture instead of painted, as the badge lies on cards and on glass.
    Image(remember(avatar) { avatar.asImageBitmap() }, null, Modifier.fillMaxSize()
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val center = this.size.width + overhang.toPx() - mark.toPx() / 2
            if (type != null) drawCircle(Color.Black, mark.toPx() / 2 + 2.dp.toPx(), Offset(center, center), blendMode = BlendMode.Clear)
        }.clip(CircleShape))
    if (type != null) Box(Modifier.align(Alignment.BottomEnd).offset(overhang, overhang).size(mark).clip(CircleShape)
        .background(MiuixTheme.colorScheme.primary), Alignment.Center) {
        Icon(painterResource(type.icon), type.label, Modifier.requiredSize(mark * 1.1f), MiuixTheme.colorScheme.onPrimary)
    }
}

@Serializable
internal sealed interface Route : NavKey {
    @Serializable data object Home : Route
    @Serializable data object Settings : Route
    @Serializable data object About : Route
    @Serializable data class Addon(val id: String) : Route
    @Serializable data class Crop(val uri: String) : Route
}

@Composable
internal fun App(session: Transfers, updates: Updates, activity: MainActivity) {
    val state by session.state.collectAsState()
    val update by updates.state.collectAsState()
    val context = LocalContext.current
    val stack = rememberNavBackStack<Route>(Route.Home)
    var target by remember { mutableStateOf<Peer?>(null) }
    var typing by remember { mutableStateOf(false) }
    var listing by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var portraying by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf<Question?>(null) }
    LaunchedEffect(activity.functionRequest) {
        val request = activity.functionRequest ?: return@LaunchedEffect
        activity.functionRequest = null
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        target = null
        typing = false
        listing = false
        naming = false
        portraying = false
        question = null
        session.closeAlbums()
        when (request.action) {
            Intent.ACTION_SEND -> session.choose(request.getStringExtra(Intent.EXTRA_TEXT)!!)
            PICK_CONTENT -> activity.pick(Source.valueOf(request.getStringExtra(Intent.EXTRA_TEXT)!!))
            RECEIVE_MODE -> {
                val mode = Audience.valueOf(request.getStringExtra(Intent.EXTRA_TEXT)!!)
                question = Question("更改接收范围？", when (mode) {
                    Audience.NOBODY -> "关闭接收后，附近设备将找不到本机。"
                    Audience.SHARED -> "只允许分享过的设备发现本机。"
                    Audience.SHORT -> "允许附近所有人发现本机，10 分钟后仅限分享过的设备，没有记录时关闭接收。"
                    Audience.EVERYONE -> "允许附近所有人发现本机，直到你手动更改接收范围。"
                }, "确定", GlassDialogButtonRole.Primary) {
                    if (session.state.value.busy) session.notice("传输结束后才能更改接收范围")
                    else activity.setAudience(mode)
                }
            }
        }
    }
    val portrait = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) stack.add(Route.Crop(uri.toString()))
    }
    val pickAvatar = { portrait.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
    LaunchedEffect(state.notice) {
        if (state.notice.isEmpty()) return@LaunchedEffect
        Toast.makeText(context, state.notice, Toast.LENGTH_SHORT).show()
        session.notice("")
    }
    LaunchedEffect(update.confirmation) {
        activity.startActivity(update.confirmation ?: return@LaunchedEffect)
        updates.confirmed()
    }
    // Dialogs and sheets blur the recorded page, so they have to sit outside it.
    val page = rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0)) { _ ->
        Box(Modifier.fillMaxSize().layerBackdrop(page)) {
            NavDisplay(stack, effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius())) {
                entry<Route.Home> {
                    val current by session.state.collectAsState()
                    val fresh by updates.state.collectAsState()
                    MainTabs(
                        state = current,
                        found = fresh.found,
                        showUpdate = updates::show,
                        session = session,
                        activity = activity,
                        page = page,
                        settings = { if (Route.Settings !in stack) stack.add(Route.Settings) },
                        openAddon = { id -> val route = Route.Addon(id); if (route !in stack) stack.add(route) },
                        ask = { question = it },
                        openPeer = { peer -> if (current.files.isEmpty()) target = peer else session.send(peer.id) },
                    )
                }
                entry<Route.Settings> {
                    val current by session.state.collectAsState()
                    SettingsPage(current, session, updates, activity, page, { if (current.avatar == null) pickAvatar() else portraying = true },
                        { naming = true }, { typing = true }, { listing = true }, { question = it },
                        { id -> val route = Route.Addon(id); if (route !in stack) stack.add(route) },
                        { if (Route.About !in stack) stack.add(Route.About) }) { stack.remove(Route.Settings) }
                }
                entry<Route.Addon> { route ->
                    session.addonEntries.firstOrNull { it.id == route.id }?.screen { stack.remove(route) }
                }
                entry<Route.About> { AboutPage(activity) { stack.remove(Route.About) } }
                entry<Route.Crop> { route -> CropPage(route.uri.toUri(), session) { stack.remove(route) } }
            }
        }
        IncomingDialog(state, session, page)
        AlertPromptDialog(state, session, page)
        TextDialog(state, session, activity, page)
        PickSheet(target, activity, page) { target = null }
        AlbumSheet(state.albums, page, activity::choose, session::closeAlbums)
        QuestionDialog(remember { conflict(session) }.takeIf { state.conflict }, page) { session.preempt(false) }
        TypeSheet(typing, state, session, page) { typing = false }
        SharedSheet(listing, state, session, page, { question = it }) { listing = false }
        NameDialog(naming, state, session, page) { naming = false }
        AvatarSheet(portraying, state, session, page, pickAvatar, { question = it }) { portraying = false }
        QuestionDialog(question, page) { question = null }
        UpdateDialog(update, updates, page)
    }
}

private enum class MainTab { SHARE, HUB, HISTORY }

@Composable
private fun MainTabs(
    state: TransferState,
    found: Release?,
    showUpdate: () -> Unit,
    session: Transfers,
    activity: MainActivity,
    page: LayerBackdrop,
    settings: () -> Unit,
    openAddon: (String) -> Unit,
    ask: (Question) -> Unit,
    openPeer: (Peer) -> Unit,
) {
    val hubEntries = remember(session.addonEntries) {
        session.addonEntries.filter { it.placement == AddonPlacement.HUB && it.hubContent != null }.sortedBy { it.hubOrder }
    }
    val banners = remember(session.addonEntries) {
        session.addonEntries.mapNotNull { it.banner }
    }
    val tabs = remember(hubEntries) {
        if (hubEntries.isEmpty()) listOf(MainTab.SHARE, MainTab.HISTORY)
        else listOf(MainTab.SHARE, MainTab.HUB, MainTab.HISTORY)
    }
    var selected by remember { mutableStateOf(MainTab.SHARE) }
    val activeTab = if (selected in tabs) selected else MainTab.SHARE
    val selectedIndex = tabs.indexOf(activeTab).coerceAtLeast(0)
    val content = rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val hasCapsule = state.transfer?.let { it.phase != Phase.ASKING && !it.readable } == true
    val barPadding = PaddingValues(bottom = bottomInset + if (hasCapsule) 168.dp else 96.dp)

    Box(Modifier.fillMaxSize()) {
        when (activeTab) {
            MainTab.SHARE -> Home(state, found, showUpdate, session, activity, page, content, barPadding, settings, openPeer)
            MainTab.HUB -> HubPage(hubEntries, content, barPadding, settings, openAddon)
            MainTab.HISTORY -> HistoryPage(state, hubEntries.isNotEmpty(), content, barPadding, session, activity, settings, ask)
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = bottomInset + 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            banners.forEach { banner ->
                Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    banner(openAddon)
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                TransferCapsule(state, session, activity, content)
            }
            GlassNavigationBar(
                items = tabs.map { tab ->
                    when (tab) {
                        MainTab.SHARE -> GlassNavigationItem(Icons.Share, "互传", "互传")
                        MainTab.HUB -> GlassNavigationItem(Icons.Connections, "互联", "互联")
                        MainTab.HISTORY -> GlassNavigationItem(Icons.Recent, "记录", "记录")
                    }
                },
                selectedIndex = selectedIndex,
                onSelect = { selected = tabs[it] },
                backdrop = content,
                modifier = Modifier.padding(horizontal = 12.dp),
                defaultWindowInsetsPadding = false,
            )
        }
    }
}

@Composable
private fun Home(
    state: TransferState,
    found: Release?,
    showUpdate: () -> Unit,
    session: Transfers,
    activity: MainActivity,
    page: LayerBackdrop,
    content: LayerBackdrop,
    bottomPadding: PaddingValues,
    settings: () -> Unit,
    open: (Peer) -> Unit,
) {
    val scroll = MiuixScrollBehavior()
    Scaffold(
        topBar = {
            GlassTopAppBar(title = "Hymony", scrollBehavior = scroll, backdrop = content, progressiveBlur = true, actions = {
                GlassIconButton(settings) { Icon(Icons.Settings, "设置", Modifier.size(24.dp)) }
            })
        },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().layerBackdrop(content).nestedScroll(scroll.nestedScrollConnection),
            contentPadding = PaddingValues(top = padding.calculateTopPadding() + 12.dp, bottom = bottomPadding.calculateBottomPadding() + 24.dp)) {
            state.blocker?.let { blocker ->
                item(key = "blocker") { BlockerCard(blocker) { activity.resolve(blocker) } }
            }
            item(key = "self") { SelfCard(state, activity, page) }
            state.airGrab?.takeIf { state.airReceive && !state.busy }?.let { grab ->
                item(key = "air-grab") { AirGrabCard(grab, state.airResponding, session::acceptAirGrab) }
            }
            val gestureMode = when {
                !state.airGesture || state.busy -> null
                state.airReceive && state.airGrab != null && !state.airResponding -> AirGestureMode.RECEIVE
                state.airSend && state.files.isNotEmpty() && !state.airSending -> AirGestureMode.SEND
                else -> null
            }
            if (gestureMode != null) {
                item(key = "air-gesture") {
                    AirGestureCard(
                        mode = gestureMode,
                        grabTag = state.airGrab?.tag,
                        onGrab = session::startAirSend,
                        onPreAccept = session::preAcceptAirGrab,
                        onRelease = session::acceptAirGrab,
                    )
                }
            }
            // Below the first card, as the list stays where it is when something appears above.
            if (found != null) item(key = "update") {
                Card(card) {
                    BasicComponent(title = "有新版本", summary = found.name, endActions = {
                        TextButton("查看", showUpdate, colors = ButtonDefaults.textButtonColorsPrimary())
                    })
                }
            }
            item(key = "files") {
                if (state.files.isEmpty()) PickTiles(card) { activity.pick(it) }
                else FilesCard(state, session)
            }
            item(key = "peers") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SmallTitle(if (state.files.isEmpty()) "附近设备" else "选择要发送到的设备", Modifier.weight(1f))
                    if (state.scanning && state.peers.isNotEmpty())
                        Orbit(Modifier.padding(end = 28.dp).size(14.dp))
                }
                PeersCard(state, open)
            }
        }
    }
}

/** How others see this device, and who does. */
@Composable
private fun SelfCard(state: TransferState, activity: MainActivity, page: LayerBackdrop) = Card(card) {
    GlassDropdownPreference(title = state.name, backdrop = page, enabled = !state.busy, showValue = false,
        startAction = { TypeBadge(state.type, 48.dp, state.avatar) },
        summary = when (state.audience) {
            Audience.NOBODY -> "未开启接收，别人找不到本机"
            Audience.SHARED -> if (state.shared.isEmpty()) "还没有分享过的设备，请先用“所有人”传一次" else "分享过的设备可以发现"
            Audience.SHORT -> "所有人可以发现，${state.closing(activity)} 结束"
            Audience.EVERYONE -> "所有人可以发现"
        },
        items = Audience.entries.map(Audience::label), selectedIndex = state.audience.ordinal,
        onSelectedIndexChange = { activity.setAudience(Audience.entries[it]) })
}

@Composable
private fun AirGrabCard(grab: AirGrab, responding: Boolean, accept: () -> Unit) = Card(card) {
    BasicComponent(
        title = "附近有设备正在隔空分享",
        summary = if (responding) "已响应，等待对方发送…" else "设备 ${grab.id.takeLast(4)} · 点击接收",
        startAction = { Badge(Icons.Share, 44.dp) },
        endActions = {
            TextButton(
                text = if (responding) "等待中" else "接收",
                onClick = accept,
                enabled = !responding,
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        },
    )
}

@Composable
private fun BlockerCard(blocker: Blocker, resolve: () -> Unit) {
    val (title, summary, action) = when (blocker) {
        Blocker.PERMISSION -> Triple("需要附近设备权限", "用来发现设备和传输文件，不会获取位置", "授权")
        Blocker.BLUETOOTH -> Triple("蓝牙已关闭", "打开后才能发现附近设备", "打开")
        Blocker.WIFI -> Triple("WLAN 已关闭", "传输需要打开 WLAN，不必连接网络", "打开")
    }
    Card(card) {
        BasicComponent(title = title, summary = summary, endActions = {
            TextButton(action, resolve, colors = ButtonDefaults.textButtonColorsPrimary())
        })
    }
}

/** Where to choose what to send from. */
enum class Source(val label: String, val icon: ImageVector) {
    MEDIA("照片和视频", Icons.Photos),
    ALBUM("相册", Icons.Album),
    FILES("文件", Icons.File),
    FOLDER("文件夹", Icons.Folder)
}

@Composable
private fun PickTiles(modifier: Modifier, pick: (Source) -> Unit) =
    Column(modifier, Arrangement.spacedBy(12.dp)) {
        Source.entries.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach {
                    Card(Modifier.weight(1f), onClick = { pick(it) }, showIndication = true, pressFeedbackType = PressFeedbackType.Sink) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                            Badge(it.icon, 40.dp)
                            Line(it.label, weight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }

@Composable
private fun FilesCard(state: TransferState, session: Transfers) = Card(card) {
    Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Line("已选${amount(state.files.map(Picked::name))}", weight = FontWeight.Medium)
            Line(Formatter.formatFileSize(LocalContext.current, state.files.sumOf(Picked::size)), small = true, color = faint)
        }
        IconButton(session::clear) { Icon(Icons.Close, "清空", Modifier.size(20.dp), faint) }
    }
    val text = state.files.first().text
    if (text != null) Line(text, Modifier.padding(16.dp), color = faint, lines = 6)
    else LazyRow(contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(state.files) { Thumb(it.uri, it.name.substringAfterLast('/')) }
    }
    if (state.airSend && !state.busy) {
        BasicComponent(
            title = "隔空发送",
            summary = state.airSendStatus.ifEmpty { "向附近设备广播，对方「放一放」后自动发送" },
            endActions = {
                TextButton(
                    text = if (state.airSending) "停止" else "开始",
                    onClick = if (state.airSending) session::stopAirSend else session::startAirSend,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            },
        )
    }
}

@Composable
internal fun Thumb(uri: Uri, name: String, size: Dp = 84.dp, open: (() -> Unit)? = null) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<Bitmap?>(null, uri) {
        // Providers may refuse or fail to draw a preview; the file icon stays then.
        value = withContext(Dispatchers.IO) { runCatching { resolver.loadThumbnail(uri, Size(320, 320), null) }.getOrNull() }
    }
    val kind = kind(name)
    Box(Modifier.size(size).clip(RoundedCornerShape(16.dp)).background(MiuixTheme.colorScheme.secondaryContainer)
        .then(if (open != null) Modifier.clickable(onClickLabel = "打开", onClick = open) else Modifier), Alignment.Center) {
        val shown = image
        if (shown != null) {
            Image(shown.asImageBitmap(), name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (kind == Kind.VIDEO) Icon(Icons.Video, null, Modifier.align(Alignment.BottomStart).padding(6.dp).size(18.dp), Color.White)
        } else Column(Modifier.padding(8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            Icon(when (kind) {
                Kind.IMAGE -> Icons.Photos
                Kind.VIDEO -> Icons.Video
                Kind.AUDIO -> Icons.Music
                Kind.FILE -> Icons.File
            }, null, Modifier.size(26.dp), MiuixTheme.colorScheme.primary)
            Line(name, small = true, color = faint)
        }
    }
}

@Composable
private fun PeersCard(state: TransferState, open: (Peer) -> Unit) = Card(card) {
    Box(Modifier.fillMaxWidth().animateContentSize()) {
        if (state.peers.isEmpty()) return@Box Searching(state.scanning)
        Column(Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) {
            state.peers.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { peer ->
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                            .clickable { open(peer) }.padding(horizontal = 4.dp, vertical = 10.dp),
                            Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
                            TypeBadge(peer.type, avatar = state.avatar(peer))
                            Line(peer.name, small = true, align = TextAlign.Center, lines = 2)
                            state.status(peer)?.let {
                                Line(it, small = true, align = TextAlign.Center, lines = 3, color = MiuixTheme.colorScheme.primary)
                            }
                        }
                    }
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Searching(active: Boolean) =
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(132.dp), Alignment.Center) {
            if (active) Ripples()
            Badge(Icons.Search)
        }
        Spacer(Modifier.height(8.dp))
        Line(if (active) "正在寻找附近设备" else "暂时无法寻找设备", weight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Line("请让对方打开鸿蒙 Harmony 分享并亮屏", small = true, color = faint, align = TextAlign.Center, lines = 2)
    }

/**
 * Runs from 0 to 1 again and again at about 25 frames a second. These animations stay on screen for as long as the app
 * does, and at the full rate each frame would draw the page and its glass anew.
 */
@Composable
private fun rememberCycle(millis: Int): State<Float> {
    val lifecycle = LocalLifecycleOwner.current
    return produceState(0f) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(40)
                value = SystemClock.uptimeMillis() % millis / millis.toFloat()
            }
        }
    }
}

/** The look of the miuix progress indicator. */
@Composable
private fun Orbit(modifier: Modifier) {
    val color = faint
    val phase by rememberCycle(1000)
    Canvas(modifier) {
        val line = 2.dp.toPx()
        val radius = size.minDimension / 2 - line / 2
        drawCircle(color, radius, style = Stroke(line))
        rotate(phase * 360) { drawCircle(color, line, center - Offset(0f, radius - line * 1.5f)) }
    }
}

@Composable
private fun Ripples() {
    val color = MiuixTheme.colorScheme.primary
    val phase by rememberCycle(3600)
    Canvas(Modifier.fillMaxSize()) {
        val inner = 28.dp.toPx()
        repeat(3) {
            val step = (phase + it / 3f) % 1f
            drawCircle(color.copy(alpha = 0.16f * (1 - step)), inner + (size.minDimension / 2 - inner) * step)
        }
    }
}

/** The running or finished transfer, floating above the page. */
@Composable
private fun TransferCapsule(state: TransferState, session: Transfers, activity: MainActivity, backdrop: LayerBackdrop) {
    val current = state.transfer?.takeIf { it.phase != Phase.ASKING && !it.readable }
    // Keeps the content in place while the capsule slides out.
    var shown by remember { mutableStateOf(current) }
    if (current != null) shown = current
    LaunchedEffect(current?.phase, state.foreground) {
        if (current?.phase == Phase.DONE && current.sending && state.foreground) {
            delay(4000)
            session.dismiss()
        }
    }
    AnimatedVisibility(current != null, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        val transfer = shown ?: return@AnimatedVisibility
        GlassFloatingToolbar(backdrop = backdrop, cornerRadius = 32.dp) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Status(transfer)
                transfer.preview?.image?.takeIf { !transfer.sending }?.let { thumb ->
                    Image(
                        remember(thumb) { thumb.asImageBitmap() },
                        null,
                        Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Line(if (transfer.cancelling) "正在取消" else transfer.title, weight = FontWeight.Medium)
                    Line(transfer.detail(activity), small = true, color = faint, lines = if (transfer.phase == Phase.FAILED) 3 else 1)
                }
                when {
                    transfer.phase == Phase.DONE && !transfer.sending ->
                        TextButton("查看", { activity.open(transfer.viewer(activity)); session.dismiss() },
                            colors = ButtonDefaults.textButtonColorsPrimary())
                    transfer.phase == Phase.FAILED && transfer.sending ->
                        TextButton("重试", { session.send(transfer.target) }, colors = ButtonDefaults.textButtonColorsPrimary())
                }
                IconButton({ if (transfer.active) session.cancel() else session.dismiss() }, enabled = !transfer.cancelling) {
                    Icon(Icons.Close, if (transfer.active) "取消" else "关闭", Modifier.size(20.dp), faint)
                }
            }
        }
    }
}

@Composable
private fun Status(transfer: Transfer) = Box(Modifier.size(44.dp), Alignment.Center) {
    val scheme = MiuixTheme.colorScheme
    when (transfer.phase) {
        Phase.RUNNING -> {
            CircularProgressIndicator(progress = { transfer.fraction }, size = 44.dp)
            Line("${(transfer.fraction * 100).toInt()}", small = true, weight = FontWeight.Medium)
        }
        Phase.DONE -> Badge(Icons.Done, 44.dp, scheme.primary, scheme.onPrimary)
        Phase.FAILED -> Badge(Icons.Close, 44.dp, scheme.error.copy(alpha = 0.14f), scheme.error)
        else -> InfiniteProgressIndicator(size = 28.dp)
    }
}

@Composable
private fun IncomingDialog(state: TransferState, session: Transfers, backdrop: LayerBackdrop) {
    val context = LocalContext.current
    val asking = state.transfer?.takeIf { it.phase == Phase.ASKING }
    var shown by remember { mutableStateOf(asking) }
    if (asking != null) shown = asking
    var left by remember { mutableIntStateOf(30) }
    LaunchedEffect(asking) {
        if (asking == null) return@LaunchedEffect
        left = 30
        while (left > 0) {
            delay(1000)
            left--
        }
    }
    val names = shown?.names.orEmpty()
    GlassDialog(show = asking != null, backdrop = backdrop, onDismissRequest = { session.answer(false) }, title = shown?.title,
        summary = shown?.let {
            val size = "共 ${Formatter.formatFileSize(context, it.total)}"
            val content = if (names.all { name -> kind(name).media || name in textFiles }) size
                else names.joinToString("\n", limit = 4, truncated = "…") + "\n" + size
            if (it.changed) "这台设备的身份和以前不同，可能重置过，也可能是别的设备在冒充。\n$content" else content
        }) {
        shown?.preview?.image?.let {
            Box(Modifier.fillMaxWidth().padding(bottom = 20.dp), Alignment.Center) {
                Image(it.asImageBitmap(), null, Modifier.heightIn(max = 260.dp).aspectRatio(it.width.toFloat() / it.height)
                    .clip(RoundedCornerShape(16.dp)))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ session.answer(false) }, Modifier.weight(1f)) { Text("拒绝（$left）") }
            GlassDialogButton({ session.answer(true) }, Modifier.weight(1f), role = GlassDialogButtonRole.Primary) { Text("接收") }
        }
    }
}

/** High-priority foreground alert dialog (e.g., peer ringing this device to find it). */
@Composable
private fun AlertPromptDialog(state: TransferState, session: Transfers, backdrop: LayerBackdrop) {
    val active = state.alert
    var shown by remember { mutableStateOf(active) }
    if (active != null) shown = active
    GlassDialog(
        show = active != null,
        backdrop = backdrop,
        onDismissRequest = session::triggerAlertAction,
        title = shown?.title,
        summary = shown?.summary,
    ) {
        GlassDialogButton(
            onClick = session::triggerAlertAction,
            modifier = Modifier.fillMaxWidth(),
            role = GlassDialogButtonRole.Primary,
        ) { Text(shown?.actionLabel.orEmpty()) }
    }
}

/** Received text, which is often a link. Opening it stays the choice of the user, as anyone nearby can send one. */
@Composable
private fun TextDialog(state: TransferState, session: Transfers, activity: MainActivity, backdrop: LayerBackdrop) {
    val current = state.transfer?.takeIf(Transfer::readable)
    var shown by remember { mutableStateOf(current) }
    if (current != null) shown = current
    GlassDialog(show = current != null, backdrop = backdrop, onDismissRequest = session::dismiss,
        title = shown?.let { "${it.peer} 分享了${it.content}" },
        summary = if (shown?.changed == true) "这台设备的身份和以前不同，可能重置过，也可能是别的设备在冒充。" else null) {
        val transfer = shown ?: return@GlassDialog
        Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
            SelectionContainer { Text(transfer.text.orEmpty()) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton(session::save, Modifier.weight(1f)) { Text("存为文件") }
            GlassDialogButton(session::copy, Modifier.weight(1f),
                role = if (transfer.link == null) GlassDialogButtonRole.Primary else GlassDialogButtonRole.Normal) { Text("复制") }
        }
        if (transfer.link != null) GlassDialogButton({
            activity.open(Intent(Intent.ACTION_VIEW, transfer.link.toUri()))
            session.dismiss()
        }, Modifier.fillMaxWidth().padding(top = 12.dp), role = GlassDialogButtonRole.Primary) { Text("打开链接") }
    }
}

@Composable
private fun AlbumSheet(albums: List<Album>?, backdrop: LayerBackdrop, choose: (Album) -> Unit, close: () -> Unit) {
    // Keeps the list in place while the sheet leaves.
    var shown by remember { mutableStateOf(albums) }
    if (albums != null) shown = albums
    GlassBottomSheet(show = albums != null, backdrop = backdrop, onDismissRequest = close, title = "选择相册") { padding ->
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = padding.calculateBottomPadding() + 24.dp)) {
            items(shown.orEmpty(), key = Album::id) {
                BasicComponent(title = it.name, summary = "${it.count} 项", startAction = { Thumb(it.cover.uri, it.cover.name, 56.dp) },
                    onClick = { choose(it) })
            }
        }
    }
}

@Composable
private fun PickSheet(target: Peer?, activity: MainActivity, backdrop: LayerBackdrop, close: () -> Unit) {
    var shown by remember { mutableStateOf(target) }
    if (target != null) shown = target
    GlassBottomSheet(show = target != null, backdrop = backdrop, onDismissRequest = close, title = "分享给 ${shown?.name}") { _ ->
        PickTiles(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            activity.pick(it, shown?.id)
            close()
        }
    }
}
