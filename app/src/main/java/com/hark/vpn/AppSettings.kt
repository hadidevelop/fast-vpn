package com.hark.vpn

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the VPN reaches the internet. */
enum class ConnectionMode {
    /** Hadi VPN's own engine: Xray + VLESS servers from the subscription / imported links. */
    VLESS,

    /** Arman VPN's engine: Mozilla's VPN servers (Fastly) with the user's own Firefox account. */
    MOZILLA,
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class SettingsSnapshot(
    val mode: ConnectionMode = ConnectionMode.VLESS,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val onboarded: Boolean = false,
    val subUrl: String = Config.SUB_URL,
    /** vless:// links the user imported by hand (one per line). */
    val customLinks: List<String> = emptyList(),
    val bypassIran: Boolean = Config.BYPASS_IRAN,
    val fragment: Boolean = Config.FRAGMENT_ENABLED,
    /** Mozilla location: "" = Mozilla's recommended, "fastest", or a country code. */
    val mozLocation: String = "",
    /** Display name of mozLocation (kept so the home screen can show it before the core runs). */
    val mozLocationName: String = "",
)

/** The app's settings, in SharedPreferences, mirrored in a StateFlow for the UI. Same process for UI and service. */
object AppSettings {
    private const val PREFS = "hadi_settings"
    private lateinit var prefs: SharedPreferences
    private val _state = MutableStateFlow(SettingsSnapshot())
    val state: StateFlow<SettingsSnapshot> = _state
    val value: SettingsSnapshot get() = _state.value

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _state.value = read()
    }

    private fun read() = SettingsSnapshot(
        mode = runCatching { ConnectionMode.valueOf(prefs.getString("mode", null) ?: "VLESS") }.getOrDefault(ConnectionMode.VLESS),
        theme = runCatching { ThemeMode.valueOf(prefs.getString("theme", null) ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
        onboarded = prefs.getBoolean("onboarded", false),
        subUrl = prefs.getString("sub_url", null) ?: Config.SUB_URL,
        customLinks = prefs.getString("custom_links", "").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() },
        bypassIran = prefs.getBoolean("bypass_iran", Config.BYPASS_IRAN),
        fragment = prefs.getBoolean("fragment", Config.FRAGMENT_ENABLED),
        mozLocation = prefs.getString("moz_location", "").orEmpty(),
        mozLocationName = prefs.getString("moz_location_name", "").orEmpty(),
    )

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _state.value = read()
    }

    fun setMode(m: ConnectionMode) = edit { putString("mode", m.name) }
    fun setTheme(t: ThemeMode) = edit { putString("theme", t.name) }
    fun setOnboarded() = edit { putBoolean("onboarded", true) }
    fun setSubUrl(url: String) = edit { putString("sub_url", url.trim()) }
    fun setBypassIran(on: Boolean) = edit { putBoolean("bypass_iran", on) }
    fun setFragment(on: Boolean) = edit { putBoolean("fragment", on) }
    fun setMozLocation(code: String, name: String) = edit {
        putString("moz_location", code)
        putString("moz_location_name", name)
    }

    /** Adds the vless:// links found in text; returns how many new ones were added. */
    fun importLinks(text: String): Int {
        val found = Subscription.decode(text).filter { VlessParser.parse(it) != null }
        val known = value.customLinks.mapNotNull { VlessParser.parse(it)?.key }.toSet()
        val fresh = found.filter { VlessParser.parse(it)!!.key !in known }.distinctBy { VlessParser.parse(it)!!.key }
        if (fresh.isEmpty()) return 0
        edit { putString("custom_links", (value.customLinks + fresh).joinToString("\n")) }
        return fresh.size
    }

    fun removeCustom(key: String) = edit {
        putString("custom_links", value.customLinks.filter { VlessParser.parse(it)?.key != key }.joinToString("\n"))
    }

    fun clearCustom() = edit { putString("custom_links", "") }
}
