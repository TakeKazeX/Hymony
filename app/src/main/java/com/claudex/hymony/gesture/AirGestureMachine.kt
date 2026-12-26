package com.claudex.hymony.gesture

import kotlin.math.max
import kotlin.math.sqrt

internal enum class HandPose { NONE, OPEN, FIST }

internal enum class AirGestureMode { SEND, RECEIVE }

internal enum class AirGesturePhase {
    IDLE,
    PALM_READY,
    GRABBED,
    WAIT_FIST,
    WAIT_RELEASE,
    RELEASED,
}

internal enum class AirGestureEvent { NONE, GRAB, PRE_ACCEPT, RELEASE }

internal data class HandPoint(val x: Float, val y: Float, val z: Float = 0f)

internal data class HandSample(
    val openScore: Float,
    val fistScore: Float,
    val curlRatio: Float,
    val boxRatio: Float,
    val timestampMs: Long,
)

internal data class AirGestureSnapshot(
    val phase: AirGesturePhase,
    val pose: HandPose,
    val holdProgress: Float,
    val handDetected: Boolean,
    val inRange: Boolean,
    val event: AirGestureEvent = AirGestureEvent.NONE,
    val landmarks: List<HandPoint> = emptyList(),
)

internal data class AirGestureConfig(
    val classifierThreshold: Float = 0.55f,
    val geometryOpen: Float = 1.65f,
    val geometryFist: Float = 1.20f,
    val minBoxRatio: Float = 0.16f,
    val holdMs: Long = 150L,
    val cooldownMs: Long = 650L,
)

internal object HandGeometry {
    private val fingerPairs = arrayOf(8 to 5, 12 to 9, 16 to 13, 20 to 17)

    private fun distance(a: HandPoint, b: HandPoint): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = (a.z - b.z) * 0.5f
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Scale-invariant average of dist(tip, wrist) / dist(mcp, wrist) across index to pinky. */
    fun curlRatio(landmarks: List<HandPoint>): Float {
        if (landmarks.size < 21) return 0f
        val wrist = landmarks[0]
        var sum = 0f
        for ((tip, mcp) in fingerPairs) {
            val base = max(distance(landmarks[mcp], wrist), 1e-4f)
            sum += distance(landmarks[tip], wrist) / base
        }
        return sum / fingerPairs.size
    }

    /** Larger normalized bounding-box edge, used as a rough distance filter. */
    fun boxRatio(landmarks: List<HandPoint>): Float {
        if (landmarks.isEmpty()) return 0f
        var minX = landmarks[0].x
        var minY = landmarks[0].y
        var maxX = landmarks[0].x
        var maxY = landmarks[0].y
        for (p in landmarks) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        return max(max(0f, maxX - minX), max(0f, maxY - minY))
    }
}

/**
 * Debounced edge-triggered state machine converting fused hand poses into grab/release events.
 */
internal class AirGestureMachine(
    private val config: AirGestureConfig = AirGestureConfig(),
) {
    var mode: AirGestureMode = AirGestureMode.SEND
        private set
    var phase: AirGesturePhase = AirGesturePhase.IDLE
        private set

    private var candidatePose = HandPose.NONE
    private var candidateSinceMs = 0L
    private var stablePose = HandPose.NONE
    private var lastTriggerMs = Long.MIN_VALUE / 2

    fun reset(newMode: AirGestureMode = mode) {
        mode = newMode
        phase = if (newMode == AirGestureMode.RECEIVE) AirGesturePhase.WAIT_FIST else AirGesturePhase.IDLE
        candidatePose = HandPose.NONE
        candidateSinceMs = 0L
        stablePose = HandPose.NONE
    }

    fun update(sample: HandSample?, landmarks: List<HandPoint> = emptyList()): AirGestureSnapshot {
        if (sample == null) {
            candidatePose = HandPose.NONE
            candidateSinceMs = 0L
            return AirGestureSnapshot(phase, HandPose.NONE, 0f, handDetected = false, inRange = false)
        }
        val inRange = sample.boxRatio >= config.minBoxRatio
        val pose = classify(sample, inRange)
        var holdProgress = 0f
        var event = AirGestureEvent.NONE

        if (pose == HandPose.NONE) {
            candidatePose = HandPose.NONE
            candidateSinceMs = 0L
        } else {
            if (pose != candidatePose) {
                candidatePose = pose
                candidateSinceMs = sample.timestampMs
            }
            val elapsed = (sample.timestampMs - candidateSinceMs).coerceAtLeast(0L)
            holdProgress = (elapsed.toFloat() / config.holdMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            if (elapsed >= config.holdMs && pose != stablePose && sample.timestampMs - lastTriggerMs >= config.cooldownMs) {
                stablePose = pose
                lastTriggerMs = sample.timestampMs
                event = advance(pose)
            }
        }
        return AirGestureSnapshot(phase, pose, holdProgress, handDetected = true, inRange = inRange, event = event, landmarks = landmarks)
    }

    private fun classify(sample: HandSample, inRange: Boolean): HandPose {
        if (!inRange) return HandPose.NONE
        val clsPose = when {
            sample.openScore >= config.classifierThreshold && sample.openScore > sample.fistScore -> HandPose.OPEN
            sample.fistScore >= config.classifierThreshold && sample.fistScore > sample.openScore -> HandPose.FIST
            else -> HandPose.NONE
        }
        val geoPose = when {
            sample.curlRatio >= config.geometryOpen -> HandPose.OPEN
            sample.curlRatio <= config.geometryFist -> HandPose.FIST
            else -> HandPose.NONE
        }
        return if (clsPose == geoPose) clsPose else HandPose.NONE
    }

    private fun advance(pose: HandPose): AirGestureEvent = when (mode) {
        AirGestureMode.SEND -> when {
            phase == AirGesturePhase.IDLE && pose == HandPose.OPEN -> {
                phase = AirGesturePhase.PALM_READY
                AirGestureEvent.NONE
            }
            phase == AirGesturePhase.PALM_READY && pose == HandPose.FIST -> {
                phase = AirGesturePhase.GRABBED
                AirGestureEvent.GRAB
            }
            else -> AirGestureEvent.NONE
        }
        AirGestureMode.RECEIVE -> when {
            phase == AirGesturePhase.WAIT_FIST && pose == HandPose.FIST -> {
                phase = AirGesturePhase.WAIT_RELEASE
                AirGestureEvent.PRE_ACCEPT
            }
            phase == AirGesturePhase.WAIT_RELEASE && pose == HandPose.OPEN -> {
                phase = AirGesturePhase.RELEASED
                AirGestureEvent.RELEASE
            }
            else -> AirGestureEvent.NONE
        }
    }
}
