package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ExitCacheTest {
    @Test
    fun providerNames() {
        assertEquals("Cloudflare", ExitCache.providerName("1.1.1.1"))
        assertEquals("Cloudflare", ExitCache.providerName("www.cloudflare.com"))
        assertEquals("IP.SB", ExitCache.providerName("api.ip.sb"))
        assertEquals("ipinfo.io", ExitCache.providerName("ipinfo.io"))
        assertEquals("GeoJS", ExitCache.providerName("get.geojs.io"))
        assertEquals("", ExitCache.providerName(""))
        assertEquals("example.net", ExitCache.providerName("example.net"))
    }

    @Test
    fun keys() {
        assertEquals("direct", ExitCache.key(true, ConnectionMode.WARP, "x"))
        assertEquals("xray|Xray (de-1)", ExitCache.key(false, ConnectionMode.XRAY, " Xray (de-1) "))
    }
}
