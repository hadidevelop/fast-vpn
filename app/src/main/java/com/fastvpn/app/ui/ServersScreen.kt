package com.fastvpn.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.Config
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.MozLocation
import com.fastvpn.app.R

@Composable
fun ServersScreen(vm: MainViewModel, onBack: () -> Unit, onSignIn: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val firefox = settings.mode == ConnectionMode.FIREFOX
    val masque = settings.mode == ConnectionMode.MASQUE
    val busy by (if (firefox) vm.pinging else vm.scanning).collectAsStateWithLifecycle()

    LaunchedEffect(firefox) { if (firefox) vm.refreshMozilla() else vm.refreshWarp() }

    Box(Modifier.fillMaxSize()) {
        PageBackground()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            GlassTopBar(
                stringResource(
                    when {
                        firefox -> R.string.choose_location
                        masque -> R.string.masque_sni
                        else -> R.string.warp_servers
                    },
                ),
                onBack,
            ) {
                if (masque) {
                    // Nothing to scan: the core scans MASQUE gateways when it connects.
                } else if (busy) {
                    // Stop: the only thing that ends a ping or scan (leaving
                    // the screen lets it run on).
                    IconButton(onClick = { if (firefox) vm.cancelPing() else vm.cancelWarpScan() }) {
                        Sym(Ic.close, description = stringResource(R.string.ping_stop))
                    }
                } else {
                    IconButton(onClick = { if (firefox) vm.pingLocations() else vm.scanWarp() }) {
                        Sym(Ic.refresh, description = stringResource(if (firefox) R.string.test_ping else R.string.warp_scan))
                    }
                }
            }
            AnimatedVisibility(busy, enter = fadeIn(), exit = fadeOut()) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth().padding(horizontal = 28.dp).clip(RoundedCornerShape(50)),
                    trackColor = Color.Transparent,
                )
            }
            when {
                firefox -> MozillaList(vm, settings.mozLocation, onSignIn)
                masque -> MasqueList(vm, settings.masqueSni)
                else -> WarpList(vm, settings.warpEndpoint)
            }
        }
    }
}

// Measured ones first, fastest on top. The list sorts itself as each figure
// comes in; the sort is stable (unmeasured rows keep their order) and the
// rows are keyed, so they glide to their places.
private val BySpeed = compareBy<MozLocation>({ if (it.ping > 0) 0 else 1 }, { if (it.ping > 0) it.ping else 0L })

@Composable
private fun MozillaList(vm: MainViewModel, selected: String, onSignIn: () -> Unit) {
    val context = LocalContext.current
    val extra = LocalExtra.current
    val locations by vm.locations.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val loaded by vm.accountsLoaded.collectAsStateWithLifecycle()
    val pinging by vm.pinging.collectAsStateWithLifecycle()
    val testing by vm.testing.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val fastest = settings.mozFastest
    var query by rememberSaveable { mutableStateOf("") }
    val appear = rememberAppearState()

    if (loaded && accounts.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.sign_in_needed_body), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onSignIn) { Text(stringResource(R.string.sign_in)) }
        }
        return
    }

    // Sorted and filtered only when the list or the query change, not on
    // every recomposition (a streamed ping updates the list per server).
    val shown = remember(locations, query) {
        val sorted = locations.sortedWith(BySpeed)
        val q = query.trim()
        if (q.isEmpty()) sorted else sorted.filter {
            it.name.contains(q, true) || it.city.contains(q, true) || it.code.equals(q, true) ||
                Countries.name(context, it.code, it.name).contains(q, true)
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item {
            OutlinedTextField(
                query, { query = it },
                Modifier.fillMaxWidth().glass(RoundedCornerShape(50), extra.dark),
                placeholder = { Text(stringResource(R.string.search)) },
                leadingIcon = { Sym(Ic.search, size = 20.dp) },
                singleLine = true, shape = RoundedCornerShape(50),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = Color.Transparent,
                    focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                ),
            )
            Spacer(Modifier.height(12.dp))
            // Pinned first: Fastest, a choice of its own that is measured
            // again on every connect.
            ServerRow(
                lead = { Sym(Ic.bolt, tint = Brand.Amber, size = 30.dp) },
                title = stringResource(R.string.moz_fastest_choice),
                // While a ping runs: how far it is ("12/40"), not a spinner per row.
                subtitle = if (pinging && locations.isNotEmpty()) {
                    stringResource(R.string.testing) + " " +
                        Format.number((locations.size - testing.size).coerceAtLeast(0).toLong()) + "/" + Format.number(locations.size.toLong())
                } else {
                    stringResource(R.string.fastest_hint)
                },
                ping = 0, selected = fastest,
            ) { vm.selectFastest() }
            ServerRow(
                lead = { Sym(Ic.globe, tint = MaterialTheme.colorScheme.primary, size = 30.dp) },
                title = stringResource(R.string.moz_recommended), ping = 0, selected = !fastest && selected.isEmpty(),
            ) { vm.pickLocation("", "") }
            Spacer(Modifier.height(8.dp))
        }
        itemsIndexed(shown, key = { _, it -> it.code }) { i, loc ->
            Appear(appear, loc.code, i, Modifier.animateItem()) {
                ServerRow(
                    lead = { Flag(loc.code, size = 30.dp) },
                    title = Countries.label(context, loc.code, loc.city, loc.name),
                    ping = loc.ping,
                    selected = !fastest && selected.equals(loc.code, ignoreCase = true),
                ) { vm.pickLocation(loc.code, loc.name) }
            }
        }
    }
}

