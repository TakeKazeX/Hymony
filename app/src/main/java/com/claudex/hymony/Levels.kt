package com.claudex.hymony

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.util.VelocityTracker1D
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.anim.folmeSpring
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/** Ends the springs within a pixel, the default leaves a visible last step. */
private const val THRESHOLD = 0.0005f

/**
 * A list and the details of one of its items inside a sheet. [progress] alone moves everything, from 0 for the list to
 * 1 for the details, so a gesture and the animations can take over from each other at any point.
 */
@Stable
internal class Levels<T : Any>(private val scope: CoroutineScope) {
    private val progress = Animatable(0f).apply { updateBounds(lowerBound = 0f) }
    val value get() = progress.value

    /** What the details show, also while they still slide out. */
    var item by mutableStateOf<T?>(null)
        private set
    /** Whether the details are open or opening. */
    var deep by mutableStateOf(false)
        private set

    fun open(item: T) {
        this.item = item
        deep = true
        scope.launch {
            // Composing and drawing the details takes several frames' time, which the animation would skip.
            repeat(2) { withFrameNanos { } }
            if (deep) settle()
        }
    }

    fun back(velocity: Float = 0f) {
        deep = false
        settle(velocity)
    }

    /** Without a velocity the running one carries on. */
    fun settle(velocity: Float = 0f) {
        scope.launch {
            val start = if (velocity != 0f) velocity else progress.velocity
            // Bouncing below the list would cut it off, so only opening does.
            if (deep) progress.animateTo(1f, folmeSpring(0.85f, 0.4f, THRESHOLD), start)
            else {
                progress.animateTo(0f, folmeSpring(1f, 0.38f, THRESHOLD), start)
                item = null
            }
        }
    }

    suspend fun drag(value: Float) = progress.snapTo(value)

    fun reset() {
        deep = false
        item = null
        scope.launch { progress.snapTo(0f) }
    }
}

@Composable
internal fun <T : Any> rememberLevels(): Levels<T> {
    val scope = rememberCoroutineScope()
    return remember { Levels(scope) }
}

/**
 * Stands in for the title of the sheet. It keeps the height of the button on both levels, as the sheet would jump by the
 * difference when the button comes or goes.
 */
@Composable
internal fun <T : Any> LevelsHeader(levels: Levels<T>, list: String, details: (T) -> String) =
    Box(Modifier.fillMaxWidth().height(GlassTopAppBarDefaults.ButtonSize), Alignment.Center) {
        HeaderTitle(list) { 1f - levels.value * 2 }
        levels.item?.let { item ->
            HeaderTitle(details(item)) { levels.value * 2 - 1f }
            GlassIconButton({ levels.back() }, Modifier.align(Alignment.CenterStart).graphicsLayer {
                alpha = levels.value.coerceIn(0f, 1f)
                scaleX = 0.6f + 0.4f * levels.value
                scaleY = scaleX
            }) { Icon(Icons.Back, "返回", Modifier.size(24.dp)) }
        }
    }

@Composable
private fun HeaderTitle(text: String, alpha: () -> Float) =
    Text(text, Modifier.padding(horizontal = GlassTopAppBarDefaults.ButtonSize + 8.dp)
        .graphicsLayer { this.alpha = alpha().coerceIn(0f, 1f) },
        fontSize = MiuixTheme.textStyles.title4.fontSize, fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
internal fun <T : Any> LevelsLayout(levels: Levels<T>, list: @Composable () -> Unit, details: @Composable (T) -> Unit) {
    // Only present on the second level, so it comes after the handler of the sheet and gets the gesture first.
    if (levels.deep) PredictiveBackHandler { events ->
        val tracker = VelocityTracker1D(isDataDifferential = false)
        try {
            events.collect {
                val value = 1f - it.progress
                tracker.addDataPoint(System.nanoTime() / 1_000_000, value)
                levels.drag(value)
            }
            levels.back(tracker.calculateVelocity().coerceAtMost(0f))
        } catch (e: CancellationException) {
            levels.settle()
            throw e
        }
    }
    Layout({
        Box(Modifier.graphicsLayer { alpha = 1f - levels.value.coerceAtMost(1f) }) { list() }
        levels.item?.let { item ->
            Box(Modifier.graphicsLayer { alpha = levels.value.coerceAtMost(1f) }) { details(item) }
        }
    }) { measurables, constraints ->
        val pages = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
        val value = levels.value
        val first = pages.first()
        val second = pages.getOrNull(1)
        val height = if (second == null) first.height
            else lerp(first.height, second.height, value).coerceAtLeast(minOf(first.height, second.height))
        layout(first.width, height) {
            // The hidden list must not be reachable by touch or accessibility services.
            if (value < 1f || second == null) first.place((-value * first.width).roundToInt(), 0)
            // Only the height bounces, the page stops at the margin.
            second?.place(((1f - value).coerceAtLeast(0f) * first.width).roundToInt(), 0)
        }
    }
}
