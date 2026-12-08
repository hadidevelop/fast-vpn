package com.fastvpn.app

import android.app.PendingIntent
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
import kotlinx.coroutines.launch

// One tap in Quick Settings connects or disconnects.
class QuickTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    override fun onStartListening() {
        AppSettings.init(this)
        watch?.cancel()
        watch = scope.launch { VpnState.state.collect { update(it) } }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        if (VpnState.isActive) {
            VpnControl.disconnect(this)
            return
        }
        if (VpnService.prepare(this) != null || !AppSettings.value.onboarded) {
            openApp()
            return
        }
        VpnControl.connect(this)
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun update(s: UiState) {
        val tile = qsTile ?: return
        tile.state = when (s.status) {
            Status.CONNECTED -> Tile.STATE_ACTIVE
            Status.DISCONNECTED -> Tile.STATE_INACTIVE
            else -> Tile.STATE_ACTIVE
        }
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_vpn)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when (s.status) {
                Status.CONNECTED -> s.server.ifEmpty { getString(R.string.status_connected) }
                Status.DISCONNECTED -> getString(R.string.status_disconnected)
                Status.RECONNECTING -> getString(R.string.status_reconnecting)
                else -> getString(R.string.status_connecting)
            }
        }
        tile.updateTile()
    }
}
