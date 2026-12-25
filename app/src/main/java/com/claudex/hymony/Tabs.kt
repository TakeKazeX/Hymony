package com.claudex.hymony

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.claudex.hymony.addons.AddonEntry
import com.claudex.hymony.addons.HistoryEvent
import com.claudex.hymony.addons.HistoryKind
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

@Composable
internal fun HubPage(
    entries: List<AddonEntry>,
    content: LayerBackdrop,
    bottomPadding: PaddingValues,
    settings: () -> Unit,
    openAddon: (String) -> Unit,
) {
    val scroll = MiuixScrollBehavior()
    Scaffold(
        topBar = {
            GlassTopAppBar(title = "互联", scrollBehavior = scroll, backdrop = content, progressiveBlur = true, actions = {
                GlassIconButton(settings) { Icon(Icons.Settings, "设置", Modifier.size(24.dp)) }
            })
        },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().layerBackdrop(content).nestedScroll(scroll.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 12.dp,
                bottom = bottomPadding.calculateBottomPadding() + 24.dp,
            ),
        ) {
            entries.forEach { entry ->
                val body = entry.hubContent ?: return@forEach
                item(key = "hub-${entry.id}") {
                    body(openAddon)
                }
            }
        }
    }
}

private enum class HistoryFilter(val label: String) {
    ALL("全部"),
    FILE("文件"),
    TEXT("文字"),
    INTERCONNECT("互联"),
}

