package com.fastvpn.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.fastvpn.app.ui.Countries
import com.fastvpn.app.ui.Format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

class FastVpnService : VpnService() {
    companion object {
        const val ACTION_CONNECT = "com.fastvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.fastvpn.app.DISCONNECT"
        const val ACTION_RESTART = "com.fastvpn.app.RESTART"
        private const val TAG = "FastVpn"
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "fastvpn_status"
        private const val HOLDER = "vpn"
        private const val STOP_TIMEOUT_MS = 6_000L
        private const val SHARE_FOLLOW_DELAY_MS = 2_000L

        // How often (in status ticks of a second) sharing checks that it
        // listens on the phone's current Wi-Fi and hotspot addresses.
        private const val SHARE_FOLLOW_TICKS = 5

        // The speed line in the notification: at most this often, and only
        // while the screen is on (nobody reads it otherwise, and each update
        // wakes the system UI).
        private const val NOTIF_SPEED_MS = 3_000L

        // How often the service needs the core's status with the screen
        // off: only to follow the state, so less often.
        private const val STATUS_SCREEN_OFF_MS = 3_000L

        // The holder name in CoreMonitor.
        private const val MONITOR = "vpn"
    }

    // How a session ended: what to tell the user, and whether trying again
    // can help.
    private class Ended(val errorRes: Int, val detail: String = "", val retry: Boolean = true)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stopping = false

    // The network the session connected on (NetOperator.key).
    private var network = ""

    // Set by ACTION_RESTART: the next session establishes a fresh TUN.
    @Volatile
    private var rebuildTun = false

    // ACTION_CONNECT arrived while stop() was running.
    @Volatile
    private var connectAfterStop = false

    private var engineHeld = false
    private var sessionStart = 0L
    private var lastTitle = ""
    private var lastText = ""

    @Volatile
    private var lastSpeedAt = 0L

