package com.fastvpn.app

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// Asks Android to bring the Quick Settings tile (and the home-screen
// widget) up to date each time the
// VPN's state (or its server) changes, from the one VpnState every part of
// the app shares. Android then binds the tile (onStartListening), which
// draws the new state; while the panel is open it follows VpnState itself.
object TileSync {
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val tile = ComponentName(app, QuickTileService::class.java)
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            VpnState.state
                .map { Triple(it.status, it.server, it.mode) }
                .distinctUntilChanged()
                // The first value is how the app started: nothing changed.
                .drop(1)
                .collect {
                    runCatching { TileService.requestListeningState(app, tile) }
                    // The home-screen widget too.
                    FastVpnWidget.refresh(app)
                }
        }
    }
}
