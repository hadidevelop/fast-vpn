package com.fastvpn.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.CleanIp
import com.fastvpn.app.R
import com.fastvpn.app.Status

// How many of the fastest addresses one tap turns into configs.
private const val APPLY_BEST = 3

// Clean Cloudflare IP scanner: finds Cloudflare addresses this network
// still reaches, measured with the chosen CDN config's SNI and port, and
// adds copies of that config through the fastest ones. The scan runs in
// the ViewModel (CleanIpState): it goes on when the user leaves the screen
// and only Stop ends it.
@Composable
fun CleanIpScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val results by vm.cleanIp.results.collectAsStateWithLifecycle()
    val progress by vm.cleanIp.progress.collectAsStateWithLifecycle()
    val scanning by vm.cleanIp.scanning.collectAsStateWithLifecycle()
    val targets by vm.cleanIp.targets.collectAsStateWithLifecycle()
    val target by vm.cleanIp.target.collectAsStateWithLifecycle()
    val sni by vm.cleanIp.sni.collectAsStateWithLifecycle()
    val applying by vm.cleanIp.applying.collectAsStateWithLifecycle()
    var allPorts by rememberSaveable { mutableStateOf(false) }
    var ipv6 by rememberSaveable { mutableStateOf(false) }
    var full by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(false) }
    // Addresses the user ticked (address:port); none means the fastest.
    // Kept as one string so it survives the activity being recreated.
    var chosenRaw by rememberSaveable { mutableStateOf("") }
    val chosen = if (chosenRaw.isEmpty()) emptySet() else chosenRaw.split('\n').toSet()

    // Which configs can use a clean IP: read again when the list changes.
    LaunchedEffect(s.xrayLoaded, s.xrayConfigs.size) {
        if (s.xrayLoaded) vm.loadCdnTargets()
    }

    val current = targets.firstOrNull { it.link == target }
    val picked = results.filter { it.endpoint in chosen }
    val toApply = picked.ifEmpty { results.take(APPLY_BEST) }

    LazyPage(stringResource(R.string.cleanip_title), onBack) {
        item(key = "head") {
            Column {
                Card { Hint(Ic.info, stringResource(R.string.cleanip_about)) }
                if (vpn.status != Status.DISCONNECTED) {
                    Spacer(Modifier.height(8.dp))
                    // The core runs outside the VPN, so the scan measures the
                    // phone's own network either way; said so it is not a
                    // surprise that the figures differ from the VPN's.
                    Card { Hint(Ic.shield, stringResource(R.string.cleanip_vpn_on)) }
                }

                SectionTitle(stringResource(R.string.cleanip_config))
                Card {
                    if (targets.isEmpty()) {
                        Row2(Ic.info, stringResource(R.string.cleanip_no_cdn), stringResource(R.string.cleanip_no_cdn_hint))
                    } else {
                        Row2(
                            Ic.servers,
                            current?.name?.ifBlank { null } ?: stringResource(R.string.cleanip_pick),
                            current?.let { "${it.sni} · ${it.port}" },
                            onClick = if (scanning) null else ({ picking = true }),
                        )
                    }
                }

                SectionTitle(stringResource(R.string.cleanip_options))
                Card {
                    SwitchRow(null, stringResource(R.string.cleanip_all_ports), stringResource(R.string.cleanip_all_ports_hint), allPorts, enabled = !scanning) { allPorts = it }
                    SwitchRow(null, stringResource(R.string.cleanip_full), stringResource(R.string.cleanip_full_hint), full, enabled = !scanning) { full = it }
                    SwitchRow(null, stringResource(R.string.cleanip_ipv6), stringResource(R.string.cleanip_ipv6_hint), ipv6, enabled = !scanning) { ipv6 = it }
                }

                Spacer(Modifier.height(12.dp))
                if (scanning) {
                    OutlinedButton(onClick = { vm.stopCleanIpScan() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cleanip_stop, progress.done, progress.total), textAlign = TextAlign.Center)
                    }
                } else {
                    Button(onClick = { chosenRaw = ""; vm.startCleanIpScan(allPorts, ipv6, full) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cleanip_start))
                    }
                }
                AnimatedVisibility(scanning || progress.total > 0) {
                    Column(Modifier.padding(top = 10.dp)) {
                        LinearProgressIndicator(
                            progress = { if (progress.total > 0) progress.done.toFloat() / progress.total else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.cleanip_progress, progress.done, progress.total, progress.ok) +
                                (if (sni.isNotEmpty()) " · SNI $sni" else ""),
                            style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted,
                        )
                    }
                }

                if (results.isNotEmpty()) {
                    SectionTitle(stringResource(R.string.cleanip_results, results.size))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { vm.applyCleanIps(toApply) },
                            enabled = current != null && !applying && toApply.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            FitText(
                                if (picked.isEmpty()) stringResource(R.string.cleanip_apply_best, toApply.size) else stringResource(R.string.cleanip_apply_picked, picked.size),
                                textAlign = TextAlign.Center,
                            )
                        }
                        OutlinedButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("IPs", (picked.ifEmpty { results }).joinToString("\n") { it.ip }))
                            vm.say(R.string.cleanip_copied)
                        }) { Text(stringResource(R.string.cleanip_copy)) }
                    }
                    if (current == null) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.cleanip_apply_needs_config), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        // Sorted as they come in (CleanIps.merge keeps the list fastest
        // first); keyed, so rows glide into place.
        itemsIndexed(results, key = { _, r -> r.endpoint }) { _, r ->
            CleanIpRow(r, r.endpoint in chosen, Modifier.animateItem()) {
                chosenRaw = (if (r.endpoint in chosen) chosen - r.endpoint else chosen + r.endpoint).joinToString("\n")
            }
        }
        item(key = "foot") { Spacer(Modifier.height(24.dp)) }
    }

    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.cleanip_config)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(targets, key = { it.link }) { t ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = t.link == target, onClick = { vm.setCleanIpTarget(t.link); picking = false })
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(t.name, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                                Text("${t.sni} · ${t.port}", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun CleanIpRow(r: CleanIp, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ServerRow(
        lead = { Sym(if (selected) Ic.checkCircle else Ic.globe, tint = MaterialTheme.colorScheme.secondary, size = 24.dp) },
        title = r.endpoint,
        subtitle = listOf(r.colo, "TCP ${r.tcpMs} · TLS ${r.tlsMs} ms").filter { it.isNotEmpty() }.joinToString(" · "),
        ping = r.ms,
        selected = selected,
        ltr = true,
        modifier = modifier,
        onClick = onClick,
    )
}
