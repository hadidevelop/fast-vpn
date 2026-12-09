package com.fastvpn.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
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

    // Downloaded and verified; installs when the app goes to the background
    // with the VPN off, or on a tap.
    data class Ready(val release: UpdateRelease) : UpdateState

    // Android needs "Install unknown apps" allowed for this app once.
    data class NeedsPermission(val release: UpdateRelease) : UpdateState
    data class Installing(val release: UpdateRelease) : UpdateState

    // Android asks the user to confirm; the confirmation could not be shown
    // by itself (the app was in the background), so a tap opens it.
    data class NeedsConfirm(val release: UpdateRelease, val confirm: Intent) : UpdateState

    // detail: the raw reason (the installer's status message, an HTTP
    // status); retry: a Retry button helps.
    data class Failed(val messageRes: Int, val detail: String = "", val retry: Boolean = true) : UpdateState
}

// The in-app updater: checks GitHub's latest release, downloads the APK for
// this phone's ABI over HTTPS, checks it against the release's SHA256SUMS
// and against the signing certificate of the installed app and the pinned
// release certificate, then installs it with PackageInstaller.
//
// The download resumes (HTTP Range) after any break, with backoff, from a
// file kept in the app's own storage (not the cache, which Android empties
// when storage runs low). The app is left out of its own VPN, so while the
// VPN is connected the file comes through it, by the core (GET
// /api/mobile/fetch), and directly when that fails; with the VPN off,
// directly. A periodic job checks and downloads in the background; a ready
// update installs when the app leaves the screen with the VPN off, else a
// notification offers it (installing ends the app, and so the VPN). After
// an update that did stop the VPN, PackageReplacedReceiver connects again.
object Updater {
    private const val LATEST_URL = "https://api.github.com/repos/hadidevelop/fast-vpn/releases/latest"
    private const val USER_AGENT = "FastVPN-Android-Updater"

    // SHA-256 of the release signing certificate (hex, no colons).
    private const val PINNED_CERT_SHA256 = "9BFDF0D8CB8B3CBABBE716E4C20FF33EA0D8FAA62A8C9484318F9C7DA1771867"

    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val MAX_APK_BYTES = 400L * 1024 * 1024

    // Attempts in a row that bring no new byte before the download gives up
    // (the next check resumes it).
    private const val MAX_STALLED_ATTEMPTS = 6
    private const val PREFS = "updater"
    const val ACTION_INSTALL_STATUS = "com.fastvpn.app.UPDATE_INSTALL_STATUS"
    const val ACTION_INSTALL_UPDATE = "com.fastvpn.app.INSTALL_UPDATE"
    // "New version X is ready" (the periodic check found it): opens the
    // update row in Settings.
    const val ACTION_SHOW_UPDATE = "com.fastvpn.app.SHOW_UPDATE"
    private const val EXTRA_VERSION = "com.fastvpn.app.extra.UPDATE_VERSION"
    // A one-time token in the notification's intent: MainActivity is
    // exported (it is the launcher), so any app could send it
    // INSTALL_UPDATE or SHOW_UPDATE; only an intent with the token this app
    // put in its own notification is acted on.
    private const val EXTRA_TOKEN = "com.fastvpn.app.extra.UPDATE_TOKEN"
    private const val CHANNEL_ID = "fastvpn_updates"
    private const val NOTIF_ID = 7301
    private const val JOB_ID = 7302
    private const val KEY_RECONNECT = "reconnect_after_update"
    private const val KEY_AVAILABLE = "available_version"
    private const val KEY_ANNOUNCED = "announced_version"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state

    // The newer version the last check found ("" none): a dot on Home's
    // Settings button and a line on the update row.
    private val _availableVersion = MutableStateFlow("")
    val availableVersion: StateFlow<String> = _availableVersion

    // Each tap on the "new version" notification: Settings opens.
    private val _showRequests = MutableStateFlow(0)
    val showRequests: StateFlow<Int> = _showRequests

    fun onShowTapped(context: Context) {
        init(context)
        _showRequests.value += 1
    }

    private val _autoUpdate = MutableStateFlow(true)
    val autoUpdate: StateFlow<Boolean> = _autoUpdate

    // Whether an activity of the app is on screen (ProcessLifecycleOwner).
    @Volatile
    private var foreground = false

