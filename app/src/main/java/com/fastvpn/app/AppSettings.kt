package com.fastvpn.app

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

enum class ConnectionMode {
    FIREFOX, WARP, MASQUE, AUTO, XRAY, PSIPHON, TOR, DNSTT, SSH,

    // AmneziaWG with the user's own .conf (core ModeAwg); runs as a stream
    // mode in the core, UDP included.
    AWG,

    // No server: TLS fragmented straight to the sites (core ModeDirect).
    DIRECT;

    // Carried over a WARP or MASQUE tunnel (Auto mostly is).
    val tunnel: Boolean get() = this == WARP || this == MASQUE || this == AUTO

    // Carried as TCP streams to names (Tor, Xray, Psiphon, dnstt, SSH); the
    // core answers DNS itself, as in Firefox mode.
    val stream: Boolean get() = this == XRAY || this == PSIPHON || this == TOR || this == DNSTT || this == SSH || this == DIRECT || this == AWG

    val wire: String get() = name.lowercase()
}

enum class TorTransport(val wire: String) { AUTO(""), SNOWFLAKE("snowflake"), WEBTUNNEL("webtunnel"), OBFS4("obfs4"), MEEK("meek_lite") }

enum class SshTransport(val wire: String) { DIRECT("direct"), HTTP("http"), TLS("tls"), WS("ws") }

// One Xray config: the link (or outbound JSON) and its name.
data class XrayConfig(val link: String, val name: String, val protocol: String = "", val fromSub: Boolean = false)

// MASQUE transport: auto, HTTP/2 or HTTP/3.
enum class MasqueTransport(val wire: String) { AUTO("auto"), H2("h2"), H3("h3") }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class Language { SYSTEM, FA, EN }

enum class SplitMode { OFF, EXCLUDE, ONLY }

// The address check on Home: every source, Cloudflare only (the user tells
// no one else where the phone is), or off.
enum class IpCheck { ALL, CLOUDFLARE, OFF }

