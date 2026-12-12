package com.fastvpn.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.DnsResolver
import com.fastvpn.app.DnsTunnel
import com.fastvpn.app.R
import com.fastvpn.app.Status
import com.fastvpn.app.TunnelCheck

// The server script, run as root on a fresh Ubuntu or Debian server.
private const val SETUP_SCRIPT = "https://raw.githubusercontent.com/hadidevelop/fast-vpn/main/server/dnstt-setup.sh"
private const val SETUP_GUIDE = "https://github.com/hadidevelop/fast-vpn/blob/main/server/README.md"

private fun setupCommand(domain: String) =
    "curl -fsSL $SETUP_SCRIPT | sudo bash -s -- ${domain.ifBlank { "t.example.com" }}"

// DNS tunnel: the user adds resolver addresses (by hand, pasted, or from
// the scanner) and taps one to connect dnstt through it with the default
// server. A server comes from a shared link or the setup script.
@Composable
fun DnsttScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val scanning by DnsScan.running.collectAsStateWithLifecycle()
    val testing by DnsScan.testing.collectAsStateWithLifecycle()
    val progress by DnsScan.progress.collectAsStateWithLifecycle()
    val found by DnsScan.found.collectAsStateWithLifecycle()
    val scanTunnel by DnsScan.tunnel.collectAsStateWithLifecycle()

    val image = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { vm.importTunnelQr(it, false) } }
    var shot by rememberSaveable { mutableStateOf("") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && shot.isNotEmpty()) vm.importTunnelQr(android.net.Uri.parse(shot), true) else QrCamera.clear(context)
        shot = ""
    }
    var manual by rememberSaveable { mutableStateOf(false) }
    var guide by rememberSaveable { mutableStateOf(false) }
    var resolverText by rememberSaveable { mutableStateOf("") }
    var seedIran by rememberSaveable { mutableStateOf(true) }
    var seedRanges by rememberSaveable { mutableStateOf(false) }
    var seedPublic by rememberSaveable { mutableStateOf(true) }
    var extra by rememberSaveable { mutableStateOf("") }

    val profile = s.defaultProfile
    val resolvers = remember(s.dnsResolvers) { DnsTunnel.sorted(s.dnsResolvers) }
    val results = remember(found) { DnsTunnel.sorted(found).take(DnsScan.SHOWN) }
    val connectedHere = vpn.status != Status.DISCONNECTED && vpn.mode == ConnectionMode.DNSTT
    val clip = { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    val pasteText = { clip().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty() }
    val openCamera = {
        val u = QrCamera.target(context)
        if (u == null) {
            vm.say(R.string.xray_no_camera)
        } else {
            shot = u.toString()
            try {
                camera.launch(u)
            } catch (e: android.content.ActivityNotFoundException) {
                shot = ""
                vm.say(R.string.xray_no_camera)
            }
        }
    }

    LazyPage(
        stringResource(R.string.mode_dnstt), onBack,
        actions = {
            if (testing) {
                CircularProgressIndicator(Modifier.padding(11.dp).size(18.dp), strokeWidth = 2.dp)
            } else if (s.dnsResolvers.isNotEmpty() && !scanning) {
                IconButton(onClick = { vm.testResolvers() }) { Sym(Ic.refresh, description = stringResource(R.string.dns_test_all)) }
            }
        },
    ) {
        item(key = "hint") {
            Column(Modifier.padding(horizontal = 4.dp, vertical = 6.dp)) { Muted(stringResource(R.string.dns_hint)) }
        }

        // Servers
        item(key = "servers_title") { SectionTitle(stringResource(R.string.dns_servers)) }
        if (profile == null) {
            item(key = "need_server") {
                Hint(Ic.warning, stringResource(R.string.dns_need_server_long), action = stringResource(R.string.dns_guide)) { guide = true }
                Spacer(Modifier.height(10.dp))
            }
        }
        item(key = "servers") {
            Card {
                s.tunnelProfiles.forEach { p ->
                    Row2(
                        null, p.name, if (p.name != p.domain) p.domain else null,
                        onClick = { vm.setDefaultTunnel(p.id) },
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = p.id == profile?.id, onClick = { vm.setDefaultTunnel(p.id) })
                                IconButton(onClick = {
                                    clip().setPrimaryClip(ClipData.newPlainText("dnstt", DnsTunnel.link(p)))
                                    vm.say(R.string.dns_link_copied)
                                }) { Sym(Ic.share, tint = LocalExtra.current.muted, size = 20.dp, description = stringResource(R.string.dns_share_link)) }
                                IconButton(onClick = { vm.removeTunnel(p.id) }) {
                                    Sym(Ic.delete, tint = LocalExtra.current.muted, size = 20.dp, description = stringResource(R.string.remove))
                                }
                            }
                        },
                    )
                }
                Row2(Ic.copy, stringResource(R.string.dns_import_paste), stringResource(R.string.dns_import_paste_hint), onClick = { vm.importTunnelText(pasteText()) })
                Row2(Ic.qr, stringResource(R.string.xray_qr_camera), null, onClick = openCamera)
                Row2(Ic.qr, stringResource(R.string.xray_qr), null, onClick = { image.launch("image/*") })
                Row2(Ic.key, stringResource(R.string.dns_add_manual), null, onClick = { manual = !manual })
                AnimatedVisibility(manual) { ManualServer(vm) { manual = false } }
                Row2(Ic.code, stringResource(R.string.dns_guide), stringResource(R.string.dns_guide_hint), onClick = { guide = true })
            }
        }

        // Resolvers
        item(key = "res_title") { SectionTitle(stringResource(R.string.dns_resolvers)) }
        item(key = "res_add") {
            Card {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    LtrField(resolverText, { resolverText = it }, stringResource(R.string.dns_resolver_field), "2.188.21.130")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.addResolvers(pasteText()) }) { Text(stringResource(R.string.dns_paste_list)) }
                        Button(
                            onClick = { if (vm.addResolvers(resolverText) >= 0) resolverText = "" },
                            enabled = resolverText.isNotBlank(), modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.add)) }
                    }
                    Muted(stringResource(R.string.dns_resolver_hint))
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { vm.connectBestResolver() },
                        enabled = profile != null && (s.dnsResolvers.isNotEmpty() || found.isNotEmpty()),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.dns_connect_best)) }
                }
                SwitchRow(Ic.speed, stringResource(R.string.dns_parallel), stringResource(R.string.dns_parallel_hint), s.dnsParallel) { vm.setDnsParallel(it) }
            }
        }
        if (resolvers.isEmpty()) {
            item(key = "res_empty") { Column(Modifier.padding(16.dp)) { Muted(stringResource(R.string.dns_empty_list)) } }
        } else {
            item(key = "res_list_top") { Spacer(Modifier.height(10.dp)) }
            item(key = "res_list") {
                Card {
                    resolvers.forEach { r ->
                        val current = r.address == s.dnsttResolver
                        ResolverRow(r, current && connectedHere, current, s.dnsTunnelTested, onClick = { vm.connectResolver(r.address) }, onRemove = { vm.removeResolver(r.address) })
                    }
                    if (resolvers.any { it.ms < 0 || (s.dnsTunnelTested && it.tunnel == TunnelCheck.FAIL) }) {
                        Row2(Ic.delete, stringResource(R.string.dns_drop_dead), null, onClick = { vm.dropDeadResolvers() })
                    }
                }
            }
        }

        // Scanner
        item(key = "scan_title") { SectionTitle(stringResource(R.string.dns_scanner)) }
        item(key = "scan") {
            Card {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Muted(stringResource(if (profile != null) R.string.dns_scanner_hint else R.string.dns_scan_untested_note))
                }
                SwitchRow(null, stringResource(R.string.dns_seed_iran), stringResource(R.string.dns_seed_iran_hint), seedIran, enabled = !scanning) { seedIran = it }
                SwitchRow(null, stringResource(R.string.dns_seed_ranges), stringResource(R.string.dns_seed_ranges_hint), seedRanges, enabled = !scanning) { seedRanges = it }
                SwitchRow(null, stringResource(R.string.dns_seed_public), null, seedPublic, enabled = !scanning) { seedPublic = it }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    LtrField(extra, { extra = it }, stringResource(R.string.dns_extra_ranges), "5.200.200.0/24, 2.189.x", lines = 2)
                    Spacer(Modifier.height(6.dp))
                    if (scanning) {
                        OutlinedButton(onClick = { vm.stopResolverScan() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.dns_scan_stop)) }
                    } else {
                        Button(
                            onClick = {
                                val seeds = buildList {
                                    if (seedIran) add(DnsScan.IRAN)
                                    if (seedRanges) add(DnsScan.IRAN_RANGES)
                                    if (seedPublic) add(DnsScan.PUBLIC)
                                }
                                vm.scanResolvers(seeds, extra)
                            },
                            enabled = !testing, modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.dns_scan_start)) }
                    }
                    if (scanning || progress.total > 0) {
                        Spacer(Modifier.height(8.dp))
                        if (scanning) {
                            LinearProgressIndicator(
                                progress = { if (progress.total > 0) progress.done.toFloat() / progress.total else 0f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                        Muted(
                            if (scanTunnel) {
                                stringResource(R.string.dns_scan_progress, progress.done, progress.total, progress.ok, progress.tunnel)
                            } else {
                                stringResource(R.string.dns_scan_progress_plain, progress.done, progress.total, progress.ok)
                            },
                        )
                    }
                }
            }
        }
        if (results.isNotEmpty()) {
            item(key = "found_top") {
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { vm.addScanResults() }, enabled = !scanning) { Text(stringResource(R.string.dns_add_all)) }
                }
            }
            items(results, key = { "f_" + it.address }) { r ->
                Card(Modifier.padding(vertical = 3.dp)) {
                    ResolverRow(r, false, false, scanTunnel, onClick = { vm.connectResolver(r.address) }, onRemove = null)
                }
            }
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }

    if (guide) SetupGuide(vm) { guide = false }
}

