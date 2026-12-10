package com.fastvpn.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.RemoteViews
import com.fastvpn.app.ui.Countries
import java.util.Locale

// The home-screen widget (2x1, resizable): the exit country's flag, the
// state, the mode and location, and a connect/disconnect button. Plain
// RemoteViews (no Glance, no new dependency). It is never polled
// (updatePeriodMillis 0): WidgetSync redraws it when the VPN's state, the
// mode or location, or the exit country change, and only while a widget
// is placed.
class VpnWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        render(context, manager, intArrayOf(id))
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TOGGLE) {
            toggle(context)
            return
        }
        super.onReceive(context, intent)
    }

    // Same as the Quick Settings tile. The button only sends this when the
    // VPN may start from here (consent given, setup done); otherwise it
    // opens the app (render).
    private fun toggle(context: Context) {
        val app = context.applicationContext
        AppSettings.init(app)
        if (VpnState.isActive) {
            VpnControl.disconnect(app)
        } else if (!VpnControl.connect(app)) {
            // Android refused (consent withdrawn since the last draw): the
            // next draw makes the button open the app.
            VpnState.clearError()
        }
        refresh(app)
    }

    companion object {
        const val ACTION_TOGGLE = "com.fastvpn.app.widget.TOGGLE"

        // Redraws every placed widget; nothing when none is placed.
        fun refresh(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = runCatching { manager.getAppWidgetIds(ComponentName(app, VpnWidget::class.java)) }.getOrNull()
            if (ids == null || ids.isEmpty()) return
            render(app, manager, ids)
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val app = context.applicationContext
            AppSettings.init(app)
            val res = Lang.wrap(app)
            val views = build(app, res)
            runCatching { manager.updateAppWidget(ids, views) }
        }

        private fun build(app: Context, res: Context): RemoteViews {
            val st = VpnState.state.value
            val s = AppSettings.value
            val v = RemoteViews(app.packageName, R.layout.widget_vpn)
            val rtl = TextUtils.getLayoutDirectionFromLocale(res.resources.configuration.locales[0] ?: Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL
            v.setInt(R.id.widget_root, "setLayoutDirection", if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR)

            val connected = st.status == Status.CONNECTED
            v.setTextViewText(R.id.widget_status, res.getString(statusText(st.status)))
            val mode = if (st.status == Status.DISCONNECTED) s.mode else st.mode
            v.setTextViewText(R.id.widget_detail, WidgetText.detail(res.getString(modeName(mode)), place(st, s, mode)))

            val code = flagCode(app, st, s, mode)
            v.setImageViewResource(R.id.widget_flag, code.let(Countries::flag) ?: R.drawable.widget_globe)
            v.setContentDescription(R.id.widget_flag, if (code.isEmpty()) "" else Countries.anyName(res, code))

            v.setInt(
                R.id.widget_button, "setBackgroundResource",
                when (st.status) {
                    Status.CONNECTED -> R.drawable.widget_btn_on
                    Status.DISCONNECTED -> R.drawable.widget_btn_off
                    else -> R.drawable.widget_btn_busy
                },
            )
            v.setContentDescription(R.id.widget_button, res.getString(if (st.status == Status.DISCONNECTED) R.string.widget_connect else R.string.widget_disconnect))

            val open = PendingIntent.getActivity(
                app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            v.setOnClickPendingIntent(R.id.widget_root, open)
            // From the background only a broadcast can start the VPN, and
            // only once Android has the user's consent and setup is done;
            // else the button opens the app, where both are asked for.
            val canStart = VpnState.isActive || (s.onboarded && runCatching { VpnService.prepare(app) == null }.getOrDefault(false))
            val button = if (canStart) {
                PendingIntent.getBroadcast(
                    app, 1, Intent(app, VpnWidget::class.java).setAction(ACTION_TOGGLE),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            } else {
                open
            }
            v.setOnClickPendingIntent(R.id.widget_button, button)
            if (!connected && st.status != Status.DISCONNECTED) {
                // Connecting: the button still stops it.
                v.setContentDescription(R.id.widget_button, res.getString(R.string.widget_disconnect))
            }
            return v
        }

        private fun statusText(status: Status) = when (status) {
            Status.CONNECTED -> R.string.status_connected
            Status.DISCONNECTED -> R.string.status_disconnected
            Status.RECONNECTING -> R.string.status_reconnecting
            Status.DISCONNECTING -> R.string.status_disconnecting
            else -> R.string.status_connecting
        }

        fun modeName(mode: ConnectionMode) = when (mode) {
            ConnectionMode.FIREFOX -> R.string.mode_firefox_short
            ConnectionMode.WARP -> R.string.mode_warp_short
            ConnectionMode.MASQUE -> R.string.mode_masque
            ConnectionMode.AUTO -> R.string.mode_auto
            ConnectionMode.XRAY -> R.string.mode_xray
            ConnectionMode.PSIPHON -> R.string.mode_psiphon
            ConnectionMode.TOR -> R.string.mode_tor
            ConnectionMode.DNSTT -> R.string.mode_dnstt_short
            ConnectionMode.SSH -> R.string.mode_ssh
            ConnectionMode.DIRECT -> R.string.mode_direct_short
        }

        // The server or location: the running session's, else the one the
        // next connect goes to (Firefox locations only; other modes pick).
        private fun place(st: UiState, s: SettingsSnapshot, mode: ConnectionMode): String = when {
            st.status != Status.DISCONNECTED && st.server.isNotBlank() -> st.server
            mode == ConnectionMode.FIREFOX -> s.mozLocationName
            else -> ""
        }

        // Connected: the exit country found for this connection (Home's
        // address check), else the server's own; off: the chosen location's.
        private fun flagCode(app: Context, st: UiState, s: SettingsSnapshot, mode: ConnectionMode): String {
            if (st.status == Status.CONNECTED) {
                val exit = runCatching { ExitCache.find(app, ExitCache.key(false, st.mode, st.server)) }.getOrNull()
                return WidgetText.flag(exit?.country.orEmpty(), st.serverCode)
            }
            if (st.status == Status.DISCONNECTED && mode == ConnectionMode.FIREFOX) return WidgetText.flag("", s.mozLocation)
            return WidgetText.flag("", st.serverCode)
        }
    }
}

// The widget's text, apart from Android so it can be tested on the JVM.
object WidgetText {
    fun detail(mode: String, place: String): String =
        if (place.isBlank() || place.equals(mode, ignoreCase = true)) mode else "$mode · ${place.trim()}"

    // A two-letter country code from the exit, else from the server code
    // ("de-fra" → "de"); "" when neither has one.
    fun flag(exitCountry: String, serverCode: String): String {
        fun two(c: String): String {
            val t = c.trim().lowercase(Locale.US).take(2)
            return if (t.length == 2 && t.all { it in 'a'..'z' }) t else ""
        }
        val e = exitCountry.trim()
        if (e.length == 2) two(e).let { if (it.isNotEmpty()) return it }
        val sc = serverCode.trim()
        if (sc.length == 2 || (sc.length > 2 && !sc[2].isLetter())) return two(sc)
        return ""
    }
}
