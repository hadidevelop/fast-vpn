package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExitParseTest {
    @Test
    fun cloudflareTrace() {
        val e = ExitParse.trace("fl=1\nh=1.1.1.1\nip=104.28.201.162\nts=1\nvisit_scheme=https\nloc=US\nwarp=on\n")
        assertEquals(ExitInfo("104.28.201.162", "US", ""), e)
        assertEquals("", ExitParse.trace("ip=2a09:bac1::1\nloc=T1\n")?.country)
        assertNull(ExitParse.trace("<html>blocked</html>"))
    }

    @Test
    fun jsonSources() {
        val sb = """{"region":"Leinster","city":"Dublin","ip":"34.248.143.213","country":"Ireland","timezone":"Europe\/Dublin","country_code":"IE"}"""
        assertEquals(ExitInfo("34.248.143.213", "IE", "Dublin"), ExitParse.json(sb))
        val info = "{\n  \"ip\": \"34.248.143.213\",\n  \"city\": \"Dublin\",\n  \"country\": \"IE\"\n}"
        assertEquals(ExitInfo("34.248.143.213", "IE", "Dublin"), ExitParse.json(info))
        assertNull(ExitParse.json("""{"ip":"8.8.8.8","success":false}"""))
        assertEquals("Zürich", ExitParse.json("""{"ip":"5.6.7.8","country_code":"CH","city":"Z\u00fcrich"}""")?.city)
    }

    @Test
    fun refusesWhatIsNotAPublicAddress() {
        for (ip in listOf("10.1.2.3", "192.168.0.1", "172.19.0.1", "100.64.0.1", "127.0.0.1", "fd00::1", "fe80::1", "", "1.2.3")) {
            assertNull(ip, ExitParse.trace("ip=$ip\nloc=US\n"))
        }
        assertEquals("1.2.3.4", ExitParse.trace("ip=::ffff:1.2.3.4\n")?.ip)
    }

    @Test
    fun pickedByUrl() {
        assertEquals("9.9.9.9", ExitParse.parse("https://1.1.1.1/cdn-cgi/trace", "ip=9.9.9.9\nloc=CH")?.ip)
        assertEquals("9.9.9.9", ExitParse.parse("https://ipinfo.io/json", """{"ip":"9.9.9.9"}""")?.ip)
    }
}
