package com.fastvpn.app

import com.fastvpn.app.ui.ExitCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitCheckTest {
    @Test
    fun addresses() {
        for (ok in listOf("1.2.3.4", "255.255.255.255", "2a09:bac1::1", "::ffff:1.2.3.4", "2001:db8:0:0:0:0:0:1", "fe80::")) {
            assertTrue(ok, ExitCheck.validIp(ok))
        }
        for (bad in listOf("", "1.2.3", "1.2.3.256", "01.2.3.4", "1.2.3.4.5", "abc", "1::2::3", "12345::1", "<html>", "1.2.3.4 ", "2001:db8:0:0:0:0:0:0:1")) {
            assertFalse(bad, ExitCheck.validIp(bad))
        }
    }

    @Test
    fun countryAndCity() {
        assertEquals("DE", ExitCheck.country("de"))
        assertEquals("", ExitCheck.country("Germany"))
        assertEquals("Frankfurt am Main", ExitCheck.city(" Frankfurt am Main "))
        assertEquals("", ExitCheck.city("<b>x</b>"))
    }
}
