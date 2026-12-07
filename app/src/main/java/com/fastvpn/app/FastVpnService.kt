package com.fastvpn.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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

class FastVpnService : VpnService() {
    companion object {
        const val ACTION_CONNECT = "com.fastvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.fastvpn.app.DISCONNECT"

        const val ACTION_SWITCH = "com.fastvpn.app.SWITCH"
        private const val TAG = "FastVpn"
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "fastvpn_status"
        private const val RETRY_DELAY_MS = 10_000L
        private const val STATS_INTERVAL_MS = 1_000L
        private const val HOLDER = "vpn"

        private const val ENGINE_CONNECT_TIMEOUT_MS = 75_000L
        private const val STOP_TIMEOUT_MS = 6_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val detached = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stopping = false

    private var candidates: List<VlessServer> = emptyList()
    private var current = -1

    private var net: NetId = NetId("none", "", NetId.Type.NONE)

    private var sessionStart = 0L
    private var upTotal = 0L
    private var downTotal = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            restartAfterStop = false
            if (job == null && !stopping) {
                // Nothing running: the service may have been started only for this intent.
                stopSelf()
                if (VpnState.state.value.status != Status.DISCONNECTED) VpnState.disconnected()
            } else {
                stopVpn(0)
            }
            return START_NOT_STICKY
        }
        AppSettings.init(this)
        if (!goForeground()) {
            VpnState.disconnected(R.string.err_generic)
            stopSelf()
            return START_NOT_STICKY
        }
        if (stopping) {
            // A connect that arrives while the previous session is still shutting down.
            restartAfterStop = true
            return START_NOT_STICKY
        }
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

    @Volatile
    private var restartAfterStop = false

    private fun goForeground(): Boolean = try {
        val n = buildNotification(getString(R.string.status_fetching))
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

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked / another VPN started")
        stopVpn(0)
    }

    override fun onDestroy() {
        scope.cancel()
        detached.cancel()
        // stopLoop can block for a while; keep it off the main thread.
        Thread({ CoreBridge.stop() }, "core-stop").start()
        stopWatchingNetwork()
        releaseEngineAsync()
        closeTun()
        if (VpnState.state.value.status != Status.DISCONNECTED) VpnState.disconnected()
        super.onDestroy()
    }

    @Volatile
    private var mode = ConnectionMode.VLESS

    private suspend fun run() {
        if (mode == ConnectionMode.MOZILLA) runEngine() else runConnection()
    }

