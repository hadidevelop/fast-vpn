package com.hark.vpn

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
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

/** Something the core said no to, with its API error text. */
class ArmanException(message: String, val httpCode: Int = 0) : IOException(message)

/** One Firefox account in the core. */
data class MozAccount(
    val id: String,
    val email: String,
    val status: String,
    val active: Boolean,
    val enabled: Boolean,
    /** Bytes used / limit this month; limit 0 = unknown, -1 = unlimited. */
    val used: Long,
    val limit: Long,
    val resetAt: String,
)

/** One Mozilla location. ping: >0 ms, -1 failed, 0 unknown. */
data class MozLocation(
    val code: String,
    val name: String,
    val city: String,
    val recommended: Boolean,
    val ping: Long,
)

/** A step of the core's background Firefox sign-in (GET /api/signin/{id}). */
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

/**
 * Arman VPN's core, run as a child process (arman-core/cmd/hadi-core, shipped as lib/<abi>/libarmancore.so).
 * See that file for why it is a process and for the stdin/stdout line protocol. Everything else goes
 * through the core's dashboard API on loopback with the local token, exactly as Arman VPN's app does.
 *
 * Users hold it with acquire()/release(): the screen while Mozilla mode is shown, the VPN service while it runs.
 */
object ArmanCore {
    private const val TAG = "ArmanCore"
    const val BINARY = "libarmancore.so"

    private val lock = Mutex()
    private var process: Process? = null
    private var stdin: BufferedWriter? = null
    private var stdout: BufferedReader? = null
    private var base = ""
    private var token = ""
    private val holders = mutableSetOf<String>()
    private lateinit var appContext: Context

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, BINARY)

    /** False on a build/ABI without the core (e.g. 32-bit x86 emulator). */
    fun isAvailable(context: Context): Boolean = binary(context).canExecute() || binary(context).exists()

    private fun dataDir(context: Context) = File(context.filesDir, "arman").apply { mkdirs() }

    val isRunning: Boolean get() = process?.isAliveCompat() == true

    private fun Process.isAliveCompat(): Boolean = try {
        exitValue(); false
    } catch (e: IllegalThreadStateException) {
        true
    }

    suspend fun acquire(context: Context, holder: String) {
        lock.withLock { holders += holder }
        ensureStarted(context)
    }

    /** Stops the core once nobody holds it. */
    suspend fun release(holder: String) {
        val stop = lock.withLock {
            holders -= holder
            holders.isEmpty()
        }
        if (stop) stop()
    }

    suspend fun ensureStarted(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (isRunning && base.isNotEmpty()) return@withLock
            appContext = context.applicationContext
            val bin = binary(appContext)
            if (!bin.exists()) throw ArmanException("Arman core is missing from this build ($BINARY)")
            val dir = dataDir(appContext)
            val tz = TimeZone.getDefault()
            val pb = ProcessBuilder(
                bin.absolutePath, "-data-dir", dir.absolutePath,
                "-tz", tz.id, "-tz-offset", (tz.getOffset(System.currentTimeMillis()) / 1000).toString(),
            ).directory(dir)
            pb.environment()["HOME"] = dir.absolutePath
            pb.environment()["TMPDIR"] = appContext.cacheDir.absolutePath
            val p = pb.start()
            process = p
            stdin = BufferedWriter(OutputStreamWriter(p.outputStream))
            stdout = BufferedReader(InputStreamReader(p.inputStream))
            // The core logs to stderr: keep it in logcat (and drained, or the pipe fills up).
            Thread({
                try {
                    p.errorStream.bufferedReader().forEachLine { Log.i("ArmanCoreLog", it) }
                } catch (_: IOException) {
                }
            }, "arman-log").apply { isDaemon = true }.start()
            val first = stdout!!.readLine() ?: throw ArmanException("Arman core exited at start")
            if (!first.startsWith("ready ")) {
                p.destroy()
                process = null
                throw ArmanException(first.removePrefix("error ").ifBlank { "Arman core did not start" })
            }
            base = "http://" + first.removePrefix("ready ").trim()
            token = File(dir, "local-api.token").readText().trim()
            Log.i(TAG, "core ready at $base")
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            val p = process ?: return@withLock
            try {
                stdin?.apply { write("quit\n"); flush() }
                p.waitFor()
            } catch (_: Exception) {
                p.destroy()
            }
            process = null
            base = ""
        }
    }

    /** One line command, one line reply (see cmd/hadi-core). */
    suspend fun command(line: String): String = withContext(Dispatchers.IO) {
        lock.withLock {
            val w = stdin ?: throw ArmanException("Arman core is not running")
            if (process?.isAliveCompat() != true) throw ArmanException("Arman core is not running")
            w.write(line + "\n")
            w.flush()
            stdout?.readLine() ?: throw ArmanException("Arman core stopped")
        }
    }

    /** The core's TUN listener: host, port, user, pass. */
    suspend fun openTun(mtu: Int): List<String> {
        val r = command("tun $mtu").split(' ')
        if (r.firstOrNull() != "tun" || r.size < 5) throw ArmanException(r.drop(1).joinToString(" ").ifBlank { "TUN listener failed" })
        return r.drop(1).map { if (it == "-") "" else it }
    }

    data class CoreState(val running: Boolean, val on: Boolean, val pending: Boolean, val country: String)

    suspend fun state(): CoreState {
        val r = command("state").split(' ')
        if (r.size < 5 || r[0] != "state") return CoreState(false, false, false, "")
        return CoreState(r[1] == "1", r[2] == "1", r[3] == "1", r[4].takeIf { it != "-" }.orEmpty())
    }

    // ------------------------------------------------------------------ dashboard API

    suspend fun api(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 30_000): String =
        withContext(Dispatchers.IO) {
            if (base.isEmpty()) throw ArmanException("Arman core is not running")
            // Loopback, never through a system proxy.
            val c = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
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
                    throw ArmanException(msg.ifBlank { "HTTP $code" }, code)
                }
                text
            } finally {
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

    private fun parseLocations(arr: JSONArray?): List<MozLocation> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i ->
            val l = arr.getJSONObject(i)
            MozLocation(
                code = l.optString("code"),
                name = l.optString("name"),
                city = l.optString("city"),
                recommended = l.optBoolean("recommended"),
                ping = when {
                    l.optLong("ping_ms") > 0 -> l.optLong("ping_ms")
                    l.optString("ping_error").isNotEmpty() -> -1
                    else -> 0
                },
            )
        }
    }

    suspend fun locations(): List<MozLocation> =
        parseLocations(JSONObject(api("GET", "/api/locations")).optJSONArray("locations"))

    /** Real-delay test of every location through the tunnel; needs the proxy running (connected). */
    suspend fun pingLocations(): List<MozLocation> =
        parseLocations(JSONObject(api("POST", "/api/locations/ping", JSONObject(), timeoutMs = 150_000)).optJSONArray("locations"))

    /** "" = recommended, "fastest", or a country code. Restarts the core's proxy. */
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

    /** The core's sign-in proxy for the in-app Firefox page: "127.0.0.1:port". */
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
}
