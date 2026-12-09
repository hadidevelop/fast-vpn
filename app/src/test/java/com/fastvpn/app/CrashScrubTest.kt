package com.fastvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashScrubTest {
    @Test
    fun removesPersonalData() {
        val s = CrashScrub.scrub(
            "dial tcp 5.200.14.9:443: i/o timeout\n" +
                "user someone@example.com signed in\n" +
                "link vless://0b1f8a5e-1111-2222-3333-444455556666@server.example.com:443?security=reality#name\n" +
                "v6 2a01:4f8:c17:1234::1 and fe80::1%wlan0\n" +
                "token=abcDEF123ghiJKL456mnoPQR789stuVWX0 password: hunter2\n" +
                "uuid 0b1f8a5e-1111-2222-3333-444455556666\n",
        )
        for (leak in listOf("5.200.14.9", "someone@example.com", "server.example.com", "2a01:4f8", "hunter2", "abcDEF123ghiJKL456", "0b1f8a5e")) {
            assertFalse("$leak left in:\n$s", s.contains(leak))
        }
        assertTrue(s.contains("[ip]") && s.contains("[email]") && s.contains("vless://[link]"))
    }

    @Test
    fun keepsStackTraces() {
        val trace = "goroutine 17 [running]:\n" +
            "github.com/armanlife/arman-vpn-client/core/internal/tunstack.(*Stack).run(0x4000123abc)\n" +
            "\t/build/core/internal/tunstack/stack.go:214 +0x1c4\n" +
            "panic: runtime error: index out of range [3] with length 3\n" +
            "at 12:34:56 on 127.0.0.1:9050"
        assertEquals(trace, CrashScrub.scrub(trace))
    }
}
