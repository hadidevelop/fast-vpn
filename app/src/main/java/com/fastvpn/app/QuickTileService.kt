package com.fastvpn.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// One tap in Quick Settings connects or disconnects.
class QuickTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    // The tile's words in the app's language.
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    override fun onStartListening() {
        AppSettings.init(this)
        watch?.cancel()
        // At once, as it is now (TileSync asked for this when it changed)...
        VpnState.state.value.let { update(it.status, it.server) }
        // ...and then as it changes; only what the tile shows: the figures
        // change every second.
        watch = scope.launch {
            VpnState.state.map { it.status to it.server }.distinctUntilChanged().collect { (status, server) -> update(status, server) }
        }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // Works with the app closed: the service is started from here. When
    // Android refuses that (no VPN consent yet, setup not done, or a start
    // from the background denied), the app opens instead so one tap still
    // leads somewhere.
    override fun onClick() {
        AppSettings.init(this)
        if (VpnState.isActive) {
            VpnControl.disconnect(this)
            return
        }
        val prepared = runCatching { VpnService.prepare(this) == null }.getOrDefault(false)
        if (!prepared || !AppSettings.value.onboarded) {
            openAppUnlocked()
            return
        }
        if (!VpnControl.connect(this)) {
            VpnState.clearError()
            openAppUnlocked()
        }
    }

    private fun openAppUnlocked() {
        if (isLocked) unlockAndRun { openApp() } else openApp()
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun update(status: Status, server: String) {
        val tile = qsTile ?: return
        tile.state = when (status) {
            Status.CONNECTED -> Tile.STATE_ACTIVE
            Status.DISCONNECTED -> Tile.STATE_INACTIVE
            else -> Tile.STATE_ACTIVE
        }
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_vpn)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when (status) {
                Status.CONNECTED -> server.ifEmpty { getString(R.string.status_connected) }
                Status.DISCONNECTED -> getString(R.string.status_disconnected)
                Status.RECONNECTING -> getString(R.string.status_reconnecting)
                else -> getString(R.string.status_connecting)
            }
        }
        tile.updateTile()
    }
}
