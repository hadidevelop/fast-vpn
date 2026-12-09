package com.fastvpn.app.ui

import com.fastvpn.app.XrayConfig
import com.fastvpn.app.XrayResult
import org.junit.Assert.assertEquals
import org.junit.Test

class PingOrderTest {
    @Test
    fun fastestFirstPendingNextFailedLast() {
        val cs = listOf("a", "b", "c", "d", "e").map { XrayConfig(it, it) }
        // As the figures come in, one at a time.
        var res = mapOf("c" to XrayResult(2, "c", 300, ""))
        assertEquals(listOf("c", "a", "b", "d", "e"), cs.sortedWith(xraySpeed(res)).map { it.link })
        res = res + ("a" to XrayResult(0, "a", -1, "timeout"))
        assertEquals(listOf("c", "b", "d", "e", "a"), cs.sortedWith(xraySpeed(res)).map { it.link })
        res = res + ("e" to XrayResult(4, "e", 120, ""))
        assertEquals(listOf("e", "c", "b", "d", "a"), cs.sortedWith(xraySpeed(res)).map { it.link })
        // Equal figures keep the list's own order (the sort is stable).
        res = res + ("d" to XrayResult(3, "d", 120, ""))
        assertEquals(listOf("d", "e", "c", "b", "a"), cs.sortedWith(xraySpeed(res)).map { it.link })
    }
}
