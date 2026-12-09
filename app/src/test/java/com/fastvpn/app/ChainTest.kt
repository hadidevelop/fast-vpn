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

    @Test
    fun udpOnlyThroughIpTunnels() {
        assertTrue(ChainRules.carriesUdp(ChainOuter.MASQUE))
        assertTrue(ChainRules.carriesUdp(ChainOuter.WARP))
        assertFalse(ChainRules.carriesUdp(ChainOuter.PSIPHON))
        assertFalse(ChainRules.carriesUdp(ChainOuter.TOR))
    }

    @Test
    fun xrayUdpTransports() {
        assertTrue(XrayUdp.usesUdp("vless://id@h.example:443?type=kcp&security=none#a"))
        assertTrue(XrayUdp.usesUdp("vless://id@h.example:443?security=tls&type=quic#a"))
        assertTrue(XrayUdp.usesUdp("vless://id@h.example:443?type=xhttp&alpn=h3&security=tls#a"))
        assertTrue(XrayUdp.usesUdp("vless://id@h.example:443?type=xhttp&alpn=h2%2Ch3&security=tls#a"))
        assertTrue(XrayUdp.usesUdp("hysteria2://pw@h.example:443#a"))
        assertFalse(XrayUdp.usesUdp("vless://id@h.example:443?type=xhttp&alpn=h2&security=tls#a"))
        assertFalse(XrayUdp.usesUdp("vless://id@h.example:443?type=ws&security=tls#a"))
        assertFalse(XrayUdp.usesUdp("trojan://pw@h.example:443?type=grpc#a"))
        assertFalse(XrayUdp.usesUdp("ss://YWVzLTI1Ni1nY206cHc@h.example:8388#a"))
        // vmess: base64 JSON ({"net":"kcp"} and {"net":"ws"}).
        val kcp = "eyJ2IjoiMiIsImFkZCI6ImguZXhhbXBsZSIsInBvcnQiOiI0NDMiLCJuZXQiOiJrY3AifQ=="
        val ws = "eyJ2IjoiMiIsImFkZCI6ImguZXhhbXBsZSIsInBvcnQiOiI0NDMiLCJuZXQiOiJ3cyJ9"
        assertEquals("{\"v\":\"2\",\"add\":\"h.example\",\"port\":\"443\",\"net\":\"kcp\"}", XrayUdp.b64(kcp))
        assertTrue(XrayUdp.usesUdp("vmess://$kcp"))
        assertFalse(XrayUdp.usesUdp("vmess://$ws"))
        // Outbound JSON.
        assertTrue(XrayUdp.usesUdp("""{"protocol":"vless","streamSettings":{"network":"kcp"}}"""))
        assertTrue(XrayUdp.usesUdp("""{"protocol":"vless","streamSettings":{"network":"xhttp","tlsSettings":{"alpn":["h3"]}}}"""))
        assertFalse(XrayUdp.usesUdp("""{"protocol":"vless","streamSettings":{"network":"tcp"}}"""))
    }
}