@Composable
private fun ResolverRow(
    r: DnsResolver, connected: Boolean, current: Boolean, tunnelTested: Boolean, onClick: () -> Unit, onRemove: (() -> Unit)?,
) {
    val ping = when {
        r.ms > 0 -> Format.ping(r.ms)
        r.ms < 0 -> stringResource(R.string.dns_r_silent)
        else -> stringResource(R.string.dns_r_not_measured)
    }
    val tunnel = when {
        r.tunnel == TunnelCheck.OK -> stringResource(R.string.dns_r_tunnel_ok, Format.ping(r.tunnelMs))
        r.tunnel == TunnelCheck.FAIL && tunnelTested -> stringResource(R.string.dns_r_tunnel_fail)
        else -> stringResource(R.string.dns_r_untested)
    }
    val sub = buildString {
        append(ping)
        append(" · ")
        append(tunnel)
        if (connected) append(" · ").append(stringResource(R.string.dns_r_current))
    }
    Row2(
        if (current) Ic.checkCircle else Ic.servers, "\u2066" + DnsTunnel.label(r.address) + "\u2069", sub, onClick = onClick,
        trailing = if (onRemove != null) {
            { IconButton(onClick = onRemove) { Sym(Ic.delete, tint = LocalExtra.current.muted, size = 20.dp, description = stringResource(R.string.remove)) } }
        } else {
            null
        },
    )
}

