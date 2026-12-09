package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryTest {
    @Test
    fun roundTrip() {
        val l = listOf(
            ConnectionHistory.Entry(1_700_000_000_000, 125, "warp", true, 10_000, 2_000),
            ConnectionHistory.Entry(1_700_000_500_000, 3600, "xray", false, 5, 6),
        )
        assertEquals(l, ConnectionHistory.decode(ConnectionHistory.encode(l)))
        assertEquals(emptyList<ConnectionHistory.Entry>(), ConnectionHistory.decode(null))
        assertEquals(1, ConnectionHistory.decode("garbage\n1|2|tor|0|3|4").size)
    }

    @Test
    fun recorderFollowsASession() {
        var now = 1_000_000L
        val r = ConnectionHistory.Recorder { now }
        assertNull(r.end())
        r.connected("masque", true, 100, 10)
        now += 90_000
        r.connected("masque", true, 5_000, 700)
        val e = r.end()!!
        assertEquals(90, e.seconds)
        assertEquals("masque", e.mode)
        assertEquals(5_000, e.down)
        assertEquals(700, e.up)
        assertEquals(true, e.auto)
        assertNull(r.end())
    }
}
