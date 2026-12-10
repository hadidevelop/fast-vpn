package com.fastvpn.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

// Redraws the home-screen widget (VpnWidget) when what it shows changes:
// the VPN's state, server and mode, the chosen mode and location, the
// language, and (from Home's address check) the exit country through
// changed(). The per-second figures are left out, and nothing is drawn
// while no widget is placed, so it costs nothing on the battery.
object WidgetSync {
    private var started = false
    // On the main thread, like the tile and the widget's own broadcasts, so
    // AppSettings.init never runs on two threads at once.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        scope.launch {
            merge(
                // The first value draws the widget as the app starts: a widget
                // left showing "connected" by a process Android killed is
                // put right.
                VpnState.state.map { Triple(it.status, it.server, it.mode to it.serverCode) }.distinctUntilChanged().map { },
                AppSettings.state
                    .map { listOf(it.mode, it.mozLocation, it.mozLocationName, it.language, it.onboarded) }
                    .distinctUntilChanged().drop(1).map { },
            ).conflate().collect { runCatching { VpnWidget.refresh(app) } }
        }
    }

    // The exit country was found again.
    fun changed(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.Main) { runCatching { VpnWidget.refresh(app) } }
    }
}
