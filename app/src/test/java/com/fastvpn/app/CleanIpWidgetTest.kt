package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanIpWidgetTest {
    @Test
    fun mergeKeepsFastestFirstAndOnce() {
        var l = emptyList<CleanIp>()
        l = CleanIps.merge(l, CleanIp("104.16.1.1", 443, 300))
        l = CleanIps.merge(l, CleanIp("104.16.2.2", 443, 120))
        l = CleanIps.merge(l, CleanIp("104.16.3.3", 443, -1))
        l = CleanIps.merge(l, CleanIp("104.16.1.1", 443, 90))
        l = CleanIps.merge(l, CleanIp("104.16.1.1", 8443, 200))
        assertEquals(listOf("104.16.1.1:443", "104.16.2.2:443", "104.16.1.1:8443"), l.map { it.endpoint })
    }

    @Test
    fun mergeCapsTheList() {
        var l = emptyList<CleanIp>()
        for (i in 1..CleanIps.KEEP + 50) l = CleanIps.merge(l, CleanIp("172.64.0.$i", 443, (1000 - i).toLong()))
        assertEquals(CleanIps.KEEP, l.size)
        assertTrue(l.zipWithNext().all { (a, b) -> a.ms <= b.ms })
        assertEquals(CleanIps.KEEP, CleanIps.merge(l, CleanIp("1.1.1.1", 443, 5000)).size)
    }

    @Test
    fun ipv6EndpointInBrackets() {
        assertEquals("[2606:4700::1]:2053", CleanIp("2606:4700::1", 2053, 10).endpoint)
    }

    @Test
    fun portsAndLimit() {
        assertEquals(listOf(8443), CleanIps.ports(8443, false))
        assertEquals(listOf(443), CleanIps.ports(80, false))
        assertEquals(listOf(2053, 443, 2083, 2087, 2096, 8443), CleanIps.ports(2053, true))
        assertEquals(1500, CleanIps.limit(false, 1))
        assertEquals(36000, CleanIps.limit(true, 6))
    }

    @Test
    fun widgetDetailAndFlag() {
        assertEquals("Xray", WidgetText.detail("Xray", ""))
        assertEquals("Xray · Germany", WidgetText.detail("Xray", " Germany "))
        assertEquals("WARP", WidgetText.detail("WARP", "warp"))
        assertEquals("de", WidgetText.flag("DE", "us-nyc"))
        assertEquals("us", WidgetText.flag("", "us-nyc"))
        assertEquals("se", WidgetText.flag("", "se"))
        assertEquals("", WidgetText.flag("", "warp"))
        assertEquals("", WidgetText.flag("", ""))
    }
}
