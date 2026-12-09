package com.fastvpn.app.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fastvpn.app.AlwaysOn
import com.fastvpn.app.R

// A help card for Android's Always-on VPN and "Block connections without
// VPN": what they do, how to turn them on, and their state as the VPN
// service last saw it (VpnService.isAlwaysOn / isLockdownEnabled, Android
// 10+). The button opens Android's VPN settings.
@Composable
fun AlwaysOnCard(state: AlwaysOn.State?) {
    val context = LocalContext.current
    val muted = LocalExtra.current.muted
    Card {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(if (state?.lockdown == true) Ic.shieldLock else Ic.shield, tint = MaterialTheme.colorScheme.primary, size = 22.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.always_on_card_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.always_on_card_body), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            if (Build.VERSION.SDK_INT >= 29) {
                StateRow(stringResource(R.string.always_on_label), state?.alwaysOn)
                StateRow(stringResource(R.string.lockdown_label), state?.lockdown)
                if (state == null) {
                    Text(stringResource(R.string.always_on_unknown_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                }
            } else {
                Text(stringResource(R.string.always_on_old_android), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.always_on_steps), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.always_on_lockdown_note), style = MaterialTheme.typography.bodySmall, color = muted)
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                modifier = Modifier.fillMaxWidth(),
            ) { FitText(stringResource(R.string.always_on_open), maxLines = 2) }
        }
    }
}

@Composable
private fun StateRow(label: String, on: Boolean?) {
    val (text, color) = when (on) {
        true -> stringResource(R.string.state_on) to MaterialTheme.colorScheme.tertiary
        false -> stringResource(R.string.state_off) to MaterialTheme.colorScheme.error
        null -> stringResource(R.string.state_unknown) to LocalExtra.current.muted
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Sym(if (on == true) Ic.checkCircle else Ic.info, tint = color, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(text, style = MaterialTheme.typography.labelLarge, color = color)
    }
}
