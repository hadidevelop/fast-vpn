package com.fastvpn.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.fastvpn.app.AppSettings
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.EngineCore
import com.fastvpn.app.ModesAvailable
import com.fastvpn.app.R
import com.fastvpn.app.SettingsSnapshot
import com.fastvpn.app.TorTransport
import com.fastvpn.app.VpnControl
import com.fastvpn.app.XrayConfig
import com.fastvpn.app.XrayPingEvent
import com.fastvpn.app.XrayResult
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ModesState {
    internal val _available = MutableStateFlow(ModesAvailable())
    val available: StateFlow<ModesAvailable> = _available
    internal val _results = MutableStateFlow<Map<String, XrayResult>>(emptyMap())
    val results: StateFlow<Map<String, XrayResult>> = _results
    // Links of the configs the running ping has not measured yet.
    internal val _xrayTesting = MutableStateFlow<Set<String>>(emptySet())
    val xrayTesting: StateFlow<Set<String>> = _xrayTesting
    internal val _xrayPinging = MutableStateFlow(false)
    val xrayPinging: StateFlow<Boolean> = _xrayPinging
    internal var xrayPingJob: Job? = null
    internal val _xrayBusy = MutableStateFlow(false)
    val xrayBusy: StateFlow<Boolean> = _xrayBusy
    internal val _torBusy = MutableStateFlow(false)
    val torBusy: StateFlow<Boolean> = _torBusy
    internal val _torFetched = MutableStateFlow(0)
    val torFetched: StateFlow<Int> = _torFetched
}

private const val MAX_IMPORT_BYTES = 2 * 1024 * 1024

private fun MainViewModel.restartIf(vararg modes: ConnectionMode) {
    if (vpn.value.mode in modes || vpn.value.mode == ConnectionMode.AUTO) VpnControl.restartIfRunning(application)
}

fun MainViewModel.refreshModes() {
    viewModelScope.launch {
        runCatching { EngineCore.modes() }.onSuccess { modesState._available.value = it }
        runCatching { EngineCore.torFetched() }.onSuccess { modesState._torFetched.value = it }
    }
}

// Xray

private fun MainViewModel.addConfigs(found: List<XrayConfig>, skipped: Int, error: String) {
    if (found.isEmpty()) {
        if (error.isNotBlank()) _say(error) else say(R.string.xray_nothing_found)
        return
    }
    val s = settings.value
    AppSettings.setXrayConfigs(found + s.xrayConfigs)
    say(R.string.xray_added, found.size)
    if (skipped > 0) say(R.string.xray_skipped, skipped)
}

private fun MainViewModel._say(text: String) = sayError(Exception(text))

fun MainViewModel.importXrayText(text: String) {
    if (text.isBlank()) {
        say(R.string.xray_clipboard_empty)
        return
    }
    viewModelScope.launch {
        try {
            EngineCore.ensureStarted(application)
            val p = EngineCore.xrayParse(text)
            addConfigs(p.configs, p.skipped, p.error)
        } catch (e: Exception) {
            sayError(e)
        }
    }
}

fun MainViewModel.importXrayFile(uri: Uri) {
    viewModelScope.launch {
        val text = withContext(Dispatchers.IO) {
            runCatching {
                application.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
        }
        when {
            text == null -> say(R.string.xray_file_unreadable)
            text.size > MAX_IMPORT_BYTES -> say(R.string.xray_file_unreadable)
            text.size >= 4 && String(text, 0, 4, Charsets.US_ASCII) == "NPVS" -> say(R.string.xray_npvs_unsupported)
            else -> importXrayText(String(text, Charsets.UTF_8))
        }
    }
}

// Reads a QR code from a picture the user picked.
fun MainViewModel.importXrayQr(uri: Uri) {
    viewModelScope.launch {
        val text = withContext(Dispatchers.Default) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
                val bmp = application.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    ?: return@runCatching null
                val scaled = if (bmp.width > 1600 || bmp.height > 1600) {
                    val f = 1600f / maxOf(bmp.width, bmp.height)
                    android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt(), (bmp.height * f).toInt(), true)
                } else bmp
                val px = IntArray(scaled.width * scaled.height)
                scaled.getPixels(px, 0, scaled.width, 0, 0, scaled.width, scaled.height)
                val src = RGBLuminanceSource(scaled.width, scaled.height, px)
                MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(src)), mapOf(DecodeHintType.TRY_HARDER to true)).text
            }.getOrNull()
        }
        if (text.isNullOrBlank()) say(R.string.xray_no_qr) else importXrayText(text)
    }
}

fun MainViewModel.removeXrayConfig(link: String) {
    val s = settings.value
    AppSettings.setXrayConfigs(s.xrayConfigs.filter { it.link != link })
    if (s.xrayPick == link) AppSettings.setXrayPick("")
}

fun MainViewModel.pickXray(link: String) {
    AppSettings.setXrayPick(link)
    restartIf(ConnectionMode.XRAY)
}

fun MainViewModel.addXraySub(url: String) {
    val u = url.trim()
    if (!u.startsWith("https://") && !u.startsWith("http://")) {
        say(R.string.xray_sub_invalid)
        return
    }
    AppSettings.setXraySubs(settings.value.xraySubs + u)
    refreshXraySubs()
}

