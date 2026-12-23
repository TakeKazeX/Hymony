package com.claudex.hymony

import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.*
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val PROJECT = "https://github.com/TakeKazeX/Hymony"

private class Credit(val name: String, val summary: String, val url: String)

private val credits = listOf(
    Credit("HWShare", "华为分享协议研究参考", "https://gitcode.com/lqsxy/HWShare"),
    Credit("Miuix", "界面组件和图标 · Apache-2.0", "https://github.com/compose-miuix-ui/miuix"),
    Credit("Shizuku API", "直连备用授权 · MIT", "https://github.com/RikkaApps/Shizuku-API"),
    Credit("AndroidX", "Jetpack Compose 等基础库 · Apache-2.0", "https://github.com/androidx/androidx"),
    Credit("Kotlin", "编程语言、协程和序列化 · Apache-2.0", "https://github.com/JetBrains/kotlin"),
)

@Composable
internal fun AboutPage(activity: MainActivity, back: () -> Unit) {
    val scroll = MiuixScrollBehavior()
    val list = rememberLazyListState()
    val content = rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    // From 0 to 1 while the cards move up over the logo.
    val progress by remember {
        computedStateOf {
            // The space stays among the visible items behind the top bar, so the index goes first.
            val space = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "space" }
            if (list.firstVisibleItemIndex > 0) 1f
            else if (space != null) (list.firstVisibleItemScrollOffset.toFloat() / space.size).coerceIn(0f, 1f) else 0f
        }
    }
    val collapsed by remember { computedStateOf { progress == 1f } }
    val titled by remember { computedStateOf { progress >= 0.45f } }
    val title = animateFloatAsState(if (titled) 1f else 0f, tween(200))
    Scaffold(topBar = {
        GlassTopAppBar(title = "关于", isContentScrolled = collapsed, expandable = false, scrollBehavior = scroll, backdrop = content,
            progressiveBlur = true, titleAlpha = { title.value }, navigationIcon = {
                GlassIconButton(back) { Icon(Icons.Back, "返回", Modifier.size(24.dp)) }
            })
    }) { padding ->
        Box(Modifier.fillMaxSize().layerBackdrop(content)) {
            val light = rememberLayerBackdrop()
            var header by remember { mutableIntStateOf(0) }
            FlowingLight(Modifier.fillMaxSize().layerBackdrop(light)) { 1f - progress }
            Header(activity, light, Modifier.onSizeChanged { header = it.height }.padding(top = padding.calculateTopPadding() + 92.dp)) { progress }
            LazyColumn(Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection), list,
                contentPadding = PaddingValues(top = padding.calculateTopPadding())) {
                item(key = "space") {
                    Spacer(Modifier.height(with(LocalDensity.current) { header.toDp() } - padding.calculateTopPadding() + 88.dp))
                }
                item(key = "cards") {
                    // At least as high as the window, so the logo can always be scrolled away.
                    Column(Modifier.heightIn(min = LocalWindowInfo.current.containerDpSize.height - padding.calculateTopPadding())
                        .padding(bottom = padding.calculateBottomPadding() + 12.dp)) {
                        val browse = { url: String -> activity.open(Intent(Intent.ACTION_VIEW, url.toUri())) }
                        GlassCard(card) {
                            ArrowPreference(title = "项目地址", summary = PROJECT.removePrefix("https://"), onClick = { browse(PROJECT) })
                            ArrowPreference(title = "软件许可", summary = "GPL-3.0-only · 不提供担保", onClick = { browse("https://www.gnu.org/licenses/gpl-3.0.html") })
                        }
                        SmallTitle("开源致谢")
                        GlassCard(card) {
                            credits.forEach { ArrowPreference(title = it.name, summary = it.summary, onClick = { browse(it.url) }) }
                        }
                    }
                }
            }
        }
    }
}

/** The logo, name and version, filled with the blurred [light] and leaving from the bottom up as [progress] grows. */
@Composable
private fun Header(activity: MainActivity, light: LayerBackdrop, modifier: Modifier, progress: () -> Float) =
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val version = remember { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }
        val blend = if (MiuixTheme.colorScheme.background.luminance() < 0.5f) nightBlend else dayBlend
        Box(Modifier.size(88.dp).leave(0.35f, progress), Alignment.Center) {
            Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(168.dp).lit(light, 200f, blend))
        }
        Text("Hymony", Modifier.padding(top = 12.dp, bottom = 5.dp).leave(0.2f, progress).lit(light, 150f, blend),
            fontSize = 35.sp, fontWeight = FontWeight.Bold)
        Text("版本 $version", Modifier.leave(0.05f, progress), color = faint, style = MiuixTheme.textStyles.body2)
    }

private fun Modifier.leave(start: Float, progress: () -> Float) = graphicsLayer {
    val gone = ((progress() - start) / 0.15f).coerceIn(0f, 1f)
    alpha = 1f - gone
    scaleX = 1f - gone * 0.05f
    scaleY = scaleX
}

/** Shows the blurred [light] in the shape of the content. */
@Composable
private fun Modifier.lit(light: LayerBackdrop, radius: Float, blend: List<BlendColorEntry>) =
    textureBlur(backdrop = light, shape = RoundedCornerShape(16.dp), blurRadius = radius,
        noiseCoefficient = BlurDefaults.NoiseCoefficient, colors = BlurDefaults.blurColors(blendColors = blend),
        contentBlendMode = BlendMode.DstIn)

private val dayBlend = listOf(
    BlendColorEntry(Color(0xcc4a4a4a), BlurBlendMode.ColorBurn),
    BlendColorEntry(Color(0xff4f4f4f), BlurBlendMode.LinearLight),
    BlendColorEntry(Color(0xff1af200), BlurBlendMode.Lab),
)
private val nightBlend = listOf(
    BlendColorEntry(Color(0xe6a1a1a1), BlurBlendMode.ColorDodge),
    BlendColorEntry(Color(0x4de6e6e6), BlurBlendMode.LinearLight),
    BlendColorEntry(Color(0xff1af500), BlurBlendMode.Lab),
)
