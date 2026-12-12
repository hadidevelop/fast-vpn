package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsTunnelTest {
    private val key = "d24293af2ff87db807b61ce39d62c032929f8e92b7201b013b67db2ad164ca3d"

    @Test
    fun resolvers() {
        assertEquals("udp://8.8.8.8:53", DnsTunnel.normalize("8.8.8.8"))
        assertEquals("udp://1.1.1.1:5353", DnsTunnel.normalize("udp://1.1.1.1:5353"))
        assertEquals("udp://[2001:4860:4860::8888]:53", DnsTunnel.normalize("2001:4860:4860::8888"))
        assertEquals("tls://dns.google:853", DnsTunnel.normalize("tls://dns.google"))
        assertEquals("https://dns.google/dns-query", DnsTunnel.normalize("https://dns.google/dns-query"))
        assertNull(DnsTunnel.normalize("dns.google"))
        assertNull(DnsTunnel.normalize("300.1.1.1"))
        assertEquals(
            listOf("udp://2.188.21.130:53", "udp://5.200.200.200:53", "udp://78.157.42.100:53"),
            DnsTunnel.parseMany("2.188.21.130, 5.200.200.200\n78.157.42.100;2.188.21.130 junk"),
        )
        assertEquals("8.8.8.8", DnsTunnel.label("udp://8.8.8.8:53"))
        assertEquals("8.8.8.8:5353", DnsTunnel.label("udp://8.8.8.8:5353"))
    }

    @Test
    fun sortAndFallback() {
        val list = listOf(
            DnsResolver("udp://1.1.1.1:53", ms = -1),
            DnsResolver("udp://2.2.2.2:53", ms = 40, tunnel = TunnelCheck.FAIL),
            DnsResolver("udp://3.3.3.3:53", ms = 90, tunnel = TunnelCheck.OK, tunnelMs = 1200),
            DnsResolver("udp://4.4.4.4:53", ms = 20, tunnel = TunnelCheck.OK, tunnelMs = 1100),
            DnsResolver("udp://5.5.5.5:53", ms = 10),
            DnsResolver("udp://6.6.6.6:53"),
        )
        assertEquals(listOf("4.4.4.4", "3.3.3.3", "5.5.5.5", "2.2.2.2", "6.6.6.6", "1.1.1.1"), DnsTunnel.sorted(list).map { DnsTunnel.label(it.address) })
        assertEquals(listOf("udp://1.1.1.1:53", "udp://4.4.4.4:53", "udp://3.3.3.3:53"), DnsTunnel.fallback(list, "udp://1.1.1.1:53", true))
        assertEquals(listOf("udp://5.5.5.5:53"), DnsTunnel.fallback(list.filter { it.tunnel == TunnelCheck.UNTESTED }, "", false))
        val merged = DnsTunnel.merge(list, listOf(DnsResolver("udp://4.4.4.4:53"), DnsResolver("udp://7.7.7.7:53", ms = 5)))
        assertEquals(TunnelCheck.OK, merged.first { it.address == "udp://4.4.4.4:53" }.tunnel)
        assertEquals(7, merged.size)
    }

    @Test
    fun dnsttLinks() {
        val p = DnsTunnel.parseLink("dnstt://t.example.com?pubkey=$key&user=u&pass=p%20q#My%20server").getOrThrow()
        assertEquals("t.example.com", p.domain)
        assertEquals(key, p.pubkey)
        assertEquals("u", p.user)
        assertEquals("p q", p.pass)
        assertEquals("My server", p.name)
        assertEquals(p, DnsTunnel.parseLink(DnsTunnel.link(p)).getOrThrow())
        val q = DnsTunnel.parseLink("dnstt://${key.uppercase()}@T.Example.com.?resolver=2.188.21.130").getOrThrow()
        assertEquals("t.example.com", q.domain)
        assertEquals("udp://2.188.21.130:53", q.resolver)
        assertFalse(DnsTunnel.parseLink("dnstt://t.example.com?pubkey=abc").isSuccess)
        assertFalse(DnsTunnel.parseLink("dnstt://nodot?pubkey=$key").isSuccess)
    }

    @Test
    fun slipnetLinks() {
        val p = DnsTunnel.parseLink("slipnet://MjJ8ZG5zdHR8bXktZG5zdHR8dC5leGFtcGxlLmNvbXwyLjE4OC4yMS4xMzA6NTM6MHx8fHx8fHxkMjQyOTNhZjJmZjg3ZGI4MDdiNjFjZTM5ZDYyYzAzMjkyOWY4ZTkyYjcyMDFiMDEzYjY3ZGIyYWQxNjRjYTNkfHUxfHAxfHx8fHx8fHx8dWRwfHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8").getOrThrow()
        assertEquals("my-dnstt", p.name)
        assertEquals("t.example.com", p.domain)
        assertEquals(key, p.pubkey)
        assertEquals("u1", p.user)
        assertEquals("p1", p.pass)
        assertEquals("udp://2.188.21.130:53", p.resolver)
        val noiz = DnsTunnel.parseLink("slipnet://MjJ8c2F5ZWRuc3xteS1kbnN0dHx0LmV4YW1wbGUuY29tfDIuMTg4LjIxLjEzMDo1MzowfHx8fHx8fGQyNDI5M2FmMmZmODdkYjgwN2I2MWNlMzlkNjJjMDMyOTI5ZjhlOTJiNzIwMWIwMTNiNjdkYjJhZDE2NGNhM2R8dTF8cDF8fHx8fHx8fHx1ZHB8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHw=")
        assertTrue(noiz.isFailure)
    }

    @Test
    fun dnstLinks() {
        val p = DnsTunnel.parseLink("dnst://eyJ2IjogMSwgInRhZyI6ICJ0dW4xIiwgInRyYW5zcG9ydCI6IHsidHlwZSI6ICJkbnN0dCIsICJkb21haW4iOiAidC5leC5vcmciLCAicHVia2V5IjogImQyNDI5M2FmMmZmODdkYjgwN2I2MWNlMzlkNjJjMDMyOTI5ZjhlOTJiNzIwMWIwMTNiNjdkYjJhZDE2NGNhM2QifSwgImJhY2tlbmQiOiB7InR5cGUiOiAic29ja3MiLCAidXNlciI6ICJhIiwgInBhc3N3b3JkIjogImJcImMifX0").getOrThrow()
        assertEquals("tun1", p.name)
        assertEquals("t.ex.org", p.domain)
        assertEquals("b\"c", p.pass)
        val (list, why) = DnsTunnel.parseLinks("hello\ndnstt://t.example.com?pubkey=$key\nvless://x\ndnstt://bad")
        assertEquals(1, list.size)
        assertTrue(why.isNotEmpty())
    }
}
