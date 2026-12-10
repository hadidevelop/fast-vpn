package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SuggestTest {
    private val all = Suggest.Can(xray = true, psiphon = true, tor = true, firefoxAccount = false)
    private val withConfigs = SettingsSnapshot(xrayConfigs = listOf(XrayConfig("vless://x@h:443", "x")))

    @Test
    fun masqueFailedOffersXrayWhenThereAreConfigs() {
        assertEquals(ConnectionMode.XRAY, Suggest.next(ConnectionMode.MASQUE, emptySet(), withConfigs, all))
    }

    @Test
    fun masqueFailedWithoutConfigsOffersPsiphon() {
        assertEquals(ConnectionMode.PSIPHON, Suggest.next(ConnectionMode.MASQUE, emptySet(), SettingsSnapshot(), all))
    }

    @Test
    fun warpFailedOffersMasque() {
        assertEquals(ConnectionMode.MASQUE, Suggest.next(ConnectionMode.WARP, emptySet(), SettingsSnapshot(), all))
    }

    @Test
    fun whatFailedOnThisNetworkIsSkipped() {
        val tried = setOf(ConnectionMode.MASQUE, ConnectionMode.XRAY)
        assertEquals(ConnectionMode.PSIPHON, Suggest.next(ConnectionMode.XRAY, tried, withConfigs, all))
    }

    @Test
    fun autoFailedOffersFirefoxThenDirect() {
        assertEquals(ConnectionMode.DIRECT, Suggest.next(ConnectionMode.AUTO, emptySet(), SettingsSnapshot(), all))
        assertEquals(ConnectionMode.FIREFOX, Suggest.next(ConnectionMode.AUTO, emptySet(), SettingsSnapshot(), all.copy(firefoxAccount = true)))
        assertNull(Suggest.next(ConnectionMode.AUTO, setOf(ConnectionMode.DIRECT), SettingsSnapshot(), all))
    }

    @Test
    fun nothingFailedNothingOffered() {
        assertNull(Suggest.next(null, emptySet(), SettingsSnapshot(), all))
    }
}
