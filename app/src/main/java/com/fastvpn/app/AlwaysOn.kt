package com.fastvpn.app

import android.content.Context
import android.net.VpnService
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// Android's "Always-on VPN" and "Block connections without VPN" for this app,
// as the VPN service last saw them (VpnService.isAlwaysOn and
// isLockdownEnabled, Android 10+; only the service itself can ask). Settings
// shows them beside the shortcut to Android's VPN settings.
object AlwaysOn {
    private const val PREFS = "always_on"

    // null: not known (Android 9 and older, or the VPN has not run since).
    data class State(val alwaysOn: Boolean, val lockdown: Boolean)

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state
    private var loaded = false

    fun load(context: Context) {
        if (loaded || Build.VERSION.SDK_INT < 29) return
        loaded = true
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.contains("always_on")) _state.value = State(p.getBoolean("always_on", false), p.getBoolean("lockdown", false))
    }

    fun record(service: VpnService) {
        if (Build.VERSION.SDK_INT < 29) return
        val st = runCatching { State(service.isAlwaysOn, service.isLockdownEnabled) }.getOrNull() ?: return
        loaded = true
        _state.value = st
        service.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("always_on", st.alwaysOn).putBoolean("lockdown", st.lockdown).apply()
    }
}
