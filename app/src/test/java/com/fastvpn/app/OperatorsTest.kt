package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorsTest {
    @Test
    fun iranianOperatorsByAsnAndName() {
        assertEquals(Operators.Iran.IRANCELL, Operators.iranian(44244, ""))
        assertEquals(Operators.Iran.MCI, Operators.iranian(0, "Mobile Communication Company of Iran PLC"))
        assertEquals(Operators.Iran.TCI, Operators.iranian(0, "Iran Telecommunication Company PJS"))
        assertEquals(Operators.Iran.TCI, Operators.iranian(0, "TCI"))
        assertEquals(Operators.Iran.RIGHTEL, Operators.iranian(57218, "whatever"))
        assertEquals(Operators.Iran.SHATEL, Operators.iranian(0, "Aria Shatel PJSC"))
        assertEquals(Operators.Iran.PARSONLINE, Operators.iranian(0, "Pars Online PJS"))
        assertNull(Operators.iranian(13335, "Cloudflare, Inc."))
    }

    @Test
    fun iranShowsOperatorElsewhereTheNetwork() {
        assertEquals(Operators.Name.Known(Operators.Iran.IRANCELL), Operators.name("IR", 44244, "Iran Cell Service and Communication Company"))
        assertEquals(Operators.Name.Raw("Some Local ISP"), Operators.name("IR", 1, "Some Local ISP Co."))
        assertEquals(Operators.Name.Raw("Hetzner Online"), Operators.name("DE", 24940, "Hetzner Online GmbH"))
        assertEquals(Operators.Name.Raw("Cloudflare"), Operators.name("US", 13335, "Cloudflare, Inc."))
        assertEquals(Operators.Name.None, Operators.name("SE", 0, ""))
        // A German server of a network that also has "arvan" in its name is
        // not turned into an Iranian operator.
        assertTrue(Operators.name("DE", 0, "Darvan Hosting") is Operators.Name.Raw)
    }

    @Test
    fun iranByNetworkWhenNoCountry() {
        assertTrue(Operators.isIran("", 197207, ""))
        assertTrue(Operators.isIran("ir", 0, ""))
        assertFalse(Operators.isIran("DE", 197207, ""))
    }

    @Test
    fun tidyCutsAtAWord() {
        assertEquals("AS Name Removed", Operators.tidy("AS123 AS Name Removed LLC"))
        val long = Operators.tidy("A very long network name that goes on and on beyond forty characters")
        assertTrue(long.length <= 40 && !long.endsWith(" "))
    }
}
