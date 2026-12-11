package com.fastvpn.app.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.AppSettings
import com.fastvpn.app.Config
import com.fastvpn.app.ChainRules
import com.fastvpn.app.AwgConf
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.XrayConfig
import com.fastvpn.app.IpCheck
import com.fastvpn.app.Language
import com.fastvpn.app.LeakTest
import com.fastvpn.app.MasqueTransport
import com.fastvpn.app.MozAccount
import com.fastvpn.app.R
import com.fastvpn.app.Usage
import com.fastvpn.app.SplitMode
import com.fastvpn.app.ThemeMode
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onLanguage: (Language) -> Unit,
    onAddAccount: () -> Unit,
    onApps: () -> Unit,
    onShare: () -> Unit,
    onAbout: () -> Unit,
    onMode: (ConnectionMode) -> Unit,
) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val warp by vm.warp.collectAsStateWithLifecycle()
    val licenseBusy by vm.licenseBusy.collectAsStateWithLifecycle()
    val strictDns by vm.privateDnsStrict.collectAsStateWithLifecycle()
    val coverage by vm.iranCoverage.collectAsStateWithLifecycle()
    val core by vm.core.collectAsStateWithLifecycle()
    val alwaysOn by vm.alwaysOn.collectAsStateWithLifecycle()
    val leak by vm.leak.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        vm.refreshMozilla()
        vm.refreshWarp()
        vm.loadIranCoverage()
    }

    Page(stringResource(R.string.settings), onBack) {
        SectionTitle(stringResource(R.string.appearance))
        Card {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.theme), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                Choices(
                    listOf(
                        ThemeMode.SYSTEM to stringResource(R.string.theme_system),
                        ThemeMode.LIGHT to stringResource(R.string.theme_light),
                        ThemeMode.DARK to stringResource(R.string.theme_dark),
                    ),
                    s.theme, AppSettings::setTheme,
                )
                Spacer(Modifier.height(14.dp))
                Text(stringResource(R.string.language), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                Choices(
                    listOf(
                        Language.SYSTEM to stringResource(R.string.lang_system),
                        Language.FA to stringResource(R.string.lang_fa),
                        Language.EN to stringResource(R.string.lang_en),
                    ),
                    s.language, onLanguage,
                )
            }
            SwitchRow(
                Ic.contrast, stringResource(R.string.amoled), stringResource(R.string.amoled_hint),
                s.amoled, enabled = s.theme != ThemeMode.LIGHT, onChange = AppSettings::setAmoled,
            )
        }

        SectionTitle(stringResource(R.string.connection_section))
        Card {
            SwitchRow(Ic.shieldLock, stringResource(R.string.kill_switch), stringResource(R.string.kill_switch_hint), s.killSwitch, onChange = AppSettings::setKillSwitch)
            SwitchRow(Ic.sync, stringResource(R.string.auto_reconnect), stringResource(R.string.auto_reconnect_hint), s.autoReconnect, onChange = AppSettings::setAutoReconnect)
            SwitchRow(Ic.restart, stringResource(R.string.connect_on_boot), null, s.connectOnBoot, onChange = AppSettings::setConnectOnBoot)
            // Android's own switches: Always-on and Block connections
            // without VPN live in its VPN settings; what the VPN service last
            // saw of them is shown (Android 10+).
            val alwaysOnState = when {
                alwaysOn == null -> null
                alwaysOn?.lockdown == true -> stringResource(R.string.always_on_state_lockdown)
                alwaysOn?.alwaysOn == true -> stringResource(R.string.always_on_state_on)
                else -> stringResource(R.string.always_on_state_off)
            }
            NavRow(
                if (alwaysOn?.lockdown == true) Ic.shieldLock else Ic.shield,
                stringResource(R.string.always_on),
                listOfNotNull(alwaysOnState, stringResource(R.string.always_on_hint)).joinToString("\n"),
            ) {
                runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
        if (s.mode == ConnectionMode.FIREFOX && strictDns) {
            Spacer(Modifier.height(12.dp))
            Hint(Ic.warning, stringResource(R.string.private_dns_hint), stringResource(R.string.open_settings)) {
                runCatching { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        SectionTitle(stringResource(R.string.usage_section))
        Card {
            androidx.compose.runtime.LaunchedEffect(Unit) { Usage.init(context) }
            val usage by Usage.state.collectAsStateWithLifecycle()
            Row2(
                Ic.down,
                stringResource(R.string.usage_month),
                stringResource(R.string.usage_value, Format.bytes(usage.down), Format.bytes(usage.up)),
            ) {
                androidx.compose.material3.TextButton(onClick = { Usage.reset() }) { Text(stringResource(R.string.usage_reset)) }
            }
        }

        SectionTitle(stringResource(R.string.privacy_section))
        Card {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.ip_check), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                Choices(
                    listOf(
                        IpCheck.ALL to stringResource(R.string.ip_check_all),
                        IpCheck.CLOUDFLARE to stringResource(R.string.ip_check_cloudflare),
                        IpCheck.OFF to stringResource(R.string.ip_check_off),
                    ),
                    s.ipCheck, vm::setIpCheck,
                )
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.ip_check_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
            NavRow(Ic.search, stringResource(R.string.leak_test), stringResource(R.string.leak_test_hint), onClick = vm::runLeakTest)
        }
        if (leak != LeakUi.Idle) LeakDialog(leak, onAgain = vm::runLeakTest, onClose = vm::closeLeakTest)

        SectionTitle(stringResource(R.string.routing_section))
        Card {
            val iranHint = if (s.mode.tunnel && Build.VERSION.SDK_INT < 33 && coverage >= 0) {
                stringResource(R.string.bypass_iran_warp_old, (coverage * 100).roundToInt())
            } else {
                stringResource(R.string.bypass_iran_hint)
            }
            SwitchRow(Ic.location, stringResource(R.string.bypass_iran), iranHint, s.bypassIran, onChange = vm::setBypassIran)
            NavRow(
                Ic.apps, stringResource(R.string.split_tunnel),
                when (s.splitMode) {
                    SplitMode.OFF -> stringResource(R.string.split_off)
                    SplitMode.EXCLUDE -> stringResource(R.string.split_exclude) + " · " + stringResource(R.string.split_count, s.splitApps.size)
                    SplitMode.ONLY -> stringResource(R.string.split_only) + " · " + stringResource(R.string.split_count, s.splitApps.size)
                },
                onApps,
            )
            NavRow(
                Ic.hotspot, stringResource(R.string.sharing),
                if (core?.share?.on == true) stringResource(R.string.sharing_on) else stringResource(R.string.sharing_hint),
                onShare,
            )
        }

        SectionTitle(stringResource(R.string.other_modes))
        Card {
            val avail by vm.modesState.available.collectAsStateWithLifecycle()
            if (avail.xray) NavRow(Ic.code, stringResource(R.string.mode_xray), stringResource(R.string.xray_count, s.xrayConfigs.size)) { onMode(ConnectionMode.XRAY) }
            if (avail.psiphon) NavRow(Ic.globe, stringResource(R.string.mode_psiphon), stringResource(R.string.psiphon_region)) { onMode(ConnectionMode.PSIPHON) }
            if (avail.tor) NavRow(Ic.lock, stringResource(R.string.mode_tor), stringResource(R.string.tor_bridges)) { onMode(ConnectionMode.TOR) }
            NavRow(Ic.signal, stringResource(R.string.mode_dnstt), if (s.dnsttConfigured) s.dnsttDomain else stringResource(R.string.not_set_up)) { onMode(ConnectionMode.DNSTT) }
            NavRow(Ic.key, stringResource(R.string.mode_own_server), if (s.sshConfigured) s.sshHost else stringResource(R.string.not_set_up)) { onMode(ConnectionMode.SSH) }
            NavRow(Ic.shieldLock, stringResource(R.string.mode_awg), AwgConf.parse(s.awgConf)?.endpoint ?: stringResource(R.string.not_set_up)) { onMode(ConnectionMode.AWG) }
            if (avail.xray) NavRow(Ic.bolt, stringResource(R.string.mode_direct), stringResource(R.string.direct_card)) { onMode(ConnectionMode.DIRECT) }
        }

        // Connect with one IP, as the single-field apps do (IpConnect).
        SectionTitle(stringResource(R.string.ipc_section))
        Card {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.ipc_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                Spacer(Modifier.height(8.dp))
                var ipText by rememberSaveable { mutableStateOf("") }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        ipText, { ipText = it.trim() }, Modifier.fillMaxWidth(),
                        placeholder = { Text("162.159.198.2") },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.connectByIp(ipText) }, enabled = ipText.isNotBlank()) { Text(stringResource(R.string.ipc_connect)) }
                    if (s.masqueEndpoint.isNotBlank() || s.warpEndpoint.isNotBlank()) {
                        OutlinedButton(onClick = { vm.clearFixedIps() }) { Text(stringResource(R.string.ipc_clear)) }
                    }
                }
            }
        }

        // Mode chains: any modes in a row, each through the one before.
        SectionTitle(stringResource(R.string.chain_section))
        Card {
            val avail by vm.modesState.available.collectAsStateWithLifecycle()
            val resolver = s.dnsttResolver.ifBlank { Config.DNSTT_RESOLVER }
            val usable = ChainRules.modes.filter {
                when (it) {
                    ConnectionMode.XRAY, ConnectionMode.DIRECT -> avail.xray
                    ConnectionMode.PSIPHON -> avail.psiphon
                    ConnectionMode.TOR -> avail.tor
                    ConnectionMode.DNSTT -> s.dnsttConfigured
                    ConnectionMode.SSH -> s.sshConfigured
                    ConnectionMode.AWG -> s.awgConfigured
                    else -> true
                }
            }
            val hops = s.chainHops
            val picks = ChainRules.alignXray(hops, s.chainXray)
            var pickFor by rememberSaveable { mutableIntStateOf(-1) }
            // Moves or drops hop i together with its own Xray config.
            fun swap(i: Int, j: Int) {
                val l = hops.toMutableList()
                val p = picks.toMutableList()
                l[i] = l[j].also { l[j] = l[i] }
                p[i] = p[j].also { p[j] = p[i] }
                vm.setChain(true, l, p)
            }
            SwitchRow(Ic.shieldLock, stringResource(R.string.chain_title), stringResource(R.string.chain_hint), s.chainOn) { on ->
                vm.setChain(on, hops)
            }
            if (pickFor in hops.indices && hops[pickFor] == ConnectionMode.XRAY) {
                val i = pickFor
                ChainXrayDialog(s.xrayConfigs, picks[i], onClose = { pickFor = -1 }) { link ->
                    vm.setChain(true, hops, picks.toMutableList().also { it[i] = link })
                    pickFor = -1
                }
            }
            AnimatedVisibility(s.chainOn) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.chain_inner), style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(8.dp))
                    hops.forEachIndexed { i, m ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}. " + chainModeName(m), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            if (i > 0) {
                                IconButton(onClick = { swap(i, i - 1) }) { Sym(Ic.up, description = stringResource(R.string.chain_move_up)) }
                            }
                            if (i < hops.size - 1) {
                                IconButton(onClick = { swap(i, i + 1) }) { Sym(Ic.down, description = stringResource(R.string.chain_move_down)) }
                            }
                            IconButton(onClick = {
                                vm.setChain(true, hops.filterIndexed { j, _ -> j != i }, picks.filterIndexed { j, _ -> j != i })
                            }) {
                                Sym(Ic.delete, description = stringResource(R.string.remove))
                            }
                        }
                        if (m == ConnectionMode.XRAY) {
                            val own = ChainRules.xrayFor(picks[i], s.xrayConfigs)
                            val name = if (own.isEmpty()) {
                                stringResource(R.string.chain_xray_default)
                            } else {
                                s.xrayConfigs.first { it.link == own }.name.ifBlank { own.substringBefore("://") }
                            }
                            TextButton(onClick = { pickFor = i }) {
                                Text(stringResource(R.string.chain_xray_config, name), maxLines = 1)
                            }
                        }
                    }
                    if (hops.size < 2) {
                        Text(stringResource(R.string.chain_need_two), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    } else if (!ChainRules.valid(hops, resolver)) {
                        Text(stringResource(R.string.chain_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    val next = usable.filter { ChainRules.canAdd(hops, it, resolver) }
                    if (next.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text(stringResource(R.string.chain_outer), style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(8.dp))
                        next.chunked(3).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { m ->
                                    OutlinedButton(onClick = { vm.setChain(true, hops + m, picks + "") }, Modifier.weight(1f)) {
                                        Text(chainModeName(m), maxLines = 2)
                                    }
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                    if (hops.isNotEmpty()) {
                        OutlinedButton(onClick = { vm.setChain(true, emptyList()) }) { Text(stringResource(R.string.chain_clear)) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.chain_note), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                }
            }
        }

        SectionTitle(stringResource(R.string.masque_section))
        Card {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.masque_transport), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                Choices(
                    listOf(
                        MasqueTransport.AUTO to stringResource(R.string.masque_transport_auto),
                        MasqueTransport.H2 to "HTTP/2",
                        MasqueTransport.H3 to "HTTP/3",
                    ),
                    s.masqueTransport, vm::setMasqueTransport,
                )
                Spacer(Modifier.height(14.dp))
                Text(stringResource(R.string.masque_sni), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                var sni by rememberSaveable(s.masqueSni) { mutableStateOf(s.masqueSni) }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        sni, { sni = it.trim() }, Modifier.fillMaxWidth(),
                        placeholder = { Text(Config.MASQUE_SNI) },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    )
                }
                Text(stringResource(R.string.masque_sni_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { sni = Config.MASQUE_SNI; vm.setMasqueSni(Config.MASQUE_SNI) }) {
                        Text(stringResource(R.string.masque_sni_default))
                    }
                    Button(
                        onClick = { vm.setMasqueSni(sni) },
                        enabled = sni.isNotBlank() && sni != s.masqueSni,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.apply)) }
                }
            }
        }

        SectionTitle(stringResource(R.string.warp_section))
        Card {
            Column(Modifier.padding(16.dp)) {
                var key by rememberSaveable { mutableStateOf("") }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Sym(Ic.key, tint = MaterialTheme.colorScheme.primary, size = 20.dp)
                    Spacer(Modifier.padding(start = 8.dp))
                    Text(stringResource(R.string.warp_license), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Text(
                        if (warp?.plus == true) stringResource(R.string.warp_plus) else stringResource(R.string.warp_account_free),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (warp?.plus == true) MaterialTheme.colorScheme.tertiary else LocalExtra.current.muted,
                    )
                }
                Spacer(Modifier.height(8.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(
                        key, { key = it.trim() }, Modifier.fillMaxWidth(),
                        placeholder = { Text("xxxxxxxx-xxxxxxxx-xxxxxxxx") },
                        singleLine = true, shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    )
                }
                Text(stringResource(R.string.warp_license_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                Spacer(Modifier.height(8.dp))
                if (licenseBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Button(
                    onClick = { vm.applyWarpLicense(key) }, enabled = key.length >= 26 && !licenseBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.apply)) }
            }
        }

        SectionTitle(stringResource(R.string.accounts_section))
        Card {
            if (accounts.isEmpty()) {
                Row2(Ic.account, stringResource(R.string.no_accounts))
            }
            accounts.forEach { a ->
                AccountItem(a, vm)
            }
            NavRow(Ic.add, stringResource(R.string.add_account), onClick = onAddAccount)
        }

        UpdateSection()

        SectionTitle(stringResource(R.string.about))
        Card {
            val update by com.fastvpn.app.Updater.availableVersion.collectAsStateWithLifecycle()
            NavRow(Ic.info, stringResource(R.string.about), if (update.isNotEmpty()) stringResource(R.string.update_notif_new, update) else null, onClick = onAbout)
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun AccountItem(a: MozAccount, vm: MainViewModel) {
    val status = when (a.status) {
        "ready", "active" -> stringResource(R.string.acc_ready)
        "reauth_required" -> stringResource(R.string.acc_needs_signin)
        "reserved", "quota_exhausted" -> stringResource(R.string.acc_waiting)
        else -> a.status
    }
    val usage = when {
        a.limit < 0 -> stringResource(R.string.quota_unlimited)
        a.limit > 0 -> stringResource(R.string.quota_of, Format.bytes(a.used), Format.bytes(a.limit))
        else -> ""
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Sym(Ic.mail, tint = MaterialTheme.colorScheme.primary, size = 20.dp)
            Spacer(Modifier.padding(start = 8.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(a.email, style = MaterialTheme.typography.bodyLarge, maxLines = 1, modifier = Modifier.weight(1f))
            }
            if (a.active) {
                Text(stringResource(R.string.active), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
            }
        }
        Text(
            listOf(status, usage).filter { it.isNotEmpty() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
        )
        if (a.limit > 0) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (a.used.toFloat() / a.limit).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!a.active) TextButton(onClick = { vm.activateAccount(a.id) }) { Text(stringResource(R.string.use_account)) }
            TextButton(onClick = { vm.refreshAccount(a.id) }) { Text(stringResource(R.string.refresh_quota)) }
            OutlinedButton(onClick = { vm.removeAccount(a.id) }) { Text(stringResource(R.string.remove)) }
        }
    }
}

// The leak test's answer: one row each for IPv4, IPv6 and DNS.
@Composable
private fun LeakDialog(state: LeakUi, onAgain: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.leak_test)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (state) {
                    LeakUi.Running, LeakUi.Idle -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.padding(end = 12.dp))
                        Text(stringResource(R.string.leak_running))
                    }
                    is LeakUi.Failed -> Text(state.message)
                    is LeakUi.Done -> {
                        val r = state.report
                        val none = stringResource(R.string.leak_none)
                        fun side(x: LeakTest.Side) = if (x.ip.isEmpty()) none else "\u2066${x.ip}\u2069" + if (x.country.isNotEmpty()) " (${x.country})" else ""
                        LeakRow(
                            "IPv4", r.v4,
                            listOf(stringResource(R.string.leak_via_vpn, side(r.v4Vpn)), stringResource(R.string.leak_direct, side(r.v4Direct))),
                        )
                        LeakRow(
                            "IPv6", r.v6,
                            listOfNotNull(
                                stringResource(R.string.leak_via_vpn, side(r.v6Vpn)),
                                stringResource(R.string.leak_direct, side(r.v6Direct)),
                                when (r.v6Routed) {
                                    true -> if (r.v6Vpn.ip.isEmpty()) stringResource(R.string.leak_v6_blocked) else null
                                    false -> stringResource(R.string.leak_v6_not_routed)
                                    null -> null
                                },
                            ),
                        )
                        fun list(l: List<String>) = if (l.isEmpty()) none else l.joinToString(", ") { "\u2066$it\u2069" }
                        LeakRow(
                            "DNS", r.dns,
                            listOf(stringResource(R.string.leak_via_vpn, list(r.dnsVpn)), stringResource(R.string.leak_direct, list(r.dnsDirect))),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAgain, enabled = state != LeakUi.Running) { Text(stringResource(R.string.leak_again)) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.dismiss)) }
        },
    )
}

