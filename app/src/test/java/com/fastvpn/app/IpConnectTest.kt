package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Test

class IpConnectTest {
    @Test
    fun kinds() {
        assertEquals(IpConnect.Kind.MASQUE, IpConnect.parse("162.159.198.2").kind)
        assertEquals("162.159.198.2:443", IpConnect.parse("162.159.198.2").endpoint)
        assertEquals(IpConnect.Kind.WARP, IpConnect.parse("188.114.97.3").kind)
        assertEquals("188.114.97.3:2408", IpConnect.parse("188.114.97.3").endpoint)
        assertEquals("162.159.192.5:500", IpConnect.parse("162.159.192.5:500").endpoint)
        assertEquals(IpConnect.Kind.CDN, IpConnect.parse("104.16.1.1").kind)
        assertEquals(0, IpConnect.parse("104.16.1.1").port)
        assertEquals(IpConnect.Kind.MASQUE, IpConnect.parse("2606:4700:103::2").kind)
        assertEquals("[2606:4700:103::2]:443", IpConnect.parse("2606:4700:103::2").endpoint)
        assertEquals(IpConnect.Kind.WARP, IpConnect.parse("[2606:4700:d0::a29f:c007]:2408").kind)
        assertEquals(IpConnect.Kind.BAD, IpConnect.parse("example.com").kind)
        assertEquals(IpConnect.Kind.BAD, IpConnect.parse("300.1.1.1").kind)
        assertEquals(IpConnect.Kind.BAD, IpConnect.parse("").kind)
    }
}

class AetherLinkTest {
    @Test
    fun masqueWithPsiphon() {
        val a = AetherLink.parse("aether://[2606:4700:103::ac41:fb0f]:443?protocol=masque&scan=ironclad&ip=v6&transport=h2&sni=chatgpt.com&psiphon=chain&psiphon_mode=auto#Aether-Psiphon")!!
        assertEquals(ConnectionMode.MASQUE, a.mode)
        assertEquals("[2606:4700:103::ac41:fb0f]:443", a.endpoint)
        assertEquals("chatgpt.com", a.sni)
        assertEquals(MasqueTransport.H2, a.transport)
        assertEquals(true, a.psiphonChain)
    }

    @Test
    fun noAddress() {
        val a = AetherLink.parse("aether://?protocol=masque&scan=balanced&ip=v4&transport=h2&sni=chatgpt.com#Aether")!!
        assertEquals("", a.endpoint)
        assertEquals(false, a.psiphonChain)
        assertEquals(null, AetherLink.parse("vless://x@y:1"))
        assertEquals(null, AetherLink.parse("aether://?protocol=tor"))
    }
}
