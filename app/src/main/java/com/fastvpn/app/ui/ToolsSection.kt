package com.fastvpn.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.ConnectionHistory
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.R
import java.text.DateFormat
import java.util.Date
import java.util.Locale

// Settings: the speed test through the VPN, the connection history and
// Auto's learning per network (both kept on the phone only).
@Composable
fun ToolsSection(vm: MainViewModel) {
    val speed by vm.speed.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val learned by vm.learned.collectAsStateWithLifecycle()
    var showHistory by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refreshLearned() }

    SectionTitle(stringResource(R.string.tools_section))
    Card {
        NavRow(Ic.bolt, stringResource(R.string.speed_test), stringResource(R.string.speed_test_hint), onClick = vm::runSpeedTest)
        NavRow(
            Ic.sync, stringResource(R.string.history),
            stringResource(R.string.history_hint) + "\n" +
                if (history.isEmpty()) stringResource(R.string.history_empty) else stringResource(R.string.history_count, history.size),
        ) { showHistory = true }
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(Ic.signal, tint = MaterialTheme.colorScheme.primary, size = 20.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.auto_learn), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.auto_learn_count, learned), style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted)
            }
            Text(stringResource(R.string.auto_learn_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            if (learned > 0) {
                OutlinedButton(onClick = vm::clearLearning, modifier = Modifier.padding(top = 6.dp)) {
                    FitText(stringResource(R.string.auto_learn_clear), maxLines = 1)
                }
            }
        }
    }
    if (speed != SpeedUi.Idle) SpeedDialog(speed, onAgain = vm::runSpeedTest, onClose = vm::closeSpeedTest)
    if (showHistory) HistoryDialog(history, onClear = vm::clearHistory, onClose = { showHistory = false })
}

@Composable
private fun SpeedDialog(state: SpeedUi, onAgain: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        icon = { Sym(Ic.bolt, tint = Brand.Amber) },
        title = { Text(stringResource(R.string.speed_test)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    SpeedUi.Idle, SpeedUi.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.padding(end = 12.dp))
                        Text(stringResource(R.string.speed_running))
                    }
                    SpeedUi.NeedVpn -> Text(stringResource(R.string.speed_need_vpn))
                    is SpeedUi.Failed -> Text(stringResource(R.string.speed_failed, state.message))
                    is SpeedUi.Done -> {
                        val r = state.result
                        SpeedRow(stringResource(R.string.speed_ping), stringResource(R.string.speed_ms, r.pingMs.toInt()))
                        SpeedRow(stringResource(R.string.speed_down), stringResource(R.string.speed_mbps, num(r.downMbps)))
                        SpeedRow(stringResource(R.string.speed_up), stringResource(R.string.speed_mbps, num(r.upMbps)))
                        Text(
                            stringResource(R.string.speed_via, modeName(state.mode.wire)),
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAgain, enabled = state != SpeedUi.Running) { Text(stringResource(R.string.leak_again)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.dismiss)) } },
    )
}

private fun num(v: Double): String = if (v >= 100) "%.0f".format(Locale.US, v) else "%.1f".format(Locale.US, v)

@Composable
private fun SpeedRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        // Figures read left to right inside the RTL row.
        Text("\u2066$value\u2069", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

// The core's mode name as the app shows it.
@Composable
private fun modeName(wire: String): String = when (wire) {
    "warp" -> stringResource(R.string.mode_warp_short)
    "masque" -> stringResource(R.string.mode_masque)
    "xray" -> stringResource(R.string.mode_xray)
    "psiphon" -> stringResource(R.string.mode_psiphon)
    "tor" -> stringResource(R.string.mode_tor)
    "dnstt" -> stringResource(R.string.mode_dnstt_short)
    "ssh" -> stringResource(R.string.mode_ssh)
    "auto" -> stringResource(R.string.mode_auto)
    "firefox" -> stringResource(R.string.mode_firefox_short)
    else -> wire
}

@Composable
private fun HistoryDialog(entries: List<ConnectionHistory.Entry>, onClear: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.history)) },
        text = {
            if (entries.isEmpty()) {
                Text(stringResource(R.string.history_empty))
            } else {
                val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(entries, key = { it.start }) { e ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val mode = modeName(e.mode)
                                Text(
                                    if (e.auto) stringResource(R.string.history_auto, mode) else mode,
                                    style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
                                )
                                Text("\u2066${Format.duration(e.seconds * 1000)}\u2069", style = MaterialTheme.typography.labelLarge)
                            }
                            Text(fmt.format(Date(e.start)), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                            Text(
                                stringResource(R.string.history_data, "\u2066${Format.bytes(e.down)}\u2069", "\u2066${Format.bytes(e.up)}\u2069"),
                                style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.dismiss)) } },
        dismissButton = {
            if (entries.isNotEmpty()) TextButton(onClick = onClear) { Text(stringResource(R.string.history_clear), color = MaterialTheme.colorScheme.error) }
        },
    )
}