fun MainViewModel.removeXraySub(url: String) {
    AppSettings.setXraySubs(settings.value.xraySubs.filter { it != url })
}

// Downloads every subscription; their configs replace the ones they gave before.
fun MainViewModel.refreshXraySubs() {
    if (modesState._xrayBusy.value) return
    viewModelScope.launch {
        modesState._xrayBusy.value = true
        try {
            EngineCore.ensureStarted(application)
            val got = ArrayList<XrayConfig>()
            var failed = 0
            for (u in settings.value.xraySubs) {
                val p = runCatching { EngineCore.xrayFetch(u) }.getOrNull()
                if (p == null || p.configs.isEmpty()) failed++ else got += p.configs
            }
            if (got.isNotEmpty()) {
                val own = settings.value.xrayConfigs.filter { !it.fromSub }
                AppSettings.setXrayConfigs(own + got.map { it.copy(fromSub = true) })
                say(R.string.xray_subs_updated, got.size)
            } else if (failed > 0) {
                say(R.string.xray_subs_failed)
            }
        } catch (e: Exception) {
            sayError(e)
        } finally {
            modesState._xrayBusy.value = false
        }
    }
}

// Measures every config's real delay; each row gets its figure as the core
// streams it. A ping already running is left alone.
fun MainViewModel.pingXray() {
    if (modesState._xrayPinging.value) return
    val list = settings.value.xrayConfigs
    if (list.isEmpty()) return
    val links = list.map { it.link }
    modesState._xrayPinging.value = true
    modesState.xrayPingJob = viewModelScope.launch {
        var any = false
        try {
            EngineCore.ensureStarted(application)
            EngineCore.xrayPingStream(links) { ev ->
                when (ev) {
                    is XrayPingEvent.Start -> modesState._xrayTesting.value = links.toSet()
                    is XrayPingEvent.Config -> {
                        val link = links.getOrNull(ev.result.index) ?: return@xrayPingStream
                        if (ev.result.ping > 0) any = true
                        modesState._results.update { it + (link to ev.result) }
                        modesState._xrayTesting.update { it - link }
                    }
                    is XrayPingEvent.Done -> modesState._xrayTesting.value = emptySet()
                }
            }
            if (!any) say(R.string.xray_none_working)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sayError(e)
        } finally {
            modesState._xrayTesting.value = emptySet()
            modesState._xrayPinging.value = false
        }
    }
}

// Stops the running ping (the screen was left, or the user pressed Stop);
// the figures that came stay.
fun MainViewModel.cancelXrayPing() {
    modesState.xrayPingJob?.cancel()
    modesState.xrayPingJob = null
}

// Keeps only the configs that carried traffic in the last test.
fun MainViewModel.dropFailedXray() {
    val res = modesState._results.value
    if (res.isEmpty()) return
    AppSettings.setXrayConfigs(settings.value.xrayConfigs.filter { (res[it.link]?.ping ?: 1) > 0 })
}

// Tor

fun MainViewModel.setTor(transport: TorTransport, bridges: String, overMasque: Boolean) {
    AppSettings.setTor(transport, bridges, overMasque)
    restartIf(ConnectionMode.TOR)
}

fun MainViewModel.fetchTorBridges() {
    if (modesState._torBusy.value) return
    viewModelScope.launch {
        modesState._torBusy.value = true
        try {
            EngineCore.ensureStarted(application)
            val (n, err) = EngineCore.torFetchBridges()
            modesState._torFetched.value = n
            if (err.isNotBlank()) _say(err) else say(R.string.tor_bridges_fetched, n)
        } catch (e: Exception) {
            sayError(e)
        } finally {
            modesState._torBusy.value = false
        }
    }
}

// Psiphon, dnstt, SSH

fun MainViewModel.setPsiphonRegion(region: String) {
    AppSettings.setPsiphonRegion(region)
    restartIf(ConnectionMode.PSIPHON)
}

fun MainViewModel.saveDnstt(domain: String, pubkey: String, resolver: String, user: String, pass: String) {
    val d = domain.trim().trimEnd('.')
    val k = pubkey.trim()
    if (d.isNotEmpty() && (!d.contains('.') || d.any { it == ' ' || it == '/' })) {
        say(R.string.dnstt_bad_domain)
        return
    }
    if (k.isNotEmpty() && !(k.length == 64 && k.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })) {
        say(R.string.dnstt_bad_key)
        return
    }
    val r = resolver.trim()
    if (r.isNotEmpty() && !(r.startsWith("udp://") || r.startsWith("https://") || r.startsWith("tls://"))) {
        say(R.string.dnstt_bad_resolver)
        return
    }
    AppSettings.setDnstt(d, k, r, user, pass)
    say(R.string.saved)
    restartIf(ConnectionMode.DNSTT)
}

fun MainViewModel.saveSsh(s: SettingsSnapshot) {
    if (s.sshHost.isNotBlank() && (s.sshPort !in 1..65535)) {
        say(R.string.ssh_bad_port)
        return
    }
    AppSettings.setSsh(s)
    say(R.string.saved)
    restartIf(ConnectionMode.SSH)
}
