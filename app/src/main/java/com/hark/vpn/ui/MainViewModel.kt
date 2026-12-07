package com.hark.vpn.ui

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hark.vpn.AppSettings
import com.hark.vpn.ArmanCore
import com.hark.vpn.ArmanErrors
import com.hark.vpn.ConnectionMode
import com.hark.vpn.CoreBridge
import com.hark.vpn.HarkVpnService
import com.hark.vpn.MozAccount
import com.hark.vpn.MozLocation
import com.hark.vpn.R
import com.hark.vpn.ServerList
import com.hark.vpn.ServerMemory
import com.hark.vpn.SignInStep
import com.hark.vpn.Status
import com.hark.vpn.Subscription
import com.hark.vpn.VpnState
import com.hark.vpn.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the Firefox sign-in screen shows. */
sealed interface SignInUi {
    data object Idle : SignInUi
    data object Working : SignInUi
    data class Step(val s: SignInStep) : SignInUi
    data object Done : SignInUi
    data class Failed(val messageRes: Int, val detail: String) : SignInUi
}

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val settings = AppSettings.state
    val vpn = VpnState.state
    val servers = ServerList.items

    private val _accounts = MutableStateFlow<List<MozAccount>>(emptyList())
    val accounts: StateFlow<List<MozAccount>> = _accounts
    private val _locations = MutableStateFlow<List<MozLocation>>(emptyList())
    val locations: StateFlow<List<MozLocation>> = _locations
    private val _coreReady = MutableStateFlow(false)
    val coreReady: StateFlow<Boolean> = _coreReady
    private val _coreError = MutableStateFlow("")
    val coreError: StateFlow<String> = _coreError
    private val _busy = MutableStateFlow(false)
    /** A list refresh / ping test is running. */
    val busy: StateFlow<Boolean> = _busy
    private val _signIn = MutableStateFlow<SignInUi>(SignInUi.Idle)
    val signIn: StateFlow<SignInUi> = _signIn
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    val armanAvailable: Boolean = ArmanCore.isAvailable(app)
    private var holding = false

    init {
        if (ServerList.items.value.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { ServerList.setServers(Subscription.loadCached(app)) }
        }
        if (settings.value.mode == ConnectionMode.MOZILLA) startCore()
    }

    private fun say(res: Int, vararg args: Any) {
        _messages.tryEmit(app.getString(res, *args))
    }

    // ------------------------------------------------------------------ mode

    fun setMode(m: ConnectionMode) {
        if (vpn.value.status != Status.DISCONNECTED) {
            say(R.string.mode_locked_while_on)
            return
        }
        AppSettings.setMode(m)
        if (m == ConnectionMode.MOZILLA) startCore()
    }

    fun startCore() {
        if (!armanAvailable) {
            _coreError.value = app.getString(R.string.err_arman_missing)
            return
        }
        viewModelScope.launch {
            try {
                if (!holding) {
                    ArmanCore.acquire(app, UI_HOLDER)
                    holding = true
                }
                _coreReady.value = true
                _coreError.value = ""
                refreshMozilla()
            } catch (e: Exception) {
                _coreError.value = e.message.orEmpty()
            }
        }
    }

    fun refreshMozilla() {
        viewModelScope.launch {
            runCatching { _accounts.value = ArmanCore.accounts() }
            runCatching { _locations.value = ArmanCore.locations() }
        }
    }

    override fun onCleared() {
        if (holding) {
            holding = false
            CoroutineScope(Dispatchers.IO).launch { ArmanCore.release(UI_HOLDER) }
        }
    }

    // ------------------------------------------------------------------ VPN

    fun startVpnService() {
        val intent = Intent(app, HarkVpnService::class.java).setAction(HarkVpnService.ACTION_CONNECT)
        VpnState.start(settings.value.mode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent) else app.startService(intent)
    }

    fun disconnect() {
        app.startService(Intent(app, HarkVpnService::class.java).setAction(HarkVpnService.ACTION_DISCONNECT))
    }

    private fun switchIfConnected(mode: ConnectionMode) {
        val s = vpn.value
        if (s.mode == mode && (s.status == Status.CONNECTED || s.status == Status.CONNECTING)) {
            app.startService(Intent(app, HarkVpnService::class.java).setAction(HarkVpnService.ACTION_SWITCH))
        }
    }

    fun clearError() = VpnState.clearError()

    // ------------------------------------------------------------------ VLESS servers

    /** "" = automatic. */
    fun pickVless(key: String) {
        ServerMemory.setManual(app, key)
        switchIfConnected(ConnectionMode.VLESS)
    }

    fun refreshSubscription() {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val list = withContext(Dispatchers.IO) { Subscription.loadServers(app) }
                ServerList.setServers(list)
                if (list.isEmpty()) say(R.string.err_no_servers) else say(R.string.servers_updated, list.size)
            } finally {
                _busy.value = false
            }
        }
    }

    private var testJob: Job? = null

    /** Real-delay test of every VLESS server (throw-away Xray instances, as the service does). */
    fun testVless() {
        if (testJob?.isActive == true) return
        testJob = viewModelScope.launch(Dispatchers.IO) {
            _busy.value = true
            try {
                CoreBridge.init(app)
                val sem = Semaphore(Config.MAX_PARALLEL_TESTS)
                ServerList.items.value.map { item ->
                    async {
                        sem.withPermit {
                            ServerList.setPing(item.server.key, ServerList.PING_TESTING)
                            val d = async { CoreBridge.measureServer(item.server) }
                            val p = withTimeoutOrNull(Config.SERVER_TEST_TIMEOUT_MS) { d.await() } ?: -1L
                            ServerList.setPing(item.server.key, if (p > 0) p else ServerList.PING_FAILED)
                        }
                    }
                }.awaitAll()
            } finally {
                _busy.value = false
            }
        }
    }

    fun importLinks(text: String) {
        val n = AppSettings.importLinks(text)
        if (n > 0) {
            say(R.string.imported_n, n)
            viewModelScope.launch(Dispatchers.IO) { ServerList.setServers(Subscription.loadCached(app)) }
        } else {
            say(R.string.imported_none)
        }
    }

    fun clearCustom() {
        AppSettings.clearCustom()
        viewModelScope.launch(Dispatchers.IO) { ServerList.setServers(Subscription.loadCached(app)) }
    }

    fun saveSubUrl(url: String) {
        AppSettings.setSubUrl(url)
        say(R.string.saved)
        refreshSubscription()
    }

    // ------------------------------------------------------------------ Mozilla locations

    fun pickLocation(code: String, name: String) {
        AppSettings.setMozLocation(code, name)
        viewModelScope.launch {
            try {
                ArmanCore.setLocation(code)
                switchIfConnected(ConnectionMode.MOZILLA)
            } catch (e: Exception) {
                _messages.tryEmit(e.message.orEmpty())
            }
        }
    }

    fun testLocations() {
        if (_busy.value) return
        if (vpn.value.status != Status.CONNECTED || vpn.value.mode != ConnectionMode.MOZILLA) {
            say(R.string.ping_needs_connection)
            return
        }
        viewModelScope.launch {
            _busy.value = true
            try {
                _locations.value = ArmanCore.pingLocations()
            } catch (e: Exception) {
                _messages.tryEmit(e.message.orEmpty())
            } finally {
                _busy.value = false
            }
        }
    }

    // ------------------------------------------------------------------ Firefox accounts

    fun removeAccount(id: String) = viewModelScope.launch {
        runCatching { ArmanCore.removeAccount(id) }.onFailure { _messages.tryEmit(it.message.orEmpty()) }
        refreshMozilla()
    }

    fun refreshAccount(id: String) = viewModelScope.launch {
        runCatching { ArmanCore.refreshAccount(id) }.onFailure { _messages.tryEmit(it.message.orEmpty()) }
        refreshMozilla()
    }

    fun activateAccount(id: String) = viewModelScope.launch {
        runCatching { ArmanCore.activateAccount(id) }.onFailure { _messages.tryEmit(it.message.orEmpty()) }
        refreshMozilla()
    }

    private var signInId = ""
    private var follow: Job? = null

    fun resetSignIn() {
        follow?.cancel()
        if (signInId.isNotEmpty()) {
            val id = signInId
            CoroutineScope(Dispatchers.IO).launch { ArmanCore.cancelSignIn(id) }
        }
        signInId = ""
        _signIn.value = SignInUi.Idle
    }

    fun startSignIn(email: String, password: String) {
        follow?.cancel()
        _signIn.value = SignInUi.Working
        viewModelScope.launch {
            try {
                ArmanCore.ensureStarted(app)
                followSignIn(ArmanCore.startSignIn(email.trim(), password))
            } catch (e: Exception) {
                _signIn.value = SignInUi.Failed(R.string.si_failed, e.message.orEmpty())
            }
        }
    }

    /** The in-app Mozilla page signed in: the core takes the session over (it waits for any code the page asks). */
    fun browserSession(email: String, token: String) {
        follow?.cancel()
        viewModelScope.launch {
            try {
                followSignIn(ArmanCore.startBrowserSignIn(email, token))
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
                show(ArmanCore.answer(id, value.trim()))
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
                    ArmanCore.signIn(first.id)
                } catch (e: Exception) {
                    continue
                }
                // While the user types an answer, keep the step on screen (only replace on a real change).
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
                val res = ArmanErrors.signInMessage(s.errorCode).takeIf { it != 0 } ?: R.string.si_failed
                SignInUi.Failed(res, s.error.ifBlank { s.message })
            }
            else -> SignInUi.Step(s)
        }
    }

    suspend fun openSignInProxy(): String? = try {
        ArmanCore.ensureStarted(app)
        ArmanCore.openSignInProxy().ifBlank { null }
    } catch (e: Exception) {
        null
    }

    fun closeSignInProxy() {
        CoroutineScope(Dispatchers.IO + NonCancellable).launch { ArmanCore.closeSignInProxy() }
    }

    companion object {
        private const val UI_HOLDER = "ui"
    }
}
