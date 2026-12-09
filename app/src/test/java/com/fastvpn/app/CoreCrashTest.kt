package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreCrashTest {
    @Test
    fun keepsOnlyFromTheCrashOn() {
        val t = CoreCrash.Tail()
        t.add("12:00:01 INFO account user@example.com signed in")
        t.add("12:00:02 INFO exit 5.6.7.8")
        assertFalse(t.crashed)
        t.add("panic: runtime error: index out of range [3] with length 3")
        t.add("")
        t.add("goroutine 42 [running]:")
        t.add("github.com/armanlife/arman-vpn-client/core/mobile.handleExit(...)")
        assertTrue(t.crashed)
        assertFalse(t.text.contains("example.com"))
        assertTrue(t.text.startsWith("panic: runtime error"))
        assertEquals(4, t.text.lines().size)
    }

    @Test
    fun crashLines() {
        assertTrue(CoreCrash.isCrashLine("fatal error: concurrent map writes"))
        assertTrue(CoreCrash.isCrashLine("SIGSEGV: segmentation violation"))
        assertTrue(CoreCrash.isCrashLine("  panic: boom"))
        assertFalse(CoreCrash.isCrashLine("INFO the panic button was pressed"))
    }
}
