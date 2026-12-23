package com.claudex.hymony

import com.claudex.hymony.p2p.Band
import org.junit.Assert.assertEquals
import org.junit.Test

class BandTest {
    private val all = Band.of(511, 0).channels

    @Test fun readsWhatHarmonySends() {
        assertEquals(setOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805, 5825), all)
        assertEquals(511, Band(all).bits)
        assertEquals(setOf(5180, 5745), Band.of(0b10001, 0).channels)
    }

    @Test fun staysOnTheChannelInUse() {
        assertEquals(5220, Band(all, 5220).choose(Band(all, 5745)))
        assertEquals(5745, Band(all, 2437).choose(Band(all, 5745)))
        assertEquals(5745, Band(all, 5220).choose(Band(all - 5220, 5745)))
        assertEquals(5180, Band(all, 5260).choose(Band(all, 0)))
    }

    @Test fun addsTheChannelInUse() {
        val upper = listOf(5745, 5765, 5785, 5805, 5825)
        assertEquals(5220, Band.usable(upper, 5220).choose(Band(all, 5220)))
        assertEquals(upper.toSet(), Band.usable(upper, 2437).channels)
        assertEquals(upper.toSet(), Band.usable(upper + 5500, 5260).channels)
    }

    @Test fun fallsBackToTheBasicChannel() {
        assertEquals(2412, Band(all, 5220).choose(Band()))
        assertEquals(2412, Band(setOf(5180)).choose(Band(setOf(5745))))
    }

    @Test fun acceptsOnlyUsableChannels() {
        assertEquals(5220, Band(all).accept(5220))
        assertEquals(2437, Band(all).accept(2437))
        assertEquals(2412, Band(setOf(5180)).accept(5745))
        assertEquals(2412, Band(all).accept(5260))
        assertEquals(2412, Band(all).accept(0))
    }
}