@Composable
private fun MasqueList(vm: MainViewModel, selected: String) {
    val names = (Config.MASQUE_SNIS + selected).distinct()
    val appear = rememberAppearState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item {
            CloudflareWay(vm, ConnectionMode.MASQUE)
            Text(stringResource(R.string.masque_sni_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            Spacer(Modifier.height(8.dp))
        }
        itemsIndexed(names, key = { _, it -> it }) { i, name ->
            Appear(appear, name, i) {
                ServerRow(
                    lead = { Sym(Ic.bolt, tint = Brand.Amber, size = 28.dp) },
                    title = name, ping = 0, selected = selected == name, ltr = true,
                ) { vm.setMasqueSni(name) }
            }
        }
    }
}

@Composable
private fun WarpList(vm: MainViewModel, selected: String) {
    val all by vm.warpEndpoints.collectAsStateWithLifecycle()
    // Keys must be unique; a scan could name one gateway twice.
    // Answered ones first, fastest on top; the order otherwise kept.
    val endpoints = remember(all) {
        all.distinctBy { it.endpoint }.sortedWith(compareBy({ if (it.ping > 0) 0 else 1 }, { if (it.ping > 0) it.ping else 0L }))
    }
    val appear = rememberAppearState()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item {
            CloudflareWay(vm, ConnectionMode.WARP)
            Text(stringResource(R.string.warp_scan_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            Spacer(Modifier.height(12.dp))
            ServerRow(
                lead = { Sym(Ic.bolt, tint = Brand.Amber, size = 30.dp) },
                title = stringResource(R.string.warp_fastest),
                ping = 0, selected = selected.isEmpty(),
            ) { vm.pickWarpEndpoint("") }
            // A scan in progress shows as a thin bar, also while the list fills.
            androidx.compose.animation.AnimatedVisibility(scanning) {
                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            }
            if (endpoints.isEmpty()) {
                Spacer(Modifier.height(12.dp))
                if (scanning) {
                    androidx.compose.material3.OutlinedButton(onClick = { vm.cancelWarpScan() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ping_stop))
                    }
                } else {
                    Button(onClick = { vm.scanWarp() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.warp_scan))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        itemsIndexed(endpoints, key = { _, it -> it.endpoint }) { i, ep ->
            Appear(appear, ep.endpoint, i, Modifier.animateItem()) {
                ServerRow(
                    lead = { Sym(Ic.servers, tint = MaterialTheme.colorScheme.secondary, size = 26.dp) },
                    title = ep.endpoint, ping = ep.ping, selected = selected == ep.endpoint, ltr = true,
                ) { vm.pickWarpEndpoint(ep.endpoint) }
            }
        }
    }
}

// Cloudflare is one entry: MASQUE (the default) or WireGuard (advanced:
// WireGuard and unknown UDP are blocked on most Iranian networks).
@Composable
private fun CloudflareWay(vm: MainViewModel, now: ConnectionMode) {
    // Auto also lists WARP's gateways here; the choice is only for Cloudflare.
    val mode by vm.settings.collectAsStateWithLifecycle()
    if (mode.mode != ConnectionMode.MASQUE && mode.mode != ConnectionMode.WARP) return
    Text(stringResource(R.string.cf_way), style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(8.dp))
    Choices(
        listOf(ConnectionMode.MASQUE to stringResource(R.string.cf_masque), ConnectionMode.WARP to stringResource(R.string.cf_wireguard)),
        now, { vm.setMode(it) },
    )
    if (now == ConnectionMode.WARP) {
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.cf_wireguard_hint), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
internal fun ServerRow(
    lead: @Composable () -> Unit,
    title: String,
    ping: Long,
    selected: Boolean,
    subtitle: String? = null,
    ltr: Boolean = false,
    testing: Boolean = false,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val dark = LocalExtra.current.dark
    val haptics = LocalHapticFeedback.current
    val bg by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.20f) else Color.Transparent,
        spring(stiffness = Spring.StiffnessMediumLow), label = "rowBg",
    )
    val scale by animateFloatAsState(if (selected) 1f else 0.985f, springSoft, label = "rowScale")
    Row(
        modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glass(RoundedCornerShape(22.dp), dark)
            .background(bg)
            .clickable {
                Haptics.tick(haptics)
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { lead() }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            // Long names (subscriptions) wrap to two lines and shrink a
            // little rather than end in "…".
            FitText(
                if (ltr) "\u2066$title\u2069" else title,
                style = MaterialTheme.typography.bodyLarge, maxLines = 2, minSize = 11.sp,
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
        }
        if (testing) {
            // Still being measured.
            CircularProgressIndicator(
                Modifier.size(16.dp), strokeWidth = 2.dp,
                color = LocalExtra.current.muted,
            )
        } else {
            PingText(ping)
        }
        if (onRemove != null) {
            IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
                Sym(Ic.delete, tint = LocalExtra.current.muted, size = 18.dp, description = stringResource(R.string.remove))
            }
        }
        // The check pops in on the chosen row.
        val check by animateFloatAsState(if (selected) 1f else 0f, Motion.pop, label = "check")
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .size(22.dp)
                .graphicsLayer {
                    val c = check.coerceAtLeast(0f)
                    alpha = c.coerceAtMost(1f)
                    scaleX = 0.4f + 0.6f * c
                    scaleY = 0.4f + 0.6f * c
                },
        ) {
            if (check > 0.01f) Sym(Ic.checkCircle, tint = MaterialTheme.colorScheme.primary, size = 22.dp)
        }
    }
}
