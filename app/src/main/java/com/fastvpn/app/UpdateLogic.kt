package com.fastvpn.app

import android.content.pm.PackageInstaller
import java.util.Locale

// The updater's decisions that need no Android: kept apart so they are
// unit-tested (app/src/test).
object UpdateLogic {
    val ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    // "3.10.0" > "3.9.1"; a suffix such as "-beta" is ignored.
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("v").split('-', '+')[0].split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    // The release's APK for this phone: the first of the phone's ABIs (in
    // its order of preference) the release has, else the universal APK.
    // Asset names are "FastVPN-3.6.0-arm64-v8a.apk", "...-universal.apk".
    fun pickApk(version: String, phoneAbis: List<String>, assets: Set<String>): String? {
        for (abi in phoneAbis) {
            if (abi !in ABIS) continue
            val name = "FastVPN-$version-$abi.apk"
            if (name in assets) return name
        }
        return "FastVPN-$version-universal.apk".takeIf { it in assets }
    }

    fun sumsName(version: String) = "FastVPN-$version-SHA256SUMS.txt"

    // The SHA-256 (lower-case hex) SHA256SUMS gives for name. Lines are
    // `hash  name` (sha256sum's text mode) or `hash *name` (binary mode);
    // a path before the name, CRLF line ends and a byte-order mark are
    // allowed. Null when the file names it not, or not with 64 hex digits.
    fun checksumFor(sums: String, name: String): String? = sums.removePrefix("\uFEFF").lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val file = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (file == name) parts[0].lowercase(Locale.US) else null
        }
        .firstOrNull()
        ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }

    // A 206's Content-Range, "bytes 100-999/1000": (start, total); total -1
    // when the server gives "*". Null when it cannot be read.
    fun parseContentRange(v: String?): Pair<Long, Long>? {
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").find(v?.trim().orEmpty()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val total = m.groupValues[3].let { if (it == "*") -1L else it.toLongOrNull() ?: return null }
        return start to total
    }

    // How long to wait before download attempt n (0 first): 2, 4, 8, 16,
    // then 30 s.
    fun backoffMs(n: Int): Long = if (n <= 0) 0L else minOf(30_000L, 1_000L shl minOf(n, 5))

    // Room needed to finish: the rest of the download, and the whole APK
    // again for the installer's copy, with a margin.
    fun spaceNeeded(total: Long, have: Long): Long = (total - have).coerceAtLeast(0) + total + 16L * 1024 * 1024

    // What a PackageInstaller status means to the user.
    fun statusMessage(status: Int): Int = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.update_err_blocked
        PackageInstaller.STATUS_FAILURE_ABORTED -> R.string.update_err_aborted
        PackageInstaller.STATUS_FAILURE_INVALID -> R.string.update_err_invalid
        PackageInstaller.STATUS_FAILURE_CONFLICT -> R.string.update_err_conflict
        PackageInstaller.STATUS_FAILURE_STORAGE -> R.string.update_err_storage
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> R.string.update_err_incompatible
        STATUS_FAILURE_TIMEOUT -> R.string.update_err_timeout
        else -> R.string.update_err_install
    }

    // PackageInstaller.STATUS_FAILURE_TIMEOUT (Android 14); spelled out so
    // older compile targets need not know it.
    const val STATUS_FAILURE_TIMEOUT = 8

    // Whether the downloaded file is bad and must be fetched again.
    fun dropsDownload(status: Int): Boolean = status == PackageInstaller.STATUS_FAILURE_INVALID

    // Whether "new version" should be posted for version, given the one last
    // announced: once per version, never again for an older or the same one.
    fun shouldAnnounce(announced: String, version: String): Boolean =
        version.isNotBlank() && (announced.isBlank() || compareVersions(version, announced) > 0)

    // Compares two tokens in constant time; empty never matches.
    fun sameToken(want: String, got: String): Boolean =
        want.isNotEmpty() && got.isNotEmpty() &&
            java.security.MessageDigest.isEqual(want.toByteArray(Charsets.UTF_8), got.toByteArray(Charsets.UTF_8))
}
