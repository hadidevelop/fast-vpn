package com.fastvpn.app

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLogicTest {
    private val assets = setOf(
        "FastVPN-3.6.0-arm64-v8a.apk",
        "FastVPN-3.6.0-armeabi-v7a.apk",
        "FastVPN-3.6.0-x86_64.apk",
        "FastVPN-3.6.0-universal.apk",
        "FastVPN-3.6.0-SHA256SUMS.txt",
    )

    @Test
    fun picksThePhonesAbi() {
        // A Galaxy A04s: arm64 first.
        assertEquals("FastVPN-3.6.0-arm64-v8a.apk", UpdateLogic.pickApk("3.6.0", listOf("arm64-v8a", "armeabi-v7a", "armeabi"), assets))
        // A 32-bit phone.
        assertEquals("FastVPN-3.6.0-armeabi-v7a.apk", UpdateLogic.pickApk("3.6.0", listOf("armeabi-v7a", "armeabi"), assets))
        // An emulator whose first ABI has no APK: the next one it runs.
        assertEquals("FastVPN-3.6.0-x86_64.apk", UpdateLogic.pickApk("3.6.0", listOf("x86", "x86_64"), assets))
        // Nothing for the ABI: the universal APK.
        assertEquals("FastVPN-3.6.0-universal.apk", UpdateLogic.pickApk("3.6.0", listOf("riscv64"), assets))
        assertNull(UpdateLogic.pickApk("3.6.0", listOf("riscv64"), setOf("FastVPN-3.6.0-arm64-v8a.apk")))
        assertEquals("FastVPN-3.6.0-SHA256SUMS.txt", UpdateLogic.sumsName("3.6.0"))
    }

    @Test
    fun readsSha256Sums() {
        val h1 = "a".repeat(64)
        val h2 = "0123456789ABCDEF".repeat(4)
        val sums = "\uFEFF$h1  FastVPN-3.6.0-universal.apk\r\n$h2 *dist/FastVPN-3.6.0-arm64-v8a.apk\r\n\r\n"
        assertEquals(h1, UpdateLogic.checksumFor(sums, "FastVPN-3.6.0-universal.apk"))
        assertEquals(h2.lowercase(), UpdateLogic.checksumFor(sums, "FastVPN-3.6.0-arm64-v8a.apk"))
        assertNull(UpdateLogic.checksumFor(sums, "FastVPN-3.6.0-x86_64.apk"))
        assertNull(UpdateLogic.checksumFor("abc  FastVPN-3.6.0-universal.apk", "FastVPN-3.6.0-universal.apk"))
        // A name that only ends like ours is not ours.
        assertNull(UpdateLogic.checksumFor("$h1  XFastVPN-3.6.0-universal.apk", "FastVPN-3.6.0-universal.apk"))
    }

    @Test
    fun readsContentRange() {
        assertEquals(100L to 1000L, UpdateLogic.parseContentRange("bytes 100-999/1000"))
        assertEquals(0L to -1L, UpdateLogic.parseContentRange("bytes 0-9/*"))
        assertNull(UpdateLogic.parseContentRange(null))
        assertNull(UpdateLogic.parseContentRange("bytes */1000"))
    }

    @Test
    fun backsOff() {
        assertEquals(0L, UpdateLogic.backoffMs(0))
        assertEquals(2_000L, UpdateLogic.backoffMs(1))
        assertEquals(16_000L, UpdateLogic.backoffMs(4))
        assertEquals(30_000L, UpdateLogic.backoffMs(9))
        assertTrue(UpdateLogic.spaceNeeded(100, 40) >= 160)
    }

    @Test
    fun comparesVersions() {
        assertTrue(UpdateLogic.compareVersions("3.10.0", "3.9.1") > 0)
        assertTrue(UpdateLogic.compareVersions("v3.7.0", "3.6.0") > 0)
        assertEquals(0, UpdateLogic.compareVersions("3.7.0-beta", "3.7.0"))
    }

    @Test
    fun namesEveryFailure() {
        assertEquals(R.string.update_err_incompatible, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE))
        assertEquals(R.string.update_err_storage, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_STORAGE))
        assertEquals(R.string.update_err_conflict, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertEquals(R.string.update_err_blocked, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_BLOCKED))
        assertEquals(R.string.update_err_invalid, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_INVALID))
        assertEquals(R.string.update_err_aborted, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(R.string.update_err_timeout, UpdateLogic.statusMessage(8))
        assertEquals(R.string.update_err_install, UpdateLogic.statusMessage(PackageInstaller.STATUS_FAILURE))
        assertTrue(UpdateLogic.dropsDownload(PackageInstaller.STATUS_FAILURE_INVALID))
    }

    @Test
    fun announceOncePerVersion() {
        org.junit.Assert.assertTrue(UpdateLogic.shouldAnnounce("", "3.9.1"))
        org.junit.Assert.assertFalse(UpdateLogic.shouldAnnounce("3.9.1", "3.9.1"))
        org.junit.Assert.assertFalse(UpdateLogic.shouldAnnounce("3.9.2", "3.9.1"))
        org.junit.Assert.assertTrue(UpdateLogic.shouldAnnounce("3.9.1", "3.10.0"))
        org.junit.Assert.assertFalse(UpdateLogic.shouldAnnounce("", ""))
    }

    @Test
    fun tokensCompare() {
        org.junit.Assert.assertTrue(UpdateLogic.sameToken("ab12", "ab12"))
        org.junit.Assert.assertFalse(UpdateLogic.sameToken("ab12", "ab13"))
        org.junit.Assert.assertFalse(UpdateLogic.sameToken("", ""))
        org.junit.Assert.assertFalse(UpdateLogic.sameToken("ab12", ""))
    }
}
