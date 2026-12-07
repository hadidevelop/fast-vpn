package com.fastvpn.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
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

object EngineCore {
    private const val TAG = "EngineCore"
    const val BINARY = "libfastcore.so"

    private const val START_TIMEOUT_MS = 20_000L
    private const val COMMAND_TIMEOUT_MS = 60_000L
    private const val QUIT_TIMEOUT_MS = 3_000L

    private val lock = Mutex()
    private var process: Process? = null
    private var stdin: BufferedWriter? = null
    private var stdout: BufferedReader? = null

    @Volatile
    private var base = ""

    @Volatile
    private var token = ""
    private val holders = mutableSetOf<String>()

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
            cleanup()
            val app = context.applicationContext
            val bin = binary(app)
            if (!bin.exists()) throw EngineException("Engine core is missing from this build ($BINARY)")
            val dir = dataDir(app)
            val tz = TimeZone.getDefault()
            val pb = ProcessBuilder(
                bin.absolutePath, "-data-dir", dir.absolutePath,
                "-tz", tz.id, "-tz-offset", (tz.getOffset(System.currentTimeMillis()) / 1000).toString(),
            ).directory(dir)
            pb.environment()["HOME"] = dir.absolutePath
            pb.environment()["TMPDIR"] = app.cacheDir.absolutePath
            val p = pb.start()
            process = p
            val out = BufferedReader(InputStreamReader(p.inputStream))
            stdin = BufferedWriter(OutputStreamWriter(p.outputStream))
            stdout = out
            Thread({
                try {
                    p.errorStream.bufferedReader().forEachLine { Log.i("EngineLog", it) }
                } catch (_: IOException) {
                }
            }, "engine-log").apply { isDaemon = true }.start()
            try {
                val first = watchdog(p, START_TIMEOUT_MS) { out.readLine() }
                    ?: throw EngineException("Engine core exited at start")
                if (!first.startsWith("ready ")) {
                    throw EngineException(first.removePrefix("error ").ifBlank { "Engine core did not start" })
                }
                token = File(dir, "local-api.token").readText().trim()
                base = "http://" + first.removePrefix("ready ").trim()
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
        runCatching { stdin?.close() }
        runCatching { stdout?.close() }
        stdin = null
        stdout = null
        process?.let { kill(it) }
        process = null
    }

    private fun kill(p: Process) {
        p.destroy()
        if (Build.VERSION.SDK_INT >= 26) {
            if (!p.waitFor(QUIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) p.destroyForcibly()
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            val p = process ?: return@withLock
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

    suspend fun openTun(mtu: Int): List<String> {
        val r = command("tun $mtu").split(' ')
        if (r.firstOrNull() != "tun" || r.size < 5) throw EngineException(r.drop(1).joinToString(" ").ifBlank { "TUN listener failed" })
        return r.drop(1).map { if (it == "-") "" else it }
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
                    throw EngineException(msg.ifBlank { "HTTP $code" }, code)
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

    suspend fun pingLocations(): List<MozLocation> =
        parseLocations(JSONObject(api("POST", "/api/locations/ping", JSONObject(), timeoutMs = 150_000)).optJSONArray("locations"))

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
}