@Composable
private fun ManualServer(vm: MainViewModel, onDone: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var domain by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }
    var user by rememberSaveable { mutableStateOf("") }
    var pass by rememberSaveable { mutableStateOf("") }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        LtrField(name, { name = it }, stringResource(R.string.dns_profile_name))
        LtrField(domain, { domain = it.trim() }, stringResource(R.string.dnstt_domain), "t.example.com")
        LtrField(key, { key = it.trim() }, stringResource(R.string.dnstt_pubkey), "64 hex")
        LtrField(user, { user = it }, stringResource(R.string.dnstt_socks_user))
        LtrField(pass, { pass = it }, stringResource(R.string.dnstt_socks_pass), password = true)
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                if (vm.saveTunnelProfile(name, domain, key, user, pass)) {
                    name = ""; domain = ""; key = ""; user = ""; pass = ""
                    onDone()
                }
            },
            enabled = domain.isNotBlank() && key.isNotBlank(), modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.save)) }
    }
}

@Composable
private fun SetupGuide(vm: MainViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var domain by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Sym(Ic.code) },
        title = { Text(stringResource(R.string.dns_guide_title)) },
        text = {
            Column {
                Text(stringResource(R.string.dns_guide_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                LtrField(domain, { domain = it.trim() }, stringResource(R.string.dnstt_domain), "t.example.com")
                Text(
                    "curl -fsSL …/dnstt-setup.sh | sudo bash -s -- " + domain.ifBlank { "t.example.com" },
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                )
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.dns_guide_after), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("setup", setupCommand(domain)))
                vm.say(R.string.dns_command_copied)
            }) { Text(stringResource(R.string.dns_copy_command)) }
        },
        dismissButton = {
            TextButton(onClick = { context.openUrl(SETUP_GUIDE) }) { Text(stringResource(R.string.dns_open_guide)) }
        },
    )
}