@Composable
internal fun HistoryPage(
    state: TransferState,
    hasHub: Boolean,
    content: LayerBackdrop,
    bottomPadding: PaddingValues,
    session: Transfers,
    activity: MainActivity,
    settings: () -> Unit,
    ask: (Question) -> Unit,
) {
    val scroll = MiuixScrollBehavior()
    val filters = remember(hasHub) {
        if (hasHub) HistoryFilter.entries else HistoryFilter.entries.filter { it != HistoryFilter.INTERCONNECT }
    }
    var selected by remember { mutableIntStateOf(0) }
    val activeFilter = filters.getOrElse(selected) { HistoryFilter.ALL }
    val filtered = remember(state.history, activeFilter) {
        when (activeFilter) {
            HistoryFilter.ALL -> state.history
            HistoryFilter.FILE -> state.history.filter { it.kind == HistoryKind.FILE }
            HistoryFilter.TEXT -> state.history.filter { it.kind == HistoryKind.TEXT || it.kind == HistoryKind.LINK }
            HistoryFilter.INTERCONNECT -> state.history.filter { it.kind == HistoryKind.CLIPBOARD || it.kind == HistoryKind.DEVICE }
        }
    }
    val grouped = remember(filtered) { groupByDay(filtered) }

    Scaffold(
        topBar = {
            GlassTopAppBar(title = "记录", scrollBehavior = scroll, backdrop = content, progressiveBlur = true, actions = {
                if (state.history.isNotEmpty()) {
                    GlassIconButton({
                        ask(Question("清空流转记录？", "只会清除记录列表，不会删除已保存的文件或照片。", "清空") {
                            session.clearHistory()
                        })
                    }) { Icon(Icons.Delete, "清空记录", Modifier.size(22.dp)) }
                }
                GlassIconButton(settings) { Icon(Icons.Settings, "设置", Modifier.size(24.dp)) }
            })
        },
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().layerBackdrop(content).nestedScroll(scroll.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = bottomPadding.calculateBottomPadding() + 24.dp,
            ),
        ) {
            item(key = "filters") {
                GlassSegmentedTabRow(
                    tabs = filters.map { it.label },
                    selectedIndex = selected.coerceIn(0, filters.lastIndex),
                    onSelect = { selected = it },
                    backdrop = content,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            if (filtered.isEmpty()) {
                item(key = "empty") {
                    Card(card.padding(top = 8.dp)) {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier.size(56.dp).clip(CircleShape)
                                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)),
                                Alignment.Center,
                            ) {
                                Icon(Icons.Recent, null, Modifier.size(26.dp), MiuixTheme.colorScheme.primary)
                            }
                            Text("暂无流转记录", style = MiuixTheme.textStyles.main, fontWeight = FontWeight.Medium)
                            Text(
                                "发送或接收的文件、文字、链接会按时间显示在这里",
                                color = faint,
                                style = MiuixTheme.textStyles.footnote1,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            } else {
                grouped.forEach { (dayLabel, events) ->
                    item(key = "header-$dayLabel") {
                        SmallTitle(dayLabel)
                    }
                    item(key = "group-$dayLabel") {
                        Card(card) {
                            events.forEach { event ->
                                HistoryRow(event, session, activity)
                            }
                        }
                    }
                }
            }
            if (activeFilter == HistoryFilter.FILE && state.recent.isNotEmpty() && filtered.isEmpty()) {
                item(key = "fallback-recent") {
                    SmallTitle("最近收到")
                    Card(card) {
                        state.recent.forEach { saved ->
                            BasicComponent(
                                title = saved.name,
                                startAction = { Thumb(saved.uri, saved.name, 44.dp) },
                                onClick = { activity.open(saved.viewer(activity)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(event: HistoryEvent, session: Transfers, activity: MainActivity) {
    val context = LocalContext.current
    val timeText = remember(event.timestampMs) {
        DateFormat.getTimeFormat(context).format(Date(event.timestampMs))
    }
    val direction = if (event.outgoing) "↑ 发往" else "↓ 来自"
    val sizeText = remember(event.bytes) {
        if (event.bytes > 0L) Formatter.formatFileSize(context, event.bytes) else ""
    }
    val meta = buildString {
        if (event.kind == HistoryKind.DEVICE) append(event.peer)
        else append("$direction ${event.peer}")
        if (sizeText.isNotEmpty()) append(" · $sizeText")
        if (event.detail.isNotEmpty()) append(" · ${event.detail}")
        append(" · $timeText")
    }
    val onOpen: (() -> Unit)? = when {
        event.failed -> null
        event.link != null -> { { activity.open(Intent(Intent.ACTION_VIEW, event.link!!.toUri())) } }
        event.text != null -> {
            {
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(null, event.text))
                session.notice("已复制到剪贴板")
            }
        }
        event.uri != null -> {
            {
                val uri = event.uri!!.toUri()
                val saved = Saved(uri, event.title)
                activity.open(saved.viewer(activity))
            }
        }
        else -> null
    }

    if (onOpen != null) {
        ArrowPreference(
            title = event.title,
            summary = meta,
            startAction = { HistoryLeading(event) },
            onClick = onOpen,
        )
    } else {
        BasicComponent(
            title = event.title,
            summary = meta,
            startAction = { HistoryLeading(event) },
            endActions = {
                when {
                    event.failed && event.targetId != null -> {
                        TextButton(
                            "重试",
                            { session.send(event.targetId!!) },
                            minWidth = 0.dp,
                            minHeight = 32.dp,
                            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                    event.failed -> {
                        Text("失败", color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.footnote1)
                    }
                }
            },
        )
    }
}

@Composable
private fun HistoryLeading(event: HistoryEvent) {
    val uri = event.uri
    if (event.kind == HistoryKind.FILE && uri != null && !event.failed) {
        Thumb(uri.toUri(), event.title, 44.dp)
        return
    }
    val scheme = MiuixTheme.colorScheme
    val fill = if (event.failed) scheme.error.copy(alpha = 0.14f) else scheme.primary.copy(alpha = 0.12f)
    val tint = if (event.failed) scheme.error else scheme.primary
    val icon = when (event.kind) {
        HistoryKind.FILE -> Icons.File
        HistoryKind.LINK -> Icons.Link
        HistoryKind.TEXT -> Icons.Copy
        HistoryKind.CLIPBOARD -> Icons.Paste
        HistoryKind.DEVICE -> Icons.Device
    }
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(fill), Alignment.Center) {
        Icon(icon, null, Modifier.size(22.dp), tint)
    }
}

private fun groupByDay(events: List<HistoryEvent>): List<Pair<String, List<HistoryEvent>>> {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val yesterday = today.minusDays(1)
    return events.groupBy { event ->
        val date = Instant.ofEpochMilli(event.timestampMs).atZone(zone).toLocalDate()
        when (date) {
            today -> "今天"
            yesterday -> "昨天"
            else -> "${date.monthValue} 月 ${date.dayOfMonth} 日"
        }
    }.toList()
}
