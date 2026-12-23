package com.claudex.hymony

import com.claudex.hymony.ble.Radio
import com.claudex.hymony.protocol.Identity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.HexFormat

class DeviceTypeTest {
    @Test fun announcedTypeIsReadBack() {
        val identity = Identity()
        for (type in DeviceType.entries) {
            val frame = Radio.announce(identity, type, search = false, receive = true)
            assertEquals(24, frame.size)
            assertEquals(type, Radio.parse(frame, null)?.type)
        }
    }

    @Test fun nameIsReadBackInBothForms() {
        val frame = Radio.announce(Identity(), DeviceType.PHONE, search = false, receive = true)
        val name = Radio.label("一二三四五六七八九")
        assertEquals("一二三四五六七", name)
        for (nickname in listOf(false, true))
            assertEquals(name, Radio.parse(frame, Radio.response(name, nickname))?.name)
    }

    @Test fun seekerIsNamedAsInItsHandshake() {
        val identity = Identity()
        val searching = Radio.announce(identity, DeviceType.PHONE, search = true, receive = false)
        assertEquals(identity.summary.decodeToString(), Radio.seeker(searching))
        assertNull(Radio.seeker(Radio.announce(identity, DeviceType.PHONE, search = false, receive = true)))
        // The frame of a Mate 70 with its share panel open, with other ids.
        val mate = HexFormat.of().parseHex("0e900001000100000006a1b2c3d4e5f62711223344556677")
        assertEquals("A1B2C3D4E5F6", Radio.seeker(mate))
    }
}