    private suspend fun runEngine() {
        try {
            VpnState.set(Status.FETCHING)
            updateNotification(getString(R.string.status_starting_engine))
            if (!EngineCore.isAvailable(this)) {
                stopVpn(R.string.err_engine_missing)
                return
            }
            engineHeld = true
            EngineCore.acquire(this, HOLDER)
            if (EngineCore.accounts().none { it.enabled }) {
                stopVpn(R.string.err_no_account)
                return
            }
            watchNetwork()
            EngineCore.command("net 1")
            EngineCore.command("on")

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
            runCatching { EngineCore.command("untun") }
            val (host, port, user, pass) = EngineCore.openTun(Config.VPN_MTU)
            CoreBridge.start(XrayConfig.forEngine(host, port.toInt(), user, pass), fd)

            val deadline = android.os.SystemClock.elapsedRealtime() + ENGINE_CONNECT_TIMEOUT_MS
            var ping = -1L
            while (ping <= 0) {
                currentCoroutineContext().ensureActive()
                ping = timed(Config.CONNECT_TIMEOUT_MS * 2) { CoreBridge.measureRunning() }
                if (ping > 0) break
                val st = EngineCore.state()
                if (!st.running) {
                    stopVpn(R.string.err_engine_stopped)
                    return
                }
                if (!st.on || android.os.SystemClock.elapsedRealtime() > deadline) {
                    val code = engineFailure()
                    stopVpn(EngineErrors.messageFor(code), engineDetail)
                    return
                }
                delay(1_500)
            }
            if (sessionStart == 0L) sessionStart = android.os.SystemClock.elapsedRealtime()
            val name = engineLocationName()
            VpnState.connected(name, "moz", ping, sessionStart)
            updateNotification(getString(R.string.notif_connected, name))

            coroutineScope {
                launch { statsLoop() }
                engineMonitor()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Mozilla mode failed", e)
            stopVpn(R.string.err_generic, e.message.orEmpty())
        }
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

    private suspend fun engineLocationName(): String = try {
        val st = EngineCore.status()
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

    private suspend fun engineMonitor() {
        var fails = 0
        var named = false
        while (true) {
            delay(Config.PING_INTERVAL_MS)
            val st = EngineCore.state()
            if (!st.running) {
                stopVpn(R.string.err_engine_stopped)
                return
            }
            if (!st.on) {
                val code = engineFailure()
                stopVpn(EngineErrors.messageFor(code), engineDetail)
                return
            }
            if (!named || st.country.isNotEmpty()) {
                val name = engineLocationName()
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
                    runCatching { EngineCore.api("POST", "/api/retry", org.json.JSONObject()) }
                    fails = 0
                }
            }
        }
    }

    @Volatile
    private var engineHeld = false

    private fun releaseEngineAsync() {
        if (!engineHeld) return
        engineHeld = false
        CoroutineScope(Dispatchers.IO).launch {
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                runCatching { EngineCore.command("untun") }
                runCatching { EngineCore.command("off") }
            }
            runCatching { EngineCore.release(HOLDER) }
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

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
                if (changed) scope.launch { runCatching { EngineCore.command("net 1") } }
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                scope.launch { runCatching { EngineCore.command("net 0") } }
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

    private suspend fun runConnection() {
        try {
            VpnState.set(Status.FETCHING)
            CoreBridge.init(this)

            val servers = detached.async { Subscription.loadServers(this@FastVpnService) }.await()
            Log.i(TAG, "${servers.size} usable servers")
            if (servers.isEmpty()) {
                stopVpn(R.string.err_no_servers, Subscription.lastError)
                return
            }
            ServerList.setServers(servers)

            net = NetInfo.current(this)
            val manualKey = ServerMemory.manual(this)
            val manual = servers.firstOrNull { it.key == manualKey }
            val remembered = ServerMemory.bestFor(this, net.key)?.let { k -> servers.firstOrNull { it.key == k } }
            val preferred = manual ?: remembered
            Log.i(TAG, "network ${net.key}, manual=${manual?.name}, remembered=${remembered?.name}")

            var connected = false
            var rankLater = false
            if (preferred != null) {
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

    private fun establishTun(): ParcelFileDescriptor? {
        val b = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(Config.VPN_MTU)
            .addAddress(Config.VPN_ADDRESS, Config.VPN_PREFIX)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(Config.VPN_DNS)
        if (Config.CAPTURE_IPV6) {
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
            if (withTimeoutOrNull(STOP_TIMEOUT_MS) { running?.cancelAndJoin() } == null && running?.isActive == true) {
                Log.w(TAG, "session did not stop in time")
            }
            job = null
            CoreBridge.stop()
            if (engineHeld) {
                engineHeld = false
                withTimeoutOrNull(STOP_TIMEOUT_MS) {
                    runCatching { EngineCore.command("untun") }
                    runCatching { EngineCore.command("off") }
                }
                runCatching { EngineCore.release(HOLDER) }
            }
            withContext(Dispatchers.Main) {
                stopWatchingNetwork()
                sessionStart = 0L
                upTotal = 0L
                downTotal = 0L
                val restart = restartAfterStop
                restartAfterStop = false
                stopping = false
                if (restart) {
                    closeTun()
                    mode = AppSettings.value.mode
                    VpnState.start(mode)
                    job = scope.launch { run() }
                    return@withContext
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                closeTun()
                VpnState.disconnected(errorRes, detail)
            }
        }
    }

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
            Intent(this, FastVpnService::class.java).setAction(ACTION_DISCONNECT),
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