data class SettingsSnapshot(
    val mode: ConnectionMode = ConnectionMode.FIREFOX,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val amoled: Boolean = false,
    val language: Language = Language.SYSTEM,
    val onboarded: Boolean = false,
    val killSwitch: Boolean = true,
    val autoReconnect: Boolean = true,
    val connectOnBoot: Boolean = false,
    val bypassIran: Boolean = true,
    val splitMode: SplitMode = SplitMode.OFF,
    val splitApps: Set<String> = emptySet(),
    val mozLocation: String = "",
    val mozLocationName: String = "",
    // "Fastest": every connect from the app first measures the locations
    // and takes the fastest; mozLocation is then the one last used.
    val mozFastest: Boolean = false,
    val warpEndpoint: String = "",
    val masqueSni: String = Config.MASQUE_SNI,
    val masqueTransport: MasqueTransport = MasqueTransport.AUTO,
    // A fixed MASQUE gateway (address:port), set by Connect with an IP;
    // empty lets the core pick and scan.
    val masqueEndpoint: String = "",
    val sharePort: Int = Config.SHARE_PORT,
    val shareUser: String = "",
    val sharePass: String = "",
    // Sharing without a login, chosen after the warning.
    val shareOpen: Boolean = false,
    val torTransport: TorTransport = TorTransport.AUTO,
    val torBridges: String = "",
    val torOverMasque: Boolean = false,
    val xrayConfigs: List<XrayConfig> = emptyList(),
    // The saved configs (up to 400) are read apart from the main thread;
    // until then xrayConfigs is empty and this is false.
    val xrayLoaded: Boolean = false,
    // The user's own subscription addresses.
    val xraySubs: List<String> = emptyList(),
    // The public subscriptions (Config.PUBLIC_SUBS, by id) the user turned on,
    // and whether the user has read the warning about them.
    val publicSubs: Set<String> = emptySet(),
    val publicSubsWarned: Boolean = false,
    // When the subscriptions were last downloaded (ms), 0 never.
    val subsUpdatedAt: Long = 0L,
    val xrayPick: String = "",
    val psiphonRegion: String = "",
    val dnsttDomain: String = "",
    val dnsttPubKey: String = "",
    val dnsttResolver: String = "",
    val dnsttSocksUser: String = "",
    val dnsttSocksPass: String = "",
    // dnstt servers (TunnelProfile) and the default one, whose settings are
    // the dnstt* fields above; the resolver list with its last figures;
    // which server the tunnel figures were measured for; and whether a
    // connect spreads its queries over several resolvers.
    val tunnelProfiles: List<TunnelProfile> = emptyList(),
    val tunnelDefault: String = "",
    val dnsResolvers: List<DnsResolver> = emptyList(),
    val dnsTestedFor: String = "",
    val dnsParallel: Boolean = true,
    // The AmneziaWG .conf as imported (private prefs).
    val awgConf: String = "",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUser: String = "",
    val sshPass: String = "",
    val sshKey: String = "",
    val sshTransport: SshTransport = SshTransport.DIRECT,
    val sshProxyHost: String = "",
    val sshProxyPort: Int = 0,
    val sshSni: String = "",
    val sshPayload: String = "",
    val sshHostKey: String = "",
    val ipCheck: IpCheck = IpCheck.ALL,
    // A mode chain (ChainRules): the modes from the outermost to the
    // innermost. While on and valid it is used instead of the chosen mode.
    val chainOn: Boolean = false,
    val chainHops: List<ConnectionMode> = emptyList(),
    // Each hop's own Xray config link ("" = the chosen config), as long as chainHops.
    val chainXray: List<String> = emptyList(),
    // TLS fragment for every Xray config that sets none of its own.
    val xrayFragment: Boolean = false,
    // The fragment lengths: A (Irancell's firewall) or B; Direct uses it too.
    val fragmentB: Boolean = false,
    // What Auto connected with last, per network (NetOperator.key).
    val autoMemory: Map<String, String> = emptyMap(),
) {
    // Whether the chain is used for the next connection.
    val chainActive: Boolean
        get() = chainOn && ChainRules.valid(chainHops, dnsttResolver.ifBlank { Config.DNSTT_RESOLVER })

    // Every subscription address to download: the user's, then the public ones on.
    val allSubs: List<String>
        get() = (xraySubs + Config.PUBLIC_SUBS.filter { it.id in publicSubs }.map { it.url }).distinct()

    val dnsttConfigured: Boolean get() = dnsttDomain.isNotBlank() && dnsttPubKey.isNotBlank()
    val defaultProfile: TunnelProfile? get() = tunnelProfiles.firstOrNull { it.id == tunnelDefault } ?: tunnelProfiles.firstOrNull()

    // Whether the resolver list's tunnel figures are for the default server.
    val dnsTunnelTested: Boolean
        get() = defaultProfile != null && dnsTestedFor == defaultProfile?.id && dnsResolvers.any { it.tunnel != TunnelCheck.UNTESTED }
    val awgConfigured: Boolean get() = AwgConf.parse(awgConf) != null
    val sshConfigured: Boolean get() = sshHost.isNotBlank() && sshUser.isNotBlank() && (sshPass.isNotEmpty() || sshKey.isNotBlank())
}

object AppSettings {
    private const val PREFS = "settings"
    private lateinit var prefs: SharedPreferences

    // Kept apart so backups never carry them (data_extraction_rules.xml).
    private lateinit var secret: SharedPreferences
    private val _state = MutableStateFlow(SettingsSnapshot())
    val state: StateFlow<SettingsSnapshot> = _state
    val value: SettingsSnapshot get() = _state.value

