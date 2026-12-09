package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChainTest {
    @Test
    fun firefoxIsNeverInAChain() {
        assertFalse(ConnectionMode.FIREFOX in ChainRules.inners)
        assertTrue(ChainRules.outers(ConnectionMode.FIREFOX).isEmpty())
        // No outer hop is named after Firefox.
        assertTrue(ChainOuter.entries.none { it.wire.contains("firefox") || it.name.contains("FIREFOX") })
        for (m in ConnectionMode.entries) {
            for (o in ChainRules.outers(m)) assertTrue("$m through $o", m in ChainRules.inners)
        }
    }

    @Test
    fun matrix() {
        assertTrue(ChainRules.ok(ConnectionMode.XRAY, ChainOuter.MASQUE))
        assertTrue(ChainRules.ok(ConnectionMode.XRAY, ChainOuter.TOR))
        assertTrue(ChainRules.ok(ConnectionMode.TOR, ChainOuter.WARP))
        assertFalse(ChainRules.ok(ConnectionMode.TOR, ChainOuter.TOR))
        assertFalse(ChainRules.ok(ConnectionMode.PSIPHON, ChainOuter.PSIPHON))
        assertFalse(ChainRules.ok(ConnectionMode.WARP, ChainOuter.MASQUE))
    }

    @Test
    fun activeChainOnlyForItsMode() {
        val s = SettingsSnapshot(mode = ConnectionMode.XRAY, chainOn = true, chainInner = ConnectionMode.XRAY, chainOuter = ChainOuter.WARP)
        assertEquals(ChainOuter.WARP, s.activeChain)
        assertNull(s.copy(mode = ConnectionMode.FIREFOX).activeChain)
        assertNull(s.copy(chainOn = false).activeChain)
        assertNull(s.copy(mode = ConnectionMode.TOR, chainInner = ConnectionMode.TOR, chainOuter = ChainOuter.PSIPHON).activeChain)
    }
}
