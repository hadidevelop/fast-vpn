package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChainTest {
    private val m = ConnectionMode.MASQUE
    private val w = ConnectionMode.WARP
    private val x = ConnectionMode.XRAY
    private val p = ConnectionMode.PSIPHON
    private val t = ConnectionMode.TOR
    private val f = ConnectionMode.FIREFOX
    private val d = ConnectionMode.DIRECT
    private val n = ConnectionMode.DNSTT

    @Test
    fun anyModeAtAnyPlace() {
        assertTrue(ChainRules.valid(listOf(m, p)))
        assertTrue(ChainRules.valid(listOf(m, w, p)))
        assertTrue(ChainRules.valid(listOf(f, x)))
        assertTrue(ChainRules.valid(listOf(x, f)))
        assertTrue(ChainRules.valid(listOf(x, t)))
        assertTrue(ChainRules.valid(listOf(t, x)))
        assertTrue(ChainRules.valid(listOf(d, p, x)))
        assertTrue(ChainRules.valid(listOf(w, x, f)))
    }

    @Test
    fun limits() {
        assertFalse("one mode is no chain", ChainRules.valid(listOf(x)))
        assertFalse("twice", ChainRules.valid(listOf(m, x, m)))
        assertTrue("xray again", ChainRules.valid(listOf(x, m, x)))
        assertTrue("xray again", ChainRules.canAdd(listOf(x, m), x))
        assertFalse(ChainRules.canAdd(listOf(m, x), m))
        assertFalse("direct not first", ChainRules.valid(listOf(x, d)))
        assertFalse("warp needs udp", ChainRules.valid(listOf(x, w)))
        assertFalse("too long", ChainRules.valid(listOf(m, w, x, p, t, f)))
        assertFalse("auto is no hop", ChainRules.valid(listOf(ConnectionMode.AUTO, x)))
        assertFalse("dnstt over udp after another mode", ChainRules.valid(listOf(m, n), "udp://8.8.8.8:53"))
        assertTrue(ChainRules.valid(listOf(m, n), "https://dns.example/dns-query"))
        assertTrue(ChainRules.valid(listOf(n, x), "udp://8.8.8.8:53"))
    }

    @Test
    fun parseKeepsOrderAndDropsUnknown() {
        assertEquals(listOf(m, x, x), ChainRules.parse("MASQUE,XRAY,NOPE,XRAY,MASQUE"))
        assertEquals("MASQUE,XRAY", ChainRules.format(listOf(m, x)))
    }

    @Test
    fun ownXrayConfigPerHop() {
        assertEquals(listOf("", "a", "", ""), ChainRules.alignXray(listOf(m, x, p, x), listOf("z", "a")))
        assertEquals(listOf("", ""), ChainRules.alignXray(listOf(m, x), emptyList()))
        val configs = listOf(XrayConfig("vless://a", "A"), XrayConfig("vless://b", "B"))
        assertEquals("vless://b", ChainRules.xrayFor("vless://b", configs))
        assertEquals("removed config falls back", "", ChainRules.xrayFor("vless://gone", configs))
        assertEquals("", ChainRules.xrayFor("", configs))
    }

    @Test
    fun activeOnlyWhenOnAndValid() {
        val s = SettingsSnapshot(chainOn = true, chainHops = listOf(m, x))
        assertTrue(s.chainActive)
        assertFalse(s.copy(chainOn = false).chainActive)
        assertFalse(s.copy(chainHops = listOf(x)).chainActive)
    }
}
