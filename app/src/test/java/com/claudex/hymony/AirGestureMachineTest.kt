package com.claudex.hymony

import com.claudex.hymony.gesture.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AirGestureMachineTest {

    private fun openSample(ts: Long, box: Float = 0.25f) = HandSample(
        openScore = 0.90f,
        fistScore = 0.02f,
        curlRatio = 1.90f,
        boxRatio = box,
        timestampMs = ts,
    )

    private fun fistSample(ts: Long, box: Float = 0.25f) = HandSample(
        openScore = 0.02f,
        fistScore = 0.88f,
        curlRatio = 1.00f,
        boxRatio = box,
        timestampMs = ts,
    )

    @Test
    fun sendModeTriggersGrabAfterHoldAndCooldown() {
        val machine = AirGestureMachine()
        machine.reset(AirGestureMode.SEND)

        // Open palm held for 150ms moves IDLE -> PALM_READY.
        assertEquals(AirGestureEvent.NONE, machine.update(openSample(0)).event)
        val ready = machine.update(openSample(160))
        assertEquals(AirGesturePhase.PALM_READY, ready.phase)
        assertEquals(AirGestureEvent.NONE, ready.event)

        // Fist inside cooldown window does not fire yet.
        assertEquals(AirGestureEvent.NONE, machine.update(fistSample(300)).event)
        assertEquals(AirGestureEvent.NONE, machine.update(fistSample(500)).event)

        // Once cooldown passes and fist stayed held, GRAB fires.
        val grabbed = machine.update(fistSample(820))
        assertEquals(AirGestureEvent.GRAB, grabbed.event)
        assertEquals(AirGesturePhase.GRABBED, grabbed.phase)
    }

    @Test
    fun receiveModeEmitsPreAcceptThenRelease() {
        val machine = AirGestureMachine()
        machine.reset(AirGestureMode.RECEIVE)

        assertEquals(AirGesturePhase.WAIT_FIST, machine.phase)
        assertEquals(AirGestureEvent.NONE, machine.update(fistSample(0)).event)
        val pre = machine.update(fistSample(160))
        assertEquals(AirGestureEvent.PRE_ACCEPT, pre.event)
        assertEquals(AirGesturePhase.WAIT_RELEASE, pre.phase)

        assertEquals(AirGestureEvent.NONE, machine.update(openSample(300)).event)
        val released = machine.update(openSample(850))
        assertEquals(AirGestureEvent.RELEASE, released.event)
        assertEquals(AirGesturePhase.RELEASED, released.phase)
    }

    @Test
    fun ignoresDisagreementAndDistantHand() {
        val machine = AirGestureMachine()
        machine.reset(AirGestureMode.SEND)

        // Classifier says open, geometry says fist -> rejected.
        val mismatch = HandSample(openScore = 0.90f, fistScore = 0.02f, curlRatio = 1.00f, boxRatio = 0.25f, timestampMs = 0)
        assertEquals(HandPose.NONE, machine.update(mismatch).pose)
        assertEquals(HandPose.NONE, machine.update(mismatch.copy(timestampMs = 300)).pose)
        assertEquals(AirGesturePhase.IDLE, machine.phase)

        // Hand too small/far -> ignored.
        val far = machine.update(openSample(400, box = 0.05f))
        assertTrue(far.handDetected)
        assertFalse(far.inRange)
        assertEquals(HandPose.NONE, far.pose)
    }

    @Test
    fun computesExpectedCurlRatio() {
        val open = MutableList(21) { HandPoint(0.5f, 0.2f) }.apply {
            this[0] = HandPoint(0.5f, 0.2f)
            // MCPs at y=0.4, tips at y=0.6 -> ratio 2.0, box height 0.4
            listOf(5, 9, 13, 17).forEach { this[it] = HandPoint(0.5f, 0.4f) }
            listOf(8, 12, 16, 20).forEach { this[it] = HandPoint(0.5f, 0.6f) }
        }
        assertEquals(2.0f, HandGeometry.curlRatio(open), 1e-4f)
        assertEquals(0.4f, HandGeometry.boxRatio(open), 1e-4f)
    }
}
