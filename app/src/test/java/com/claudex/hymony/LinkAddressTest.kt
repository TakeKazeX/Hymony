package com.claudex.hymony

import com.claudex.hymony.p2p.P2pLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class LinkAddressTest {
    private fun read(ip: String) = P2pLink.hardwareAddress(InetAddress.getByName(ip).address)

    @Test fun derivesHardwareAddress() = assertEquals("02:11:22:33:44:56", read("fe80::11:22ff:fe33:4456"))
    @Test fun ignoresRandomAddress() = assertNull(read("fe80::1234:5678:9abc:def0"))
}
