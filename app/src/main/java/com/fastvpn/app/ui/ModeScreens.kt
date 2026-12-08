package com.fastvpn.app.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.Config
import com.fastvpn.app.R
import com.fastvpn.app.SshTransport
import com.fastvpn.app.TorTransport
import com.fastvpn.app.XrayConfig

// A text field for names, keys and addresses: always left to right.
@Composable
private fun LtrField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    password: Boolean = false,
    number: Boolean = false,
    lines: Int = 1,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        OutlinedTextField(
            value, onChange, Modifier.fillMaxWidth().padding(vertical = 4.dp),
            label = { Text(label) },
            placeholder = { if (placeholder.isNotEmpty()) Text(placeholder) },
            singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else lines + 4,
            shape = RoundedCornerShape(14.dp),
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                keyboardType = when {
                    number -> KeyboardType.Number
                    password -> KeyboardType.Password
                    else -> KeyboardType.Uri
                },
            ),
        )
    }
}

@Composable
private fun Muted(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
}

// Xray: the user's configs, subscriptions and the free list.
@Composable
fun XrayScreen(vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val results by vm.modesState.results.collectAsStateWithLifecycle()
    val busy by vm.modesState.xrayBusy.collectAsStateWithLifecycle()
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importXrayFile(it) } }
    val image = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { vm.importXrayQr(it) } }
    LaunchedEffect(Unit) {
        if (s.xrayConfigs.none { it.fromSub } && s.xraySubs.isNotEmpty()) vm.refreshXraySubs()
    }

    Page(stringResource(R.string.mode_xray), onBack) {
        if (s.xraySubs.any { it in Config.FREE_SUBS }) {
            Hint(Ic.info, stringResource(R.string.xray_free_notice))
            Spacer(Modifier.height(8.dp))
        }
        SectionTitle(stringResource(R.string.xray_add))
        Card {
            Row2(Ic.copy, stringResource(R.string.xray_paste), stringResource(R.string.xray_paste_hint), onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                vm.importXrayText(text)
            })
            Row2(Ic.qr, stringResource(R.string.xray_qr), stringResource(R.string.xray_qr_hint), onClick = { image.launch("image/*") })
            Row2(Ic.open, stringResource(R.string.xray_file), stringResource(R.string.xray_file_hint), onClick = { file.launch(arrayOf("*/*")) })
        }

        SectionTitle(stringResource(R.string.xray_subs))
        Card {
            s.xraySubs.forEach { u ->
                Row2(Ic.sync, if (u in Config.FREE_SUBS) stringResource(R.string.xray_free_sub) else u.removePrefix("https://"), if (u in Config.FREE_SUBS) u.removePrefix("https://") else null) {
                    IconButton(onClick = { vm.removeXraySub(u) }) { Sym(Ic.delete, description = stringResource(R.string.remove)) }
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                var url by rememberSaveable { mutableStateOf("") }
                LtrField(url, { url = it.trim() }, stringResource(R.string.xray_sub_url), "https://…")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.refreshXraySubs() }, enabled = !busy && s.xraySubs.isNotEmpty()) { Text(stringResource(R.string.xray_update)) }
                    Button(onClick = { vm.addXraySub(url); url = "" }, enabled = url.isNotBlank(), modifier = Modifier.weight(1f)) { Text(stringResource(R.string.add)) }
                }
                if (Config.FREE_SUBS.any { it !in s.xraySubs }) {
                    TextButton(onClick = { Config.FREE_SUBS.forEach { if (it !in s.xraySubs) vm.addXraySub(it) } }) { Text(stringResource(R.string.xray_free_restore)) }
                }
            }
        }

        SectionTitle(stringResource(R.string.xray_configs, s.xrayConfigs.size))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { vm.testXray() }, enabled = !busy && s.xrayConfigs.isNotEmpty(), modifier = Modifier.weight(1f)) { Text(stringResource(R.string.xray_test)) }
            OutlinedButton(onClick = { vm.dropFailedXray() }, enabled = !busy && results.isNotEmpty()) { Text(stringResource(R.string.xray_drop_failed)) }
        }
        AnimatedVisibility(busy) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
        Spacer(Modifier.height(8.dp))
        Card {
            PickRow(stringResource(R.string.xray_best), stringResource(R.string.xray_best_hint), s.xrayPick.isEmpty()) { vm.pickXray("") }
            val sorted = s.xrayConfigs.sortedWith(compareBy<XrayConfig> { c -> results[c.link]?.ping?.let { if (it > 0) it else Long.MAX_VALUE - 1 } ?: Long.MAX_VALUE })
            sorted.take(150).forEach { c ->
                HorizontalDivider(color = LocalExtra.current.cardBorder)
                val r = results[c.link]
                val detail = listOf(
                    c.protocol.uppercase(),
                    if (c.fromSub) stringResource(R.string.xray_from_sub) else "",
                    when {
                        r == null -> ""
                        r.ping > 0 -> stringResource(R.string.ms, r.ping)
                        else -> stringResource(R.string.xray_failed)
                    },
                ).filter { it.isNotEmpty() }.joinToString(" · ")
                PickRow(c.name, detail, s.xrayPick == c.link, onRemove = { vm.removeXrayConfig(c.link) }) { vm.pickXray(c.link) }
            }
            if (s.xrayConfigs.isEmpty()) Row2(Ic.info, stringResource(R.string.xray_empty))
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PickRow(title: String, subtitle: String, selected: Boolean, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) Muted(subtitle)
        }
        if (onRemove != null) {
            IconButton(onClick = onRemove) { Sym(Ic.delete, tint = LocalExtra.current.muted, size = 20.dp, description = stringResource(R.string.remove)) }
        }
    }
}

