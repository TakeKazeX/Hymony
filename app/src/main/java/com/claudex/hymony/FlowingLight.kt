// Copyright 2026, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0
// Taken from the example of Miuix and reduced to the effect of HyperOS 3 on phones.

package com.claudex.hymony

import android.graphics.RuntimeShader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** The least time between two frames, for 60 of them a second. */
private const val FRAME = 1_000_000_000L / 60

/** Four spots, each with a place and a radius in [POINTS], that wander by [drift] and change between three sets of [colors]. */
private class Flow(val colors: List<FloatArray>, val period: Float, val light: Float, val saturate: Float, val drift: Float)

private val POINTS = floatArrayOf(0.8f, 0.2f, 1f, 0.8f, 0.9f, 1f, 0.2f, 0.9f, 1f, 0.2f, 0.2f, 1f)

private val day = Flow(listOf(
    floatArrayOf(1f, 0.9f, 0.94f, 1f, 1f, 0.84f, 0.89f, 1f, 0.97f, 0.73f, 0.82f, 1f, 0.64f, 0.65f, 0.98f, 1f),
    floatArrayOf(0.58f, 0.74f, 1f, 1f, 1f, 0.9f, 0.93f, 1f, 0.74f, 0.76f, 1f, 1f, 0.97f, 0.77f, 0.84f, 1f),
    floatArrayOf(0.98f, 0.86f, 0.9f, 1f, 0.6f, 0.73f, 0.98f, 1f, 0.92f, 0.93f, 1f, 1f, 0.56f, 0.69f, 1f, 1f),
), period = 5f, light = 0.1f, saturate = 0.2f, drift = 0.2f)

private val night = Flow(listOf(
    floatArrayOf(0.2f, 0.06f, 0.88f, 0.4f, 0.3f, 0.14f, 0.55f, 0.5f, 0f, 0.64f, 0.96f, 0.5f, 0.11f, 0.16f, 0.83f, 0.4f),
    floatArrayOf(0.07f, 0.15f, 0.79f, 0.5f, 0.62f, 0.21f, 0.67f, 0.5f, 0.06f, 0.25f, 0.84f, 0.5f, 0f, 0.2f, 0.78f, 0.5f),
    floatArrayOf(0.58f, 0.3f, 0.74f, 0.4f, 0.27f, 0.18f, 0.6f, 0.5f, 0.66f, 0.26f, 0.62f, 0.5f, 0.12f, 0.16f, 0.7f, 0.6f),
), period = 8f, light = 0f, saturate = 0.17f, drift = 0.4f)

private class FlowPainter(private val flow: Flow) {
    private val shader = RuntimeShader(FLOW).apply {
        setFloatUniform("uPoints", POINTS)
        setFloatUniform("uLightOffset", flow.light)
        setFloatUniform("uSaturateOffset", flow.saturate)
    }
    val brush = ShaderBrush(shader)
    private val points = FloatArray(8)
    private val colors = FloatArray(16)

    fun update(size: Size, time: Float, stage: Float) {
        shader.setFloatUniform("uResolution", size.width, size.height)
        // The spots fill the upper half, or a square around its middle on a wide window.
        val aspect = size.width / size.height
        if (aspect <= 1f) shader.setFloatUniform("uBound", 0f, 0.5f, 1f, 0.5f)
        else shader.setFloatUniform("uBound", 0f, 0.75f - aspect / 2, 1f, aspect)
        shader.setFloatUniform("uAnimTime", time)
        for (i in 0 until 4) {
            val x = POINTS[i * 3] + sin(time + POINTS[i * 3 + 1]) * flow.drift
            points[i * 2] = x
            points[i * 2 + 1] = POINTS[i * 3 + 1] + cos(time + x) * flow.drift
        }
        shader.setFloatUniform("uPointsAnim", points)
        val base = floor(stage).toInt()
        val from = palette(base)
        val to = palette(base + 1)
        for (i in colors.indices) colors[i] = from[i] + (to[i] - from[i]) * (stage - base)
        shader.setFloatUniform("uColors", colors)
    }

    /** The second set lies between the other two in both directions. */
    private fun palette(stage: Int) = flow.colors[when (stage % 4) { 1 -> 0; 3 -> 2; else -> 1 }]
}

