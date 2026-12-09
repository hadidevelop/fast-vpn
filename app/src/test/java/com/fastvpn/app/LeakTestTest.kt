package com.fastvpn.app

import com.fastvpn.app.LeakTest.Side
import com.fastvpn.app.LeakTest.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class LeakTestTest {
    @Test
    fun ipv4() {
        assertEquals(Verdict.OK, LeakTest.judgeV4(Side("104.28.1.2", "NL"), Side("5.160.1.1", "IR")))
        assertEquals(Verdict.LEAK, LeakTest.judgeV4(Side("5.160.1.1", "IR"), Side("5.160.1.1", "IR")))
        // In Iran through the VPN: not tunnelled, whatever the phone's own is.
        assertEquals(Verdict.LEAK, LeakTest.judgeV4(Side("5.160.9.9", "IR"), Side()))
        assertEquals(Verdict.UNKNOWN, LeakTest.judgeV4(Side(), Side("5.160.1.1", "IR")))
        // The phone's own could not be asked: the VPN's answer still counts.
        assertEquals(Verdict.OK, LeakTest.judgeV4(Side("104.28.1.2", "NL"), Side()))
    }

    @Test
    fun ipv6() {
        // No IPv6 through the VPN, all IPv6 taken in: blocked, fine.
        assertEquals(Verdict.OK, LeakTest.judgeV6(Side(), Side("2a01:5ec0::1", "IR"), routed = true))
        // IPv6 left outside the VPN on a network that has it.
        assertEquals(Verdict.LEAK, LeakTest.judgeV6(Side(), Side("2a01:5ec0::1", "IR"), routed = false))
        // The phone's own IPv6 seen through the VPN.
        assertEquals(Verdict.LEAK, LeakTest.judgeV6(Side("2a01:5ec0::1", "IR"), Side("2A01:5EC0::1", "IR"), routed = true))
        // IPv6 through the VPN, elsewhere.
        assertEquals(Verdict.OK, LeakTest.judgeV6(Side("2a09:bac1::1", "NL"), Side("2a01:5ec0::1", "IR"), routed = true))
        // No IPv6 anywhere and the routes unknown.
        assertEquals(Verdict.UNKNOWN, LeakTest.judgeV6(Side(), Side(), routed = null))
        // No IPv6 on the phone's network: nothing to leak.
        assertEquals(Verdict.OK, LeakTest.judgeV6(Side(), Side(), routed = false))
    }

    @Test
    fun dns() {
        assertEquals(Verdict.OK, LeakTest.judgeDns(listOf("172.70.1.2"), listOf("217.218.1.1")))
        assertEquals(Verdict.LEAK, LeakTest.judgeDns(listOf("217.218.1.1"), listOf("217.218.1.1")))
        assertEquals(Verdict.UNKNOWN, LeakTest.judgeDns(emptyList(), listOf("217.218.1.1")))
        assertEquals(Verdict.OK, LeakTest.judgeDns(listOf("172.70.1.2"), emptyList()))
    }
}