@Composable
private fun LeakRow(title: String, verdict: LeakTest.Verdict, lines: List<String>) {
    val (label, color) = when (verdict) {
        LeakTest.Verdict.OK -> stringResource(R.string.leak_ok) to MaterialTheme.colorScheme.tertiary
        LeakTest.Verdict.LEAK -> stringResource(R.string.leak_found) to MaterialTheme.colorScheme.error
        LeakTest.Verdict.UNKNOWN -> stringResource(R.string.leak_unknown) to LocalExtra.current.muted
    }
    Column {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Sym(if (verdict == LeakTest.Verdict.LEAK) Ic.warning else Ic.checkCircle, tint = color, size = 18.dp)
            Spacer(Modifier.padding(start = 6.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(label, style = MaterialTheme.typography.labelLarge, color = color)
        }
        lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted) }
    }
}


// Chooses the config of one Xray hop of a chain; the first row keeps the
// config chosen on the Xray screen.
@Composable
private fun ChainXrayDialog(configs: List<XrayConfig>, current: String, onClose: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.chain_xray_pick)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                item {
                    ChainXrayRow(stringResource(R.string.chain_xray_default), current.isEmpty()) { onPick("") }
                }
                items(configs, key = { it.link }) { c ->
                    ChainXrayRow(c.name.ifBlank { c.link.substringBefore("://") }, c.link == current) { onPick(c.link) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ChainXrayRow(name: String, chosen: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = chosen, onClick = onClick)
        Text(name, Modifier.weight(1f), maxLines = 2, style = MaterialTheme.typography.bodyLarge)
    }
}