@Composable
fun TorScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val busy by vm.modesState.torBusy.collectAsStateWithLifecycle()
    val fetched by vm.modesState.torFetched.collectAsStateWithLifecycle()
    var bridges by rememberSaveable(s.torBridges) { mutableStateOf(s.torBridges) }
    LaunchedEffect(Unit) { vm.refreshModes() }
    Page(stringResource(R.string.mode_tor), onBack) {
        Muted(stringResource(R.string.tor_hint))
        SectionTitle(stringResource(R.string.tor_transport))
        Card {
            Column(Modifier.padding(16.dp)) {
                Choices(
                    listOf(
                        TorTransport.AUTO to stringResource(R.string.masque_transport_auto),
                        TorTransport.SNOWFLAKE to "Snowflake",
                        TorTransport.WEBTUNNEL to "WebTunnel",
                    ),
                    s.torTransport, { vm.setTor(it, s.torBridges, s.torOverMasque) },
                )
                Spacer(Modifier.height(6.dp))
                Choices(
                    listOf(TorTransport.OBFS4 to "obfs4", TorTransport.MEEK to "meek"),
                    s.torTransport, { vm.setTor(it, s.torBridges, s.torOverMasque) },
                )
                Spacer(Modifier.height(6.dp))
                Muted(stringResource(R.string.tor_transport_hint))
            }
            SwitchRow(Ic.shieldLock, stringResource(R.string.tor_over_masque), stringResource(R.string.tor_over_masque_hint), s.torOverMasque) {
                vm.setTor(s.torTransport, s.torBridges, it)
            }
        }
        SectionTitle(stringResource(R.string.tor_bridges))
        Card {
            Column(Modifier.padding(16.dp)) {
                LtrField(bridges, { bridges = it }, stringResource(R.string.tor_bridges_own), "webtunnel [2001:db8::1]:443 FINGERPRINT url=https://…", lines = 4)
                Muted(stringResource(R.string.tor_bridges_hint))
                Spacer(Modifier.height(8.dp))
                Button(onClick = { vm.setTor(s.torTransport, bridges, s.torOverMasque) }, enabled = bridges != s.torBridges, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.apply))
                }
            }
            HorizontalDivider(color = LocalExtra.current.cardBorder)
            Row2(Ic.sync, stringResource(R.string.tor_fetch), stringResource(R.string.tor_fetch_hint, fetched), onClick = { vm.fetchTorBridges() })
            AnimatedVisibility(busy) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun PsiphonScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    Page(stringResource(R.string.mode_psiphon), onBack) {
        Muted(stringResource(R.string.psiphon_hint))
        SectionTitle(stringResource(R.string.psiphon_region))
        Card {
            Config.PSIPHON_REGIONS.forEachIndexed { i, r ->
                if (i > 0) HorizontalDivider(color = LocalExtra.current.cardBorder)
                val label = if (r.isEmpty()) stringResource(R.string.psiphon_best) else Countries.label(LocalContext.current, r, "", r)
                PickRow(label, "", s.psiphonRegion == r) { vm.setPsiphonRegion(r) }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun DnsttScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var domain by rememberSaveable { mutableStateOf(s.dnsttDomain) }
    var key by rememberSaveable { mutableStateOf(s.dnsttPubKey) }
    var resolver by rememberSaveable { mutableStateOf(s.dnsttResolver) }
    var user by rememberSaveable { mutableStateOf(s.dnsttSocksUser) }
    var pass by rememberSaveable { mutableStateOf(s.dnsttSocksPass) }
    Page(stringResource(R.string.mode_dnstt), onBack) {
        Muted(stringResource(R.string.dnstt_hint))
        SectionTitle(stringResource(R.string.dnstt_server))
        Card {
            Column(Modifier.padding(16.dp)) {
                LtrField(domain, { domain = it.trim() }, stringResource(R.string.dnstt_domain), "t.example.com")
                LtrField(key, { key = it.trim() }, stringResource(R.string.dnstt_pubkey), "64 hex")
                LtrField(resolver, { resolver = it.trim() }, stringResource(R.string.dnstt_resolver), Config.DNSTT_RESOLVER)
                Muted(stringResource(R.string.dnstt_resolver_hint))
                Spacer(Modifier.height(8.dp))
                LtrField(user, { user = it }, stringResource(R.string.dnstt_socks_user))
                LtrField(pass, { pass = it }, stringResource(R.string.dnstt_socks_pass), password = true)
                Spacer(Modifier.height(8.dp))
                Button(onClick = { vm.saveDnstt(domain, key, resolver, user, pass) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.save)) }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun SshScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var host by rememberSaveable { mutableStateOf(s.sshHost) }
    var port by rememberSaveable { mutableStateOf(s.sshPort.toString()) }
    var user by rememberSaveable { mutableStateOf(s.sshUser) }
    var pass by rememberSaveable { mutableStateOf(s.sshPass) }
    var key by rememberSaveable { mutableStateOf(s.sshKey) }
    var transport by rememberSaveable { mutableStateOf(s.sshTransport) }
    var proxyHost by rememberSaveable { mutableStateOf(s.sshProxyHost) }
    var proxyPort by rememberSaveable { mutableStateOf(if (s.sshProxyPort > 0) s.sshProxyPort.toString() else "") }
    var sni by rememberSaveable { mutableStateOf(s.sshSni) }
    var payload by rememberSaveable { mutableStateOf(s.sshPayload) }
    var hostKey by rememberSaveable { mutableStateOf(s.sshHostKey) }
    Page(stringResource(R.string.mode_ssh), onBack) {
        Muted(stringResource(R.string.ssh_hint))
        SectionTitle(stringResource(R.string.ssh_server))
        Card {
            Column(Modifier.padding(16.dp)) {
                LtrField(host, { host = it.trim() }, stringResource(R.string.ssh_host), "ssh.example.com")
                LtrField(port, { port = it.filter(Char::isDigit).take(5) }, stringResource(R.string.ssh_port), "22", number = true)
                LtrField(user, { user = it.trim() }, stringResource(R.string.ssh_user))
                LtrField(pass, { pass = it }, stringResource(R.string.ssh_password), password = true)
                LtrField(key, { key = it }, stringResource(R.string.ssh_key), "-----BEGIN OPENSSH PRIVATE KEY-----", lines = 3)
                LtrField(hostKey, { hostKey = it.trim() }, stringResource(R.string.ssh_host_key), "SHA256:…")
                Muted(stringResource(R.string.ssh_host_key_hint))
            }
        }
        SectionTitle(stringResource(R.string.ssh_transport))
        Card {
            Column(Modifier.padding(16.dp)) {
                Choices(
                    listOf(
                        SshTransport.DIRECT to stringResource(R.string.ssh_direct),
                        SshTransport.HTTP to "HTTP",
                        SshTransport.TLS to "TLS",
                        SshTransport.WS to "WebSocket",
                    ),
                    transport, { transport = it },
                )
                Spacer(Modifier.height(8.dp))
                if (transport != SshTransport.DIRECT) {
                    LtrField(proxyHost, { proxyHost = it.trim() }, stringResource(R.string.ssh_proxy_host), stringResource(R.string.ssh_proxy_host_hint))
                    LtrField(proxyPort, { proxyPort = it.filter(Char::isDigit).take(5) }, stringResource(R.string.ssh_proxy_port), "80 / 443", number = true)
                    LtrField(sni, { sni = it.trim() }, stringResource(R.string.ssh_sni), "www.example.com")
                }
                if (transport == SshTransport.HTTP || transport == SshTransport.WS || transport == SshTransport.TLS) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.ssh_payload), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        TextButton(onClick = { payload = defaultPayload(transport) }) { Text(stringResource(R.string.masque_sni_default)) }
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        OutlinedTextField(
                            payload, { payload = it }, Modifier.fillMaxWidth().heightIn(min = 120.dp),
                            placeholder = { Text(defaultPayload(transport)) },
                            shape = RoundedCornerShape(14.dp), textStyle = MaterialTheme.typography.bodySmall,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                        )
                    }
                    Muted(stringResource(R.string.ssh_payload_hint))
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        vm.saveSsh(
                            s.copy(
                                sshHost = host, sshPort = port.toIntOrNull() ?: 22, sshUser = user, sshPass = pass, sshKey = key.trim(),
                                sshTransport = transport, sshProxyHost = proxyHost, sshProxyPort = proxyPort.toIntOrNull() ?: 0,
                                sshSni = sni, sshPayload = payload, sshHostKey = hostKey,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.save)) }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun defaultPayload(t: SshTransport): String = when (t) {
    SshTransport.HTTP -> "CONNECT [host_port] HTTP/1.1[crlf]Host: [host][crlf][crlf]"
    SshTransport.WS -> "GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf]Sec-WebSocket-Key: [ws_key][crlf]Sec-WebSocket-Version: 13[crlf][crlf]"
    else -> ""
}
