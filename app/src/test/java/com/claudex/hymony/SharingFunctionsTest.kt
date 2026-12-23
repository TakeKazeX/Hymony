package com.claudex.hymony

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharingFunctionsTest {
    private val idle = TransferState(access = Access.SYSTEM, audience = Audience.SHORT, until = 123456,
        shared = emptyList(), style = Style.PLAIN)

    @Test fun savedModeIsSeparateFromRunningServiceAndCurrentBlocker() {
        val status = idle.sharingStatus(Blocker.PERMISSION)
        assertEquals(SharingStatus("需要附近设备权限", "所有人（10 分钟）", 123456, false,
            null, null, null, 0), status)
        assertNull(idle.copy(audience = Audience.SHARED).sharingStatus(null).visibleUntil)
    }

    @Test fun reportsProgressAndQueueWithoutSharingContent() {
        val transfer = Transfer(true, "Test", listOf("private.txt"), 400, Phase.RUNNING, bytes = 100)
        val queued = Queued(Peer("test", "Other", null), emptyList())
        val state = idle.copy(transfer = transfer, queue = listOf(queued), serving = true)
        assertEquals(SharingStatus(null, "所有人（10 分钟）", 123456, true,
            "传输中", "发送", 25, 1), state.sharingStatus(null))
    }

    @Test fun incomingOfferWithUnknownSizeIsNotZeroPercent() {
        val incoming = Transfer(false, "Test", emptyList(), 0, Phase.ASKING)
        val status = idle.copy(transfer = incoming).sharingStatus(null)
        assertEquals("等待本机确认", status.phase)
        assertEquals("接收", status.direction)
        assertNull(status.progressPercent)
    }
}