    // The Xray configs as last saved, the one copy in memory: every other
    // setting is read again from the preferences on each change, these are
    // not (up to 400 configs of JSON, parsed once). Read and written on
    // one background thread, in order.
    @Volatile
    private var configs: List<XrayConfig> = emptyList()
    private val configsRead = CountDownLatch(1)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "settings-io").apply { isDaemon = true } }

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        secret = context.applicationContext.getSharedPreferences("private", Context.MODE_PRIVATE)
        migrateSubs()
        migrateDns()
        ensureShareLogin()
        _state.value = read()
        io.execute {
            val list = readConfigs(secret.getString("xray_configs", null))
            synchronized(this) {
                configs = list
                configsRead.countDown()
                _state.update { it.copy(xrayConfigs = list, xrayLoaded = true) }
            }
        }
    }

    // Waits (off the main thread) until the saved configs are read.
    suspend fun awaitConfigs() {
        _state.first { it.xrayLoaded }
    }

    private inline fun <reified T : Enum<T>> enumOf(key: String, default: T): T =
        runCatching { enumValueOf<T>(prefs.getString(key, null) ?: default.name) }.getOrDefault(default)

    private fun read() = SettingsSnapshot(
        mode = enumOf("mode2", ConnectionMode.FIREFOX),
        theme = enumOf("theme", ThemeMode.SYSTEM),
        amoled = prefs.getBoolean("amoled", false),
        language = enumOf("language", Language.SYSTEM),
        onboarded = prefs.getBoolean("onboarded", false),
        killSwitch = prefs.getBoolean("kill_switch", true),
        autoReconnect = prefs.getBoolean("auto_reconnect", true),
        connectOnBoot = prefs.getBoolean("connect_on_boot", false),
        bypassIran = prefs.getBoolean("bypass_iran", true),
        splitMode = enumOf("split_mode", SplitMode.OFF),
        splitApps = prefs.getStringSet("split_apps", emptySet()).orEmpty().toSet(),
        mozLocation = prefs.getString("moz_location", "").orEmpty(),
        mozLocationName = prefs.getString("moz_location_name", "").orEmpty(),
        mozFastest = prefs.getBoolean("moz_fastest", false),
        warpEndpoint = prefs.getString("warp_endpoint", "").orEmpty(),
        masqueEndpoint = prefs.getString("masque_endpoint", "").orEmpty(),
        masqueSni = prefs.getString("masque_sni", null)?.takeIf { it.isNotBlank() } ?: Config.MASQUE_SNI,
        masqueTransport = enumOf("masque_transport", MasqueTransport.AUTO),
        sharePort = prefs.getInt("share_port", Config.SHARE_PORT),
        shareUser = secret.getString("share_user", "").orEmpty(),
        sharePass = secret.getString("share_pass", "").orEmpty(),
        shareOpen = prefs.getBoolean("share_open", false),
        torTransport = enumOf("tor_transport", TorTransport.AUTO),
        torBridges = prefs.getString("tor_bridges", "").orEmpty(),
        torOverMasque = prefs.getBoolean("tor_over_masque", false),
        xrayConfigs = configs,
        xrayLoaded = configsRead.count == 0L,
        xraySubs = prefs.getString("xray_subs", null)?.let { t -> t.split('\n').filter { it.isNotBlank() } }.orEmpty(),
        publicSubs = prefs.getStringSet("public_subs", emptySet()).orEmpty().filter { id -> Config.PUBLIC_SUBS.any { it.id == id } }.toSet(),
        publicSubsWarned = prefs.getBoolean("public_subs_warned", false),
        subsUpdatedAt = prefs.getLong("subs_updated_at", 0L),
        xrayPick = secret.getString("xray_pick", "").orEmpty(),
        psiphonRegion = prefs.getString("psiphon_region", "").orEmpty(),
        dnsttDomain = prefs.getString("dnstt_domain", "").orEmpty(),
        dnsttPubKey = prefs.getString("dnstt_pubkey", "").orEmpty(),
        dnsttResolver = prefs.getString("dnstt_resolver", "").orEmpty(),
        dnsttSocksUser = secret.getString("dnstt_socks_user", "").orEmpty(),
        dnsttSocksPass = secret.getString("dnstt_socks_pass", "").orEmpty(),
        tunnelProfiles = readProfiles(secret.getString("dns_profiles", null)),
        tunnelDefault = prefs.getString("dns_profile_default", "").orEmpty(),
        dnsResolvers = readResolvers(prefs.getString("dns_resolvers", null)),
        dnsTestedFor = prefs.getString("dns_tested_for", "").orEmpty(),
        dnsParallel = prefs.getBoolean("dns_parallel", true),
        awgConf = secret.getString("awg_conf", "").orEmpty(),
        sshHost = prefs.getString("ssh_host", "").orEmpty(),
        sshPort = prefs.getInt("ssh_port", 22),
        sshUser = secret.getString("ssh_user", "").orEmpty(),
        sshPass = secret.getString("ssh_pass", "").orEmpty(),
        sshKey = secret.getString("ssh_key", "").orEmpty(),
        sshTransport = enumOf("ssh_transport", SshTransport.DIRECT),
        sshProxyHost = prefs.getString("ssh_proxy_host", "").orEmpty(),
        sshProxyPort = prefs.getInt("ssh_proxy_port", 0),
        sshSni = prefs.getString("ssh_sni", "").orEmpty(),
        sshPayload = prefs.getString("ssh_payload", "").orEmpty(),
        sshHostKey = prefs.getString("ssh_host_key", "").orEmpty(),
        ipCheck = enumOf("ip_check", IpCheck.ALL),
        chainOn = prefs.getBoolean("chain_on", false),
        chainHops = readChainHops(),
        chainXray = ChainRules.alignXray(readChainHops(), readChainXray()),
        xrayFragment = prefs.getBoolean("xray_fragment", false),
        fragmentB = prefs.getBoolean("fragment_b", false),
        autoMemory = readMemory(prefs.getString("auto_memory", null)),
    )

    private fun readChainXray(): List<String> = runCatching {
        val a = JSONArray(secret.getString("chain_xray", null) ?: "[]")
        List(a.length()) { a.optString(it) }
    }.getOrDefault(emptyList())

    // The hops, or the two-slot chain of 3.11 (inner through outer).
    private fun readChainHops(): List<ConnectionMode> {
        prefs.getString("chain_hops", null)?.let { return ChainRules.parse(it) }
        val inner = prefs.getString("chain_inner", null) ?: return emptyList()
        val outer = prefs.getString("chain_outer", null) ?: return emptyList()
        return ChainRules.parse("$outer,$inner")
    }

    private fun readMemory(text: String?): Map<String, String> {
        if (text.isNullOrBlank()) return emptyMap()
        return runCatching {
            val o = JSONObject(text)
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
    }

    // Before 3.9 the free lists were in the user's subscriptions, on by
    // default. They are now public subscriptions of their own: whoever had
    // them keeps them on (and sees the warning once).
    private fun migrateSubs() {
        if (prefs.getBoolean("subs_migrated_39", false)) return
        val old = prefs.getString("xray_subs", null)?.split('\n')?.filter { it.isNotBlank() }
        val hadFree = old == null || old.any { it in Config.FREE_SUBS }
        val e = prefs.edit()
        e.putString("xray_subs", old.orEmpty().filter { it !in Config.FREE_SUBS }.joinToString("\n"))
        if (hadFree) e.putStringSet("public_subs", Config.PUBLIC_SUBS.filter { it.url in Config.FREE_SUBS }.map { it.id }.toSet())
        e.putBoolean("subs_migrated_39", true).apply()
    }

    // 3.13: the one dnstt server of before becomes the first profile, and
    // its resolver the first entry of the list.
    private fun migrateDns() {
        if (prefs.getBoolean("dns_migrated_313", false)) return
        val domain = prefs.getString("dnstt_domain", "").orEmpty()
        val key = prefs.getString("dnstt_pubkey", "").orEmpty()
        if (domain.isNotBlank() && key.isNotBlank()) {
            val p = TunnelProfile(
                id = (domain + key.take(8)).hashCode().toUInt().toString(16), name = domain, domain = domain, pubkey = key,
                user = secret.getString("dnstt_socks_user", "").orEmpty(), pass = secret.getString("dnstt_socks_pass", "").orEmpty(),
            )
            secret.edit().putString("dns_profiles", writeProfiles(listOf(p))).apply()
            prefs.edit().putString("dns_profile_default", p.id).apply()
        }
        val r = DnsTunnel.normalize(prefs.getString("dnstt_resolver", "").orEmpty())
        if (r != null) prefs.edit().putString("dns_resolvers", writeResolvers(listOf(DnsResolver(r)))).apply()
        prefs.edit().putBoolean("dns_migrated_313", true).apply()
    }

    private fun readProfiles(text: String?): List<TunnelProfile> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(text)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                TunnelProfile(
                    o.getString("id"), o.optString("name"), o.getString("domain"), o.getString("pubkey"),
                    o.optString("user"), o.optString("pass"), o.optString("resolver"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeProfiles(list: List<TunnelProfile>): String = JSONArray().apply {
        list.forEach {
            put(
                JSONObject().put("id", it.id).put("name", it.name).put("domain", it.domain).put("pubkey", it.pubkey)
                    .put("user", it.user).put("pass", it.pass).put("resolver", it.resolver),
            )
        }
    }.toString()

    private fun readResolvers(text: String?): List<DnsResolver> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(text)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                DnsResolver(
                    o.getString("a"), o.optLong("ms"),
                    runCatching { TunnelCheck.valueOf(o.optString("t")) }.getOrDefault(TunnelCheck.UNTESTED), o.optLong("tms"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeResolvers(list: List<DnsResolver>): String = JSONArray().apply {
        list.forEach { put(JSONObject().put("a", it.address).put("ms", it.ms).put("t", it.tunnel.name).put("tms", it.tunnelMs)) }
    }.toString()

    // The default server's settings go to the dnstt* fields every connect reads.
    private fun SharedPreferences.Editor.activeProfile(p: TunnelProfile?) {
        putString("dns_profile_default", p?.id.orEmpty())
        putString("dnstt_domain", p?.domain.orEmpty())
        putString("dnstt_pubkey", p?.pubkey.orEmpty())
    }

    // Adds servers (one with the same id is replaced); the first added
    // becomes the default when there was none, or when makeDefault.
    fun addProfiles(add: List<TunnelProfile>, makeDefault: Boolean) {
        if (add.isEmpty()) return
        val cur = value.tunnelProfiles
        val ids = add.map { it.id }.toSet()
        val next = cur.filter { it.id !in ids } + add
        val def = if (makeDefault || value.defaultProfile == null || cur.none { it.id == value.tunnelDefault }) add.first() else value.defaultProfile
        val chosen = next.firstOrNull { it.id == def?.id }
        secret.edit().putString("dns_profiles", writeProfiles(next))
            .putString("dnstt_socks_user", chosen?.user.orEmpty()).putString("dnstt_socks_pass", chosen?.pass.orEmpty()).apply()
        edit { activeProfile(chosen) }
    }

    fun setDefaultProfile(id: String) {
        val p = value.tunnelProfiles.firstOrNull { it.id == id } ?: return
        secret.edit().putString("dnstt_socks_user", p.user).putString("dnstt_socks_pass", p.pass).apply()
        edit { activeProfile(p) }
    }

    fun removeProfile(id: String) {
        val next = value.tunnelProfiles.filter { it.id != id }
        val def = if (value.tunnelDefault == id) next.firstOrNull() else value.defaultProfile
        secret.edit().putString("dns_profiles", writeProfiles(next))
            .putString("dnstt_socks_user", def?.user.orEmpty()).putString("dnstt_socks_pass", def?.pass.orEmpty()).apply()
        edit {
            activeProfile(def)
            if (value.dnsTestedFor == id) putString("dns_tested_for", "")
        }
    }

    fun setResolvers(list: List<DnsResolver>, testedFor: String? = null) = edit {
        putString("dns_resolvers", writeResolvers(list.takeLast(DnsTunnel.KEEP)))
        if (testedFor != null) putString("dns_tested_for", testedFor)
    }

    // The resolver a connect goes through first.
    fun pickResolver(address: String) = edit { putString("dnstt_resolver", address) }

    fun setDnsParallel(on: Boolean) = edit { putBoolean("dns_parallel", on) }

    private fun readConfigs(text: String?): List<XrayConfig> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(text)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                XrayConfig(o.getString("link"), o.optString("name"), o.optString("protocol"), o.optBoolean("sub"))
            }
        }.getOrDefault(emptyList())
    }

    private fun writeConfigs(list: List<XrayConfig>): String = JSONArray().apply {
        list.forEach { put(JSONObject().put("link", it.link).put("name", it.name).put("protocol", it.protocol).put("sub", it.fromSub)) }
    }.toString()

    private fun editSecret(block: SharedPreferences.Editor.() -> Unit) {
        secret.edit().apply(block).apply()
        synchronized(this) { _state.value = read() }
    }

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        synchronized(this) { _state.value = read() }
    }

    fun setMode(m: ConnectionMode) = edit { putString("mode2", m.name) }
    fun setTheme(t: ThemeMode) = edit { putString("theme", t.name) }
    fun setAmoled(on: Boolean) = edit { putBoolean("amoled", on) }
    fun setLanguage(l: Language) = edit { putString("language", l.name) }
    fun setOnboarded() = edit { putBoolean("onboarded", true) }
    fun setKillSwitch(on: Boolean) = edit { putBoolean("kill_switch", on) }
    fun setAutoReconnect(on: Boolean) = edit { putBoolean("auto_reconnect", on) }
    fun setConnectOnBoot(on: Boolean) = edit { putBoolean("connect_on_boot", on) }
    fun setBypassIran(on: Boolean) = edit { putBoolean("bypass_iran", on) }
    fun setSplitMode(m: SplitMode) = edit { putString("split_mode", m.name) }
    fun setSplitApps(apps: Set<String>) = edit { putStringSet("split_apps", apps) }
    fun setWarpEndpoint(ep: String) = edit { putString("warp_endpoint", ep) }
    fun setMasqueEndpoint(ep: String) = edit { putString("masque_endpoint", ep.trim()) }
    fun setMasqueSni(sni: String) = edit { putString("masque_sni", sni.trim().lowercase()) }
    fun setMasqueTransport(t: MasqueTransport) = edit { putString("masque_transport", t.name) }
    fun setMozLocation(code: String, name: String) = edit {
        putString("moz_location", code)
        putString("moz_location_name", name)
    }

    fun setMozFastest(on: Boolean) = edit { putBoolean("moz_fastest", on) }

    fun setTor(transport: TorTransport, bridges: String, overMasque: Boolean) = edit {
        putString("tor_transport", transport.name)
        putString("tor_bridges", bridges.trim())
        putBoolean("tor_over_masque", overMasque)
    }

    // Changes the saved configs: change gets them as they are now (read
    // first if they are not yet). The list is shown at once; it is turned
    // into JSON and written on the settings thread.
    fun updateXrayConfigs(change: (List<XrayConfig>) -> List<XrayConfig>) {
        if (configsRead.count != 0L) configsRead.await()
        val next = synchronized(this) {
            val list = change(configs).distinctBy { XrayDedup.key(it.link) }.take(MAX_CONFIGS)
            configs = list
            _state.update { it.copy(xrayConfigs = list, xrayLoaded = true) }
            list
        }
        io.execute {
            // A later change already queued writes the newer list.
            if (configs !== next) return@execute
            secret.edit().putString("xray_configs", writeConfigs(next)).apply()
        }
    }

    fun setXrayConfigs(list: List<XrayConfig>) = updateXrayConfigs { list }
    fun setXrayPick(link: String) = editSecret { putString("xray_pick", link) }
    fun setXraySubs(subs: List<String>) = edit { putString("xray_subs", subs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")) }
    fun setPublicSubs(ids: Set<String>) = edit { putStringSet("public_subs", ids.filter { id -> Config.PUBLIC_SUBS.any { it.id == id } }.toSet()) }
    fun setPublicSubsWarned() = edit { putBoolean("public_subs_warned", true) }
    fun setSubsUpdatedAt(t: Long) = edit { putLong("subs_updated_at", t) }

    // xray: each hop's own config; null keeps the current ones when the hops
    // are unchanged.
    fun setChain(on: Boolean, hops: List<ConnectionMode>, xray: List<String>? = null) {
        val cur = value
        val picks = ChainRules.alignXray(hops, xray ?: if (hops == cur.chainHops) cur.chainXray else emptyList())
        secret.edit().putString("chain_xray", JSONArray(picks).toString()).apply()
        edit {
            putBoolean("chain_on", on)
            putString("chain_hops", ChainRules.format(hops))
        }
    }

    fun setAwgConf(conf: String) = editSecret { putString("awg_conf", conf.trim()) }

    fun setXrayFragment(on: Boolean) = edit { putBoolean("xray_fragment", on) }
    fun setFragmentB(on: Boolean) = edit { putBoolean("fragment_b", on) }

    // Remembers the Auto step that connected on this network; at most 16
    // networks, the newest kept.
    fun rememberAuto(network: String, step: String) {
        if (network.isEmpty() || step.isEmpty() || value.autoMemory[network] == step) return
        val next = LinkedHashMap(value.autoMemory).apply {
            remove(network)
            put(network, step)
        }
        while (next.size > 16) next.remove(next.keys.first())
        edit { putString("auto_memory", JSONObject(next as Map<*, *>).toString()) }
    }

    fun setPsiphonRegion(region: String) = edit { putString("psiphon_region", region) }
    fun setIpCheck(c: IpCheck) = edit { putString("ip_check", c.name) }

    fun setDnstt(domain: String, pubkey: String, resolver: String, user: String, pass: String) {
        secret.edit().putString("dnstt_socks_user", user).putString("dnstt_socks_pass", pass).apply()
        edit {
            putString("dnstt_domain", domain.trim().trimEnd('.'))
            putString("dnstt_pubkey", pubkey.trim())
            putString("dnstt_resolver", resolver.trim())
        }
    }

    fun setSsh(s: SettingsSnapshot) {
        secret.edit().putString("ssh_user", s.sshUser).putString("ssh_pass", s.sshPass).putString("ssh_key", s.sshKey).apply()
        edit {
            putString("ssh_host", s.sshHost.trim())
            putInt("ssh_port", s.sshPort)
            putString("ssh_transport", s.sshTransport.name)
            putString("ssh_proxy_host", s.sshProxyHost.trim())
            putInt("ssh_proxy_port", s.sshProxyPort)
            putString("ssh_sni", s.sshSni.trim())
            putString("ssh_payload", s.sshPayload)
            putString("ssh_host_key", s.sshHostKey.trim())
        }
    }

    const val MAX_CONFIGS = 400

    fun setShare(port: Int, user: String, pass: String) {
        secret.edit().putString("share_user", user).putString("share_pass", pass).apply()
        edit {
            putInt("share_port", port)
            // A login turns the no-login choice off again.
            if (user.isNotEmpty()) putBoolean("share_open", false)
        }
    }

    // Sharing without a login, after the user read the warning.
    fun setShareOpen(open: Boolean) = edit { putBoolean("share_open", open) }

    // Sharing has a random login unless the user chose none: anyone on the
    // same Wi-Fi could otherwise use the VPN (and its exit address).
    private fun ensureShareLogin() {
        if (prefs.getBoolean("share_open", false)) return
        if (!secret.getString("share_user", "").isNullOrEmpty()) return
        val (u, p) = ShareLogin.random()
        secret.edit().putString("share_user", u).putString("share_pass", p).apply()
    }
}

// A random login for sharing: a short user name and a 14-character
// password from an alphabet without look-alike characters, so it can be
// typed on another device.
object ShareLogin {
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val rnd = java.security.SecureRandom()

    fun random(): Pair<String, String> = ("fv" + pick(5).lowercase()) to pick(14)

    private fun pick(n: Int): String = buildString(n) { repeat(n) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) } }
}
