package com.fastvpn.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

// One release on GitHub, with the APK chosen for this phone.
data class UpdateRelease(
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sumsUrl: String,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: UpdateRelease) : UpdateState
    data class Downloading(val release: UpdateRelease, val done: Long, val total: Long) : UpdateState
    data class Verifying(val release: UpdateRelease) : UpdateState

    // Downloaded and verified; waits for a tap (the VPN is on, or a check
    // started by hand).
    data class Ready(val release: UpdateRelease) : UpdateState

    // Android needs "Install unknown apps" allowed for this app once.
    data class NeedsPermission(val release: UpdateRelease) : UpdateState
    data class Installing(val release: UpdateRelease) : UpdateState

    // Android asks the user to confirm; the confirmation could not be shown
    // by itself (the app was in the background), so a tap opens it.
    data class NeedsConfirm(val release: UpdateRelease, val confirm: Intent) : UpdateState
    data class Failed(val messageRes: Int, val detail: String = "") : UpdateState
}

// The in-app updater: checks GitHub's latest release, downloads the APK for
// this phone's ABI over HTTPS, checks it against the release's SHA256SUMS
// and against the signing certificate of the installed app and the pinned
// release certificate, then installs it with PackageInstaller.
object Updater {
    private const val LATEST_URL = "https://api.github.com/repos/hadidevelop/fast-vpn/releases/latest"
    private const val USER_AGENT = "FastVPN-Android-Updater"

    // SHA-256 of the release signing certificate (hex, no colons).
    private const val PINNED_CERT_SHA256 = "9BFDF0D8CB8B3CBABBE716E4C20FF33EA0D8FAA62A8C9484318F9C7DA1771867"

    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val MAX_APK_BYTES = 400L * 1024 * 1024
    private const val PREFS = "updater"
    const val ACTION_INSTALL_STATUS = "com.fastvpn.app.UPDATE_INSTALL_STATUS"
    private const val EXTRA_VERSION = "com.fastvpn.app.extra.UPDATE_VERSION"

    private val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private lateinit var prefs: SharedPreferences

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state

    private val _autoUpdate = MutableStateFlow(true)
    val autoUpdate: StateFlow<Boolean> = _autoUpdate

