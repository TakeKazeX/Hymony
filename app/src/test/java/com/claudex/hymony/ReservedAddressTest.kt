package com.claudex.hymony

import com.claudex.hymony.ble.reserved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReservedAddressTest {
    private val owner = "192.168.86.1"

    @Test fun acceptsAnAddressInTheGroup() = assertEquals("192.168.86.7", reserved("192.168.86.7", owner))

    @Test fun ignoresEverythingElse() {
        listOf("", owner, "10.0.0.7", "192.168.86.0", "192.168.86.255", "192.168.86.7;id", "192.168.86.7\n")
            .forEach { assertNull(it, reserved(it, owner)) }
    }
}