/** The flowing light behind the about page. It only moves while the page is on screen and [alpha] leaves it visible. */
@Composable
internal fun FlowingLight(modifier: Modifier, alpha: () -> Float) {
    val surface = MiuixTheme.colorScheme.surface
    val flow = if (MiuixTheme.colorScheme.background.luminance() < 0.5f) night else day
    val painter = remember(flow) { FlowPainter(flow) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible by remember { computedStateOf { alpha() > 0f } }
    val playing = visible && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    var time by remember { mutableFloatStateOf(0f) }
    val stage = remember { Animatable(0f) }
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) withFrameNanos {
            if (it - last >= FRAME) {
                time += (it - last) / 1_000_000_000f
                last = it
            }
        }
    }
    LaunchedEffect(playing, flow) {
        while (playing) {
            delay((flow.period * 500).toLong())
            stage.animateTo(floor(stage.value) + 1f, spring(dampingRatio = 0.9f, stiffness = 35f))
        }
    }
    Spacer(modifier.drawBehind {
        drawRect(surface)
        if (visible) {
            painter.update(size, time, stage.value)
            drawRect(painter.brush, alpha = alpha())
        }
    })
}

private const val FLOW = """
    uniform vec2 uResolution;
    uniform float uAnimTime;
    uniform vec4 uBound;
    uniform vec3 uPoints[4];
    uniform vec2 uPointsAnim[4];
    uniform vec4 uColors[4];
    uniform float uSaturateOffset;
    uniform float uLightOffset;

    vec3 rgb2hsv(vec3 c) {
        vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
        vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
        vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
        float d = q.x - min(q.w, q.y);
        float e = 1.0e-10;
        return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
    }

    vec3 hsv2rgb(vec3 c) {
        vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
        vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
        return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
    }

    float hash(vec2 p) {
        vec3 p3 = fract(vec3(p.xyx) * 0.13);
        p3 += dot(p3, p3.yzx + 3.333);
        return fract((p3.x + p3.y) * p3.z);
    }

    float perlin(vec2 x) {
        vec2 i = floor(x);
        vec2 f = fract(x);

        float a = hash(i);
        float b = hash(i + vec2(1.0, 0.0));
        float c = hash(i + vec2(0.0, 1.0));
        float d = hash(i + vec2(1.0, 1.0));

        vec2 u = f * f * (3.0 - 2.0 * f);
        return mix(a, b, u.x) + (c - a) * u.y * (1.0 - u.x) + (d - b) * u.x * u.y;
    }

    float gradientNoise(in vec2 uv) {
        return fract(52.9829189 * fract(dot(uv, vec2(0.06711056, 0.00583715))));
    }

    vec4 main(vec2 fragCoord){
        vec2 vUv = fragCoord/uResolution;
        vUv.y = 1.0-vUv.y;
        vec2 uv = vUv;
        uv.xy -= uBound.xy;
        uv.xy /= uBound.zw;

        vec4 color = vec4(0.0);
        float noiseValue = perlin(vUv * 1.5 + vec2(-uAnimTime, -uAnimTime));

        for (int i = 0; i < 4; i++){
            vec4 pointColor = uColors[i];
            pointColor.rgb *= pointColor.a;
            vec2 point = uPointsAnim[i];
            float rad = uPoints[i].z;

            float d = distance(uv, point);
            float pct = smoothstep(rad, 0., d);
            color.rgb = mix(color.rgb, pointColor.rgb, pct);
            color.a = mix(color.a, pointColor.a, pct);
        }

        float oppositeNoise = smoothstep(0., 1., noiseValue);
        color.rgb /= color.a;
        vec3 hsv = rgb2hsv(color.rgb);
        hsv.y = mix(hsv.y, 0.0, oppositeNoise * uSaturateOffset);
        color.rgb = hsv2rgb(hsv);
        color.rgb += oppositeNoise * uLightOffset;

        color.a = clamp(color.a, 0., 1.);

        color += (10.0 / 255.0) * gradientNoise(fragCoord.xy) - (5.0 / 255.0);
        return vec4(color.rgb * color.a, color.a);
    }
"""
