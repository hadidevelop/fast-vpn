package com.fastvpn.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.fastvpn.app.AppSettings
import com.fastvpn.app.AwgConf
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.EngineCore
import com.fastvpn.app.ModesAvailable
import com.fastvpn.app.R
import com.fastvpn.app.SettingsSnapshot
import com.fastvpn.app.TorTransport
import com.fastvpn.app.VpnControl
import com.fastvpn.app.XrayConfig
import com.fastvpn.app.XrayDedup
import com.fastvpn.app.SubUrl
import com.fastvpn.app.XrayPingEvent
import com.fastvpn.app.XrayResult
import com.fastvpn.app.ModeRequest
import com.fastvpn.app.CleanIp
import com.fastvpn.app.IpConnect
import com.fastvpn.app.AetherLink
import com.fastvpn.app.Status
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
import kotlinx.coroutines.flow.first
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

private const val QR_DECODE_MAX_PX = 2048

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
    AppSettings.updateXrayConfigs { found + it }
    say(R.string.xray_added, found.size)
    if (skipped > 0) say(R.string.xray_skipped, skipped)
}

private fun MainViewModel._say(text: String) = sayError(Exception(text))

fun MainViewModel.importXrayText(text: String) {
    if (text.isBlank()) {
        say(R.string.xray_clipboard_empty)
        return
    }
    // aether:// links set up MASQUE or WARP instead of adding a config.
    val aether = text.lines().firstOrNull { AetherLink.isAether(it) }
    if (aether != null) {
        importAether(aether)
        val rest = text.lines().filterNot { AetherLink.isAether(it) }.joinToString("\n")
        if (rest.isBlank()) return
        importXrayText(rest)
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

// Reads a QR code from a picture the user picked; done runs after.
fun MainViewModel.importXrayQr(uri: Uri, done: () -> Unit = {}) {
    viewModelScope.launch {
        val text = withContext(Dispatchers.Default) {
            runCatching {
                // Read the size first, then decode at most ~2048 px a side: a
                // 50 MP photo at full size is 200 MB, more than a 3 GB
                // phone's app heap.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                application.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= QR_DECODE_MAX_PX) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                }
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
        withContext(Dispatchers.IO) { runCatching(done) }
        if (text.isNullOrBlank()) say(R.string.xray_no_qr) else importXrayText(text)
    }
}

// Reads the QR code in the photo the camera app took, then deletes it.
fun MainViewModel.importXrayCamera(uri: Uri) {
    importXrayQr(uri) { QrCamera.clear(application) }
}

// TLS fragment for every config: the figures measured without it no
// longer say how the configs will connect, so the list is measured again.
fun MainViewModel.setXrayFragment(on: Boolean) {
    AppSettings.setXrayFragment(on)
    restartIf(ConnectionMode.XRAY)
    remeasure()
}

fun MainViewModel.setFragmentB(b: Boolean) {
    if (b == settings.value.fragmentB) return
    AppSettings.setFragmentB(b)
    restartIf(ConnectionMode.XRAY, ConnectionMode.DIRECT)
    if (settings.value.xrayFragment) remeasure()
}

private fun MainViewModel.remeasure() {
    if (settings.value.xrayConfigs.isEmpty()) return
    cancelXrayPing()
    modesState._results.value = emptyMap()
    viewModelScope.launch {
        // The cancelled ping clears its flag in its finally block.
        modesState._xrayPinging.first { !it }
        pingXray()
    }
}

fun MainViewModel.removeXrayConfig(link: String) {
    AppSettings.updateXrayConfigs { list -> list.filter { it.link != link } }
    if (settings.value.xrayPick == link) AppSettings.setXrayPick("")
}

fun MainViewModel.pickXray(link: String) {
    AppSettings.setXrayPick(link)
    restartIf(ConnectionMode.XRAY)
}

fun MainViewModel.addXraySub(url: String) {
    val u = url.trim()
    // HTTPS only: a subscription read in clear could be changed on the way
    // and hand the phone someone else's servers.
    if (!SubUrl.valid(u)) {
        say(R.string.xray_sub_invalid)
        return
    }
    AppSettings.setXraySubs(settings.value.xraySubs + u)
    refreshXraySubs()
}

fun MainViewModel.removeXraySub(url: String) {
    AppSettings.setXraySubs(settings.value.xraySubs.filter { it != url })
}

// Turns a public subscription on or off; on fetches the lists.
fun MainViewModel.setPublicSub(id: String, on: Boolean) {
    val now = settings.value.publicSubs
    AppSettings.setPublicSubs(if (on) now + id else now - id)
    if (on) refreshXraySubs()
}

// Downloads every subscription (the user's, then the public ones that are
// on); their configs replace the ones they gave before, the user's own
// configs first, duplicates dropped, at most AppSettings.MAX_CONFIGS.
fun MainViewModel.refreshXraySubs() {
    if (modesState._xrayBusy.value) return
    val subs = settings.value.allSubs
    if (subs.isEmpty()) return
    viewModelScope.launch {
        modesState._xrayBusy.value = true
        try {
            EngineCore.ensureStarted(application)
            val got = ArrayList<List<XrayConfig>>()
            var failed = 0
            for (u in subs) {
                val p = runCatching { EngineCore.xrayFetch(u) }.getOrNull()
                if (p == null || p.configs.isEmpty()) failed++ else got += p.configs.map { it.copy(fromSub = true) }
            }
            if (got.isNotEmpty()) {
                val fresh = XrayDedup.merge(got, AppSettings.MAX_CONFIGS)
                AppSettings.updateXrayConfigs { list -> XrayDedup.merge(listOf(list.filter { !it.fromSub }, fresh), AppSettings.MAX_CONFIGS) }
                AppSettings.setSubsUpdatedAt(System.currentTimeMillis())
                say(R.string.xray_subs_updated, fresh.size)
                // The new list is measured at once and sorts itself as the
                // figures come in.
                modesState._results.value = emptyMap()
                pingXray()
            } else if (failed > 0) {
                say(R.string.xray_subs_failed)
            }
        } catch (e: CancellationException) {
            throw e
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
    if (modesState._xrayPinging.value || modesState.xrayPingJob?.isActive == true) return
    val list = settings.value.xrayConfigs
    if (list.isEmpty()) return
    val links = list.map { it.link }
    modesState._xrayPinging.value = true
    modesState.xrayPingJob = viewModelScope.launch {
        var any = false
        try {
            EngineCore.ensureStarted(application)
            val s = settings.value
            EngineCore.xrayPingStream(links, if (s.xrayFragment) ModeRequest.variant(s) else "") { ev ->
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

// Stops the running ping (the user pressed Stop, or a new run replaces it);
// leaving the screen does not. The figures that came stay.
fun MainViewModel.cancelXrayPing() {
    modesState.xrayPingJob?.cancel()
    modesState.xrayPingJob = null
}

// Keeps only the configs that carried traffic in the last test.
fun MainViewModel.dropFailedXray() {
    val res = modesState._results.value
    if (res.isEmpty()) return
    AppSettings.updateXrayConfigs { list -> list.filter { (res[it.link]?.ping ?: 1) > 0 } }
}

// Mode chains: while on and valid, the chain is used instead of the mode.
fun MainViewModel.setChain(on: Boolean, hops: List<ConnectionMode>, xray: List<String>? = null) {
    val before = AppSettings.value.chainActive
    AppSettings.setChain(on, hops, xray)
    if (before || AppSettings.value.chainActive) VpnControl.restartIfRunning(application)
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

// AmneziaWG: a .conf pasted or read from a file; an empty text clears it.
// Returns whether it was saved.
fun MainViewModel.saveAwg(text: String): Boolean {
    val t = text.trim()
    if (t.isNotEmpty() && AwgConf.parse(t) == null) {
        say(R.string.awg_bad_conf)
        return false
    }
    AppSettings.setAwgConf(t)
    say(R.string.saved)
    restartIf(ConnectionMode.AWG)
    if (AppSettings.value.chainActive && ConnectionMode.AWG in AppSettings.value.chainHops) VpnControl.restartIfRunning(application)
    return true
}

// Reads an AmneziaWG .conf file into onText.
fun MainViewModel.readAwgFile(uri: Uri, onText: (String) -> Unit) {
    viewModelScope.launch {
        val bytes = withContext(Dispatchers.IO) {
            runCatching { application.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        }
        if (bytes == null || bytes.size > 64 * 1024) {
            say(R.string.xray_file_unreadable)
        } else {
            onText(String(bytes, Charsets.UTF_8))
        }
    }
}

// The photo the camera app takes of a QR code: one file in cache/qr,
// shared with the camera through the app's FileProvider.
object QrCamera {
    private fun file(context: android.content.Context) = java.io.File(java.io.File(context.cacheDir, "qr"), "shot.jpg")

    fun target(context: android.content.Context): Uri? = runCatching {
        val f = file(context)
        f.parentFile?.mkdirs()
        if (f.exists()) f.delete()
        androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".qr", f)
    }.getOrNull()

    fun clear(context: android.content.Context) {
        runCatching { file(context).delete() }
    }
}

// Applies an aether:// link: MASQUE or WARP with its gateway, name and
// transport, Psiphon chained after it when the link asks.
fun MainViewModel.importAether(link: String): Boolean {
    val a = AetherLink.parse(link)
    if (a == null) {
        say(R.string.ipc_bad)
        return false
    }
    if (a.mode == ConnectionMode.MASQUE) {
        AppSettings.setMasqueEndpoint(a.endpoint)
        if (a.sni.isNotEmpty()) AppSettings.setMasqueSni(a.sni)
        a.transport?.let { AppSettings.setMasqueTransport(it) }
    } else {
        AppSettings.setWarpEndpoint(a.endpoint)
    }
    AppSettings.setMode(a.mode)
    if (a.psiphonChain && modesState.available.value.psiphon) {
        AppSettings.setChain(true, listOf(a.mode, ConnectionMode.PSIPHON))
    } else {
        AppSettings.setChain(false, settings.value.chainHops)
    }
    say(R.string.aether_applied)
    VpnControl.restartIfRunning(application)
    return true
}

// Connect with one IP (IpConnect): a MASQUE gateway or a WARP endpoint is
// fixed and its mode chosen; any other address becomes a copy of the chosen
// Xray config through it (SNI and Host kept), which is then chosen. A chain
// is turned off so the address is really used.
fun MainViewModel.connectByIp(text: String) {
    if (vpn.value.status != Status.DISCONNECTED) {
        say(R.string.mode_locked_while_on)
        return
    }
    if (AetherLink.isAether(text)) {
        if (importAether(text)) connect()
        return
    }
    val t = IpConnect.parse(text)
    val s = settings.value
    when (t.kind) {
        IpConnect.Kind.BAD -> say(R.string.ipc_bad)
        IpConnect.Kind.MASQUE -> {
            AppSettings.setMasqueEndpoint(t.endpoint)
            AppSettings.setChain(false, s.chainHops)
            AppSettings.setMode(ConnectionMode.MASQUE)
            connect()
        }
        IpConnect.Kind.WARP -> {
            AppSettings.setWarpEndpoint(t.endpoint)
            AppSettings.setChain(false, s.chainHops)
            AppSettings.setMode(ConnectionMode.WARP)
            connect()
        }
        IpConnect.Kind.CDN -> viewModelScope.launch {
            try {
                EngineCore.ensureStarted(application)
                val cdn = EngineCore.cfInspect(s.xrayConfigs)
                val target = cdn.firstOrNull { it.link == s.xrayPick } ?: cdn.firstOrNull()
                if (target == null) {
                    say(R.string.ipc_need_config)
                    return@launch
                }
                val port = if (t.port > 0) t.port else target.port.takeIf { it > 0 } ?: 443
                val links = EngineCore.cfApply(target.link, listOf(CleanIp(t.ip, port, 0)))
                val made = EngineCore.xrayParse(links.joinToString("\n")).configs.firstOrNull()
                if (made == null) {
                    say(R.string.ipc_need_config)
                    return@launch
                }
                val key = XrayDedup.key(made.link)
                withContext(Dispatchers.IO) {
                    AppSettings.updateXrayConfigs { list -> listOf(made) + list.filter { XrayDedup.key(it.link) != key } }
                }
                AppSettings.setXrayPick(made.link)
                AppSettings.setChain(false, s.chainHops)
                AppSettings.setMode(ConnectionMode.XRAY)
                connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sayError(e)
            }
        }
    }
}

// Lets MASQUE and WARP pick their gateways again.
fun MainViewModel.clearFixedIps() {
    AppSettings.setMasqueEndpoint("")
    AppSettings.setWarpEndpoint("")
    say(R.string.ipc_cleared)
}
