package com.claudex.hymony

import com.claudex.hymony.ble.Radio
import com.claudex.hymony.protocol.Identity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.HexFormat

class DeviceTypeTest {
    @Test fun announcedTypeIsReadBack() {
        val identity = Identity()
        for (type in DeviceType.entries) {
            val frame = Radio.announce(identity, type, search = false, receive = true)
            assertEquals(24, frame.size)
            assertEquals(type, Radio.parse(frame, null, listOfNotNull(Radio.mark(type)))?.type)
            assertTrue((frame[1].toInt() and 15) in setOf(0, 3, 4, 5, 8))
            // Four bytes surround the name in the response, four the response in the scan response, four are the mark.
            val name = Radio.response(Radio.label("一二三四五六七八九", type), false)
            assertTrue(name.size + 4 + (if (Radio.mark(type) == null) 0 else 4) <= 31)
        }
    }

    @Test fun computersOfEarlierVersionsAreRead() {
        val frame = Radio.announce(Identity(), DeviceType.COMPUTER, search = false, receive = true)
        for (code in 11..12) assertEquals(DeviceType.COMPUTER, Radio.parse(frame.clone().also { it[1] = (0x90 or code).toByte() }, null)?.type)
        for (name in listOf("DESKTOP", "LAPTOP", "COMPUTER")) assertEquals(DeviceType.COMPUTER, DeviceType.named(name))
    }

    @Test fun nameIsReadBackInBothForms() {
        val frame = Radio.announce(Identity(), DeviceType.PHONE, search = false, receive = true)
        val name = Radio.label("一二三四五六七八九")
        assertEquals("一二三四五六七", name)
        for (nickname in listOf(false, true))
            assertEquals(name, Radio.parse(frame, Radio.response(name, nickname))?.name)
    }

    @Test fun appleDeviceIsReadFromItsServices() {
        val services = listOf(0xfe35, 0x903e, 0xb2a1, 0xd4c3, 0xf6e5, 0x0300)
        val beacon = Radio.apple(services, "iPhone")!!
        assertEquals("a1b2c3d4e5f6", beacon.id)
        assertEquals("iPhone", beacon.name)
        assertEquals(DeviceType.APPLE, beacon.type)
        for ((code, type) in mapOf(0x953e to DeviceType.IPAD, 0x933e to DeviceType.MAC))
            assertEquals(type, Radio.apple(services.toMutableList().also { it[1] = code }, "iPhone")?.type)
        assertNull(Radio.apple(services.dropLast(1), "iPhone"))
        assertNull(Radio.apple(listOf(0xfe35), "iPhone"))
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
