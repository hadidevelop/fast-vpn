package com.fastvpn.app

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build

object VpnControl {
    // Starts the VPN when Android already granted it; false when the user
    // must allow it first (from the app).
    fun connect(context: Context): Boolean {
        val app = context.applicationContext
        if (VpnService.prepare(app) != null) return false
        AppSettings.init(app)
        VpnState.start(AppSettings.value.mode)
        val intent = Intent(app, FastVpnService::class.java).setAction(FastVpnService.ACTION_CONNECT)
        return try {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            true
        } catch (e: Exception) {
            VpnState.disconnected(R.string.err_generic, e.message.orEmpty())
            false
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        try {
            app.startService(Intent(app, FastVpnService::class.java).setAction(FastVpnService.ACTION_DISCONNECT))
        } catch (e: Exception) {
            VpnState.disconnected()
        }
    }

    // Applies changed settings (location, mode, split tunnel) to a running VPN.
    fun restartIfRunning(context: Context) {
        if (!VpnState.isActive) return
        val app = context.applicationContext
        runCatching { app.startService(Intent(app, FastVpnService::class.java).setAction(FastVpnService.ACTION_RESTART)) }
    }
}
