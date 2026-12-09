package com.fastvpn.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetUtilTest {
    @Test
    fun loopbackOnly() {
        assertTrue(NetUtil.isLoopbackHostPort("127.0.0.1:43210"))
        assertTrue(NetUtil.isLoopbackHostPort("[::1]:1"))
        assertFalse(NetUtil.isLoopbackHostPort("0.0.0.0:43210"))
        assertFalse(NetUtil.isLoopbackHostPort("192.168.1.2:80"))
        assertFalse(NetUtil.isLoopbackHostPort("127.0.0.1:0"))
        assertFalse(NetUtil.isLoopbackHostPort("127.0.0.1"))
        assertFalse(NetUtil.isLoopbackHostPort("evil.example:80"))
    }
}