    @Volatile
    private var screenOn = true
    private var screenReceiver: BroadcastReceiver? = null

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppSettings.init(this)
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                connectAfterStop = false
                if (job == null && !stopping) {
                    stopForegroundCompat()
                    stopSelf()
                    if (VpnState.isActive) VpnState.disconnected()
                } else {
                    stop(0)
                }
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                val running = job
                if (running?.isActive == true && !stopping) {
                    // A restart applies changed settings (mode, split tunnel,
                    // Iranian routes): the next session builds a new TUN
                    // instead of reusing the one the kill switch keeps, whose
                    // MTU, DNS, routes and app list are the old ones.
                    rebuildTun = true
                    // Home shows Connecting at once, with the new mode, until
                    // the new session is up.
                    VpnState.restarting(AppSettings.value.mode)
                    job = scope.launch {
                        running.cancelAndJoin()
                        runCatching { EngineCore.stopVpn() }
                        run()
                    }
                }
                return START_STICKY
            }
        }
        // ACTION_CONNECT, the always-on VPN (android.net.VpnService), or a
        // restart of the service by the system.
        AlwaysOn.record(this)
        if (!goForeground()) {
            VpnState.disconnected(R.string.err_generic)
            stopSelf()
            return START_NOT_STICKY
        }
        if (stopping) {
            // Connect pressed while the last session is still being torn
            // down: start again once that is done, instead of losing the tap.
            connectAfterStop = true
            return START_STICKY
        }
        if (job?.isActive == true) return START_STICKY
        VpnState.start(AppSettings.value.mode)
        job = scope.launch { run() }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN revoked or another VPN started")
        connectAfterStop = false
        stop(0)
    }

    override fun onDestroy() {
        scope.cancel()
        CoreMonitor.drop(MONITOR)
        stopWatchingScreen()
        stopWatchingNetwork()
        if (engineHeld) {
            engineHeld = false
            CoroutineScope(Dispatchers.IO).launch {
                withTimeoutOrNull(STOP_TIMEOUT_MS) { EngineCore.stopVpn() }
                EngineCore.release(HOLDER)
            }
        }
        closeTun()
        if (VpnState.isActive) VpnState.disconnected()
        super.onDestroy()
    }

    // Runs sessions until the user stops, reconnecting with growing pauses.
    private suspend fun run() {
        var pause = Config.RECONNECT_MIN_MS
        while (scope.isActive) {
            val mode = AppSettings.value.mode
            val ended = try {
                session(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "session failed", e)
                Ended(R.string.err_generic, e.message.orEmpty())
            }
            val s = AppSettings.value
            // The kill switch implies trying again: tearing the TUN down on a
            // failure would let traffic out around the VPN. A failure that
            // retrying cannot fix (no account, no permission) still stops.
            if (!ended.retry || !(s.autoReconnect || s.killSwitch)) {
                stop(ended.errorRes, ended.detail)
                return
            }
            runCatching { EngineCore.stopVpn() }
            // "Fastest": reconnects keep the location found at connect; only
            // when the connection to it failed is the fastest looked for again.
            if (mode == ConnectionMode.FIREFOX && s.mozFastest) {
                runCatching { if (Fastest.repick()) Log.i(TAG, "fastest: moved to another location after a failure") }
            }
            // With the kill switch the TUN stays and nothing leaves outside
            // the tunnel while it is down.
            if (!s.killSwitch) closeTun()
            VpnState.set(Status.RECONNECTING, blocked = tun != null)
            updateNotification(getString(if (tun != null) R.string.status_blocked else R.string.status_reconnecting))
            delay(pause)
            pause = (pause * 2).coerceAtMost(Config.RECONNECT_MAX_MS)
        }
    }

    private suspend fun session(mode: ConnectionMode): Ended {
        if (!EngineCore.isAvailable(this)) return Ended(R.string.err_engine_missing, retry = false)
        updateNotification(getString(R.string.status_starting_engine))
        try {
            EngineCore.acquire(this, HOLDER)
            engineHeld = true
        } catch (e: EngineException) {
            return Ended(R.string.err_engine_stopped, e.message.orEmpty())
        }
        val s = AppSettings.value
        var routes: IranRoutes? = null
        var firefoxReady = false
        // A chain runs as a stream mode in the core, whatever mode is chosen.
        val chain = s.chainActive
        val tunMode = if (chain) ConnectionMode.DIRECT else mode
        if (chain) {
            if (ConnectionMode.DNSTT in s.chainHops && !s.dnsttConfigured) return Ended(R.string.err_dnstt_not_set, retry = false)
            if (ConnectionMode.SSH in s.chainHops && !s.sshConfigured) return Ended(R.string.err_ssh_not_set, retry = false)
            if (ConnectionMode.AWG in s.chainHops && !s.awgConfigured) return Ended(R.string.err_awg_not_set, retry = false)
            if (ConnectionMode.FIREFOX in s.chainHops) {
                if (EngineCore.accounts().none { it.enabled }) return Ended(R.string.err_no_account, retry = false)
                runCatching { EngineCore.setIranDirect(s.bypassIran) }
                EngineCore.command("net 1")
            }
            if (ConnectionMode.WARP in s.chainHops) runCatching { EngineCore.warpEndpoint(s.warpEndpoint) }
            if (s.bypassIran) routes = runCatching { EngineCore.iranRoutes() }.getOrNull()
        } else when (mode) {
            ConnectionMode.FIREFOX -> {
                if (EngineCore.accounts().none { it.enabled }) return Ended(R.string.err_no_account, retry = false)
                runCatching { EngineCore.setIranDirect(s.bypassIran) }
                EngineCore.command("net 1")
                EngineCore.command("on")
            }
            ConnectionMode.WARP, ConnectionMode.MASQUE, ConnectionMode.AUTO,
            ConnectionMode.XRAY, ConnectionMode.PSIPHON, ConnectionMode.TOR, ConnectionMode.DNSTT, ConnectionMode.SSH,
            ConnectionMode.DIRECT, ConnectionMode.AWG -> {
                if (mode == ConnectionMode.DNSTT && !s.dnsttConfigured) return Ended(R.string.err_dnstt_not_set, retry = false)
                if (mode == ConnectionMode.AWG && !s.awgConfigured) return Ended(R.string.err_awg_not_set, retry = false)
                if (mode == ConnectionMode.SSH && !s.sshConfigured) return Ended(R.string.err_ssh_not_set, retry = false)
                if (mode == ConnectionMode.WARP || mode == ConnectionMode.AUTO) runCatching { EngineCore.warpEndpoint(s.warpEndpoint) }
                if (s.bypassIran) routes = runCatching { EngineCore.iranRoutes() }.getOrNull()
                // Auto ends with Firefox when an account is there.
                if (mode == ConnectionMode.AUTO && runCatching { EngineCore.accounts().any { it.enabled } }.getOrDefault(false)) {
                    runCatching { EngineCore.setIranDirect(s.bypassIran) }
                    EngineCore.command("net 1")
                    firefoxReady = true
                }
            }
        }
        VpnState.set(Status.CONNECTING, blocked = false)
        updateNotification(getString(R.string.status_connecting))
        if (rebuildTun && tun != null) {
            rebuildTun = false
            // The new interface first, then the old one closed: Android moves
            // the traffic to the new TUN, so nothing leaks in between.
            val fresh = establishTun(tunMode, routes) ?: return Ended(R.string.err_vpn_permission, retry = false)
            val old = tun
            tun = fresh
            runCatching { old?.close() }
        }
        rebuildTun = false
        val pfd = tun ?: establishTun(tunMode, routes)?.also { tun = it }
            ?: return Ended(R.string.err_vpn_permission, retry = false)
        watchNetwork()
        val mtu = if (tunMode.tunnel) Config.MTU_WARP else Config.MTU_FIREFOX
        val masque = MasqueOptions(s.masqueSni, s.masqueTransport.wire, s.masqueEndpoint)
        // The Xray configs are read apart from the main thread at start.
        AppSettings.awaitConfigs()
        network = NetOperator.key(this)
        val wire = if (chain) "chain" else mode.wire
        EngineCore.sendTun(this, pfd, wire, mtu, masque, firefoxReady, ModeRequest.of(AppSettings.value, network))?.let { err ->
            if (chain) return Ended(R.string.err_chain_failed, err)
            val res = when (mode) {
                ConnectionMode.WARP -> R.string.err_warp_failed
                ConnectionMode.MASQUE -> R.string.err_masque_failed
                ConnectionMode.AUTO -> R.string.err_auto_failed
                ConnectionMode.FIREFOX -> R.string.err_tun_failed
                ConnectionMode.XRAY -> R.string.err_xray_failed
                ConnectionMode.PSIPHON -> R.string.err_psiphon_failed
                ConnectionMode.TOR -> R.string.err_tor_failed
                ConnectionMode.DNSTT -> R.string.err_dnstt_failed
                ConnectionMode.SSH -> R.string.err_ssh_failed
                ConnectionMode.DIRECT -> R.string.err_direct_failed
                ConnectionMode.AWG -> R.string.err_awg_failed
            }
            VpnState.failedOn(mode, network)
            return Ended(res, err)
        }
        return monitor()
    }

    // Follows the core's state until the session ends: each second with
    // the screen on, less often with it off. The status comes from
    // CoreMonitor, which the screen shares, so the core is asked once for
    // both.
    private suspend fun monitor(): Ended {
        watchScreen()
        Usage.init(this)
        Usage.sessionStarted()
        CoreMonitor.want(MONITOR, statusInterval())
        try {
            return follow()
        } finally {
            CoreMonitor.drop(MONITOR)
            Usage.flush()
        }
    }

    private fun statusInterval() = if (screenOn) Config.STATUS_INTERVAL_MS else STATUS_SCREEN_OFF_MS

    private suspend fun follow(): Ended {
        var named = false
        var tick = 0
        var seq = CoreMonitor.samples.value.seq
        while (true) {
            val sample = CoreMonitor.next(seq)
            seq = sample.seq
            tick++
            val st = sample.status
            if (sample.failed || st == null) {
                if (!EngineCore.isRunning) return Ended(R.string.err_engine_stopped)
                continue
            }
            if (st.state == "off" || st.state.isEmpty()) return Ended(R.string.err_tun_failed)
            if (st.mode == "firefox" && !st.coreOn) {
                val code = engineFailure()
                val retry = code in setOf("no_network", "unreachable", "server", "", "waiting_for_network", "other")
                return Ended(EngineErrors.messageFor(code), engineDetail, retry)
            }
            VpnState.stats(st.pingMs, st.down, st.up, st.totalDown, st.totalUp)
            Usage.sample(st.totalDown, st.totalUp)
            // Turning the hotspot on need not change the phone's own network,
            // so no callback says it: look now and then.
            if (st.share.on && tick % SHARE_FOLLOW_TICKS == 0) runCatching { EngineCore.followShareAddresses(st.share) }
            when (st.state) {
                "connected" -> {
                    if (sessionStart == 0L) sessionStart = SystemClock.elapsedRealtime()
                    // Auto: what worked is tried first next time on this network.
                    if (st.auto && st.step.isNotEmpty()) AppSettings.rememberAuto(network, st.step)
                    // Another location or server was chosen: Connecting until
                    // the move is done (VpnState.switching).
                    if (VpnState.isSwitching()) {
                        if (VpnState.state.value.status != Status.CONNECTING) VpnState.holdConnecting()
                        continue
                    }
                    val cur = VpnState.state.value
                    if (!named || tick % 15 == 0 || cur.status != Status.CONNECTED) {
                        // A failed read keeps the name already shown.
                        val got = locationName(st)
                        val (name, code) = got
                            ?: (cur.server.ifEmpty { getString(R.string.status_connected) } to cur.serverCode)
                        VpnState.connected(name, code, sessionStart)
                        // The core moved to another country by itself (a
                        // stream path that reconnected elsewhere): the
                        // address shown on Home is asked again.
                        if (named && code.isNotEmpty() && cur.serverCode.isNotEmpty() && !code.equals(cur.serverCode, ignoreCase = true)) {
                            VpnState.exitChanged()
                        }
                        if (got != null) named = true
                    }
                    connectedNotification(st.down, st.up)
                }
                "reconnecting" -> {
                    VpnState.set(Status.RECONNECTING, blocked = true)
                    updateNotification(getString(R.string.status_blocked))
                }
                else -> {
                    if (VpnState.state.value.status != Status.CONNECTING) VpnState.set(Status.CONNECTING)
                }
            }
        }
    }

    // The connected notification: the server at once, the speeds every few
    // seconds and only while the screen is on.
    private fun connectedNotification(down: Long, up: Long) {
        val title = getString(R.string.notif_connected, VpnState.state.value.server)
        val now = SystemClock.elapsedRealtime()
        val speedDue = screenOn && (lastSpeedAt == 0L || now - lastSpeedAt >= NOTIF_SPEED_MS)
        val titleChanged = title != lastTitle
        if (!speedDue && !titleChanged) return
        val text = if (speedDue || lastSpeedAt == 0L) {
            lastSpeedAt = now
            getString(R.string.notif_speed, Format.speed(down), Format.speed(up))
        } else {
            lastText
        }
        updateNotification(text, title = title)
    }

    private fun watchScreen() {
        if (screenReceiver != null) return
        screenOn = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
                // On again: the next status shows the speeds at once.
                if (screenOn) lastSpeedAt = 0L
                CoreMonitor.want(MONITOR, statusInterval())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            // System broadcasts; RECEIVER_NOT_EXPORTED is enough for them.
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, filter, RECEIVER_NOT_EXPORTED) else registerReceiver(r, filter)
            screenReceiver = r
        }
    }

    private fun stopWatchingScreen() {
        val r = screenReceiver ?: return
        screenReceiver = null
        runCatching { unregisterReceiver(r) }
    }

    private var engineDetail = ""

    private suspend fun engineFailure(): String = try {
        val st = EngineCore.status()
        val proxy = st.optJSONObject("proxy")
        engineDetail = proxy?.optString("wake_error").orEmpty().ifEmpty { st.optJSONObject("state")?.optString("message").orEmpty() }
        st.optString("connect_failure").ifEmpty {
            proxy?.optString("wake_error_code").orEmpty().ifEmpty { st.optJSONObject("state")?.optString("code").orEmpty() }
        }
    } catch (e: Exception) {
        engineDetail = e.message.orEmpty()
        ""
    }

    // The place the traffic leaves from: the country in the phone's language,
    // and the city only when the server names one.
    // Null when the core could not be asked.
    private suspend fun locationName(st: CoreStatus): Pair<String, String>? {
        val mode = st.mode
        val auto = st.auto
        val prefix = if (auto) getString(R.string.mode_auto) + " · " else ""
        if (mode == "warp") {
            val w = runCatching { EngineCore.warp() }.getOrNull()
            val label = getString(R.string.mode_warp) + if (w?.plus == true) " +" else ""
            return prefix + label to "warp"
        }
        val stream = mapOf(
            "xray" to R.string.mode_xray, "psiphon" to R.string.mode_psiphon, "tor" to R.string.mode_tor,
            "dnstt" to R.string.mode_dnstt, "ssh" to R.string.mode_ssh, "direct" to R.string.mode_direct,
        )[mode]
        if (stream != null) {
            // The status just read names it: no second question.
            val via = st.via
            return prefix + getString(stream) + (if (via.isNotEmpty()) " ($via)" else "") to "warp"
        }
        if (mode == "masque") {
            val m = runCatching { EngineCore.masque() }.getOrNull()
            val how = m?.let { listOf(it.transport.uppercase(), it.sni).filter { p -> p.isNotBlank() }.joinToString(" · ") }.orEmpty()
            return prefix + getString(R.string.mode_masque) + (if (how.isNotEmpty()) " ($how)" else "") to "warp"
        }
        return try {
            val st = EngineCore.status()
            val proxy = st.optJSONObject("proxy")
            val exit = st.optJSONObject("exit")
            val code = proxy?.optString("country_code").orEmpty().ifEmpty { exit?.optString("country_code").orEmpty() }
            val city = proxy?.optString("city_name").orEmpty().ifEmpty { exit?.optString("city").orEmpty() }
            val fallback = proxy?.optString("country_name").orEmpty().ifEmpty { getString(R.string.mozilla_servers) }
            Countries.label(this, code, city, fallback) to code.lowercase()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun establishTun(mode: ConnectionMode, routes: IranRoutes?): ParcelFileDescriptor? {
        val s = AppSettings.value
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(if (mode.tunnel) Config.MTU_WARP else Config.MTU_FIREFOX)
            .addAddress(Config.VPN_ADDRESS, Config.VPN_PREFIX)
            // IPv6 into the tunnel too, always, even when the way out has no
            // IPv6: v6 traffic is then captured and dropped by the core
            // instead of leaking around the VPN on the phone's own network.
            .addAddress(Config.VPN_ADDRESS_V6, Config.VPN_PREFIX_V6)
            .addRoute("::", 0)
        // DNS only through the tunnel: the servers below are routed into it
        // (0.0.0.0/0, or their own /32 routes in addRoutes), and the core
        // takes every query to port 53 anyway. Stream modes answer DNS in the
        // core with fake addresses, as Firefox mode does.
        if (mode.tunnel) Config.WARP_DNS.forEach { b.addDnsServer(it) } else b.addDnsServer(Config.VPN_DNS)
        // Non-blocking, as the core's netstack expects (it sets O_NONBLOCK on
        // the descriptor itself too); this is the Builder's default, stated
        // here so it is not changed by accident.
        b.setBlocking(false)
        addRoutes(b, mode, routes)
        when (s.splitMode) {
            SplitMode.ONLY -> {
                var any = false
                for (app in s.splitApps) {
                    if (app == packageName) continue
                    try {
                        b.addAllowedApplication(app)
                        any = true
                    } catch (_: PackageManager.NameNotFoundException) {
                    }
                }
                if (!any) excludeSelf(b)
            }
            else -> {
                excludeSelf(b)
                if (s.splitMode == SplitMode.EXCLUDE) {
                    for (app in s.splitApps) {
                        try {
                            b.addDisallowedApplication(app)
                        } catch (_: PackageManager.NameNotFoundException) {
                        }
                    }
                }
            }
        }
        // As before: the VPN does not make the network metered by itself;
        // Android then takes the underlying network's metered state.
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
        b.setConfigureIntent(mainActivityIntent())
        return try {
            b.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        }
    }

    // The core runs in the app's own process user, so leaving the app out
    // keeps the core's connections outside the VPN.
    private fun excludeSelf(b: Builder) {
        try {
            b.addDisallowedApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(TAG, "cannot exclude own package", e)
        }
    }

    // WARP with Iranian sites directly: Android 13+ leaves Iran's networks
    // out; older versions only route everything else, minus Iran's smaller
    // blocks (iproutes in the core).
    private fun addRoutes(b: Builder, mode: ConnectionMode, routes: IranRoutes?) {
        if (!(mode.tunnel || mode.stream) || routes == null) {
            b.addRoute("0.0.0.0", 0)
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            b.addRoute("0.0.0.0", 0)
            for (r in routes.exclude) {
                val (ip, bits) = splitPrefix(r) ?: continue
                runCatching { b.excludeRoute(IpPrefix(InetAddress.getByName(ip), bits)) }
            }
            return
        }
        var added = 0
        for (r in routes.include) {
            val (ip, bits) = splitPrefix(r) ?: continue
            if (runCatching { b.addRoute(ip, bits) }.isSuccess) added++
        }
        if (added == 0) b.addRoute("0.0.0.0", 0)
        // The DNS servers must be routed into the tunnel whatever happens.
        Config.WARP_DNS.forEach { runCatching { b.addRoute(it, 32) } }
    }

    private fun splitPrefix(s: String): Pair<String, Int>? {
        val i = s.indexOf('/')
        if (i <= 0) return null
        val bits = s.substring(i + 1).toIntOrNull() ?: return null
        return s.substring(0, i) to bits
    }

    private fun closeTun() {
        try {
            tun?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close tun", e)
        }
        tun = null
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun watchNetwork() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            // The core was told there is no network ("net 0"): the next
            // network must be reported, or the core keeps believing the
            // phone is offline (Firefox mode then never rebuilds its session).
            private var reportedLost = false

            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                val changed = (current != null && current != network) || (current == null && reportedLost)
                current = network
                reportedLost = false
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
                if (changed) {
                    scope.launch {
                        runCatching { EngineCore.command("net 1") }
                        VpnState.exitChanged()
                        // The hotspot's or the new Wi-Fi's address comes up a
                        // moment later.
                        delay(SHARE_FOLLOW_DELAY_MS)
                        runCatching { EngineCore.followShareAddresses() }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                reportedLost = true
                scope.launch { runCatching { EngineCore.command("net 0") } }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerBestMatchingNetworkCallback(req, cb, Handler(Looper.getMainLooper()))
            } else {
                cm.registerDefaultNetworkCallback(cb)
            }
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback failed", e)
        }
    }

    private fun stopWatchingNetwork() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
    }

    private fun stop(errorRes: Int, detail: String = "") {
        if (stopping) return
        stopping = true
        VpnState.set(Status.DISCONNECTING)
        val running = job
        CoroutineScope(Dispatchers.IO).launch {
            if (running != null) withTimeoutOrNull(STOP_TIMEOUT_MS) { running.cancelAndJoin() }
            job = null
            withContext(NonCancellable) {
                if (engineHeld) {
                    engineHeld = false
                    withTimeoutOrNull(STOP_TIMEOUT_MS) {
                        // Sharing carries nothing once the VPN is off: stop
                        // listening on the Wi-Fi and hotspot.
                        runCatching { EngineCore.setShare(false, emptyList(), 0, "", "") }
                        EngineCore.stopVpn()
                        runCatching { EngineCore.command("off") }
                    }
                    runCatching { EngineCore.release(HOLDER) }
                }
            }
            withContext(Dispatchers.Main) {
                stopWatchingScreen()
                stopWatchingNetwork()
                sessionStart = 0L
                stopping = false
                closeTun()
                if (connectAfterStop) {
                    connectAfterStop = false
                    // A new session in this same service, still in the
                    // foreground.
                    VpnState.start(AppSettings.value.mode)
                    job = scope.launch { run() }
                } else {
                    stopForegroundCompat()
                    stopSelf()
                    VpnState.disconnected(errorRes, detail)
                }
            }
        }
    }

    private fun stopForegroundCompat() = stopForeground(STOP_FOREGROUND_REMOVE)

    private fun goForeground(): Boolean = try {
        val n = buildNotification(getString(R.string.status_connecting))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "startForeground failed", e)
        false
    }

    private fun mainActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(text: String, title: String = getString(R.string.app_name)): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                    },
                )
            }
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, FastVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_close), getString(R.string.btn_disconnect), stopIntent,
        ).build()
        return builder
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(title)
            .setContentText(text)
            // Expanded, the whole line shows (Persian server names are long).
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(mainActivityIntent())
            .addAction(stopAction)
            .build()
    }

    // Skips updates that change nothing.
    private fun updateNotification(text: String, title: String = getString(R.string.app_name)) {
        if (title == lastTitle && text == lastText) return
        lastTitle = title
        lastText = text
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text, title))
        } catch (e: Exception) {
            Log.w(TAG, "notify failed", e)
        }
    }
}
