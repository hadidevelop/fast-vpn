package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubsTest {
    @Test
    fun httpsOnly() {
        assertTrue(SubUrl.valid("https://raw.githubusercontent.com/a/b/main/sub.txt"))
        assertFalse(SubUrl.valid("http://example.com/sub"))
        assertFalse(SubUrl.valid("file:///sdcard/x"))
        assertFalse(SubUrl.valid("https://"))
        assertFalse(SubUrl.valid("https://exa mple.com/x"))
        assertFalse(SubUrl.valid("javascript:alert(1)"))
    }

    @Test
    fun publicSubsAreHttps() {
        assertTrue(Config.PUBLIC_SUBS.size in 3..5)
        Config.PUBLIC_SUBS.forEach { assertTrue(it.url, SubUrl.valid(it.url)) }
        assertEquals(Config.PUBLIC_SUBS.size, Config.PUBLIC_SUBS.map { it.id }.toSet().size)
    }

    @Test
    fun allSubsListsOnlyWhatIsOn() {
        val s = SettingsSnapshot(xraySubs = listOf("https://a.example/s"), publicSubs = setOf(Config.PUBLIC_SUBS[2].id))
        assertEquals(listOf("https://a.example/s", Config.PUBLIC_SUBS[2].url), s.allSubs)
        assertEquals(emptyList<String>(), SettingsSnapshot().allSubs)
    }

    @Test
    fun dedupeAndCap() {
        fun c(l: String) = XrayConfig(l, l)
        val a = listOf(c("vless://id@h:1?x=1#one"), c("vless://id@h:1?x=1#two"), c("""{"protocol":"vless","tag":"#"}"""))
        val b = listOf(c("trojan://p@h:2#t"), c("vless://id@h:1?x=1"))
        val m = XrayDedup.merge(listOf(a, b), 400)
        assertEquals(listOf("vless://id@h:1?x=1#one", """{"protocol":"vless","tag":"#"}""", "trojan://p@h:2#t"), m.map { it.link })
        val many = (1..1000).map { c("trojan://p@h:$it") }
        assertEquals(400, XrayDedup.merge(listOf(many), 400).size)
    }

    @Test
    fun dedupNormalizesLinks() {
        val a = "vless://id@Server.Example.COM:443?type=ws&security=tls&sni=a.com#One"
        val b = "VLESS://id@server.example.com:443?security=tls&sni=a.com&type=ws&fp=#Two"
        assertEquals(XrayDedup.key(a), XrayDedup.key(b))
        // A different server or port stays apart.
        assertTrue(XrayDedup.key(a) != XrayDedup.key("vless://id@server.example.com:8443?type=ws&security=tls&sni=a.com"))
        // The user part (the id) keeps its case.
        assertTrue(XrayDedup.key("trojan://PassWord@h:1") != XrayDedup.key("trojan://password@h:1"))
        assertEquals("vmess://abc", XrayDedup.key("vmess://abc#name"))
    }
}
