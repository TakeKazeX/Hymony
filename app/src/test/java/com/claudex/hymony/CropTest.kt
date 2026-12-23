package com.claudex.hymony

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class CropTest {
    private val start = Crop(1000, 600)

    @Test fun startsAsTheLargestSquareInTheMiddle() {
        assertEquals(listOf(200f, 0f, 600f), start.run { listOf(left, top, side) })
    }

    @Test fun staysInsideThePicture() {
        val right = start.move(Offset.Zero, Offset(-9999f, -9999f), 1f, 300f)
        assertEquals(listOf(400f, 0f), listOf(right.left, right.top))
        assertEquals(600f, start.move(Offset.Zero, Offset.Zero, 0.1f, 300f).side)
        assertEquals(120f, start.move(Offset.Zero, Offset.Zero, 99f, 300f).side)
    }

    @Test fun zoomKeepsThePointUnderTheFingers() {
        val focus = Offset(60f, -30f)
        val zoomed = start.move(focus, Offset.Zero, 2f, 300f)
        assertEquals(start.center + focus * (start.side / 300f), zoomed.center + focus * (zoomed.side / 300f))
    }
}
