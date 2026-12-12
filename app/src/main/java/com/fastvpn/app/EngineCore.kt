package com.fastvpn.app

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class EngineException(message: String, val httpCode: Int = 0) : IOException(message)

data class MozAccount(
    val id: String,
    val email: String,
    val status: String,
    val active: Boolean,
    val enabled: Boolean,
    val used: Long,
    val limit: Long,
    val resetAt: String,
)

data class MozLocation(
    val code: String,
    val name: String,
    val city: String,
    val recommended: Boolean,
    val ping: Long,
)

// Events of the streamed location ping.
sealed interface PingEvent {
    data class Start(val codes: List<String>) : PingEvent
    data class Location(val location: MozLocation) : PingEvent
    data class Result(val locations: List<MozLocation>) : PingEvent
}

// MASQUE settings sent with the TUN descriptor.
data class MasqueOptions(val sni: String, val transport: String, val endpoint: String = "")

data class MasqueInfo(
    val connected: Boolean,
    val endpoint: String,
    val transport: String,
    val sni: String,
    val error: String,
)

// What a test of an Xray config found.
data class XrayResult(val index: Int, val name: String, val ping: Long, val error: String)

// The public address the traffic leaves from, its country (ISO code, upper
// case; empty when unknown) and city (empty when unknown). direct: the
// phone's own address, asked with the VPN off.
data class ExitInfo(
    val ip: String,
    val country: String,
    val city: String = "",
    val direct: Boolean = false,
    // The service that named the address (its host name).
    val source: String = "",
    // The network that holds the address (AS name and number), for the
    // operator Home shows; empty/0 when no source named it.
    val org: String = "",
    val asn: Int = 0,
)

// What the leak test found through the VPN (GET /api/mobile/leak): each
// address with its country, or why there is none.
data class LeakProbe(val ip: String, val country: String, val error: String)

data class LeakResult(val ipv4: LeakProbe, val ipv6: LeakProbe, val dnsResolvers: List<String>, val dnsError: String)

// Events of the streamed Xray ping; indexes are into the links sent.
sealed interface XrayPingEvent {
    data class Start(val indexes: List<Int>) : XrayPingEvent
    data class Config(val result: XrayResult) : XrayPingEvent
    data class Done(val results: List<XrayResult>) : XrayPingEvent
}

// Configs read from text, a file or a subscription.
data class XrayParsed(val configs: List<XrayConfig>, val skipped: Int, val error: String)

// Which helper programs this build has.
data class ModesAvailable(val tor: Boolean = true, val xray: Boolean = true, val psiphon: Boolean = true)

data class CoreStatus(
    val mode: String,
    val auto: Boolean,
    val via: String = "",
    val step: String = "",
    val state: String,
    val error: String,
    val pingMs: Long,
    val down: Long,
    val up: Long,
    val totalDown: Long,
    val totalUp: Long,
    val coreOn: Boolean,
    val share: ShareState,
    val warpPlus: Boolean,
)

data class ShareState(
    val on: Boolean = false,
    val port: Int = 0,
    val listening: List<String> = emptyList(),
    val login: Boolean = false,
    val clients: Int = 0,
    val blocked: Int = 0,
)

data class WarpEndpoint(val endpoint: String, val ping: Long)

data class WarpInfo(
    val registered: Boolean,
    val connected: Boolean,
    val endpoint: String,
    val pingMs: Long,
    val plus: Boolean,
    val accountType: String,
    val error: String,
    val endpoints: List<WarpEndpoint>,
)

data class IranRoutes(val exclude: List<String>, val include: List<String>, val coverage: Double)

data class SignInStep(
    val id: String,
    val step: String,
    val message: String,
    val error: String,
    val errorCode: String,
    val captcha: String,
) {
    val finished get() = step == "done" || step == "failed" || step == "cancelled"
}

// Runs action, on another thread, as soon as the scope is cancelled, while
// the caller is still blocked in a read that does not see the cancel.
// Job.invokeOnCompletion cannot do this: its handler only runs once the
// job has completed, which a coroutine blocked in a read never does. Call
// dispose() when the blocking part is over (also when it ended normally).
internal class CancelHook(private val watcher: Job, private val done: AtomicBoolean) {
    fun dispose() {
        done.set(true)
        watcher.cancel()
    }
}

internal fun CoroutineScope.onCancel(action: () -> Unit): CancelHook {
    val done = AtomicBoolean(false)
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) action()
        }
    }
    return CancelHook(watcher, done)
}

object EngineCore {
    private const val TAG = "EngineCore"
    const val BINARY = "libfastcore.so"

    private const val START_TIMEOUT_MS = 20_000L
    private const val COMMAND_TIMEOUT_MS = 60_000L
    private const val QUIT_TIMEOUT_MS = 3_000L

    // Questions allowed a longer wait than this take their own connection.
    private const val LINK_MAX_TIMEOUT_MS = 30_000

    private val lock = Mutex()
    private var process: Process? = null
    private var stdin: BufferedWriter? = null
    private var stdout: BufferedReader? = null

    @Volatile
    private var base = ""

    @Volatile
    private var token = ""
    private val holders = mutableSetOf<String>()

