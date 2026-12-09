package com.fastvpn.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

// The list of public subscriptions: the signed one from the repository
// (public-subs.json on main, its signature checked by the core against the
// update key) once one has been accepted, else the built-in list
// (Config.PUBLIC_SUBS). A list is kept only when its version is not older
// than the last one accepted, so a signed but outdated list cannot come
// back. Anything that fails (no key in the build, no signature, a wrong
// one, no network) leaves the list as it is.
object PublicSubs {
    private const val PREFS = "public_subs_signed"
    private const val CHECK_EVERY_MS = 12 * 60 * 60 * 1000L

    data class State(val subs: List<Config.PublicSub>, val signedVersion: Int)

    private val _state = MutableStateFlow(State(Config.PUBLIC_SUBS, 0))
    val state: StateFlow<State> = _state

    // The list in use, for code that is not a flow (AppSettings).
    val current: List<Config.PublicSub> get() = _state.value.subs

    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = p.getInt("version", 0)
        val list = p.getString("subs", null)?.let { runCatching { fromJson(JSONArray(it)) }.getOrNull() }
        if (v > 0 && !list.isNullOrEmpty()) _state.value = State(list, v)
    }

    // Asks the core for the signed list, at most every 12 hours unless forced.
    suspend fun refresh(context: Context, force: Boolean = false) {
        load(context)
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - p.getLong("checked", 0) in 0 until CHECK_EVERY_MS) return
        val j = runCatching { JSONObject(EngineCore.api("GET", "/api/mobile/public-subs", timeoutMs = 45_000)) }.getOrNull() ?: return
        p.edit().putLong("checked", now).apply()
        if (!j.optBoolean("ok")) return
        val version = j.optInt("version")
        val subs = runCatching { fromJson(j.optJSONArray("subs") ?: JSONArray()) }.getOrNull().orEmpty()
        if (!accept(p.getInt("version", 0), version, subs)) return
        val arr = JSONArray()
        subs.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url)) }
        p.edit().putInt("version", version).putString("subs", arr.toString()).apply()
        _state.value = State(subs, version)
    }

    // Whether a list that passed the core's signature check replaces the
    // one in use: not older than the last accepted, not empty, every
    // address one the app takes for a subscription, every id unique.
    fun accept(lastVersion: Int, version: Int, subs: List<Config.PublicSub>): Boolean =
        version > 0 && version >= lastVersion && subs.isNotEmpty() && subs.size <= 20 &&
            subs.all { SubUrl.valid(it.url) && it.id.isNotBlank() && it.name.isNotBlank() } &&
            subs.map { it.id }.toSet().size == subs.size

    private fun fromJson(a: JSONArray): List<Config.PublicSub> = (0 until a.length()).map {
        val o = a.getJSONObject(it)
        Config.PublicSub(o.getString("id"), o.getString("name"), o.getString("url"))
    }
}
