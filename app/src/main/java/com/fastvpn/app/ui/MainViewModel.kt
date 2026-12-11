package com.fastvpn.app.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fastvpn.app.AppExitLookup
import com.fastvpn.app.AppSettings
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.AlwaysOn
import com.fastvpn.app.CoreCrash
import com.fastvpn.app.CoreMonitor
import com.fastvpn.app.CoreStatus
import com.fastvpn.app.EngineCore
import com.fastvpn.app.EngineErrors
import com.fastvpn.app.ExitCache
import com.fastvpn.app.ExitInfo
import com.fastvpn.app.ExitParse
import com.fastvpn.app.IpCheck
import com.fastvpn.app.LeakTest
import com.fastvpn.app.Fastest
import com.fastvpn.app.MasqueTransport
import com.fastvpn.app.MozAccount
import com.fastvpn.app.MozLocation
import com.fastvpn.app.NetUtil
import com.fastvpn.app.PingEvent
import com.fastvpn.app.R
import com.fastvpn.app.ShareState
import com.fastvpn.app.SignInStep
import com.fastvpn.app.SplitMode
import com.fastvpn.app.Status
import com.fastvpn.app.VpnControl
import com.fastvpn.app.VpnState
import com.fastvpn.app.WarpEndpoint
import com.fastvpn.app.WarpInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface SignInUi {
    data object Idle : SignInUi
    data object Working : SignInUi
    data class Step(val s: SignInStep) : SignInUi
    data object Done : SignInUi
    data class Failed(val messageRes: Int, val detail: String) : SignInUi
}

data class AppEntry(val pkg: String, val label: String, val system: Boolean)

// The address chip on Home: while connected, where the traffic leaves the
// VPN; while disconnected, the phone's own address (direct).
sealed interface ExitUi {
    data object Hidden : ExitUi
    data class Loading(val direct: Boolean) : ExitUi
    // source: the service that named it; cached: the last one found for
    // this connection, shown while it is asked again.
    data class Ready(
        val ip: String,
        val country: String,
        val city: String,
        val direct: Boolean,
        val source: String = "",
        val cached: Boolean = false,
        // The network (AS name and number): Home names the operator from
        // it instead of a city.
        val org: String = "",
        val asn: Int = 0,
    ) : ExitUi
    data class Failed(val direct: Boolean) : ExitUi
}

// The leak test in Settings.
sealed interface LeakUi {
    data object Idle : LeakUi
    data object Running : LeakUi
    data class Done(val report: LeakTest.Report) : LeakUi
    data class Failed(val message: String) : LeakUi
}

