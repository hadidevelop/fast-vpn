package com.hark.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Two engines share this one VPN service and its TUN:
 *  - VLESS mode: Xray (libv2ray.aar) -> VLESS servers (Hadi VPN's original engine);
 *  - Mozilla mode: Xray's TUN inbound -> SOCKS5 -> Arman VPN's core (child process, ArmanCore), which carries the
 *    traffic to Mozilla's VPN servers on Fastly with the user's Firefox account.
 * In both, the app (and so the Arman core process, which runs under the app's uid) is excluded from the VPN.
 *
 * VpnService using Xray-core's own TUN inbound (the same mode v2rayNG uses when
 * "use hev tunnel" is off): the TUN fd is handed to CoreController.startLoop(config, fd).
 *
 * Loop prevention: this app is excluded from its own VPN with addDisallowedApplication(packageName),
 * so the core's outgoing sockets (and the subscription download) use the real network. This is how
 * v2rayNG's CoreVpnService does it; libv2ray v26.12.2 has no protect() callback.
 */
class HarkVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.hark.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.hark.vpn.DISCONNECT"
        /** Re-run the connect flow with the server chosen in the picker (ServerMemory.manual), keeping the TUN up. */
        const val ACTION_SWITCH = "com.hark.vpn.SWITCH"
        private const val TAG = "HarkVpn"
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "hark_vpn"
        private const val RETRY_DELAY_MS = 10_000L
        private const val STATS_INTERVAL_MS = 1_000L
        private const val HOLDER = "vpn"
        /** Mozilla mode: how long the first connection may take (sign-in refresh, pass, Fastly challenge...). */
        private const val ARMAN_CONNECT_TIMEOUT_MS = 75_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Blocking native calls run here, so a timeout never waits for them to return. */
    private val detached = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stopping = false

    private var candidates: List<VlessServer> = emptyList()
    private var current = -1

    /** Network this session started on (key for ServerMemory). */
    private var net: NetId = NetId("none", "", NetId.Type.NONE)

    /** elapsedRealtime of the first successful connect of this session (kept across fail-overs). */
    private var sessionStart = 0L
    private var upTotal = 0L
    private var downTotal = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            stopVpn(0)
            return START_NOT_STICKY
        }
        // ACTION_CONNECT from the app, or android.net.VpnService / null from always-on VPN.
        AppSettings.init(this)
        startForeground(NOTIF_ID, buildNotification(getString(R.string.status_fetching)))
        if (stopping) return START_NOT_STICKY
        val running = job
        if (running?.isActive == true) {
            if (intent?.action == ACTION_SWITCH) {
                job = scope.launch {
                    running.cancelAndJoin()
                    run()
                }
            }
            return START_NOT_STICKY
        }
        mode = AppSettings.value.mode
        VpnState.start(mode)
        job = scope.launch { run() }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked / another VPN started")
        stopVpn(0)
    }

    override fun onDestroy() {
        scope.cancel()
        detached.cancel()
        CoreBridge.stop()
        stopWatchingNetwork()
        if (mode == ConnectionMode.MOZILLA) releaseArmanAsync()
        closeTun()
        if (VpnState.state.value.status != Status.DISCONNECTED) VpnState.disconnected()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ connection flow

    /** Engine of this session (fixed until the VPN stops; a mode change in the UI applies to the next connect). */
    @Volatile
    private var mode = ConnectionMode.VLESS

    private suspend fun run() {
        if (mode == ConnectionMode.MOZILLA) runArman() else runConnection()
    }

    // ------------------------------------------------------------------ Mozilla mode (Arman VPN core)

    private suspend fun runArman() {
        try {
            VpnState.set(Status.FETCHING)
            updateNotification(getString(R.string.status_starting_engine))
            if (!ArmanCore.isAvailable(this)) {
                stopVpn(R.string.err_arman_missing)
                return
            }
            ArmanCore.acquire(this, HOLDER)
            armanHeld = true
            if (ArmanCore.accounts().none { it.enabled }) {
                stopVpn(R.string.err_no_account)
                return
            }
            watchNetwork()
            ArmanCore.command("net 1")
            ArmanCore.command("on")

            VpnState.set(Status.CONNECTING)
            updateNotification(getString(R.string.status_connecting))
            if (tun == null) tun = establishTun()
            val fd = tun?.fd
            if (fd == null) {
                stopVpn(R.string.err_vpn_permission)
                return
            }
            CoreBridge.init(this)
            CoreBridge.stop()
            runCatching { ArmanCore.command("untun") }
            val (host, port, user, pass) = ArmanCore.openTun(Config.VPN_MTU)
            CoreBridge.start(XrayConfig.forArman(host, port.toInt(), user, pass), fd)

            // The core connects to Mozilla on the first connection through it: the delay test is that connection.
            val deadline = android.os.SystemClock.elapsedRealtime() + ARMAN_CONNECT_TIMEOUT_MS
            var ping = -1L
            while (ping <= 0) {
                currentCoroutineContext().ensureActive()
                ping = timed(Config.CONNECT_TIMEOUT_MS * 2) { CoreBridge.measureRunning() }
                if (ping > 0) break
                val st = ArmanCore.state()
                if (!st.running) {
                    stopVpn(R.string.err_arman_stopped)
                    return
                }
                if (!st.on || android.os.SystemClock.elapsedRealtime() > deadline) {
                    val code = armanFailure()
                    stopVpn(ArmanErrors.messageFor(code), armanDetail)
                    return
                }
                delay(1_500)
            }
            if (sessionStart == 0L) sessionStart = android.os.SystemClock.elapsedRealtime()
            val name = armanLocationName()
            VpnState.connected(name, "moz", ping, sessionStart)
            updateNotification(getString(R.string.notif_connected, name))

            coroutineScope {
                launch { statsLoop() }
                armanMonitor()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Mozilla mode failed", e)
            stopVpn(R.string.err_generic, e.message.orEmpty())
        }
    }

    private var armanDetail = ""

    /** The failure code the core reports (connect_failure, or the proxy's wake_error_code). */
    private suspend fun armanFailure(): String = try {
        val st = ArmanCore.status()
        val proxy = st.optJSONObject("proxy")
        armanDetail = proxy?.optString("wake_error").orEmpty().ifEmpty { st.optJSONObject("state")?.optString("message").orEmpty() }
        st.optString("connect_failure").ifEmpty {
            proxy?.optString("wake_error_code").orEmpty().ifEmpty { st.optJSONObject("state")?.optString("code").orEmpty() }
        }
    } catch (e: Exception) {
        armanDetail = e.message.orEmpty()
        ""
    }

    private suspend fun armanLocationName(): String = try {
        val st = ArmanCore.status()
        val proxy = st.optJSONObject("proxy")
        val exit = st.optJSONObject("exit")
        listOf(
            proxy?.optString("country_name").orEmpty(),
            exit?.optString("country_name").orEmpty(),
            st.optString("selection_name"),
        ).firstOrNull { it.isNotBlank() } ?: getString(R.string.mozilla_servers)
    } catch (e: Exception) {
        getString(R.string.mozilla_servers)
    }

    /** While connected: ping, follow the core (it reconnects by itself), give up when it gives up. */
    private suspend fun armanMonitor() {
        var fails = 0
        var named = false
        while (true) {
            delay(Config.PING_INTERVAL_MS)
            val st = ArmanCore.state()
            if (!st.running) {
                stopVpn(R.string.err_arman_stopped)
                return
            }
            if (!st.on) {
                val code = armanFailure()
                stopVpn(ArmanErrors.messageFor(code), armanDetail)
                return
            }
            if (!named || st.country.isNotEmpty()) {
                val name = armanLocationName()
                if (name != VpnState.state.value.server) {
                    VpnState.connected(name, "moz", VpnState.state.value.pingMs, sessionStart)
                    updateNotification(getString(R.string.notif_connected, name))
                }
                named = true
            }
            val p = timed(Config.CONNECT_TIMEOUT_MS) { CoreBridge.measureRunning() }
            if (p > 0) {
                fails = 0
                VpnState.ping(p)
            } else {
                fails++
                VpnState.ping(-1)
                if (fails >= Config.PING_FAILS_BEFORE_SWITCH) {
                    // Ask the core to retry at once (it also does by itself after a network change).
                    runCatching { ArmanCore.api("POST", "/api/retry", org.json.JSONObject()) }
                    fails = 0
                }
            }
        }
    }

    @Volatile
    private var armanHeld = false

    private fun releaseArmanAsync() {
        if (!armanHeld) return
        armanHeld = false
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { ArmanCore.command("untun") }
            runCatching { ArmanCore.command("off") }
            ArmanCore.release(HOLDER)
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Tells Arman's core about network changes, so it reconnects to Mozilla at once. */
    private fun watchNetwork() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                val changed = current != null && current != network
                current = network
                try {
                    setUnderlyingNetworks(arrayOf(network))
                } catch (_: Exception) {
                }
                if (changed) scope.launch { runCatching { ArmanCore.command("net 1") } }
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                scope.launch { runCatching { ArmanCore.command("net 0") } }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val req = android.net.NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerBestMatchingNetworkCallback(req, cb, android.os.Handler(mainLooper))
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
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ VLESS mode (Xray)

    private suspend fun runConnection() {
        try {
            VpnState.set(Status.FETCHING)
            CoreBridge.init(this)

            val servers = detached.async { Subscription.loadServers(this@HarkVpnService) }.await()
            Log.i(TAG, "${servers.size} usable servers")
            if (servers.isEmpty()) {
                stopVpn(R.string.err_no_servers, Subscription.lastError)
                return
            }
            ServerList.setServers(servers)

            // Per-network smart selection: the user's manual pick, else the server that last worked on this network.
            net = NetInfo.current(this)
            val manualKey = ServerMemory.manual(this)
            val manual = servers.firstOrNull { it.key == manualKey }
            val remembered = ServerMemory.bestFor(this, net.key)?.let { k -> servers.firstOrNull { it.key == k } }
            val preferred = manual ?: remembered
            Log.i(TAG, "network ${net.key}, manual=${manual?.name}, remembered=${remembered?.name}")

            var connected = false
            var rankLater = false
            if (preferred != null) {
                // Fast path: try the preferred server right away, without waiting for the full speed test.
                VpnState.set(Status.CONNECTING)
                updateNotification(getString(R.string.status_connecting))
                if (tun == null) tun = establishTun()
                if (tun == null) {
                    stopVpn(R.string.err_vpn_permission)
                    return
                }
                candidates = listOf(preferred)
                connected = connectFrom(0)
                if (connected) {
                    // The other servers are still tested (below, while already connected) to order the fail-over list.
                    candidates = listOf(preferred) + servers.filter { it.key != preferred.key }
                    current = 0
                    rankLater = true
                } else if (preferred === remembered) {
                    ServerMemory.forget(this, net.key, preferred.key)
                }
            }

            if (!connected) {
                currentCoroutineContext().ensureActive()
                VpnState.set(Status.TESTING)
                updateNotification(getString(R.string.status_testing))
                val ranked = rank(servers)
                // A preferred server that just failed is moved to the end instead of being retried first.
                candidates = if (preferred != null) {
                    ranked.filter { it.key != preferred.key } + preferred
                } else ranked

                currentCoroutineContext().ensureActive()
                VpnState.set(Status.CONNECTING)
                updateNotification(getString(R.string.status_connecting))
                if (tun == null) tun = establishTun()
                if (tun == null) {
                    stopVpn(R.string.err_vpn_permission)
                    return
                }
                if (!connectFrom(0)) {
                    stopVpn(R.string.err_all_failed)
                    return
                }
            }
            coroutineScope {
                launch { statsLoop() }
                if (rankLater && preferred != null) {
                    val ranked = rank(servers)
                    candidates = listOf(preferred) + ranked.filter { it.key != preferred.key }
                    current = 0
                }
                monitor()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "connection failed", e)
            stopVpn(R.string.err_generic)
        }
    }

    /** Reads the core's traffic counters every second while the core runs (they reset on each read). */
    private suspend fun statsLoop() {
        var last = android.os.SystemClock.elapsedRealtime()
        while (true) {
            delay(STATS_INTERVAL_MS)
            val now = android.os.SystemClock.elapsedRealtime()
            val dt = (now - last).coerceAtLeast(1)
            last = now
            val t = detached.async { CoreBridge.takeTraffic() }.await() ?: continue
            upTotal += t.first
            downTotal += t.second
            VpnState.traffic(t.first * 1000 / dt, t.second * 1000 / dt, upTotal, downTotal)
        }
    }

    /** Real-delay test of every server (in parallel), fastest first. */
    private suspend fun rank(servers: List<VlessServer>): List<VlessServer> = coroutineScope {
        val sem = Semaphore(Config.MAX_PARALLEL_TESTS)
        val results = servers.map { s ->
            async {
                sem.withPermit {
                    ServerList.setPing(s.key, ServerList.PING_TESTING)
                    val p = timed(Config.SERVER_TEST_TIMEOUT_MS) { CoreBridge.measureServer(s) }
                    ServerList.setPing(s.key, if (p > 0) p else ServerList.PING_FAILED)
                    s to p
                }
            }
        }.awaitAll()
        results.forEach { Log.i(TAG, "test ${it.first.name}: ${it.second} ms") }
        val ok = results.filter { it.second > 0 }.sortedBy { it.second }.map { it.first }
        (ok.ifEmpty { servers }).take(Config.MAX_CANDIDATES)
    }

    /**
     * Starts the core with the candidates one by one, beginning at index start. A server that cannot pass traffic
     * within CONNECT_TIMEOUT_MS is dropped and the next one is tried; the TUN stays up meanwhile.
     */
    private suspend fun connectFrom(start: Int): Boolean {
        val fd = tun?.fd ?: return false
        for (i in start until candidates.size) {
            currentCoroutineContext().ensureActive()
            val s = candidates[i]
            VpnState.set(Status.CONNECTING)
            CoreBridge.stop()
            try {
                CoreBridge.start(XrayConfig.forTun(s), fd)
            } catch (e: Exception) {
                Log.w(TAG, "core start failed for ${s.name}: ${e.message}")
                continue
            }
            if (!CoreBridge.isRunning) continue
            currentCoroutineContext().ensureActive()

            val ping = timed(Config.CONNECT_TIMEOUT_MS) { CoreBridge.measureRunning() }
            if (ping > 0) {
                current = i
                if (sessionStart == 0L) sessionStart = android.os.SystemClock.elapsedRealtime()
                VpnState.connected(s.name, s.key, ping, sessionStart)
                ServerList.setPing(s.key, ping)
                ServerMemory.remember(this, net.key, s.key, ping)
                updateNotification(getString(R.string.notif_connected, s.name))
                return true
            }
            Log.w(TAG, "${s.name} passed no traffic in ${Config.CONNECT_TIMEOUT_MS} ms, trying next")
        }
        CoreBridge.stop()
        return false
    }

    /** Updates the ping while connected and fails over when the server stops answering. */
    private suspend fun monitor() {
        var fails = 0
        while (true) {
            delay(Config.PING_INTERVAL_MS)
            val p = timed(Config.CONNECT_TIMEOUT_MS) { CoreBridge.measureRunning() }
            if (p > 0) {
                fails = 0
                VpnState.ping(p)
                VpnState.state.value.serverKey.takeIf { it.isNotEmpty() }?.let { ServerList.setPing(it, p) }
                continue
            }
            fails++
            VpnState.ping(-1)
            if (fails < Config.PING_FAILS_BEFORE_SWITCH) continue
            fails = 0

            Log.w(TAG, "server lost, failing over")
            updateNotification(getString(R.string.status_connecting))
            // Try the next servers, then all of them again; keep the TUN up (no leak) until one works.
            var ok = connectFrom(current + 1) || connectFrom(0)
            while (!ok) {
                delay(RETRY_DELAY_MS)
                ok = connectFrom(0)
            }
        }
    }

    private suspend fun timed(timeoutMs: Long, block: () -> Long): Long {
        val d = detached.async { block() }
        return withTimeoutOrNull(timeoutMs) { d.await() } ?: -1L
    }

    // ------------------------------------------------------------------ VPN interface

    private fun establishTun(): ParcelFileDescriptor? {
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(Config.VPN_MTU)
            .addAddress(Config.VPN_ADDRESS, Config.VPN_PREFIX)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(Config.VPN_DNS)
        if (Config.CAPTURE_IPV6) {
            // Route IPv6 into the tunnel too, so it cannot leak around it (DNS answers are IPv4-only anyway).
            b.addAddress(Config.VPN_ADDRESS_V6, 126)
            b.addRoute("::", 0)
        }
        try {
            b.addDisallowedApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.e(TAG, "cannot exclude own package", e)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
        b.setConfigureIntent(mainActivityIntent())
        return try {
            b.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        }
    }

    private fun closeTun() {
        try {
            tun?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close tun", e)
        }
        tun = null
    }

    private fun stopVpn(errorRes: Int, detail: String = "") {
        if (stopping) return
        stopping = true
        VpnState.set(Status.DISCONNECTING)
        val running = job
        CoroutineScope(Dispatchers.IO).launch {
            running?.cancelAndJoin()
            CoreBridge.stop()
            if (mode == ConnectionMode.MOZILLA && armanHeld) {
                armanHeld = false
                runCatching { ArmanCore.command("untun") }
                runCatching { ArmanCore.command("off") }
                ArmanCore.release(HOLDER)
            }
            withContext(Dispatchers.Main) {
                stopWatchingNetwork()
                stopForeground(STOP_FOREGROUND_REMOVE)
                // v2rayNG notes stopSelf() must come before closing the interface.
                stopSelf()
                closeTun()
                sessionStart = 0L
                upTotal = 0L
                downTotal = 0L
                VpnState.disconnected(errorRes, detail)
                stopping = false
            }
        }
    }

    // ------------------------------------------------------------------ notification

    private fun mainActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
                )
            }
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, HarkVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            null as Icon?, getString(R.string.btn_disconnect), stopIntent
        ).build()
        return builder
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(mainActivityIntent())
            .addAction(stopAction)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        } catch (e: Exception) {
            Log.w(TAG, "notify failed", e)
        }
    }
}
