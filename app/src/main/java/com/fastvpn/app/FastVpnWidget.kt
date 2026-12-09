package com.fastvpn.app

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider

// The home-screen widget: the VPN's state and mode, and one tap to connect
// or disconnect. Before the VPN is allowed or the setup is done, the tap
// opens the app instead. TileSync updates it when the state changes.
class FastVpnWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val ctx = Lang.wrap(context.applicationContext)
        provideContent {
            val st by VpnState.state.collectAsState()
            WidgetContent(ctx, st)
        }
    }

    companion object {
        // Redraws every widget on the home screen.
        suspend fun refresh(context: Context) {
            runCatching { FastVpnWidget().updateAll(context.applicationContext) }
        }
    }
}

@Composable
private fun WidgetContent(ctx: Context, st: UiState) {
    val ready = AppSettings.value.onboarded && runCatching { VpnService.prepare(ctx) == null }.getOrDefault(false)
    val on = st.status == Status.CONNECTED
    val busy = st.status != Status.CONNECTED && st.status != Status.DISCONNECTED
    val status = ctx.getString(
        when (st.status) {
            Status.CONNECTED -> R.string.status_connected
            Status.DISCONNECTED -> R.string.status_disconnected
            Status.RECONNECTING -> R.string.status_reconnecting
            else -> R.string.status_connecting
        },
    )
    val mode = ctx.getString(widgetModeName(AppSettings.value.mode))
    val action = if (ready || st.status != Status.DISCONNECTED) actionRunCallback<ToggleVpnAction>() else actionStartActivity<MainActivity>()
    val bg = if (on) Color(0xFF4B2FD6) else Color(0xFF1B1A3A)
    Column(
        GlanceModifier.fillMaxSize().cornerRadius(24.dp).background(bg).padding(12.dp).clickable(action),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            GlanceModifier.size(56.dp).cornerRadius(28.dp)
                .background(if (on) Color(0xFF22D3A6) else if (busy) Color(0xFFFFB020) else Color(0xFF3B3A63)),
            contentAlignment = Alignment.Center,
        ) {
            Image(ImageProvider(R.drawable.ic_stat_vpn), contentDescription = status, modifier = GlanceModifier.size(30.dp))
        }
        Spacer(GlanceModifier.height(8.dp))
        Text(
            status, modifier = GlanceModifier.fillMaxWidth(),
            style = TextStyle(color = ColorProvider(Color.White), fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
            maxLines = 2,
        )
        Text(
            if (on && st.server.isNotEmpty()) "$mode · ${st.server}" else mode, modifier = GlanceModifier.fillMaxWidth(),
            style = TextStyle(color = ColorProvider(Color(0xCCFFFFFF)), fontSize = 12.sp, textAlign = TextAlign.Center),
            maxLines = 2,
        )
        Text(
            ctx.getString(if (st.status == Status.DISCONNECTED) R.string.widget_tap_connect else R.string.widget_tap_disconnect),
            modifier = GlanceModifier.fillMaxWidth(),
            style = TextStyle(color = ColorProvider(Color(0x99FFFFFF)), fontSize = 11.sp, textAlign = TextAlign.Center),
            maxLines = 2,
        )
    }
}

private fun widgetModeName(m: ConnectionMode): Int = when (m) {
    ConnectionMode.FIREFOX -> R.string.mode_firefox_short
    ConnectionMode.WARP -> R.string.mode_warp_short
    ConnectionMode.MASQUE -> R.string.mode_masque
    ConnectionMode.AUTO -> R.string.mode_auto
    ConnectionMode.XRAY -> R.string.mode_xray
    ConnectionMode.PSIPHON -> R.string.mode_psiphon
    ConnectionMode.TOR -> R.string.mode_tor
    ConnectionMode.DNSTT -> R.string.mode_dnstt_short
    ConnectionMode.SSH -> R.string.mode_ssh
}

// The widget's tap: connects with the chosen mode, or disconnects; when
// Android refuses the start, the app opens.
class ToggleVpnAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val app = context.applicationContext
        AppSettings.init(app)
        if (VpnState.isActive) {
            VpnControl.disconnect(app)
        } else if (!AppSettings.value.onboarded || !VpnControl.connect(app)) {
            VpnState.clearError()
            runCatching { app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        FastVpnWidget.refresh(app)
    }
}

class FastVpnWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = FastVpnWidget()
}