// What the address depends on: asked again when any of it changes. The
// server's display name is left out on purpose: the service names it again
// every few seconds, and a name that changed while the address was being
// asked used to cancel the question before it could answer.
private data class ExitKey(
    val direct: Boolean,
    val mode: ConnectionMode,
    val since: Long,
    val epoch: Int,
    val retry: Int,
    val cloudflareOnly: Boolean,
)

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val settings = AppSettings.state
    val vpn = VpnState.state

    private val _accounts = MutableStateFlow<List<MozAccount>>(emptyList())
    val accounts: StateFlow<List<MozAccount>> = _accounts
    private val _accountsLoaded = MutableStateFlow(false)
    val accountsLoaded: StateFlow<Boolean> = _accountsLoaded
    private val _locations = MutableStateFlow<List<MozLocation>>(emptyList())
    val locations: StateFlow<List<MozLocation>> = _locations
    private val _coreReady = MutableStateFlow(false)
    val coreReady: StateFlow<Boolean> = _coreReady
    private val _coreError = MutableStateFlow("")
    val coreError: StateFlow<String> = _coreError
    private val _pinging = MutableStateFlow(false)
    val pinging: StateFlow<Boolean> = _pinging
    // Codes of the locations still being measured by the running ping.
    private val _testing = MutableStateFlow<Set<String>>(emptySet())
    val testing: StateFlow<Set<String>> = _testing
    private val _warp = MutableStateFlow<WarpInfo?>(null)
    val warp: StateFlow<WarpInfo?> = _warp
    private val _warpEndpoints = MutableStateFlow<List<WarpEndpoint>>(emptyList())
    val warpEndpoints: StateFlow<List<WarpEndpoint>> = _warpEndpoints
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning
    private val _licenseBusy = MutableStateFlow(false)
    val licenseBusy: StateFlow<Boolean> = _licenseBusy
    // The core's status, asked once for the screen and the VPN service
    // together (CoreMonitor).
    val core: StateFlow<CoreStatus?> = CoreMonitor.status
    private val _shareBusy = MutableStateFlow(false)
    val shareBusy: StateFlow<Boolean> = _shareBusy
    private val _shareAddresses = MutableStateFlow<List<String>>(emptyList())
    val shareAddresses: StateFlow<List<String>> = _shareAddresses
    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps
    private val _privateDnsStrict = MutableStateFlow(false)
    val privateDnsStrict: StateFlow<Boolean> = _privateDnsStrict
    private val _iranCoverage = MutableStateFlow(-1.0)
    val iranCoverage: StateFlow<Double> = _iranCoverage

    private val _exit = MutableStateFlow<ExitUi>(ExitUi.Hidden)
    val exit: StateFlow<ExitUi> = _exit
    private val exitRetry = MutableStateFlow(0)

    // The connection the shown address belongs to (connectedSince).
    private var lastExitSince = -1L

    // When the phone's own address was last asked (elapsedRealtime).
    private var lastDirectAt = 0L
    private val directTick = MutableStateFlow(0)

    // The stream modes (ModesState.kt).
    internal val modesState = ModesState()
    // The clean Cloudflare IP scan (CleanIpState.kt).
    internal val cleanIp = CleanIpState()

    private val _signIn = MutableStateFlow<SignInUi>(SignInUi.Idle)
    val signIn: StateFlow<SignInUi> = _signIn
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    val engineAvailable: Boolean = EngineCore.isAvailable(app)
    private var holding = false

    // Whether the app is on screen (MainActivity's onStart/onStop): the
    // status below is only asked for while someone can see it.
    private val visible = MutableStateFlow(true)

    fun setVisible(on: Boolean) {
        visible.value = on
        if (on) {
            reviveCore()
            refreshDirectExit()
        }
    }

    // Back on screen after the core was ended (on a phone short of memory
    // Android ends it while the app sits in the background, and nothing
    // started it again, so accounts and statuses stayed stale): start it
    // again and read what the screens show.
    private fun reviveCore() {
        if (!engineAvailable || !holding || EngineCore.isRunning) return
        viewModelScope.launch {
            try {
                EngineCore.ensureStarted(app)
                _coreReady.value = true
                _coreError.value = ""
                refreshMozilla()
                refreshWarp()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _coreError.value = e.message.orEmpty()
            }
        }
    }

    private val _leak = MutableStateFlow<LeakUi>(LeakUi.Idle)
    val leak: StateFlow<LeakUi> = _leak
    private var leakJob: Job? = null

    private val _crash = MutableStateFlow<CoreCrash.Report?>(null)
    val crash: StateFlow<CoreCrash.Report?> = _crash
    val alwaysOn: StateFlow<AlwaysOn.State?> = AlwaysOn.state

    init {
        AlwaysOn.load(app)
        startCore()
        refreshSystem()
        // Status for sharing, Auto's step and WARP+: while the app is on
        // screen, from the one status poll the VPN service shares. Cheap,
        // it is on loopback, but not worth waking the phone for while the
        // app is in the background.
        viewModelScope.launch {
            combine(visible, _coreReady) { v, ready -> v && ready }.distinctUntilChanged().collect { on ->
                if (on) CoreMonitor.want(UI_HOLDER, STATUS_POLL_MS) else CoreMonitor.drop(UI_HOLDER)
            }
        }
        followExit()
    }

    // The address: asked each time the VPN connects or reconnects, the
    // network or the location changes (VpnState.exitChanged), and on a tap
    // on the failed chip; with the VPN off, the phone's own address when
    // Home comes back on screen (at most once a minute) or on a tap. Never
    // polled. Each question tries a few times with growing pauses; a change
    // while one is asked replaces it.
    private fun followExit() {
        viewModelScope.launch {
            val check = settings.map { it.ipCheck }.distinctUntilChanged()
            combine(vpn, exitRetry, directTick, check) { s, retry, tick, ipCheck ->
                if (ipCheck == IpCheck.OFF) return@combine null
                val cf = ipCheck == IpCheck.CLOUDFLARE
                when (s.status) {
                    Status.CONNECTED -> ExitKey(false, s.mode, s.connectedSince, s.exitEpoch, retry, cf)
                    Status.DISCONNECTED -> ExitKey(true, ConnectionMode.FIREFOX, 0, tick, retry, cf)
                    else -> null
                }
            }.distinctUntilChanged().collectLatest { key ->
                if (key == null) {
                    _exit.value = ExitUi.Hidden
                    return@collectLatest
                }
                val before = _exit.value
                // Within one connection a new question keeps the address
                // shown until the answer comes.
                val keep = before is ExitUi.Ready && before.direct == key.direct && !key.direct && lastExitSince == key.since
                if (!keep) {
                    // The last address of this connection, at once, marked
                    // as the last one, while it is asked again.
                    val cached = withContext(Dispatchers.IO) {
                        runCatching { ExitCache.find(app, ExitCache.key(key.direct, key.mode, vpn.value.server)) }.getOrNull()
                    }
                    _exit.value = cached?.let {
                        ExitUi.Ready(it.ip, it.country, it.city, key.direct, it.source, cached = true, org = it.org, asn = it.asn)
                    } ?: ExitUi.Loading(key.direct)
                }
                lastExitSince = key.since
                // Let a restarting engine (another location) settle, and
                // ask only while someone can see Home.
                delay(if (key.direct) DIRECT_SETTLE_MS else EXIT_SETTLE_MS)
                var got: ExitInfo? = null
                for (attempt in EXIT_BACKOFF_MS.indices) {
                    if (attempt > 0) delay(EXIT_BACKOFF_MS[attempt])
                    visible.first { it }
                    AppExitLookup.log("ask #$attempt direct=${key.direct} mode=${key.mode} epoch=${key.epoch}")
                    // The core asks through the VPN in every mode (or directly
                    // with it off).
                    got = try {
                        EngineCore.exit(key.direct, key.cloudflareOnly).also { AppExitLookup.log("core: ${it.ip} ${it.country} AS${it.asn}") }
                            .takeIf { ExitCheck.validIp(it.ip) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppExitLookup.log("core failed: ${e.javaClass.simpleName} ${e.message}")
                        null
                    }
                    // Apart from the core: from the app itself, directly with
                    // the VPN off, over the VPN's network when Android allows
                    // it while connected.
                    if (got == null) {
                        got = try {
                            AppExitLookup.lookup(app, throughVpn = !key.direct, cloudflareOnly = key.cloudflareOnly)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppExitLookup.log("app lookup failed: ${e.javaClass.simpleName} ${e.message}")
                            null
                        }
                        AppExitLookup.log("app: ${got?.ip ?: "none"}")
                    }
                    if (got != null) break
                }
                AppExitLookup.log("shown: ${got?.ip ?: "failed"}")
                if (key.direct) lastDirectAt = android.os.SystemClock.elapsedRealtime()
                val shownBefore = _exit.value
                _exit.value = got?.let {
                    ExitUi.Ready(it.ip, ExitCheck.country(it.country), ExitCheck.city(it.city), key.direct, it.source, org = ExitParse.cleanOrg(it.org), asn = it.asn.coerceAtLeast(0))
                } ?: when {
                    keep -> before
                    // The last known address stays, still marked as such.
                    shownBefore is ExitUi.Ready && shownBefore.cached -> shownBefore
                    else -> ExitUi.Failed(key.direct)
                }
                val ready = _exit.value as? ExitUi.Ready
                if (got != null && ready != null) {
                    // Kept for this connection, unless the check was turned
                    // off meanwhile.
                    val name = ExitCache.key(key.direct, key.mode, vpn.value.server)
                    withContext(Dispatchers.IO + NonCancellable) {
                        if (settings.value.ipCheck != IpCheck.OFF) {
                            ExitCache.put(app, name, ExitCache.Entry(ready.ip, ready.country, ready.city, ready.source, System.currentTimeMillis(), ready.org, ready.asn))
                            com.fastvpn.app.WidgetSync.changed(app)
                        }
                    }
                }
            }
        }
    }

    fun retryExit() {
        exitRetry.update { it + 1 }
    }

    // Privacy: the address check on Home. Off also forgets the addresses
    // kept for each connection.
    fun setIpCheck(c: IpCheck) {
        AppSettings.setIpCheck(c)
        if (c == IpCheck.OFF) viewModelScope.launch(Dispatchers.IO) { ExitCache.clear(app) }
    }

    // The leak test (LeakTest): only while connected.
    fun runLeakTest() {
        if (leakJob?.isActive == true) return
        if (vpn.value.status != Status.CONNECTED) {
            _leak.value = LeakUi.Failed(app.getString(R.string.leak_needs_vpn))
            return
        }
        _leak.value = LeakUi.Running
        leakJob = viewModelScope.launch {
            _leak.value = try {
                LeakUi.Done(LeakTest.run(app))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LeakUi.Failed(
                    if ((e as? com.fastvpn.app.EngineException)?.httpCode == 409) app.getString(R.string.leak_needs_vpn)
                    else e.message?.takeIf { it.isNotBlank() } ?: app.getString(R.string.err_generic),
                )
            }
        }
    }

    fun closeLeakTest() {
        leakJob?.cancel()
        leakJob = null
        _leak.value = LeakUi.Idle
    }

    // About: the core's last crash report.
    fun loadCrash() {
        viewModelScope.launch { _crash.value = withContext(Dispatchers.IO) { CoreCrash.last(app) } }
    }

    fun clearCrash() {
        _crash.value = null
        viewModelScope.launch(Dispatchers.IO) { CoreCrash.clear(app) }
    }

    // Home is on screen again with the VPN off: the network may have
    // changed meanwhile, so the phone's own address is asked again, at most
    // once a minute.
    private fun refreshDirectExit() {
        if (vpn.value.status != Status.DISCONNECTED) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastDirectAt != 0L && now - lastDirectAt < DIRECT_REFRESH_MS) return
        directTick.update { it + 1 }
    }

    internal val application: Application get() = app

    internal fun say(res: Int, vararg args: Any) {
        _messages.tryEmit(app.getString(res, *args))
    }

    internal fun sayError(e: Throwable) {
        _messages.tryEmit(e.message?.takeIf { it.isNotBlank() } ?: app.getString(R.string.err_generic))
    }

    // Reads the network interfaces and the private DNS setting: binder calls
    // and a walk of every interface, so off the main thread.
    fun refreshSystem() {
        viewModelScope.launch {
            val (strict, addresses) = withContext(Dispatchers.IO) {
                NetUtil.privateDnsStrict(app) to NetUtil.shareAddresses()
            }
            _privateDnsStrict.value = strict
            _shareAddresses.value = addresses
        }
    }

    fun startCore() {
        if (!engineAvailable) {
            _coreError.value = app.getString(R.string.err_engine_missing)
            return
        }
        viewModelScope.launch {
            try {
                if (!holding) {
                    EngineCore.acquire(app, UI_HOLDER)
                    holding = true
                }
                _coreReady.value = true
                _coreError.value = ""
                refreshMozilla()
                refreshWarp()
            } catch (e: Exception) {
                _coreError.value = e.message.orEmpty()
            }
        }
    }

    override fun onCleared() {
        CoreMonitor.drop(UI_HOLDER)
        if (holding) {
            holding = false
            CoroutineScope(Dispatchers.IO).launch { EngineCore.release(UI_HOLDER) }
        }
    }

    fun refreshMozilla() {
        viewModelScope.launch {
            runCatching { EngineCore.accounts() }.onSuccess {
                _accounts.value = it
                _accountsLoaded.value = true
            }
            runCatching { EngineCore.locations() }.onSuccess { fresh ->
                // A ping still running (the screen was left and opened
                // again): the figures it already streamed are kept.
                if (_pinging.value) {
                    val now = _locations.value.associateBy { it.code.uppercase() }
                    _locations.value = fresh.map { l -> now[l.code.uppercase()]?.let { l.copy(ping = it.ping) } ?: l }
                } else {
                    _locations.value = fresh
                }
            }
        }
    }

    fun refreshWarp() {
        viewModelScope.launch {
            runCatching { EngineCore.warp() }.onSuccess {
                _warp.value = it
                if (_warpEndpoints.value.isEmpty()) _warpEndpoints.value = it.endpoints
            }
        }
    }

    fun setMode(m: ConnectionMode) {
        if (m == settings.value.mode) return
        if (m == ConnectionMode.DNSTT && !settings.value.dnsttConfigured) {
            say(R.string.dnstt_set_up_first)
        }
        if (m == ConnectionMode.SSH && !settings.value.sshConfigured) {
            say(R.string.ssh_set_up_first)
        }
        if (m == ConnectionMode.AWG && !settings.value.awgConfigured) {
            say(R.string.awg_set_up_first)
        }
        if (vpn.value.status != Status.DISCONNECTED) {
            say(R.string.mode_locked_while_on)
            return
        }
        AppSettings.setMode(m)
    }

    fun clearError() = VpnState.clearError()

    fun disconnect() = VpnControl.disconnect(app)

    // After the user allowed the VPN. With "Fastest" chosen in Firefox mode,
    // every connect first measures the locations and takes the fastest.
    fun connect() {
        val s = settings.value
        if (s.mode == ConnectionMode.FIREFOX && s.mozFastest) {
            findFastestThenConnect()
            return
        }
        startVpn()
    }

    private fun startVpn() {
        if (!VpnControl.connect(app)) VpnState.disconnected(R.string.err_vpn_permission)
    }

    private val _finding = MutableStateFlow(false)

    // The fastest location is being looked for before connecting.
    val finding: StateFlow<Boolean> = _finding
    private var findJob: Job? = null

    private fun findFastestThenConnect() {
        if (findJob?.isActive == true) return
        VpnState.clearError()
        findJob = viewModelScope.launch {
            _finding.value = true
            try {
                val best = try {
                    EngineCore.ensureStarted(app)
                    Fastest.best(measureLocations())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (best != null) {
                    runCatching { Fastest.use(best) }
                } else {
                    // None answered: the location used last.
                    say(R.string.ping_failed)
                    runCatching { EngineCore.setLocation(settings.value.mozLocation) }
                }
            } finally {
                _finding.value = false
            }
            // A second tap may have stopped it while the location was set
            // (runCatching above does not pass the cancel on).
            if (!isActive) return@launch
            startVpn()
        }
    }

    // A second tap while looking stops it.
    fun cancelFinding() {
        findJob?.cancel()
        findJob = null
    }

    // Locations

    // The user chose a location: Fastest is off from now on.
    fun pickLocation(code: String, name: String) {
        AppSettings.setMozFastest(false)
        applyLocation(code, name)
    }

    private fun applyLocation(code: String, name: String) {
        AppSettings.setMozLocation(code, name)
        // Connected in Firefox mode: Home shows Connecting until a request
        // has gone out through the new location.
        val live = vpn.value.status == Status.CONNECTED && vpn.value.mode == ConnectionMode.FIREFOX
        if (live) VpnState.switching()
        viewModelScope.launch {
            try {
                EngineCore.ensureStarted(app)
                EngineCore.setLocation(code)
                if (live) withTimeoutOrNull(SWITCH_CHECK_MS) { runCatching { EngineCore.exit() } }
                VpnState.exitChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sayError(e)
            } finally {
                VpnState.switchDone()
            }
        }
    }

    // The user chose "Fastest": kept as the choice; while connected in
    // Firefox mode the fastest is looked for and used at once.
    fun selectFastest() {
        AppSettings.setMozFastest(true)
        if (vpn.value.status == Status.CONNECTED && vpn.value.mode == ConnectionMode.FIREFOX) pingLocations(pick = true)
    }

    // Runs the streamed test, the list updating as each server answers;
    // returns the list with the new figures. A test already running is
    // waited for instead of starting another.
    private suspend fun measureLocations(): List<MozLocation> {
        if (_pinging.value) {
            _pinging.first { !it }
            return _locations.value
        }
        _pinging.value = true
        try {
            Fastest.measure { ev ->
                when (ev) {
                    is PingEvent.Start -> _testing.value = ev.codes.map { it.uppercase() }.toSet()
                    is PingEvent.Location -> {
                        mergeLocation(ev.location)
                        _testing.update { it - ev.location.code.uppercase() }
                    }
                    is PingEvent.Result -> _testing.value = emptySet()
                }
            }
            // The full list (names, the recommended one) with the new figures.
            runCatching { EngineCore.locations() }.onSuccess { if (it.isNotEmpty()) _locations.value = it }
            return _locations.value
        } finally {
            _testing.value = emptySet()
            _pinging.value = false
        }
    }

    // The ping the user started from the locations list. It runs in the
    // ViewModel, so leaving the screen (or going to another tab) does not
    // stop it: the list keeps filling and shows where it got to on return.
    private var pingJob: Job? = null

    // Measures every location's real delay; with pick, takes the fastest
    // (keeping the Fastest choice as it is). A ping already running is left
    // alone (never two at once).
    fun pingLocations(pick: Boolean = false) {
        if (_pinging.value || pingJob?.isActive == true) return
        pingJob = viewModelScope.launch {
            try {
                val list = measureLocations()
                if (pick) {
                    val best = Fastest.best(list)
                    if (best != null) applyLocation(best.code, best.name) else say(R.string.ping_failed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sayError(e)
            }
        }
    }

    // Stop on the locations list: ends the running ping (or the fastest
    // being looked for before connecting); the figures that came stay.
    fun cancelPing() {
        pingJob?.cancel()
        pingJob = null
        if (findJob?.isActive == true) cancelFinding()
    }

    // Puts one measured location in the list in place, keeping its names.
    private fun mergeLocation(l: MozLocation) {
        _locations.update { list ->
            val i = list.indexOfFirst { it.code.equals(l.code, ignoreCase = true) }
            if (i < 0) {
                list + l
            } else {
                list.toMutableList().also { it[i] = it[i].copy(ping = l.ping) }
            }
        }
    }

    // WARP

    // The WARP endpoint scan, in the ViewModel like the pings: leaving the
    // screen does not stop it; Stop does.
    private var scanJob: Job? = null

    fun scanWarp(pick: Boolean = false) {
        if (_scanning.value || scanJob?.isActive == true) return
        _scanning.value = true
        scanJob = viewModelScope.launch {
            try {
                val list = EngineCore.warpScan()
                _warpEndpoints.value = list
                if (list.none { it.ping > 0 }) say(R.string.warp_no_answer)
                else if (pick) pickWarpEndpoint("")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sayError(e)
            } finally {
                _scanning.value = false
            }
        }
    }

    fun cancelWarpScan() {
        scanJob?.cancel()
        scanJob = null
    }

    fun pickWarpEndpoint(endpoint: String) {
        AppSettings.setWarpEndpoint(endpoint)
        viewModelScope.launch {
            runCatching { EngineCore.warpEndpoint(endpoint) }.onFailure { sayError(it) }
            if (vpn.value.mode == ConnectionMode.WARP || vpn.value.mode == ConnectionMode.AUTO) VpnControl.restartIfRunning(app)
        }
    }

    fun setMasqueSni(sni: String) {
        val name = sni.trim().lowercase()
        if (name.isEmpty() || name == settings.value.masqueSni) return
        if (!name.contains('.') || name.any { it == ' ' || it == '/' || it == ':' || it == '@' }) {
            say(R.string.masque_sni_invalid)
            return
        }
        AppSettings.setMasqueSni(name)
        if (vpn.value.mode == ConnectionMode.MASQUE || vpn.value.mode == ConnectionMode.AUTO) VpnControl.restartIfRunning(app)
    }

    fun setMasqueTransport(t: MasqueTransport) {
        if (t == settings.value.masqueTransport) return
        AppSettings.setMasqueTransport(t)
        if (vpn.value.mode == ConnectionMode.MASQUE) VpnControl.restartIfRunning(app)
    }

    fun applyWarpLicense(key: String) {
        if (_licenseBusy.value) return
        viewModelScope.launch {
            _licenseBusy.value = true
            try {
                _warp.value = EngineCore.warpLicense(key.trim())
                say(R.string.warp_license_applied)
                if (vpn.value.mode.tunnel) VpnControl.restartIfRunning(app)
            } catch (e: Exception) {
                sayError(e)
            } finally {
                _licenseBusy.value = false
            }
        }
    }

    // Settings that change the tunnel

    fun setBypassIran(on: Boolean) {
        AppSettings.setBypassIran(on)
        viewModelScope.launch {
            runCatching { EngineCore.setIranDirect(on) }
            // The stream modes (Xray, Psiphon, Tor, dnstt, SSH) leave Iran's
            // networks out of the TUN too (FastVpnService.addRoutes).
            if (vpn.value.mode.tunnel || vpn.value.mode.stream) VpnControl.restartIfRunning(app)
        }
    }

    fun loadIranCoverage() {
        if (Build.VERSION.SDK_INT >= 33 || _iranCoverage.value >= 0) return
        viewModelScope.launch {
            runCatching { EngineCore.iranRoutes() }.onSuccess { _iranCoverage.value = it.coverage }
        }
    }

    fun setSplit(mode: SplitMode, apps: Set<String>) {
        val s = settings.value
        if (s.splitMode == mode && s.splitApps == apps) return
        AppSettings.setSplitMode(mode)
        AppSettings.setSplitApps(apps)
        VpnControl.restartIfRunning(app)
    }

    fun loadApps() {
        if (_apps.value.isNotEmpty()) return
        viewModelScope.launch {
            _apps.value = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                @Suppress("DEPRECATION")
                val found = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
                found.mapNotNull { it.activityInfo?.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != app.packageName }
                    .map {
                        AppEntry(
                            pkg = it.packageName,
                            label = it.loadLabel(pm).toString(),
                            system = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                                (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0,
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
        }
    }

    // Sharing

    fun setShare(on: Boolean, port: Int, user: String, pass: String) {
        if (_shareBusy.value) return
        AppSettings.setShare(port, user, pass)
        if (on && vpn.value.status != Status.CONNECTED) {
            say(R.string.sharing_needs_vpn)
            return
        }
        _shareBusy.value = true
        viewModelScope.launch {
            try {
                // The addresses as they are now (the hotspot may have just
                // been turned on).
                val addresses = withContext(Dispatchers.IO) { NetUtil.shareAddresses() }
                _shareAddresses.value = addresses
                if (on && addresses.isEmpty()) {
                    say(R.string.sharing_no_wifi)
                    return@launch
                }
                val st = EngineCore.setShare(on, addresses, port, user, pass)
                core.value?.let { CoreMonitor.put(it.copy(share = st)) }
            } catch (e: Exception) {
                sayError(e)
            } finally {
                _shareBusy.value = false
            }
        }
    }

    val shareState: ShareState get() = core.value?.share ?: ShareState()

    // Accounts

    fun removeAccount(id: String) = viewModelScope.launch {
        runCatching { EngineCore.removeAccount(id) }.onFailure { sayError(it) }
        refreshMozilla()
    }

    fun refreshAccount(id: String) = viewModelScope.launch {
        runCatching { EngineCore.refreshAccount(id) }.onFailure { sayError(it) }
        refreshMozilla()
    }

    fun activateAccount(id: String) = viewModelScope.launch {
        runCatching { EngineCore.activateAccount(id) }.onFailure { sayError(it) }
        refreshMozilla()
    }

    // Sign-in

    private var signInId = ""
    private var follow: Job? = null

    fun resetSignIn() {
        follow?.cancel()
        if (signInId.isNotEmpty()) {
            val id = signInId
            CoroutineScope(Dispatchers.IO).launch { EngineCore.cancelSignIn(id) }
        }
        signInId = ""
        _signIn.value = SignInUi.Idle
    }

    fun startSignIn(email: String, password: String) {
        follow?.cancel()
        _signIn.value = SignInUi.Working
        viewModelScope.launch {
            try {
                EngineCore.ensureStarted(app)
                followSignIn(EngineCore.startSignIn(email.trim(), password))
            } catch (e: Exception) {
                _signIn.value = SignInUi.Failed(R.string.si_failed, e.message.orEmpty())
            }
        }
    }

    fun browserSession(email: String, token: String) {
        follow?.cancel()
        viewModelScope.launch {
            try {
                followSignIn(EngineCore.startBrowserSignIn(email, token))
            } catch (e: Exception) {
                _signIn.value = SignInUi.Failed(R.string.si_failed, e.message.orEmpty())
            }
        }
    }

    fun answer(value: String) {
        val id = signInId.ifEmpty { return }
        _signIn.value = SignInUi.Working
        viewModelScope.launch {
            try {
                show(EngineCore.answer(id, value.trim()))
            } catch (e: Exception) {
                _signIn.value = SignInUi.Failed(R.string.si_failed, e.message.orEmpty())
            }
        }
    }

    private fun followSignIn(first: SignInStep) {
        signInId = first.id
        show(first)
        follow?.cancel()
        follow = viewModelScope.launch {
            var last = first
            while (isActive && !last.finished) {
                delay(1_000)
                last = try {
                    EngineCore.signIn(first.id)
                } catch (e: Exception) {
                    continue
                }
                val cur = _signIn.value
                if (cur is SignInUi.Step && cur.s.step == last.step && cur.s.error == last.error && cur.s.captcha == last.captcha) continue
                show(last)
            }
        }
    }

    private fun show(s: SignInStep) {
        _signIn.value = when (s.step) {
            "working" -> SignInUi.Working
            "done" -> {
                signInId = ""
                refreshMozilla()
                SignInUi.Done
            }
            "failed", "cancelled" -> {
                signInId = ""
                val res = EngineErrors.signInMessage(s.errorCode).takeIf { it != 0 } ?: R.string.si_failed
                SignInUi.Failed(res, s.error.ifBlank { s.message })
            }
            else -> SignInUi.Step(s)
        }
    }

    suspend fun openSignInProxy(): String? = try {
        EngineCore.ensureStarted(app)
        EngineCore.openSignInProxy().ifBlank { null }
    } catch (e: Exception) {
        null
    }

    fun closeSignInProxy() {
        CoroutineScope(Dispatchers.IO + NonCancellable).launch { EngineCore.closeSignInProxy() }
    }

    companion object {
        private const val UI_HOLDER = "ui"

        // How long a location move waits for a request through the new one.
        private const val SWITCH_CHECK_MS = 20_000L
        private const val STATUS_POLL_MS = 2_000L
        private const val EXIT_SETTLE_MS = 700L
        private const val DIRECT_SETTLE_MS = 300L
        private const val DIRECT_REFRESH_MS = 60_000L

        // Pauses before each attempt: four tries within about half a minute
        // (each answers within the core's 15 s).
        private val EXIT_BACKOFF_MS = longArrayOf(0L, 2_000L, 4_000L, 8_000L)
    }
}