    // The kept-alive connection the short questions share (CoreLink).
    @Volatile
    private var link: CoreLink? = null

    // Set before the core is stopped on purpose, so its end is not taken
    // for a crash.
    @Volatile
    private var stopping: Process? = null

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, BINARY)

    fun isAvailable(context: Context): Boolean = binary(context).exists()

    private fun dataDir(context: Context) = File(context.filesDir, "engine").apply { mkdirs() }

    val isRunning: Boolean get() = process?.isAliveCompat() == true

    private fun Process.isAliveCompat(): Boolean = try {
        exitValue(); false
    } catch (e: IllegalThreadStateException) {
        true
    }

    // A blocking read on the core's stdout cannot be cancelled; kill the process if it hangs.
    private inline fun <T> watchdog(p: Process, timeoutMs: Long, block: () -> T): T {
        val t = Thread {
            try {
                Thread.sleep(timeoutMs)
                Log.w(TAG, "core not answering, killing it")
                p.destroy()
            } catch (_: InterruptedException) {
            }
        }
        t.isDaemon = true
        t.start()
        try {
            return block()
        } finally {
            t.interrupt()
        }
    }

    suspend fun acquire(context: Context, holder: String) {
        lock.withLock { holders += holder }
        ensureStarted(context)
    }

    // The core stops when its last holder lets go. The check is made again
    // under the lock that stops it: a holder that came in between (the VPN
    // starting as the screen closes) keeps it running.
    suspend fun release(holder: String) {
        val stop = lock.withLock {
            holders -= holder
            holders.isEmpty()
        }
        if (stop) stop(onlyIfUnheld = true)
    }

    suspend fun ensureStarted(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (isRunning && base.isNotEmpty()) return@withLock
            cleanup()
            val app = context.applicationContext
            val bin = binary(app)
            if (!bin.exists()) throw EngineException("Engine core is missing from this build ($BINARY)")
            val dir = dataDir(app)
            val tz = TimeZone.getDefault()
            val pb = ProcessBuilder(
                bin.absolutePath, "-data-dir", dir.absolutePath, "-key-stdin",
                "-tz", tz.id, "-tz-offset", (tz.getOffset(System.currentTimeMillis()) / 1000).toString(),
            ).directory(dir)
            pb.environment()["HOME"] = dir.absolutePath
            pb.environment()["TMPDIR"] = app.cacheDir.absolutePath
            // A crash report the core left from its last run is read by the
            // core at this start (and removed): keep a copy for About first.
            CoreCrash.keepGoReport(app, dir)
            val p = pb.start()
            process = p
            val out = BufferedReader(InputStreamReader(p.inputStream))
            stdin = BufferedWriter(OutputStreamWriter(p.outputStream)).apply {
                write("key " + (KeyVault.dataKeyHex(app) ?: "-") + "\n")
                flush()
            }
            stdout = out
            Thread({
                val tail = CoreCrash.Tail()
                try {
                    // The core's log may name accounts or addresses; it goes to
                    // logcat only in debug builds. It is always read, so the
                    // pipe never fills and stalls the core. Only a crash (a Go
                    // panic or fatal error and what follows it) is kept.
                    p.errorStream.bufferedReader().forEachLine {
                        if (BuildConfig.DEBUG) Log.i("EngineLog", it)
                        tail.add(it)
                    }
                } catch (_: IOException) {
                }
                // The core ended without being asked to: keep what it said.
                if (stopping !== p) {
                    val code = runCatching { p.waitFor() }.getOrDefault(-1)
                    if (code != 0 || tail.crashed) CoreCrash.keepExit(app, code, tail)
                }
            }, "engine-log").apply { isDaemon = true }.start()
            try {
                val first = watchdog(p, START_TIMEOUT_MS) { out.readLine() }
                    ?: throw EngineException("Engine core exited at start")
                if (!first.startsWith("ready ")) {
                    throw EngineException(first.removePrefix("error ").ifBlank { "Engine core did not start" })
                }
                val address = first.removePrefix("ready ").trim()
                // The token goes with every request: only ever to loopback.
                if (!NetUtil.isLoopbackHostPort(address)) throw EngineException("Engine core is not on loopback")
                token = File(dir, "local-api.token").readText().trim()
                base = "http://$address"
                link = address.substringAfterLast(':').toIntOrNull()?.let { CoreLink(address.substringBeforeLast(':').removeSurrounding("[", "]"), it) }
                Log.i(TAG, "core ready at $base")
            } catch (e: Exception) {
                cleanup()
                throw if (e is EngineException) e else EngineException(e.message ?: "Engine core did not start")
            }
        }
    }

    private fun cleanup() {
        base = ""
        token = ""
        link?.close()
        link = null
        runCatching { stdin?.close() }
        runCatching { stdout?.close() }
        stdin = null
        stdout = null
        process?.let { kill(it) }
        process = null
    }

    private fun kill(p: Process) {
        stopping = p
        p.destroy()
        if (Build.VERSION.SDK_INT >= 26) {
            if (!p.waitFor(QUIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        }
    }

    suspend fun stop(onlyIfUnheld: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (onlyIfUnheld && holders.isNotEmpty()) return@withLock
            val p = process ?: return@withLock
            stopping = p
            try {
                stdin?.apply { write("quit\n"); flush() }
                val deadline = SystemClock.elapsedRealtime() + QUIT_TIMEOUT_MS
                while (p.isAliveCompat() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
            } catch (_: Exception) {
            }
            cleanup()
        }
    }

    suspend fun command(line: String): String = withContext(Dispatchers.IO) {
        lock.withLock {
            val p = process
            val w = stdin
            val r = stdout
            if (p == null || w == null || r == null || !p.isAliveCompat()) throw EngineException("Engine core is not running")
            watchdog(p, COMMAND_TIMEOUT_MS) {
                w.write(line + "\n")
                w.flush()
                r.readLine()
            } ?: throw EngineException("Engine core stopped")
        }
    }

    data class CoreState(val running: Boolean, val on: Boolean, val pending: Boolean, val country: String)

    suspend fun state(): CoreState {
        val r = command("state").split(' ')
        if (r.size < 5 || r[0] != "state") return CoreState(false, false, false, "")
        return CoreState(r[1] == "1", r[2] == "1", r[3] == "1", r[4].takeIf { it != "-" }.orEmpty())
    }

    suspend fun api(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 30_000): String =
        withContext(Dispatchers.IO) {
            if (base.isEmpty()) throw EngineException("Engine core is not running")
            // Short questions go over the kept connection; a long one (a
            // download, a test) would hold it up, so it takes its own.
            val l = link
            if (l != null && timeoutMs <= LINK_MAX_TIMEOUT_MS) {
                val tag = Any()
                val closer = onCancel { l.abort(tag) }
                val r = try {
                    l.tryRequest(method, path, token, body?.toString(), timeoutMs, tag)
                } finally {
                    closer.dispose()
                }
                if (r != null) {
                    ensureActive()
                    if (r.code >= 400) {
                        val msg = runCatching { JSONObject(r.body).optString("error") }.getOrNull().orEmpty()
                        throw EngineException(msg.ifBlank { "HTTP ${r.code}" }, r.code)
                    }
                    return@withContext r.body
                }
            }

            val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            // A blocking read does not see a cancel: closing the connection
            // ends it, so a cancelled caller does not hold a thread until the
            // read timeout.
            val closer = onCancel { c.disconnect() }
            try {
                c.requestMethod = method
                c.connectTimeout = 5_000
                c.readTimeout = timeoutMs
                c.setRequestProperty("X-Local-Token", token)
                c.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val code = c.responseCode
                val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
                if (code >= 400) {
                    val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                    throw EngineException(msg.ifBlank { "HTTP $code" }, code)
                }
                ensureActive()
                text
            } finally {
                closer.dispose()
                c.disconnect()
            }
        }

    suspend fun status(): JSONObject = JSONObject(api("GET", "/api/status"))

    suspend fun accounts(): List<MozAccount> {
        val arr = JSONObject(api("GET", "/api/accounts")).optJSONArray("accounts") ?: JSONArray()
        return (0 until arr.length()).map { i ->
            val a = arr.getJSONObject(i)
            val usage = a.optJSONObject("usage")
            val unlimited = usage?.optBoolean("unlimited") == true
            MozAccount(
                id = a.optString("id"),
                email = a.optString("email"),
                status = a.optString("status"),
                active = a.optBoolean("active"),
                enabled = a.optBoolean("enabled", true),
                used = usage?.let { it.optLong("limit_bytes") - it.optLong("remaining_bytes") }?.coerceAtLeast(0) ?: 0,
                limit = if (unlimited) -1 else usage?.optLong("limit_bytes") ?: 0,
                resetAt = usage?.optString("reset_at").orEmpty(),
            )
        }
    }

    // One location: GET /locations names a failure "ping_error", the ping
    // answers (proxy.LocationPing) name it "error".
    private fun parseLocation(l: JSONObject) = MozLocation(
        code = l.optString("code"),
        name = l.optString("name"),
        city = l.optString("city"),
        recommended = l.optBoolean("recommended"),
        ping = when {
            l.optLong("ping_ms") > 0 -> l.optLong("ping_ms")
            l.optString("ping_error").isNotEmpty() || l.optString("error").isNotEmpty() -> -1
            else -> 0
        },
    )

    private fun parseLocations(arr: JSONArray?): List<MozLocation> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i -> parseLocation(arr.getJSONObject(i)) }
    }

    suspend fun locations(): List<MozLocation> =
        parseLocations(JSONObject(api("GET", "/api/locations")).optJSONArray("locations"))

    suspend fun pingLocations(): List<MozLocation> =
        parseLocations(JSONObject(api("POST", "/api/locations/ping", JSONObject(), timeoutMs = 150_000)).optJSONArray("locations"))

    // The streamed ping: the core answers in NDJSON as each location's result
    // comes ({type: start, codes}, {type: location, location} per location,
    // last {type: result, result}). onEvent runs on the IO thread for every
    // line; the final list is returned. An HTTP error (the core refused the
    // test before it began) throws EngineException with its httpCode set.
    suspend fun pingLocationsStream(fresh: Boolean = false, onEvent: (PingEvent) -> Unit): List<MozLocation> =
        withContext(Dispatchers.IO) {
            if (base.isEmpty()) throw EngineException("Engine core is not running")
            val c = URL("$base/api/locations/ping").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            // A blocking read does not see the cancel (a second tap on
            // Connect while Fastest is looking): closing the connection ends
            // it at once and stops the core's test.
            val closer = onCancel { c.disconnect() }
            try {
                c.requestMethod = "POST"
                c.connectTimeout = 5_000
                // Per read: each location answers within the core's own bound,
                // so a silence this long means the core is stuck.
                c.readTimeout = 90_000
                c.setRequestProperty("X-Local-Token", token)
                c.setRequestProperty("Accept", "application/x-ndjson, application/json")
                c.setRequestProperty("Content-Type", "application/json")
                c.doOutput = true
                val body = JSONObject().put("stream", true)
                if (fresh) body.put("fresh", true)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                if (code >= 400) {
                    val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                    val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                    throw EngineException(msg.ifBlank { "HTTP $code" }, code)
                }
                var result: List<MozLocation>? = null
                BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                    while (true) {
                        ensureActive()
                        val line = r.readLine() ?: break
                        if (line.isBlank()) continue
                        val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        when (j.optString("type")) {
                            "start" -> {
                                val a = j.optJSONArray("codes") ?: JSONArray()
                                onEvent(PingEvent.Start((0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }))
                            }
                            "location" -> j.optJSONObject("location")?.let { onEvent(PingEvent.Location(parseLocation(it))) }
                            "result" -> {
                                val list = parseLocations(j.optJSONObject("result")?.optJSONArray("locations"))
                                result = list
                                onEvent(PingEvent.Result(list))
                            }
                            "error" -> throw EngineException(j.optString("error").ifBlank { "ping failed" })
                        }
                    }
                }
                // A core that answered without streaming (a plain JSON body)
                // would end here with no result line.
                ensureActive()
                result ?: throw EngineException("ping ended without a result")
            } finally {
                closer.dispose()
                c.disconnect()
            }
        }

    suspend fun setLocation(code: String) {
        api("POST", "/api/location", JSONObject().put("country", code))
    }

    private fun step(j: JSONObject) = SignInStep(
        id = j.optString("id"),
        step = j.optString("step"),
        message = j.optString("message"),
        error = j.optString("error"),
        errorCode = j.optString("error_code"),
        captcha = j.optString("captcha"),
    )

    suspend fun startSignIn(email: String, password: String) =
        step(JSONObject(api("POST", "/api/signin", JSONObject().put("email", email).put("password", password))))

    suspend fun startBrowserSignIn(email: String, sessionToken: String) =
        step(JSONObject(api("POST", "/api/signin/browser", JSONObject().put("email", email).put("session_token", sessionToken))))

    suspend fun signIn(id: String) = step(JSONObject(api("GET", "/api/signin/$id")))

    suspend fun answer(id: String, value: String) =
        step(JSONObject(api("POST", "/api/signin/$id", JSONObject().put("value", value))))

    suspend fun cancelSignIn(id: String) {
        runCatching { api("DELETE", "/api/signin/$id") }
    }

    suspend fun openSignInProxy(): String =
        JSONObject(api("POST", "/api/signin/browser/proxy", JSONObject().put("port", 0))).optString("address")

    suspend fun closeSignInProxy() {
        runCatching { api("DELETE", "/api/signin/browser/proxy") }
    }

    suspend fun removeAccount(id: String) {
        api("DELETE", "/api/accounts/$id")
    }

    suspend fun refreshAccount(id: String) {
        api("POST", "/api/accounts/$id/refresh", JSONObject(), timeoutMs = 60_000)
    }

    suspend fun activateAccount(id: String) {
        api("POST", "/api/accounts/$id/activate", JSONObject())
    }

    private fun tunSocket(context: Context) = File(dataDir(context.applicationContext), "tun.sock")

    // Hands the TUN descriptor to the core with the mode; the core answers once
    // the VPN runs (WARP: once it is connected).
    suspend fun sendTun(
        context: Context,
        tun: ParcelFileDescriptor,
        mode: String,
        mtu: Int,
        masque: MasqueOptions? = null,
        firefox: Boolean = false,
        extra: JSONObject? = null,
    ): String? =
        withContext(Dispatchers.IO) {
            val socket = LocalSocket()
            // The reply can take minutes (Auto tries every way). A restart or
            // a stop cancels this coroutine, but a blocking read does not see
            // it: shutting the socket down ends the read at once, so
            // ACTION_RESTART does not wait for the core's answer.
            val closer = onCancel {
                runCatching { socket.shutdownInput() }
                runCatching { socket.close() }
            }
            try {
                socket.connect(LocalSocketAddress(tunSocket(context).absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                // Auto may try every way in turn before it answers; the core
                // bounds each step, so this is only a last guard.
                socket.soTimeout = 900_000
                socket.setFileDescriptorsForSend(arrayOf(tun.fileDescriptor))
                val req = JSONObject().put("mode", mode).put("mtu", mtu).put("firefox", firefox)
                if (masque != null) {
                    req.put(
                        "masque",
                        JSONObject().put("sni", masque.sni).put("transport", masque.transport).put("endpoint", masque.endpoint)
                            .put("prefer_ipv6", true).put("iran", true),
                    )
                }
                extra?.keys()?.forEach { k -> req.put(k, extra.get(k)) }
                val line = req.toString() + "\n"
                socket.outputStream.write(line.toByteArray())
                socket.outputStream.flush()
                val reply = BufferedReader(InputStreamReader(socket.inputStream)).readLine()
                    ?: return@withContext "the core closed the connection"
                val j = JSONObject(reply)
                if (j.optBoolean("ok")) null else j.optString("error").ifBlank { "unknown error" }
            } catch (e: IOException) {
                ensureActive()
                e.message ?: "TUN hand-over failed"
            } finally {
                closer.dispose()
                runCatching { socket.close() }
            }
        }

    suspend fun stopVpn() {
        runCatching { api("POST", "/api/mobile/vpn/stop", JSONObject()) }
    }

    private fun parseShare(j: JSONObject?): ShareState {
        if (j == null) return ShareState()
        val l = j.optJSONArray("listening") ?: JSONArray()
        return ShareState(
            on = j.optBoolean("on"),
            port = j.optInt("port"),
            listening = (0 until l.length()).map { l.getString(it) },
            login = j.optBoolean("login"),
            clients = j.optInt("clients"),
            blocked = j.optJSONArray("blocked")?.length() ?: 0,
        )
    }

    suspend fun mobileStatus(): CoreStatus {
        val j = JSONObject(api("GET", "/api/mobile/status", timeoutMs = 5_000))
        return CoreStatus(
            mode = j.optString("mode"),
            auto = j.optBoolean("auto"),
            via = j.optString("via"),
            step = j.optString("step"),
            state = j.optString("state"),
            error = j.optString("error"),
            pingMs = j.optLong("ping_ms", -1),
            down = j.optLong("down"),
            up = j.optLong("up"),
            totalDown = j.optLong("total_down"),
            totalUp = j.optLong("total_up"),
            coreOn = j.optBoolean("core_on"),
            share = parseShare(j.optJSONObject("share")),
            warpPlus = j.optBoolean("warp_plus"),
        )
    }

    private fun parseWarp(j: JSONObject): WarpInfo {
        val arr = j.optJSONArray("endpoints") ?: JSONArray()
        return WarpInfo(
            registered = j.optBoolean("registered"),
            connected = j.optBoolean("connected"),
            endpoint = j.optString("endpoint"),
            pingMs = j.optLong("ping_ms"),
            plus = j.optBoolean("plus"),
            accountType = j.optString("account_type"),
            error = j.optString("error"),
            endpoints = (0 until arr.length()).map {
                val e = arr.getJSONObject(it)
                WarpEndpoint(e.optString("endpoint"), e.optLong("ping_ms", -1))
            },
        )
    }

    suspend fun masque(): MasqueInfo {
        val j = JSONObject(api("GET", "/api/mobile/masque"))
        return MasqueInfo(
            connected = j.optBoolean("connected"),
            endpoint = j.optString("endpoint"),
            transport = j.optString("transport"),
            sni = j.optString("sni"),
            error = j.optString("error"),
        )
    }

    suspend fun modes(): ModesAvailable {
        val j = JSONObject(api("GET", "/api/mobile/modes"))
        return ModesAvailable(j.optBoolean("tor"), j.optBoolean("xray"), j.optBoolean("psiphon"))
    }

    private fun parsed(j: JSONObject, fromSub: Boolean): XrayParsed {
        val a = j.optJSONArray("configs") ?: JSONArray()
        return XrayParsed(
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                XrayConfig(o.optString("link"), o.optString("name"), o.optString("protocol"), fromSub)
            }.filter { it.link.isNotBlank() },
            j.optInt("skipped"),
            j.optString("error"),
        )
    }

    suspend fun xrayParse(text: String): XrayParsed =
        parsed(JSONObject(api("POST", "/api/mobile/xray/parse", JSONObject().put("text", text))), false)

    suspend fun xrayFetch(url: String): XrayParsed =
        parsed(JSONObject(api("POST", "/api/mobile/xray/fetch", JSONObject().put("url", url), timeoutMs = 90_000)), true)

    private fun xrayResult(o: JSONObject) =
        XrayResult(o.optInt("index"), o.optString("name"), o.optLong("ping_ms", -1), o.optString("error"))

    private fun xrayResults(a: JSONArray?): List<XrayResult> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::xrayResult) }

    suspend fun xrayTest(links: List<String>): List<XrayResult> {
        val j = JSONObject(api("POST", "/api/mobile/xray/test", JSONObject().put("configs", JSONArray(links)), timeoutMs = 90_000))
        return xrayResults(j.optJSONArray("results"))
    }

    // A GitHub release file fetched by the core through the VPN (GET
    // /api/mobile/fetch): the app itself is left out of its VPN. Null when
    // the core does not run. The caller reads and disconnects it; a 409
    // means the VPN is off.
    fun openFetch(url: String, range: Long, accept: String, userAgent: String): HttpURLConnection? {
        if (base.isEmpty() || !isRunning) return null
        val q = java.net.URLEncoder.encode(url, "UTF-8")
        val c = URL("$base/api/mobile/fetch?url=$q").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 45_000
        c.instanceFollowRedirects = false
        c.setRequestProperty("X-Local-Token", token)
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("User-Agent", userAgent)
        if (range > 0) c.setRequestProperty("Range", "bytes=$range-")
        return c
    }

    // Asked by the core through the VPN, in every mode (GET /api/mobile/exit);
    // with direct, outside it while the VPN is off. The core asks several
    // sources at once and answers within 15 s.
    // cloudflareOnly: only Cloudflare is asked (the privacy setting).
    suspend fun exit(direct: Boolean = false, cloudflareOnly: Boolean = false): ExitInfo {
        val q = listOfNotNull("direct=1".takeIf { direct }, "sources=cloudflare".takeIf { cloudflareOnly })
        val path = "/api/mobile/exit" + if (q.isEmpty()) "" else "?" + q.joinToString("&")
        val j = JSONObject(api("GET", path, timeoutMs = 20_000))
        return ExitInfo(j.optString("ip"), j.optString("country"), j.optString("city"), j.optBoolean("direct"), j.optString("source"), j.optString("org"), j.optInt("asn"))
    }

    // The leak test through the VPN (core/mobile/leak.go); a 409 means the
    // VPN is off.
    suspend fun leak(): LeakResult {
        val j = JSONObject(api("GET", "/api/mobile/leak", timeoutMs = 25_000))
        fun probe(o: JSONObject?) = LeakProbe(o?.optString("ip").orEmpty(), o?.optString("country").orEmpty(), o?.optString("error").orEmpty())
        val dns = j.optJSONObject("dns")
        val res = dns?.optJSONArray("resolvers")
        return LeakResult(
            probe(j.optJSONObject("ipv4")),
            probe(j.optJSONObject("ipv6")),
            if (res == null) emptyList() else (0 until res.length()).map { res.optString(it) }.filter { it.isNotEmpty() },
            dns?.optString("error").orEmpty(),
        )
    }

    // The streamed ping of every config (POST /api/mobile/xray/ping with
    // stream): NDJSON, {type: start, indexes}, {type: config, result} per
    // config as it finishes, last {type: result, results}. Cancelling the
    // coroutine closes the connection, which stops the core's ping and its
    // Xrays. onEvent runs on the IO thread.
    // fragment ("a", "b" or "") measures the configs fragmented, as the
    // "TLS fragment for every config" switch connects them.
    suspend fun xrayPingStream(links: List<String>, fragment: String = "", onEvent: (XrayPingEvent) -> Unit): List<XrayResult> =
        withContext(Dispatchers.IO) {
            if (base.isEmpty()) throw EngineException("Engine core is not running")
            val c = URL("$base/api/mobile/xray/ping").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            // A blocking read does not see the cancel: closing the
            // connection ends it.
            val closer = onCancel { c.disconnect() }
            try {
                c.requestMethod = "POST"
                c.connectTimeout = 5_000
                // Per read: each config answers within the core's own bound
                // (5 s; an Xray starts within 8 s), so silence this long
                // means the core is stuck.
                c.readTimeout = 60_000
                c.setRequestProperty("X-Local-Token", token)
                c.setRequestProperty("Accept", "application/x-ndjson, application/json")
                c.setRequestProperty("Content-Type", "application/json")
                c.doOutput = true
                val body = JSONObject().put("configs", JSONArray(links)).put("stream", true)
                if (fragment.isNotEmpty()) body.put("fragment", fragment)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                if (code >= 400) {
                    val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                    val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                    throw EngineException(msg.ifBlank { "HTTP $code" }, code)
                }
                var result: List<XrayResult>? = null
                BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                    while (true) {
                        ensureActive()
                        val line = r.readLine() ?: break
                        if (line.isBlank()) continue
                        val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        when (j.optString("type")) {
                            "start" -> {
                                val a = j.optJSONArray("indexes") ?: JSONArray()
                                onEvent(XrayPingEvent.Start((0 until a.length()).map { a.optInt(it) }))
                            }
                            "config" -> j.optJSONObject("result")?.let { onEvent(XrayPingEvent.Config(xrayResult(it))) }
                            "result" -> {
                                val list = xrayResults(j.optJSONArray("results"))
                                result = list
                                onEvent(XrayPingEvent.Done(list))
                            }
                            "error" -> throw EngineException(j.optString("error").ifBlank { "ping failed" })
                        }
                    }
                }
                ensureActive()
                result ?: throw EngineException("ping ended without a result")
            } finally {
                closer.dispose()
                c.disconnect()
            }
        }

    // The clean Cloudflare IP scan (POST /api/mobile/cfscan, core
    // cfscan): NDJSON, {type: start, total, sni, ports}, {type: ip, result}
    // per working address, {type: progress} a few times a second, last
    // {type: result, results}. The core probes directly (it runs outside
    // the VPN), so this works with the VPN on or off. Cancelling closes the
    // connection, which stops the scan. onEvent runs on the IO thread.
    suspend fun cfScanStream(
        link: String, ports: List<Int>, ipv6: Boolean, limit: Int, onEvent: (CfScanEvent) -> Unit,
    ): List<CleanIp> = withContext(Dispatchers.IO) {
        if (base.isEmpty()) throw EngineException("Engine core is not running")
        val c = URL("$base/api/mobile/cfscan").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val closer = onCancel { c.disconnect() }
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5_000
            // Progress comes every 300 ms while probes finish (each within
            // 2.5 s): silence this long means the core is stuck.
            c.readTimeout = 60_000
            c.setRequestProperty("X-Local-Token", token)
            c.setRequestProperty("Accept", "application/x-ndjson, application/json")
            c.setRequestProperty("Content-Type", "application/json")
            c.doOutput = true
            val body = JSONObject().put("ports", JSONArray(ports)).put("ipv6", ipv6).put("limit", limit)
            if (link.isNotEmpty()) body.put("link", link)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code >= 400) {
                val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw EngineException(msg.ifBlank { "HTTP $code" }, code)
            }
            var result: List<CleanIp>? = null
            BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                while (true) {
                    ensureActive()
                    val line = r.readLine() ?: break
                    if (line.isBlank()) continue
                    val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (j.optString("type")) {
                        "start" -> {
                            val a = j.optJSONArray("ports") ?: JSONArray()
                            onEvent(CfScanEvent.Start(j.optInt("total"), j.optString("sni"), (0 until a.length()).map { a.optInt(it) }))
                        }
                        "ip" -> j.optJSONObject("result")?.let { onEvent(CfScanEvent.Found(cleanIp(it))) }
                        "progress" -> onEvent(CfScanEvent.Progress(CfProgress(j.optInt("done"), j.optInt("ok"), j.optInt("total"))))
                        "result" -> {
                            val a = j.optJSONArray("results") ?: JSONArray()
                            val list = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::cleanIp) }
                            result = list
                            onEvent(CfScanEvent.Done(list))
                        }
                        "error" -> throw EngineException(j.optString("error").ifBlank { "scan failed" })
                    }
                }
            }
            ensureActive()
            result ?: throw EngineException("scan ended without a result")
        } finally {
            closer.dispose()
            c.disconnect()
        }
    }

    // The resolver scan (POST /api/mobile/dnsscan, core dnsscan): NDJSON,
    // {type: start, total}, {type: found, result} per answering resolver,
    // {type: progress, done, ok, tunnel, total}, last {type: result,
    // results}. targets take addresses, CIDR ranges and a.b.c.x patterns;
    // seeds name built-in groups (iran, iran_ranges, public); with a domain
    // each resolver also gets a dnstt poll. Cancelling stops the scan.
    suspend fun dnsScanStream(
        targets: List<String>, seeds: List<String>, domain: String, onEvent: (DnsScanEvent) -> Unit,
    ): List<DnsResolver> = withContext(Dispatchers.IO) {
        if (base.isEmpty()) throw EngineException("Engine core is not running")
        val c = URL("$base/api/mobile/dnsscan").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val closer = onCancel { c.disconnect() }
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5_000
            c.readTimeout = 60_000
            c.setRequestProperty("X-Local-Token", token)
            c.setRequestProperty("Accept", "application/x-ndjson, application/json")
            c.setRequestProperty("Content-Type", "application/json")
            c.doOutput = true
            val body = JSONObject().put("targets", JSONArray(targets)).put("seeds", JSONArray(seeds)).put("domain", domain)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code >= 400) {
                val text = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw EngineException(msg.ifBlank { "HTTP $code" }, code)
            }
            var result: List<DnsResolver>? = null
            BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                while (true) {
                    ensureActive()
                    val line = r.readLine() ?: break
                    if (line.isBlank()) continue
                    val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (j.optString("type")) {
                        "start" -> onEvent(DnsScanEvent.Start(j.optInt("total"), j.optBoolean("tunnel")))
                        "found" -> j.optJSONObject("result")?.let { onEvent(DnsScanEvent.Found(dnsResolver(it))) }
                        "progress" -> onEvent(DnsScanEvent.Progress(DnsProgress(j.optInt("done"), j.optInt("ok"), j.optInt("tunnel"), j.optInt("total"))))
                        "result" -> {
                            val a = j.optJSONArray("results") ?: JSONArray()
                            val list = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::dnsResolver) }
                            result = list
                            onEvent(DnsScanEvent.Done(list))
                        }
                        "error" -> throw EngineException(j.optString("error").ifBlank { "scan failed" })
                    }
                }
            }
            ensureActive()
            result ?: throw EngineException("scan ended without a result")
        } finally {
            closer.dispose()
            c.disconnect()
        }
    }

    private fun dnsResolver(o: JSONObject) = DnsResolver(
        o.optString("resolver"),
        o.optLong("ms", -1).let { if (it == 0L) 1L else it },
        when (o.optString("tunnel")) {
            "ok" -> TunnelCheck.OK
            "fail" -> TunnelCheck.FAIL
            else -> TunnelCheck.UNTESTED
        },
        o.optLong("tunnel_ms"),
    )

    private fun cleanIp(o: JSONObject) = CleanIp(
        o.optString("ip"), o.optInt("port"), o.optLong("ms", -1), o.optLong("tcp_ms"), o.optLong("tls_ms"), o.optString("colo"),
    )

    // Which configs a clean IP can carry.
    suspend fun cfInspect(configs: List<XrayConfig>): List<CdnTarget> {
        if (configs.isEmpty()) return emptyList()
        val j = JSONObject(api("POST", "/api/mobile/cfscan/inspect", JSONObject().put("links", JSONArray(configs.map { it.link }))))
        val a = j.optJSONArray("configs") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val cfg = configs.getOrNull(o.optInt("index", -1)) ?: return@mapNotNull null
            if (!o.optBoolean("ok")) null else CdnTarget(cfg.link, cfg.name, o.optString("sni"), o.optInt("port"))
        }
    }

    // Copies of link through each address, SNI and Host kept.
    suspend fun cfApply(link: String, ips: List<CleanIp>): List<String> {
        val arr = JSONArray()
        ips.forEach { arr.put(JSONObject().put("ip", it.ip).put("port", it.port)) }
        val j = JSONObject(api("POST", "/api/mobile/cfscan/apply", JSONObject().put("link", link).put("ips", arr)))
        val a = j.optJSONArray("links") ?: JSONArray()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    // Bridges from Tor's distribution for Iran; the number now kept.
    suspend fun torFetchBridges(): Pair<Int, String> {
        val j = JSONObject(api("POST", "/api/mobile/tor/bridges", JSONObject().put("country", "ir"), timeoutMs = 90_000))
        return j.optInt("fetched") to j.optString("error")
    }

    suspend fun torFetched(): Int = JSONObject(api("GET", "/api/mobile/tor")).optInt("fetched")

    suspend fun warp(): WarpInfo = parseWarp(JSONObject(api("GET", "/api/mobile/warp")))

    suspend fun warpScan(): List<WarpEndpoint> {
        val j = JSONObject(api("POST", "/api/mobile/warp/scan", JSONObject(), timeoutMs = 90_000))
        return parseWarp(j).endpoints
    }

    suspend fun warpLicense(key: String): WarpInfo =
        parseWarp(JSONObject(api("POST", "/api/mobile/warp/license", JSONObject().put("license", key), timeoutMs = 60_000)))

    suspend fun warpEndpoint(endpoint: String) {
        api("POST", "/api/mobile/warp/endpoint", JSONObject().put("endpoint", endpoint))
    }

    suspend fun setShare(on: Boolean, addresses: List<String>, port: Int, user: String, pass: String): ShareState {
        val body = JSONObject().put("on", on)
        if (on) {
            body.put("addresses", JSONArray(addresses)).put("port", port)
            if (user.isNotEmpty()) body.put("username", user).put("password", pass)
        }
        return parseShare(JSONObject(api("POST", "/api/mobile/share", body)))
    }

    // Sharing listens on the Wi-Fi and hotspot addresses it was given. When
    // they change (the hotspot turned on, which on a phone with one Wi-Fi
    // radio also drops its Wi-Fi; another Wi-Fi), it listens again on the
    // ones there are now, with the same port and login. Returns the new
    // state, or null when nothing changed.
    suspend fun followShareAddresses(current: ShareState? = null): ShareState? {
        val st = current ?: mobileStatus().share
        if (!st.on) return null
        val now = withContext(Dispatchers.IO) { NetUtil.shareAddresses() }
        if (now.isEmpty()) return null
        val hosts = st.listening.map { it.substringBeforeLast(':') }.toSet()
        if (hosts == now.toSet()) return null
        val s = AppSettings.value
        val port = if (st.port > 0) st.port else s.sharePort
        Log.i(TAG, "sharing follows the network: ${now.size} address(es)")
        return setShare(true, now, port, s.shareUser, s.sharePass)
    }

    suspend fun iranRoutes(): IranRoutes {
        val j = JSONObject(api("GET", "/api/mobile/routes/iran"))
        fun list(name: String): List<String> {
            val a = j.optJSONArray(name) ?: return emptyList()
            return (0 until a.length()).map { a.getString(it) }
        }
        return IranRoutes(list("exclude"), list("include"), j.optDouble("coverage"))
    }

    // Iranian sites directly in Firefox mode: the core's routing with region ir.
    suspend fun setIranDirect(on: Boolean) {
        val settings = JSONObject(api("GET", "/api/settings"))
        val cfg = settings.optJSONObject("config") ?: settings
        val routing = cfg.optJSONObject("routing") ?: JSONObject()
        val region = routing.optString("region")
        if (routing.optBoolean("enabled") == on && (!on || region == "ir")) return
        routing.put("enabled", on)
        if (on && region != "ir") routing.put("region", "ir")
        cfg.put("routing", routing)
        api("PUT", "/api/settings", JSONObject().put("config", cfg))
    }
}