    // The verified APK waiting to be installed.
    @Volatile
    private var verified: Pair<UpdateRelease, File>? = null

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _autoUpdate.value = prefs.getBoolean("auto", true)
    }

    fun setAutoUpdate(context: Context, on: Boolean) {
        init(context)
        prefs.edit().putBoolean("auto", on).apply()
        _autoUpdate.value = on
    }

    // At app start: checks at most every six hours, with auto-update on.
    fun onAppStart(context: Context) {
        init(context)
        if (!_autoUpdate.value) return
        val last = prefs.getLong("last_check", 0L)
        val now = System.currentTimeMillis()
        if (now - last in 0 until CHECK_INTERVAL_MS) return
        check(context, manual = false)
    }

    // The "Check for updates" row; also the auto check.
    fun check(context: Context, manual: Boolean = true) {
        init(context)
        val app = context.applicationContext
        synchronized(this) {
            if (job?.isActive == true) return
            job = scope.launch { checkNow(app, manual) }
        }
    }

    // Download and install a release that was found (the button on Available,
    // or a retry after the permission was given).
    fun install(context: Context) {
        init(context)
        val app = context.applicationContext
        synchronized(this) {
            if (job?.isActive == true) return
            val ready = verified
            val st = _state.value
            job = scope.launch {
                try {
                    if (ready != null && ready.second.exists()) {
                        commit(app, ready.first, ready.second)
                    } else {
                        val release = when (st) {
                            is UpdateState.Available -> st.release
                            is UpdateState.Ready -> st.release
                            is UpdateState.NeedsPermission -> st.release
                            is UpdateState.NeedsConfirm -> st.release
                            else -> null
                        } ?: return@launch checkNow(app, manual = true)
                        val file = download(app, release)
                        commit(app, release, file)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: UpdateException) {
                    _state.value = UpdateState.Failed(e.messageRes, e.message.orEmpty())
                } catch (e: Exception) {
                    _state.value = UpdateState.Failed(R.string.update_err_network, e.message.orEmpty())
                }
            }
        }
    }

    // Opens Android's confirmation that could not open by itself.
    fun confirm(context: Context) {
        val st = _state.value as? UpdateState.NeedsConfirm ?: return
        runCatching { context.startActivity(Intent(st.confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { _state.value = UpdateState.Failed(R.string.update_err_install, it.message.orEmpty()) }
    }

    // Android's "Install unknown apps" page for this app.
    fun openInstallPermission(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    private class UpdateException(val messageRes: Int, detail: String = "") : IOException(detail)

    private suspend fun checkNow(app: Context, manual: Boolean) {
        _state.value = UpdateState.Checking
        try {
            val release = latest()
            prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
            if (release == null) {
                _state.value = UpdateState.UpToDate
                return
            }
            _state.value = UpdateState.Available(release)
            if (manual || !_autoUpdate.value) return
            val file = download(app, release)
            // Installing replaces the app and ends the VPN for a moment; while
            // it is on, the update waits for a tap in Settings.
            if (VpnState.isActive) {
                _state.value = UpdateState.Ready(release)
                return
            }
            commit(app, release, file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            _state.value = if (manual) UpdateState.Failed(e.messageRes, e.message.orEmpty()) else UpdateState.Idle
        } catch (e: Exception) {
            // An automatic check that cannot reach GitHub says nothing.
            _state.value = if (manual) UpdateState.Failed(R.string.update_err_network, e.message.orEmpty()) else UpdateState.Idle
        }
    }

    // The latest release when it is newer than this app, with its APK; null
    // when this app is up to date.
    private suspend fun latest(): UpdateRelease? = withContext(Dispatchers.IO) {
        val j = JSONObject(httpsText(LATEST_URL))
        if (j.optBoolean("draft") || j.optBoolean("prerelease")) return@withContext null
        val tag = j.optString("tag_name").trim()
        val version = tag.removePrefix("v").removePrefix("V")
        if (version.isEmpty()) throw UpdateException(R.string.update_err_bad_release, "no tag")
        if (compareVersions(version, BuildConfig.VERSION_NAME) <= 0) return@withContext null
        val assets = j.optJSONArray("assets") ?: throw UpdateException(R.string.update_err_bad_release, "no assets")
        val byName = HashMap<String, JSONObject>()
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            byName[a.optString("name")] = a
        }
        val abi = Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it in abis }
        val apk = abi?.let { byName["FastVPN-$version-$it.apk"] } ?: byName["FastVPN-$version-universal.apk"]
            ?: throw UpdateException(R.string.update_err_bad_release, "no APK for this phone")
        val sums = byName["FastVPN-$version-SHA256SUMS.txt"]
            ?: throw UpdateException(R.string.update_err_bad_release, "no SHA256SUMS")
        val apkUrl = apk.optString("browser_download_url")
        val sumsUrl = sums.optString("browser_download_url")
        if (!apkUrl.startsWith("https://") || !sumsUrl.startsWith("https://")) {
            throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        }
        UpdateRelease(version, apk.optString("name"), apkUrl, apk.optLong("size"), sumsUrl)
    }

    // "3.10.0" > "3.9.1"; a suffix such as "-beta" is ignored.
    internal fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("v").split('-', '+')[0].split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    private fun open(url: String): HttpsURLConnection {
        val u = URL(url)
        if (u.protocol != "https") throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        val c = u.openConnection() as? HttpsURLConnection
            ?: throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", USER_AGENT)
        return c
    }

    // Follows GitHub's redirects (to its download host) itself, so that every
    // hop is checked to be HTTPS.
    private fun connect(url: String, accept: String): HttpsURLConnection {
        var next = url
        repeat(6) {
            val c = open(next)
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", accept)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrEmpty()) throw UpdateException(R.string.update_err_network, "HTTP $code")
                next = URL(URL(next), loc).toString()
                return@repeat
            }
            if (code != HttpURLConnection.HTTP_OK) {
                c.disconnect()
                throw UpdateException(R.string.update_err_network, "HTTP $code")
            }
            return c
        }
        throw UpdateException(R.string.update_err_network, "too many redirects")
    }

    private fun httpsText(url: String, accept: String = "application/vnd.github+json"): String {
        val c = connect(url, accept)
        try {
            return c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    private fun updateDir(app: Context) = File(app.cacheDir, "updates").apply { mkdirs() }

    // Downloads the APK, checks its SHA-256 against SHA256SUMS and its
    // signer against the installed app and the pinned certificate.
    private suspend fun download(app: Context, release: UpdateRelease): File = withContext(Dispatchers.IO) {
        val dir = updateDir(app)
        dir.listFiles()?.forEach { if (it.name != release.apkName) it.delete() }

        val sums = httpsText(release.sumsUrl, "application/octet-stream")
        val expected = sums.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                if (parts.size != 2) return@mapNotNull null
                val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
                if (name == release.apkName) parts[0].lowercase(Locale.US) else null
            }
            .firstOrNull()
            ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
            ?: throw UpdateException(R.string.update_err_checksum, "no checksum for ${release.apkName}")

        val file = File(dir, release.apkName)
        val part = File(dir, release.apkName + ".part")
        part.delete()
        val c = connect(release.apkUrl, "application/octet-stream")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val total = c.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
            if (total > MAX_APK_BYTES) throw UpdateException(R.string.update_err_bad_release, "too large")
            _state.value = UpdateState.Downloading(release, 0, total)
            var done = 0L
            var shown = 0L
            c.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        if (done > MAX_APK_BYTES) throw UpdateException(R.string.update_err_bad_release, "too large")
                        if (done - shown >= 256 * 1024) {
                            shown = done
                            _state.value = UpdateState.Downloading(release, done, total)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            c.disconnect()
        }

        _state.value = UpdateState.Verifying(release)
        val actual = hex(digest.digest()).lowercase(Locale.US)
        if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
            part.delete()
            throw UpdateException(R.string.update_err_checksum)
        }
        file.delete()
        if (!part.renameTo(file)) {
            part.delete()
            throw UpdateException(R.string.update_err_network, "cannot save the download")
        }
        try {
            verifyApk(app, file)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        verified = release to file
        file
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

    private fun certDigests(signatures: Array<out android.content.pm.Signature>?): Set<String> {
        if (signatures.isNullOrEmpty()) return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { hex(md.digest(it.toByteArray())) }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        if (Build.VERSION.SDK_INT >= 28) {
            val si = info.signingInfo
            if (si != null) return certDigests(si.apkContentsSigners)
        }
        return certDigests(info.signatures)
    }

    @Suppress("DEPRECATION")
    private fun archiveSigners(pm: PackageManager, path: String): Pair<Set<String>, PackageInfo?> {
        if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
            val s = signers(info)
            if (s.isNotEmpty()) return s to info
        }
        val info = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)
        return certDigests(info?.signatures) to info
    }

    @Suppress("DEPRECATION")
    private fun installedSigners(app: Context): Set<String> {
        val pm = app.packageManager
        val info = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES)
        }
        return signers(info)
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(app: Context): Long {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    // The APK must be this app, newer, and signed by exactly the installed
    // app's certificate, which must be the pinned release certificate.
    @Suppress("DEPRECATION")
    private fun verifyApk(app: Context, file: File) {
        val (apkCerts, info) = archiveSigners(app.packageManager, file.absolutePath)
        if (info == null || info.packageName != app.packageName) {
            throw UpdateException(R.string.update_err_signature, "not this app")
        }
        val apkCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (apkCode <= installedVersionCode(app)) {
            throw UpdateException(R.string.update_err_bad_release, "not newer")
        }
        val mine = installedSigners(app)
        val pinned = setOf(PINNED_CERT_SHA256.uppercase(Locale.US))
        if (apkCerts.isEmpty() || apkCerts != mine || apkCerts != pinned) {
            throw UpdateException(R.string.update_err_signature)
        }
    }

    private suspend fun commit(app: Context, release: UpdateRelease, file: File) = withContext(Dispatchers.IO) {
        if (!canInstall(app)) {
            _state.value = UpdateState.NeedsPermission(release)
            return@withContext
        }
        // Checked again just before installing: the file sat in the cache.
        verifyApk(app, file)
        _state.value = UpdateState.Installing(release)
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        params.setSize(file.length())
        if (Build.VERSION.SDK_INT >= 31) {
            // Silent once this app installed the current version itself.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val intent = Intent(app, UpdateReceiver::class.java)
                    .setAction(ACTION_INSTALL_STATUS)
                    .setPackage(app.packageName)
                    .putExtra(EXTRA_VERSION, release.version)
                // The installer adds the status extras, so it must be mutable;
                // it is explicit (our own receiver), as Android 14 requires.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(app, id, intent, flags)
                session.commit(pi.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw UpdateException(R.string.update_err_install, e.message.orEmpty())
        }
    }

    // From UpdateReceiver: what the installer says about the session.
    internal fun onInstallStatus(context: Context, intent: Intent) {
        init(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val release = verified?.first ?: (_state.value as? UpdateState.Installing)?.release
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    _state.value = UpdateState.Failed(R.string.update_err_install)
                    return
                }
                if (release != null) _state.value = UpdateState.NeedsConfirm(release, confirm)
                // Shown at once when the app is in front; otherwise Android
                // blocks it and the Settings row opens it with a tap.
                runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Usually not seen: installing this app ends its process.
                verified?.second?.delete()
                verified = null
                _state.value = UpdateState.UpToDate
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // The user said no: the download stays for another try.
                _state.value = if (release != null) UpdateState.Ready(release) else UpdateState.Idle
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                _state.value = UpdateState.Failed(R.string.update_err_install, msg)
            }
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Updater.ACTION_INSTALL_STATUS) Updater.onInstallStatus(context, intent)
    }
}
