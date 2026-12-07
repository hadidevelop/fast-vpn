package com.hark.vpn

import android.content.Context
import android.util.Log
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File

/**
 * Thin wrapper over libv2ray.aar (AndroidLibXrayLite v26.12.2). Java API verified against
 * libv2ray-sources.jar of that release:
 *   Libv2ray.initCoreEnv(String envPath, String key)
 *   Libv2ray.newCoreController(CoreCallbackHandler): CoreController
 *   Libv2ray.measureOutboundDelay(String config, String url): long  throws Exception
 *   CoreController.startLoop(String config, int tunFd) throws Exception
 *   CoreController.stopLoop() throws Exception
 *   CoreController.measureDelay(String url): long throws Exception
 *   CoreController.getIsRunning(): boolean
 *   CoreController.queryAllOutboundTrafficStats(): String   (checked with javap on the aar's classes.jar;
 *       Go source libv2ray_utils.go@v26.12.2: "tag,direction,value;..." and every counter is reset to 0 when read)
 *   CoreCallbackHandler { long startup(); long shutdown(); long onEmitStatus(long, String); }
 */
object CoreBridge {
    private const val TAG = "HarkCore"
    private val GEO_FILES = arrayOf("geoip.dat", "geosite.dat")

    @Volatile
    private var envReady = false

    val controller: CoreController by lazy {
        Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(p0: Long, p1: String?): Long {
                Log.i(TAG, "core status $p0: $p1")
                return 0
            }
        })
    }

    /**
     * Must run before the first core call. Xray-core (commit 676eaf66f8f0) os.Stat()s geo files in the
     * asset directory before reading them, so they have to exist on disk: they are copied out of the APK
     * (they ship inside libv2ray.aar's assets) exactly like v2rayNG's SettingsManager.initAssets() does.
     */
    @Synchronized
    fun init(context: Context) {
        if (envReady) return
        val app = context.applicationContext
        val assetDir = app.getDir("assets", Context.MODE_PRIVATE)
        copyGeoFiles(app, assetDir)
        Seq.setContext(app)
        Libv2ray.initCoreEnv(assetDir.absolutePath, "")
        Log.i(TAG, Libv2ray.checkVersionX())
        envReady = true
    }

    private fun copyGeoFiles(context: Context, dir: File) {
        val stamp = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        } catch (e: Exception) {
            "0"
        }
        val stampFile = File(dir, "geo.stamp")
        val upToDate = stampFile.exists() && stampFile.readText() == stamp &&
            GEO_FILES.all { File(dir, it).length() > 0 }
        if (upToDate) return

        val inApk = context.assets.list("")?.toSet().orEmpty()
        for (name in GEO_FILES) {
            if (name !in inApk) {
                Log.e(TAG, "$name missing from APK assets")
                continue
            }
            val tmp = File(dir, "$name.tmp")
            context.assets.open(name).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(File(dir, name))) {
                tmp.delete()
                throw IllegalStateException("cannot write $name")
            }
        }
        stampFile.writeText(stamp)
    }

    /** Real delay (ms) of a server measured with a throw-away core instance; -1 on failure. */
    fun measureServer(server: VlessServer): Long = try {
        Libv2ray.measureOutboundDelay(XrayConfig.forDelayTest(server), Config.TEST_URL)
    } catch (e: Exception) {
        Log.d(TAG, "test ${server.name} failed: ${e.message}")
        -1L
    }

    /** Real delay (ms) through the running core; -1 on failure. */
    fun measureRunning(): Long = try {
        controller.measureDelay(Config.TEST_URL)
    } catch (e: Exception) {
        Log.d(TAG, "ping failed: ${e.message}")
        -1L
    }

    /**
     * Bytes moved through the outbounds since the previous call (the core resets its counters when read).
     * Counts every outbound except the DNS/blackhole ones: proxied traffic plus the direct (Iranian / LAN) traffic
     * that also flows through the tunnel. Returns null when the core is not running or the call fails.
     */
    fun takeTraffic(): Pair<Long, Long>? {
        if (!isRunning) return null
        val raw = try {
            controller.queryAllOutboundTrafficStats()
        } catch (e: Throwable) {
            Log.d(TAG, "stats failed: ${e.message}")
            return null
        } ?: return null
        var up = 0L
        var down = 0L
        for (entry in raw.split(';')) {
            val parts = entry.split(',')
            if (parts.size != 3) continue
            if (parts[0] != XrayConfig.TAG_PROXY && parts[0] != XrayConfig.TAG_DIRECT) continue
            val v = parts[2].trim().toLongOrNull() ?: continue
            when (parts[1]) {
                "uplink" -> up += v
                "downlink" -> down += v
            }
        }
        return up to down
    }

    fun start(configJson: String, tunFd: Int) {
        controller.startLoop(configJson, tunFd)
    }

    fun stop() {
        try {
            if (controller.isRunning) controller.stopLoop()
        } catch (e: Exception) {
            Log.w(TAG, "stopLoop failed", e)
        }
    }

    val isRunning: Boolean get() = controller.isRunning
}
