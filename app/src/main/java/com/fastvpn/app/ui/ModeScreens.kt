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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.fastvpn.app.AppSettings
import com.fastvpn.app.AwgConf
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.Config
import com.fastvpn.app.R
import com.fastvpn.app.SshTransport
import com.fastvpn.app.TorTransport
import com.fastvpn.app.XrayConfig
import com.fastvpn.app.XrayResult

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

// Xray: the user's configs, subscriptions and the free list. A lazy list:
// a subscription can bring hundreds of configs, and only the rows on screen
// are composed (and only their spinners run) on a slow phone.
@Composable
fun XrayScreen(vm: MainViewModel, onBack: () -> Unit, onCleanIp: () -> Unit = {}) {
    val context = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val results by vm.modesState.results.collectAsStateWithLifecycle()
    val busy by vm.modesState.xrayBusy.collectAsStateWithLifecycle()
    val pinging by vm.modesState.xrayPinging.collectAsStateWithLifecycle()
    val testing by vm.modesState.xrayTesting.collectAsStateWithLifecycle()
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importXrayFile(it) } }
    val image = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { vm.importXrayQr(it) } }
    // A QR code read with the camera: the camera app takes a photo into the
    // app's cache (QrCamera), which is read like a picked picture. The
    // address survives the activity being recreated while the camera runs.
    var shot by rememberSaveable { mutableStateOf("") }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && shot.isNotEmpty()) vm.importXrayCamera(android.net.Uri.parse(shot)) else QrCamera.clear(context)
        shot = ""
    }
    var query by rememberSaveable { mutableStateOf("") }
    // Once the saved configs are read (apart from the main thread).
    LaunchedEffect(s.xrayLoaded) {
        if (s.xrayLoaded && s.xrayConfigs.none { it.fromSub } && s.allSubs.isNotEmpty()) vm.refreshXraySubs()
    }
    // The first time the list is opened (nothing measured yet), every config
    // is pinged by itself, once the subscriptions are in.
    var autoPinged by rememberSaveable { mutableStateOf(false) }
    val hasConfigs = s.xrayConfigs.isNotEmpty()
    LaunchedEffect(busy, hasConfigs) {
        // Coming back while a ping still runs: it is shown as it is, never
        // started a second time (pingXray also refuses a second run).
        if (!autoPinged && !busy && !pinging && hasConfigs && results.isEmpty()) {
            autoPinged = true
            vm.pingXray()
        }
    }
    // Leaving the screen does not stop the ping: it runs on in the
    // ViewModel (only its figures are kept, nothing is drawn while away),
    // and the list shows where it got to, sorted, when the user is back.
    // Only Stop, or a new ping, ends it.

    // The list sorts itself as each figure comes in: working ones on top,
    // fastest first, then the ones not measured yet, failed ones last. The
    // sort is stable and the rows are keyed, so they glide into place.
    val shown = remember(s.xrayConfigs, results, query) {
        val q = query.trim()
        val sorted = s.xrayConfigs.sortedWith(xraySpeed(results))
        if (q.isEmpty()) sorted else sorted.filter { it.name.contains(q, true) || it.protocol.contains(q, true) }
    }
    // While a ping runs, one figure ("12/60") instead of a spinner per row.
    val total = if (pinging && testing.isNotEmpty()) s.xrayConfigs.size else 0
    val measured = s.xrayConfigs.size - testing.size
    val appear = rememberAppearState()
    val subLabel = stringResource(R.string.xray_from_sub)
    // A public subscription waiting for the user to read the warning.
    var warnFor by rememberSaveable { mutableStateOf<String?>(null) }
    // Public lists still on from before 3.9, whose warning was never shown.
    val migratedWarn = s.publicSubs.isNotEmpty() && !s.publicSubsWarned

    LazyPage(
        stringResource(R.string.mode_xray), onBack,
        actions = {
            if (pinging) {
                CircularProgressIndicator(Modifier.padding(11.dp).size(18.dp), strokeWidth = 2.dp)
            } else if (hasConfigs) {
                IconButton(onClick = { vm.pingXray() }) { Sym(Ic.refresh, description = stringResource(R.string.xray_ping_all)) }
            }
        },
        refreshing = busy,
        onRefresh = if (s.allSubs.isNotEmpty()) ({ vm.refreshXraySubs() }) else null,
    ) {
        item(key = "head") {
            Column {
                SectionTitle(stringResource(R.string.xray_add))
                Card {
                    Row2(Ic.copy, stringResource(R.string.xray_paste), stringResource(R.string.xray_paste_hint), onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        vm.importXrayText(text)
                    })
                    Row2(Ic.qr, stringResource(R.string.xray_qr_camera), stringResource(R.string.xray_qr_camera_hint), onClick = {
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
                    })
                    Row2(Ic.qr, stringResource(R.string.xray_qr), stringResource(R.string.xray_qr_hint), onClick = { image.launch("image/*") })
                    Row2(Ic.open, stringResource(R.string.xray_file), stringResource(R.string.xray_file_hint), onClick = { file.launch(arrayOf("*/*")) })
                }

                SectionTitle(stringResource(R.string.xray_subs))
                Card {
                    s.xraySubs.forEach { u ->
                        Row2(Ic.sync, u.removePrefix("https://"), null) {
                            IconButton(onClick = { vm.removeXraySub(u) }) { Sym(Ic.delete, description = stringResource(R.string.remove)) }
                        }
                    }
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        var url by rememberSaveable { mutableStateOf("") }
                        LtrField(url, { url = it.trim() }, stringResource(R.string.xray_sub_url), "https://…")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.refreshXraySubs() }, enabled = !busy && s.allSubs.isNotEmpty()) { Text(stringResource(R.string.xray_update_subs)) }
                            Button(onClick = { vm.addXraySub(url); url = "" }, enabled = url.isNotBlank(), modifier = Modifier.weight(1f)) { Text(stringResource(R.string.add)) }
                        }
                        Muted(
                            if (s.subsUpdatedAt > 0) {
                                stringResource(
                                    R.string.xray_subs_last,
                                    android.text.format.DateUtils.getRelativeTimeSpanString(
                                        s.subsUpdatedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
                                    ).toString(),
                                )
                            } else {
                                stringResource(R.string.xray_subs_never)
                            },
                        )
                    }
                }

                SectionTitle(stringResource(R.string.public_subs))
                Card {
                    Hint(Ic.warning, stringResource(R.string.public_subs_notice))
                    Config.PUBLIC_SUBS.forEach { p ->
                        SwitchRow(null, p.name, p.url.removePrefix("https://raw.githubusercontent.com/"), p.id in s.publicSubs) { on ->
                            if (on && !s.publicSubsWarned) warnFor = p.id else vm.setPublicSub(p.id, on)
                        }
                    }
                }

                SectionTitle(stringResource(R.string.xray_fragment_section))
                Card {
                    SwitchRow(Ic.shieldLock, stringResource(R.string.xray_fragment), stringResource(R.string.xray_fragment_hint), s.xrayFragment) {
                        vm.setXrayFragment(it)
                    }
                    AnimatedVisibility(s.xrayFragment) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            FragmentChoice(s.fragmentB) { vm.setFragmentB(it) }
                        }
                    }
                }

                SectionTitle(stringResource(R.string.cleanip_section))
                Card {
                    Row2(Ic.speed, stringResource(R.string.cleanip_title), stringResource(R.string.cleanip_entry_hint), onClick = onCleanIp)
                }

                SectionTitle(stringResource(R.string.xray_configs, s.xrayConfigs.size))
                if (s.xrayConfigs.size > 6) {
                    OutlinedTextField(
                        query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        placeholder = { Text(stringResource(R.string.search)) },
                        leadingIcon = { Sym(Ic.search, size = 20.dp) },
                        singleLine = true, shape = RoundedCornerShape(50),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (pinging) {
                        OutlinedButton(onClick = { vm.cancelXrayPing() }, modifier = Modifier.weight(1f)) {
                            FitText(stringResource(R.string.xray_ping_stop, measured, s.xrayConfigs.size), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    } else {
                        Button(onClick = { vm.pingXray() }, enabled = !busy && hasConfigs, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.xray_ping_all))
                        }
                    }
                    OutlinedButton(onClick = { vm.dropFailedXray() }, enabled = !busy && !pinging && results.isNotEmpty()) { Text(stringResource(R.string.xray_drop_failed)) }
                }
                AnimatedVisibility(busy) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
                AnimatedVisibility(total > 0) {
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(
                            progress = { if (total > 0) measured.toFloat() / total else 0f },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            Format.number(measured.toLong()) + "/" + Format.number(total.toLong()),
                            style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                ServerRow(
                    lead = { Sym(Ic.bolt, tint = Brand.Amber, size = 28.dp) },
                    title = stringResource(R.string.xray_best),
                    subtitle = stringResource(R.string.xray_best_hint),
                    ping = 0, selected = s.xrayPick.isEmpty(),
                ) { vm.pickXray("") }
                if (!hasConfigs) {
                    Spacer(Modifier.height(8.dp))
                    Card { Row2(Ic.info, stringResource(R.string.xray_empty)) }
                }
            }
        }
        itemsIndexed(shown, key = { _, c -> c.link }) { i, c ->
            val r = results[c.link]
            Appear(appear, c.link, i, Modifier.animateItem()) {
                ServerRow(
                    lead = { Sym(Ic.servers, tint = MaterialTheme.colorScheme.secondary, size = 24.dp) },
                    title = c.name.ifBlank { c.protocol.uppercase() },
                    subtitle = listOf(c.protocol.uppercase(), if (c.fromSub) subLabel else "").filter { it.isNotEmpty() }.joinToString(" · "),
                    ping = r?.ping ?: 0,
                    selected = s.xrayPick == c.link,
                    onRemove = { vm.removeXrayConfig(c.link) },
                ) { vm.pickXray(c.link) }
            }
        }
        item(key = "foot") { Spacer(Modifier.height(24.dp)) }
    }

    // The one-time warning before a public subscription is used.
    if (warnFor != null || migratedWarn) {
        AlertDialog(
            onDismissRequest = { warnFor = null },
            icon = { Sym(Ic.warning, tint = Brand.Amber) },
            title = { Text(stringResource(R.string.public_subs_warn_title)) },
            text = { Text(stringResource(R.string.public_subs_warn_body)) },
            confirmButton = {
                TextButton(onClick = {
                    AppSettings.setPublicSubsWarned()
                    warnFor?.let { vm.setPublicSub(it, true) }
                    warnFor = null
                }) { Text(stringResource(R.string.public_subs_warn_ok)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    // Never read: the lists from before stay off until asked.
                    if (migratedWarn) {
                        AppSettings.setPublicSubs(emptySet())
                        AppSettings.setPublicSubsWarned()
                    }
                    warnFor = null
                }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

// Measured and working first, fastest on top; not measured next; failed last.
internal fun xraySpeed(results: Map<String, XrayResult>) = compareBy<XrayConfig>(
    { c -> results[c.link]?.ping?.let { if (it > 0) 0 else 2 } ?: 1 },
    { c -> results[c.link]?.ping?.takeIf { it > 0 } ?: 0L },
)

@Composable
private fun PickRow(title: String, subtitle: String, selected: Boolean, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            FitText(title, style = MaterialTheme.typography.bodyLarge)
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
                // obfs4 and meek are tried at the end of Auto; they are offered
                // on their own only to whoever chose one before.
                if (s.torTransport == TorTransport.OBFS4 || s.torTransport == TorTransport.MEEK) {
                    Spacer(Modifier.height(6.dp))
                    Choices(
                        listOf(TorTransport.OBFS4 to "obfs4", TorTransport.MEEK to "meek"),
                        s.torTransport, { vm.setTor(it, s.torBridges, s.torOverMasque) },
                    )
                }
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
            Config.PSIPHON_REGIONS.forEach { r ->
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
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.dnstt_presets), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Config.DNSTT_RESOLVERS.forEach { r ->
                    PickRow(r.address, stringResource(r.note), resolver == r.address) { resolver = r.address }
                }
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

// Fragment lengths: A (Serverless-for-Iran "fragA", made for Irancell's
// firewall) or B.
@Composable
internal fun FragmentChoice(b: Boolean, onB: (Boolean) -> Unit) {
    Text(stringResource(R.string.fragment_variant), style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(8.dp))
    Choices(listOf(false to stringResource(R.string.fragment_a), true to stringResource(R.string.fragment_b)), b, onB)
    Spacer(Modifier.height(6.dp))
    Muted(stringResource(R.string.fragment_variant_hint))
}

// Direct: no server. Every TLS connection goes straight to the site with
// its ClientHello fragmented, names resolved over HTTPS.
@Composable
fun DirectScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    Page(stringResource(R.string.mode_direct), onBack) {
        Muted(stringResource(R.string.direct_hint))
        SectionTitle(stringResource(R.string.direct_settings))
        Card {
            Column(Modifier.padding(16.dp)) {
                FragmentChoice(s.fragmentB) { vm.setFragmentB(it) }
            }
        }
        Spacer(Modifier.height(12.dp))
        Hint(Ic.info, stringResource(R.string.direct_limits))
        Spacer(Modifier.height(12.dp))
        if (s.mode != ConnectionMode.DIRECT) {
            Button(onClick = { vm.setMode(ConnectionMode.DIRECT) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.direct_use))
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

// AmneziaWG: the user's own server, from a standard .conf (Jc, Jmin, Jmax,
// S1, S2, H1 to H4 kept as they are).
@Composable
fun AwgScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf(s.awgConf) }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.readAwgFile(it) { t -> text = t.trim() } }
    }
    val parsed = AwgConf.parse(text)
    Page(stringResource(R.string.mode_awg), onBack) {
        Muted(stringResource(R.string.awg_hint))
        SectionTitle(stringResource(R.string.awg_config))
        Card {
            Column(Modifier.padding(16.dp)) {
                LtrField(text, { text = it }, stringResource(R.string.awg_paste), "[Interface]", lines = 6)
                when {
                    text.isBlank() -> Unit
                    parsed == null -> Text(stringResource(R.string.awg_bad_conf), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    else -> Muted(
                        stringResource(R.string.awg_server, "\u2066${parsed.endpoint}\u2069") +
                            if (parsed.obfuscated) "" else " · " + stringResource(R.string.awg_plain),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { file.launch(arrayOf("*/*")) }, Modifier.weight(1f)) { Text(stringResource(R.string.awg_open_file)) }
                    Button(onClick = { vm.saveAwg(text) }, Modifier.weight(1f)) { Text(stringResource(R.string.save)) }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Hint(Ic.info, stringResource(R.string.awg_limits))
        Spacer(Modifier.height(12.dp))
        if (s.mode != ConnectionMode.AWG && s.awgConfigured) {
            Button(onClick = { vm.setMode(ConnectionMode.AWG) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.awg_use))
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
