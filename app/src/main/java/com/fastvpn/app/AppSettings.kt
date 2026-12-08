package com.fastvpn.app

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ConnectionMode {
    FIREFOX, WARP, MASQUE, AUTO;

    // Carried over a WARP or MASQUE tunnel (Auto mostly is).
    val tunnel: Boolean get() = this != FIREFOX
}

// MASQUE transport: auto, HTTP/2 or HTTP/3.
enum class MasqueTransport(val wire: String) { AUTO("auto"), H2("h2"), H3("h3") }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class Language { SYSTEM, FA, EN }

enum class SplitMode { OFF, EXCLUDE, ONLY }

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
    val warpEndpoint: String = "",
    val masqueSni: String = Config.MASQUE_SNI,
    val masqueTransport: MasqueTransport = MasqueTransport.AUTO,
    val sharePort: Int = Config.SHARE_PORT,
    val shareUser: String = "",
    val sharePass: String = "",
)

object AppSettings {
    private const val PREFS = "settings"
    private lateinit var prefs: SharedPreferences

    // Kept apart so backups never carry them (data_extraction_rules.xml).
    private lateinit var secret: SharedPreferences
    private val _state = MutableStateFlow(SettingsSnapshot())
    val state: StateFlow<SettingsSnapshot> = _state
    val value: SettingsSnapshot get() = _state.value

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        secret = context.applicationContext.getSharedPreferences("private", Context.MODE_PRIVATE)
        _state.value = read()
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
        warpEndpoint = prefs.getString("warp_endpoint", "").orEmpty(),
        masqueSni = prefs.getString("masque_sni", null)?.takeIf { it.isNotBlank() } ?: Config.MASQUE_SNI,
        masqueTransport = enumOf("masque_transport", MasqueTransport.AUTO),
        sharePort = prefs.getInt("share_port", Config.SHARE_PORT),
        shareUser = secret.getString("share_user", "").orEmpty(),
        sharePass = secret.getString("share_pass", "").orEmpty(),
    )

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _state.value = read()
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
    fun setMasqueSni(sni: String) = edit { putString("masque_sni", sni.trim().lowercase()) }
    fun setMasqueTransport(t: MasqueTransport) = edit { putString("masque_transport", t.name) }
    fun setMozLocation(code: String, name: String) = edit {
        putString("moz_location", code)
        putString("moz_location_name", name)
    }

    fun setShare(port: Int, user: String, pass: String) {
        secret.edit().putString("share_user", user).putString("share_pass", pass).apply()
        edit { putInt("share_port", port) }
    }
}