    // The verified APK waiting to be installed.
    @Volatile
    private var verified: Pair<UpdateRelease, File>? = null

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _autoUpdate.value = prefs.getBoolean("auto", true)
        _availableVersion.value = prefs.getString(KEY_AVAILABLE, "").orEmpty()
            .takeIf { it.isNotEmpty() && UpdateLogic.compareVersions(it, BuildConfig.VERSION_NAME) > 0 }.orEmpty()
        // The cache folder of older versions.
        runCatching { File(appContext.cacheDir, "updates").deleteRecursively() }
        scope.launch { restoreReady() }
    }

    // From MainActivity: follows the app going to the background, and the
    // VPN going off, to install a ready update then.
    @Synchronized
    fun watch(context: Context) {
        init(context)
        if (watching) return
        watching = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground = true
            }

            override fun onStop(owner: LifecycleOwner) {
                foreground = false
                onAppBackground()
            }
        })
        scope.launch {
            // Transitions only: the first value is the state at start.
            VpnState.state.map { it.status == Status.DISCONNECTED }.distinctUntilChanged().drop(1).collect { off ->
                if (off && !foreground) onAppBackground()
            }
        }
        schedule(appContext, _autoUpdate.value)
    }

    @Volatile
    private var watching = false

    fun setAutoUpdate(context: Context, on: Boolean) {
        init(context)
        prefs.edit().putBoolean("auto", on).apply()
        _autoUpdate.value = on
        schedule(context.applicationContext, on)
    }

    // At app start: checks at most every six hours, with auto-update on.
    fun onAppStart(context: Context) {
        init(context)
        if (!_autoUpdate.value || !due()) return
        check(context, manual = false)
    }

    private fun due(): Boolean {
        val last = prefs.getLong("last_check", 0L)
        val now = System.currentTimeMillis()
        return now - last !in 0 until CHECK_INTERVAL_MS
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
    // Retry after a failure, or a retry after the permission was given).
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
                        val release = releaseOf(st) ?: return@launch checkNow(app, manual = true)
                        // Downloaded apart from the screen (UpdateWorker), so
                        // leaving the app does not stop it; it installs when
                        // done, since the user asked.
                        prefs.edit().putBoolean(KEY_INSTALL_AFTER, true).apply()
                        startDownload(app, release, manual = true)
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

    // Retry after a failure: the same release when it is known, else a
    // fresh check. The download resumes from what it has.
    fun retry(context: Context) {
        init(context)
        if (verified != null || lastRelease != null) install(context) else check(context)
    }

    @Volatile
    private var lastRelease: UpdateRelease? = null

    private fun releaseOf(st: UpdateState): UpdateRelease? = when (st) {
        is UpdateState.Available -> st.release
        is UpdateState.Ready -> st.release
        is UpdateState.NeedsPermission -> st.release
        is UpdateState.NeedsConfirm -> st.release
        is UpdateState.Downloading -> st.release
        else -> lastRelease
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
            val release = latest(app)
            prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
            if (release == null) {
                _state.value = UpdateState.UpToDate
                setAvailable("")
                return
            }
            lastRelease = release
            _state.value = UpdateState.Available(release)
            setAvailable(release.version)
            // Once per version, and only from the periodic check: whoever
            // pressed "Check for updates" is looking at it.
            if (!manual) notifyAvailableOnce(app, release)
            if (manual || !_autoUpdate.value) return
            // The download itself runs apart from the app (UpdateWorker).
            startDownload(app, release, manual = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            // A network trouble in the background says nothing (the next run
            // resumes); anything else (space, signature) is for the user.
            val quiet = !manual && (e.messageRes == R.string.update_err_network || e.messageRes == R.string.update_err_download)
            _state.value = if (quiet) quietFailure() else UpdateState.Failed(e.messageRes, e.message.orEmpty())
        } catch (e: Exception) {
            // An automatic check that cannot reach GitHub says nothing.
            _state.value = if (manual) UpdateState.Failed(R.string.update_err_network, e.message.orEmpty()) else quietFailure()
        }
    }

    // An automatic check's failure: a release already found stays offered
    // (its download resumes next time); nothing found says nothing.
    private fun quietFailure(): UpdateState =
        lastRelease?.let { UpdateState.Available(it) } ?: UpdateState.Idle

    // The ready update, now that nobody looks at the app: with the VPN off it
    // installs (silently where Android allows); with the VPN on a
    // notification offers it, since installing ends the VPN.
    private fun onAppBackground() {
        if (!::prefs.isInitialized || !_autoUpdate.value) return
        if (_state.value !is UpdateState.Ready || verified == null) return
        synchronized(this) {
            if (job?.isActive == true) return
            job = scope.launch { installQuietly() }
        }
    }

    // The body of onAppBackground, for a caller that already is the job.
    private suspend fun installQuietly() {
        if (!_autoUpdate.value) return
        val st = _state.value as? UpdateState.Ready ?: return
        val ready = verified ?: return
        if (VpnState.isActive) {
            notifyReady(st.release)
            return
        }
        try {
            commit(appContext, ready.first, ready.second)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            _state.value = UpdateState.Failed(e.messageRes, e.message.orEmpty())
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(R.string.update_err_install, e.message.orEmpty())
        }
    }

    // The background job: a check when one is due, the download, and the
    // install when nobody uses the app.
    internal suspend fun backgroundRun(context: Context) {
        init(context)
        if (!_autoUpdate.value) return
        if (verified != null) {
            if (!foreground) {
                onAppBackground()
                synchronized(this) { job }?.join()
            }
            return
        }
        if (!due() && lastRelease == null) return
        val running = synchronized(this) {
            if (job?.isActive == true) {
                job
            } else {
                scope.launch { checkNow(context.applicationContext, manual = false) }.also { job = it }
            }
        }
        running?.join()
    }

    // The periodic job (every 6 hours, any network), kept over reboots.
    private fun schedule(context: Context, on: Boolean) {
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        if (!on) {
            js.cancel(JOB_ID)
            return
        }
        if (js.getPendingJob(JOB_ID) != null) return
        val info = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(CHECK_INTERVAL_MS)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(info) }
    }

    // The latest release when it is newer than this app, with its APK; null
    // when this app is up to date.
    private suspend fun latest(app: Context): UpdateRelease? = withContext(Dispatchers.IO) {
        val j = JSONObject(fetchText(app, LATEST_URL, "application/vnd.github+json"))
        if (j.optBoolean("draft") || j.optBoolean("prerelease")) return@withContext null
        val tag = j.optString("tag_name").trim()
        val version = tag.removePrefix("v").removePrefix("V")
        if (version.isEmpty()) throw UpdateException(R.string.update_err_bad_release, "no tag")
        if (UpdateLogic.compareVersions(version, BuildConfig.VERSION_NAME) <= 0) return@withContext null
        val assets = j.optJSONArray("assets") ?: throw UpdateException(R.string.update_err_bad_release, "no assets")
        val byName = HashMap<String, JSONObject>()
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            byName[a.optString("name")] = a
        }
        val apkName = UpdateLogic.pickApk(version, Build.SUPPORTED_ABIS.toList(), byName.keys)
            ?: throw UpdateException(R.string.update_err_bad_release, "no APK for this phone")
        val apk = byName.getValue(apkName)
        val sums = byName[UpdateLogic.sumsName(version)]
            ?: throw UpdateException(R.string.update_err_bad_release, "no SHA256SUMS")
        val apkUrl = apk.optString("browser_download_url")
        val sumsUrl = sums.optString("browser_download_url")
        if (!apkUrl.startsWith("https://") || !sumsUrl.startsWith("https://")) {
            throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        }
        UpdateRelease(version, apkName, apkUrl, apk.optLong("size"), sumsUrl)
    }

    internal fun compareVersions(a: String, b: String): Int = UpdateLogic.compareVersions(a, b)

    // One HTTP answer, by whichever way it came.
    private class Answer(val conn: HttpURLConnection, val code: Int)

    private fun open(url: String): HttpsURLConnection {
        val u = URL(url)
        if (u.protocol != "https") throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        val c = u.openConnection() as? HttpsURLConnection
            ?: throw UpdateException(R.string.update_err_bad_release, "not HTTPS")
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", USER_AGENT)
        // The bytes as they are: lengths and ranges must stay true.
        c.setRequestProperty("Accept-Encoding", "identity")
        return c
    }

    // Directly: follows GitHub's redirect (github.com to its download host,
    // objects or release-assets.githubusercontent.com) itself, so that every
    // hop is checked to be HTTPS; a Range goes on every hop.
    private fun connectDirect(url: String, accept: String, from: Long): Answer {
        var next = url
        repeat(6) {
            val c = open(next)
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", accept)
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrEmpty()) throw UpdateException(R.string.update_err_network, "HTTP $code")
                next = URL(URL(next), loc).toString()
                return@repeat
            }
            return Answer(c, code)
        }
        throw UpdateException(R.string.update_err_network, "too many redirects")
    }

    // Through the VPN, by the core; null when the VPN is off or the core
    // does not run.
    private fun connectViaVpn(url: String, accept: String, from: Long): Answer? {
        if (VpnState.state.value.status != Status.CONNECTED) return null
        val c = EngineCore.openFetch(url, from, accept, USER_AGENT) ?: return null
        val code = try {
            c.responseCode
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        if (code == HttpURLConnection.HTTP_CONFLICT) {
            c.disconnect()
            return null
        }
        return Answer(c, code)
    }

    // The way to try on attempt n: through the VPN first while it is
    // connected, then by turns; directly when it is off.
    private fun connect(url: String, accept: String, from: Long, attempt: Int): Answer {
        if (attempt % 2 == 0) {
            runCatching { connectViaVpn(url, accept, from) }.getOrNull()?.let { return it }
        }
        return connectDirect(url, accept, from)
    }

    private suspend fun fetchText(app: Context, url: String, accept: String): String {
        var last: Exception? = null
        for (attempt in 0 until 4) {
            delay(UpdateLogic.backoffMs(attempt))
            try {
                val a = connect(url, accept, 0, attempt)
                try {
                    if (a.code != HttpURLConnection.HTTP_OK) throw UpdateException(R.string.update_err_network, "HTTP ${a.code}")
                    return a.conn.inputStream.use { it.readBytes().decodeToString() }
                } finally {
                    a.conn.disconnect()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: UpdateException(R.string.update_err_network)
    }

    // The app's own storage (not the cache): Android does not empty it.
    private fun updateDir(app: Context) = File(app.noBackupFilesDir, "updates").apply { mkdirs() }

    private fun hashFile(file: File, digest: MessageDigest) {
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
    }

    // Downloads the APK (resuming), checks its SHA-256 against SHA256SUMS
    // and its signer against the installed app and the pinned certificate.
    private suspend fun download(app: Context, release: UpdateRelease): File = withContext(Dispatchers.IO) {
        val dir = updateDir(app)
        val file = File(dir, release.apkName)
        val part = File(dir, release.apkName + ".part")
        // Files of other versions go; this one's download stays to resume.
        dir.listFiles()?.forEach { if (it != file && it != part) it.delete() }

        val sums = fetchText(app, release.sumsUrl, "application/octet-stream")
        val expected = UpdateLogic.checksumFor(sums, release.apkName)
            ?: throw UpdateException(R.string.update_err_checksum, "no checksum for ${release.apkName}")

        // Finished before (the app was closed before installing).
        if (file.exists()) {
            val d = MessageDigest.getInstance("SHA-256")
            hashFile(file, d)
            if (hex(d.digest()).lowercase(Locale.US) == expected) {
                verifyOrDrop(app, file)
                markReady(release, file, expected)
                return@withContext file
            }
            file.delete()
        }

        var digest = MessageDigest.getInstance("SHA-256")
        if (part.exists()) hashFile(part, digest)
        var have = part.length()
        var total = release.apkSize.takeIf { it > 0 } ?: -1L
        if (total in 1 until have) {
            part.delete()
            digest = MessageDigest.getInstance("SHA-256")
            have = 0
        }
        if (total > MAX_APK_BYTES) throw UpdateException(R.string.update_err_bad_release, "too large")
        checkSpace(dir, total.coerceAtLeast(have), have)
        _state.value = UpdateState.Downloading(release, have, total)

        var stalled = 0
        var attempt = 0
        while (total < 0 || have < total) {
            ensureActive()
            if (stalled >= MAX_STALLED_ATTEMPTS) {
                throw UpdateException(R.string.update_err_download, "stopped at ${have * 100 / total.coerceAtLeast(1)}%")
            }
            delay(UpdateLogic.backoffMs(stalled))
            val before = have
            try {
                val a = connect(release.apkUrl, "application/octet-stream", have, attempt++)
                try {
                    when (a.code) {
                        HttpURLConnection.HTTP_PARTIAL -> {
                            val range = UpdateLogic.parseContentRange(a.conn.getHeaderField("Content-Range"))
                            if (range == null || range.first != have) {
                                // Not where we are: start over.
                                part.delete()
                                digest = MessageDigest.getInstance("SHA-256")
                                have = 0
                                throw IOException("unexpected range ${a.conn.getHeaderField("Content-Range")}")
                            }
                            if (range.second > 0) total = range.second
                        }
                        HttpURLConnection.HTTP_OK -> {
                            // The server sent the whole file.
                            if (have > 0) {
                                part.delete()
                                digest = MessageDigest.getInstance("SHA-256")
                                have = 0
                            }
                            a.conn.contentLengthLong.takeIf { it > 0 }?.let { total = it }
                        }
                        416 -> {
                            // Nothing after `have`: the file is whole when the
                            // size is known and matches; else start over.
                            if (total > 0 && have == total) break
                            part.delete()
                            digest = MessageDigest.getInstance("SHA-256")
                            have = 0
                            throw IOException("HTTP 416")
                        }
                        else -> throw UpdateException(R.string.update_err_network, "HTTP ${a.code}")
                    }
                    if (total > MAX_APK_BYTES) throw UpdateException(R.string.update_err_bad_release, "too large")
                    if (total > 0) checkSpace(dir, total, have)
                    have = append(a.conn.inputStream, part, digest, have, total, release)
                } finally {
                    a.conn.disconnect()
                }
                if (total < 0) total = have
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                if (e.messageRes != R.string.update_err_network) throw e
                stalled++
            } catch (e: IOException) {
                // A dropped connection, a timeout, the tunnel going down:
                // resume from what arrived.
                if (have == before) stalled++ else stalled = 0
            }
            if (have > before) stalled = 0
        }

        _state.value = UpdateState.Verifying(release)
        if (total > 0 && part.length() != total) {
            part.delete()
            throw UpdateException(R.string.update_err_download, "size ${part.length()} of $total")
        }
        val actual = hex(digest.digest()).lowercase(Locale.US)
        if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
            // Bad bytes: the next try starts from nothing.
            part.delete()
            throw UpdateException(R.string.update_err_checksum)
        }
        file.delete()
        if (!part.renameTo(file)) {
            part.delete()
            throw UpdateException(R.string.update_err_download, "cannot save the download")
        }
        verifyOrDrop(app, file)
        markReady(release, file, expected)
        file
    }

    // Appends the body to part, hashing as it writes; returns the new length.
    private suspend fun append(
        input: InputStream,
        part: File,
        digest: MessageDigest,
        start: Long,
        total: Long,
        release: UpdateRelease,
    ): Long = withContext(Dispatchers.IO) {
        var done = start
        var shown = start
        FileOutputStream(part, true).use { out ->
            try {
                input.use { inp ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        if (done > MAX_APK_BYTES || (total > 0 && done > total)) {
                            throw UpdateException(R.string.update_err_bad_release, "too large")
                        }
                        if (done - shown >= 256 * 1024) {
                            shown = done
                            _state.value = UpdateState.Downloading(release, done, total)
                        }
                    }
                }
            } finally {
                // What arrived is on disk before a resume counts on it.
                runCatching { out.flush(); out.fd.sync() }
                _state.value = UpdateState.Downloading(release, done, total)
            }
        }
        done
    }

    private fun checkSpace(dir: File, total: Long, have: Long) {
        if (total <= 0) return
        val free = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val need = UpdateLogic.spaceNeeded(total, have)
        if (free < need) {
            throw UpdateException(R.string.update_err_space, "${need / (1024 * 1024)} MB")
        }
    }

    private fun verifyOrDrop(app: Context, file: File) {
        try {
            verifyApk(app, file)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    // Remembered over a restart of the app, so a ready update is not
    // downloaded again.
    private fun markReady(release: UpdateRelease, file: File, sha: String) {
        verified = release to file
        lastRelease = release
        prefs.edit()
            .putString("ready_version", release.version)
            .putString("ready_name", release.apkName)
            .putString("ready_url", release.apkUrl)
            .putString("ready_sums", release.sumsUrl)
            .putLong("ready_size", release.apkSize)
            .putString("ready_sha", sha)
            .apply()
    }

    private fun clearReady() {
        verified = null
        prefs.edit().remove("ready_version").remove("ready_name").remove("ready_url")
            .remove("ready_sums").remove("ready_size").remove("ready_sha").apply()
    }

    private fun restoreReady() {
        val version = prefs.getString("ready_version", null) ?: return
        val name = prefs.getString("ready_name", null) ?: return
        val sha = prefs.getString("ready_sha", null) ?: return
        val file = File(updateDir(appContext), name)
        if (UpdateLogic.compareVersions(version, BuildConfig.VERSION_NAME) <= 0 || !file.exists()) {
            file.delete()
            clearReady()
            return
        }
        val d = MessageDigest.getInstance("SHA-256")
        runCatching { hashFile(file, d) }.onFailure { return }
        if (hex(d.digest()).lowercase(Locale.US) != sha) {
            file.delete()
            clearReady()
            return
        }
        val release = UpdateRelease(
            version, name, prefs.getString("ready_url", "").orEmpty(), prefs.getLong("ready_size", 0),
            prefs.getString("ready_sums", "").orEmpty(),
        )
        verified = release to file
        lastRelease = release
        if (_state.value == UpdateState.Idle) _state.value = UpdateState.Ready(release)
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
    // app's certificate, which must be the pinned release certificate. A
    // copy of the app signed with another key (a debug or CI build) can
    // never take a release: Android would refuse it as INCOMPATIBLE.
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
        if (apkCerts != pinned) throw UpdateException(R.string.update_err_signature)
        if (mine != pinned) throw UpdateException(R.string.update_err_incompatible, "installed copy is not a release build")
    }

    private suspend fun commit(app: Context, release: UpdateRelease, file: File) = withContext(Dispatchers.IO) {
        if (!canInstall(app)) {
            _state.value = UpdateState.NeedsPermission(release)
            if (!foreground) notifyReady(release)
            return@withContext
        }
        // Checked again just before installing: the file sat on disk.
        verifyApk(app, file)
        _state.value = UpdateState.Installing(release)
        cancelNotification(app)
        // Installing ends the app and its VPN: connect again afterwards.
        prefs.edit().putBoolean(KEY_RECONNECT, VpnState.isActive).commit()
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        params.setSize(file.length())
        if (Build.VERSION.SDK_INT >= 31) {
            // Silent once this app installed the current version itself.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            // Keep later updates ours, so they too install without a prompt.
            params.setRequestUpdateOwnership(true)
        }
        val id = try {
            installer.createSession(params)
        } catch (e: Exception) {
            prefs.edit().remove(KEY_RECONNECT).apply()
            throw UpdateException(R.string.update_err_install, e.message.orEmpty())
        }
        try {
            installer.openSession(id).use { session ->
                // Written, synced and closed before the commit.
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
            prefs.edit().remove(KEY_RECONNECT).apply()
            val res = if (e is IOException && e.message.orEmpty().contains("ENOSPC", true)) R.string.update_err_storage else R.string.update_err_install
            throw UpdateException(res, e.message.orEmpty())
        }
    }

    // From UpdateReceiver: what the installer says about the session.
    internal fun onInstallStatus(context: Context, intent: Intent) {
        init(context)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val release = verified?.first ?: (_state.value as? UpdateState.Installing)?.release
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION && status != PackageInstaller.STATUS_SUCCESS) {
            // Nothing was replaced: the VPN was not stopped by it.
            prefs.edit().remove(KEY_RECONNECT).apply()
        }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    _state.value = UpdateState.Failed(R.string.update_err_install, "no confirmation")
                    return
                }
                if (release != null) _state.value = UpdateState.NeedsConfirm(release, confirm)
                if (foreground) {
                    runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                } else if (release != null) {
                    // Android does not let a background app open it: a
                    // notification does, on a tap.
                    notifyConfirm(context, release, confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Usually not seen: installing this app ends its process.
                verified?.second?.delete()
                clearReady()
                _state.value = UpdateState.UpToDate
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // The user said no: the download stays for another try.
                _state.value = if (release != null) UpdateState.Ready(release) else UpdateState.Idle
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                if (UpdateLogic.dropsDownload(status)) {
                    verified?.second?.delete()
                    clearReady()
                }
                _state.value = UpdateState.Failed(UpdateLogic.statusMessage(status), msg.ifBlank { "status $status" })
            }
        }
    }

    // After this app was replaced (PackageReplacedReceiver): the files go,
    // and the VPN comes back when the update stopped it. Always-on VPN
    // starts it by itself; it is then running already.
    internal fun onPackageReplaced(context: Context): Boolean {
        init(context)
        runCatching { updateDir(context.applicationContext).deleteRecursively() }
        clearReady()
        cancelNotification(context)
        val again = prefs.getBoolean(KEY_RECONNECT, false)
        prefs.edit().remove(KEY_RECONNECT).apply()
        return again
    }

    // The download, by UpdateWorker

    enum class WorkOutcome { DONE, RETRY, FAILED }

    private const val KEY_INSTALL_AFTER = "install_after_download"

    // Network trouble is tried again by WorkManager, with growing pauses, up
    // to this many runs; the next check or a Retry starts again from what
    // arrived.
    private const val MAX_WORK_RUNS = 8

    private val downloadLock = kotlinx.coroutines.sync.Mutex()

    private fun startDownload(app: Context, release: UpdateRelease, manual: Boolean) {
        lastRelease = release
        prefs.edit()
            .putString("dl_version", release.version)
            .putString("dl_name", release.apkName)
            .putString("dl_url", release.apkUrl)
            .putString("dl_sums", release.sumsUrl)
            .putLong("dl_size", release.apkSize)
            .apply()
        if (_state.value !is UpdateState.Downloading) {
            _state.value = UpdateState.Downloading(release, 0, release.apkSize.takeIf { it > 0 } ?: -1)
        }
        UpdateWorker.enqueue(app, release.version, manual)
    }

    // The release being downloaded, also after the process was ended and
    // the worker started it again.
    private fun downloadRelease(): UpdateRelease? {
        releaseOf(_state.value)?.let { return it }
        val version = prefs.getString("dl_version", null) ?: return null
        val name = prefs.getString("dl_name", null) ?: return null
        val url = prefs.getString("dl_url", null) ?: return null
        val sums = prefs.getString("dl_sums", null) ?: return null
        if (UpdateLogic.compareVersions(version, BuildConfig.VERSION_NAME) <= 0) return null
        return UpdateRelease(version, name, url, prefs.getLong("dl_size", 0), sums)
    }

    // The body of UpdateWorker: downloads and verifies the release, then
    // installs it (a tap asked for it) or offers it (auto-update).
    internal suspend fun runDownloadWork(context: Context, manual: Boolean, runs: Int): WorkOutcome {
        init(context)
        val app = context.applicationContext
        return downloadLock.withLock {
            val release = downloadRelease() ?: try {
                latest(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock if (runs < MAX_WORK_RUNS) WorkOutcome.RETRY else WorkOutcome.FAILED
            } ?: return@withLock WorkOutcome.DONE
            lastRelease = release
            try {
                val file = download(app, release)
                _state.value = UpdateState.Ready(release)
                val install = manual || prefs.getBoolean(KEY_INSTALL_AFTER, false)
                prefs.edit().remove(KEY_INSTALL_AFTER).apply()
                if (install) {
                    try {
                        commit(app, release, file)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: UpdateException) {
                        _state.value = UpdateState.Failed(e.messageRes, e.message.orEmpty())
                    } catch (e: Exception) {
                        _state.value = UpdateState.Failed(R.string.update_err_install, e.message.orEmpty())
                    }
                } else if (!foreground) {
                    // Nobody looks at the app: installs now with the VPN off,
                    // else a notification offers it.
                    installQuietly()
                }
                WorkOutcome.DONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                val network = e.messageRes == R.string.update_err_network || e.messageRes == R.string.update_err_download
                if (network && runs < MAX_WORK_RUNS) {
                    // Shown as paused at what arrived; WorkManager tries again.
                    WorkOutcome.RETRY
                } else {
                    prefs.edit().remove(KEY_INSTALL_AFTER).apply()
                    _state.value = UpdateState.Failed(e.messageRes, e.message.orEmpty())
                    WorkOutcome.FAILED
                }
            } catch (e: Exception) {
                if (runs < MAX_WORK_RUNS) {
                    WorkOutcome.RETRY
                } else {
                    _state.value = UpdateState.Failed(R.string.update_err_download, e.message.orEmpty())
                    WorkOutcome.FAILED
                }
            }
        }
    }

    // Notifications

    private fun channel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }

    // Whether it was posted.
    private fun notify(context: Context, title: String, text: String, tap: PendingIntent): Boolean {
        // Without the permission (Android 13+, not given) there is no
        // notification; Settings still offers the update.
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        channel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val n = b.setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        return runCatching { nm.notify(NOTIF_ID, n) }.isSuccess
    }

    // "Update ready: tap to install" (the VPN is on, or a permission is
    // needed): opens the app, which installs.
    private fun notifyReady(release: UpdateRelease) {
        // In the app's language, not only the phone's.
        val context = Lang.wrap(appContext)
        val open = Intent(context, MainActivity::class.java)
            .setAction(ACTION_INSTALL_UPDATE)
            .putExtra(EXTRA_TOKEN, mintToken(ACTION_INSTALL_UPDATE))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(context, NOTIF_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notify(
            context, context.getString(R.string.update_notif_ready, release.version),
            context.getString(if (VpnState.isActive) R.string.update_notif_ready_vpn else R.string.update_notif_ready_text), pi,
        )
    }

    // Android's own confirmation, opened from the notification.
    private fun notifyConfirm(base: Context, release: UpdateRelease, confirm: Intent) {
        val context = Lang.wrap(base.applicationContext)
        val pi = PendingIntent.getActivity(
            context, NOTIF_ID + 1, Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notify(context, context.getString(R.string.update_notif_ready, release.version), context.getString(R.string.update_needs_confirm), pi)
    }

    private fun setAvailable(version: String) {
        _availableVersion.value = version
        prefs.edit().putString(KEY_AVAILABLE, version).apply()
    }

    // "New version X is ready" for a version not announced before. Without
    // POST_NOTIFICATIONS (Android 13+) notify() posts nothing; the version is
    // then not marked, so it is announced once the permission is given.
    private fun notifyAvailableOnce(base: Context, release: UpdateRelease) {
        if (!UpdateLogic.shouldAnnounce(prefs.getString(KEY_ANNOUNCED, "").orEmpty(), release.version)) return
        val context = Lang.wrap(base.applicationContext)
        val open = Intent(context, MainActivity::class.java)
            .setAction(ACTION_SHOW_UPDATE)
            .putExtra(EXTRA_TOKEN, mintToken(ACTION_SHOW_UPDATE))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(context, NOTIF_ID + 2, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        if (notify(context, context.getString(R.string.update_notif_new, release.version), context.getString(R.string.update_notif_new_text), pi)) {
            prefs.edit().putString(KEY_ANNOUNCED, release.version).apply()
        }
    }

    private fun mintToken(action: String): String {
        val b = ByteArray(16)
        java.security.SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("token_$action", t).commit()
        return t
    }

    // Whether intent is one of this app's update notifications, by its
    // token; a token works once.
    fun trusted(context: Context, intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        if (action != ACTION_INSTALL_UPDATE && action != ACTION_SHOW_UPDATE) return false
        val p = if (::prefs.isInitialized) prefs else context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val want = p.getString("token_$action", null) ?: return false
        val got = runCatching { intent.getStringExtra(EXTRA_TOKEN) }.getOrNull() ?: return false
        val ok = UpdateLogic.sameToken(want, got)
        if (ok) p.edit().remove("token_$action").apply()
        return ok
    }

    private fun cancelNotification(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
    }

    // MainActivity opened from "tap to install".
    fun onInstallTapped(context: Context) {
        init(context)
        cancelNotification(context)
        install(context)
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Updater.ACTION_INSTALL_STATUS) Updater.onInstallStatus(context, intent)
    }
}

// The app was replaced by an update: connect again when the update stopped
// the VPN, unless it already runs (always-on VPN restarts it by itself).
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val again = Updater.onPackageReplaced(app)
                AppSettings.init(app)
                if (again && AppSettings.value.onboarded) {
                    // Always-on starts it within moments; it is then
                    // already active here.
                    delay(RECONNECT_DELAY_MS)
                    if (!VpnState.isActive) VpnControl.connect(app)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val RECONNECT_DELAY_MS = 2_500L
    }
}

// The periodic check and download, in the background on any network. A
// stop by the system keeps what arrived; the next run resumes it.
class UpdateJobService : JobService() {
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                Updater.backgroundRun(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing to report; the next run tries again.
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        return true
    }
}
