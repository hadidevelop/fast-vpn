package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLearnTest {
    @Test
    fun mostRecentFirst() {
        assertEquals(listOf("xray"), AutoLearn.mru(emptyList(), "xray"))
        assertEquals(listOf("tor", "xray", "warp"), AutoLearn.mru(listOf("xray", "tor", "warp"), "tor"))
        assertEquals(listOf("ssh", "a", "b", "c"), AutoLearn.mru(listOf("a", "b", "c", "d"), "ssh"))
    }

    @Test
    fun decodeKeepsKnownStepsOnly() {
        assertEquals(listOf("warp", "tor-masque"), AutoLearn.decode("warp,firefox,tor-masque,warp,bogus"))
        assertEquals(emptyList<String>(), AutoLearn.decode(null))
        // Firefox is Auto's last resort, never a learned step.
        assertTrue("firefox" !in AutoLearn.knownSteps)
    }

    @Test
    fun networksAreCapped() {
        val order = (1..30).map { "n$it" }
        val r = AutoLearn.lru(order, "new")
        assertEquals(30, r.kept.size)
        assertEquals("new", r.kept.first())
        assertEquals(listOf("n30"), r.dropped)
        val again = AutoLearn.lru(order, "n5")
        assertEquals("n5", again.kept.first())
        assertTrue(again.dropped.isEmpty())
    }

    @Test
    fun networkKeys() {
        val a = AutoLearn.keyOf(true, "\"Home\"", "192.168.1.1", null)
        val b = AutoLearn.keyOf(true, "\"Office\"", "192.168.1.1", null)
        assertTrue(a!!.startsWith("wifi:"))
        assertNotEquals(a, b)
        // The name never appears in the key.
        assertTrue("Home" !in a)
        // Without the name (no location access), the gateway and DNS tell Wi-Fis apart.
        val c = AutoLearn.keyOf(true, "<unknown ssid>", "10.0.0.1|10.0.0.1", null)
        val d = AutoLearn.keyOf(true, "<unknown ssid>", "192.168.0.1|8.8.8.8", null)
        assertNotEquals(c, d)
        assertNull(AutoLearn.keyOf(true, "<unknown ssid>", "", null))
        assertEquals("cell:43211", AutoLearn.keyOf(false, null, "", "43211"))
        assertNull(AutoLearn.keyOf(false, null, "", ""))
    }
}
