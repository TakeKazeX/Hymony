package com.claudex.hymony

import com.claudex.hymony.ble.AirAction
import com.claudex.hymony.ble.AirGrab
import com.claudex.hymony.ble.Radio
import com.claudex.hymony.protocol.Identity
import com.claudex.hymony.protocol.bytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AirReceiveTest {

    private fun samplePrimary(idHex: String = "010203040506"): ByteArray =
        bytes(0x0e, 0x90, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x06) +
            idHex.hexToByteArray() +
            bytes(0x27, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77)

    private fun sampleResponse(channel: Int = 40, macHex: String = "02aabbccdde0", tagHex: String = "a1b2", active: Boolean = true): ByteArray =
        bytes(0x0f, 0x71, 0x00, 0x0f, channel) +
            macHex.hexToByteArray() +
            bytes(0x30, 0x30, 0x30, 0x30, 0x00) +
            tagHex.hexToByteArray() +
            byteArrayOf(if (active) 0x31 else 0x30)

    @Test
    fun parsesActiveAirGrab() {
        val grab = Radio.airGrab(samplePrimary(), sampleResponse())
        assertEquals(AirGrab("010203040506", 40, "02:aa:bb:cc:dd:e0", "A1B2"), grab)
    }

    @Test
    fun ignoresInactiveOrMalformedGrab() {
        assertNull(Radio.airGrab(samplePrimary(), sampleResponse(active = false)))
        assertNull(Radio.airGrab(samplePrimary(), sampleResponse(channel = 0)))
        assertNull(Radio.airGrab(samplePrimary(), sampleResponse(macHex = "000000000000")))
        assertNull(Radio.airGrab(samplePrimary(), null))
    }

    @Test
    fun convertsChannelToFrequency() {
        assertEquals(2412, AirAction.channelFrequency(1))
        assertEquals(2437, AirAction.channelFrequency(6))
        assertEquals(2484, AirAction.channelFrequency(14))
        assertEquals(5180, AirAction.channelFrequency(36))
        assertEquals(5200, AirAction.channelFrequency(40))
        assertEquals(5745, AirAction.channelFrequency(149))
        assertNull(AirAction.channelFrequency(0))
        assertNull(AirAction.channelFrequency(15))
        assertNull(AirAction.channelFrequency(200))
    }

    @Test
    fun buildsCleanNonHmlActionBody() {
        val identity = Identity()
        val grab = AirGrab("010203040506", 40, "02:aa:bb:cc:dd:e0", "A1B2")
        val localMac = "021122334455".hexToByteArray()
        val built = AirAction.buildBody(grab, identity, "TestPhone", DeviceType.PHONE, localMac)
        val body = built.bytes

        // Header prefix and channel fields
        assertArrayEquals(bytes(0x04, 0x09, 0x00, 0xe0, 0xfc, 0x88, 0xf5, 0x01, 0x0a), body.copyOfRange(0, 9))
        assertEquals(40, body[12].toInt() and 0xff)
        assertEquals(40, body[13].toInt() and 0xff)

        // Sequence slot and length fields
        assertEquals(18, built.seqOffset)
        val payloadLen = (body[20].toInt() and 0xff) or ((body[21].toInt() and 0xff) shl 8)
        val outerLen = (body[9].toInt() and 0xff) or ((body[10].toInt() and 0xff) shl 8)
        assertEquals(body.size - 22, payloadLen)
        assertEquals(payloadLen + 11, outerLen)

        // Local MAC offset matches TLV 0x24 value
        assertArrayEquals(localMac, body.copyOfRange(built.macOffset, built.macOffset + 6))

        // Parse TLVs after the 80-byte networkId field
        val tlvs = linkedMapOf<Int, ByteArray>()
        var cursor = 22 + 80
        while (cursor + 2 <= body.size) {
            val tag = body[cursor].toInt() and 0xff
            val len = body[cursor + 1].toInt() and 0xff
            cursor += 2
            tlvs[tag] = body.copyOfRange(cursor, cursor + len)
            cursor += len
        }
        assertEquals(body.size, cursor)
        assertArrayEquals(identity.fingerprint, tlvs[0x10])
        assertArrayEquals(identity.contact, tlvs[0x0c])
        assertArrayEquals(byteArrayOf(0x00), tlvs[0x1c]) // isOh = 0
        assertArrayEquals(byteArrayOf(0x0f), tlvs[0x28]) // ability = 15
        assertEquals("E7A1B201\u0000", tlvs[0x30]?.decodeToString())
    }
}
