package com.fastvpn.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.R
import com.fastvpn.app.Status
import com.fastvpn.app.UiState
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    vm: MainViewModel,
    onToggle: () -> Unit,
    onServers: () -> Unit,
    onSettings: () -> Unit,
    onSignIn: () -> Unit,
) {
    val context = LocalContext.current
    val extra = LocalExtra.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val vpnState = vm.vpn.collectAsStateWithLifecycle()
    // Everything but the figures that change every second: those are read
    // by Stats alone, so Home does not recompose with each of them.
    val vpn by remember { derivedStateOf { vpnState.value.copy(pingMs = 0, downSpeed = 0, upSpeed = 0, downTotal = 0, upTotal = 0) } }
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val accountsLoaded by vm.accountsLoaded.collectAsStateWithLifecycle()
    val locations by vm.locations.collectAsStateWithLifecycle()
    val coreError by vm.coreError.collectAsStateWithLifecycle()
    val strictDns by vm.privateDnsStrict.collectAsStateWithLifecycle()
    val coreState = vm.core.collectAsStateWithLifecycle()
    // Of the core's status (asked every 2 s) Home shows only these.
    val autoStep by remember { derivedStateOf { coreState.value?.step.orEmpty() } }
    val warpPlus by remember { derivedStateOf { coreState.value?.warpPlus == true } }
    val avail by vm.modesState.available.collectAsStateWithLifecycle()
    val finding by vm.finding.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshModes() }

    var modesOpen by rememberSaveable { mutableStateOf(false) }

    val firefox = settings.mode == ConnectionMode.FIREFOX
    val phase = if (finding) ButtonPhase.BUSY else when (vpn.status) {
        Status.CONNECTED -> ButtonPhase.ON
        Status.DISCONNECTED -> if (vpn.errorRes != 0) ButtonPhase.ERROR else ButtonPhase.OFF
        else -> ButtonPhase.BUSY
    }
    val accent = when (phase) {
        ButtonPhase.ON -> Brand.Teal
        ButtonPhase.BUSY -> Brand.Amber
        ButtonPhase.OFF -> Brand.VioletDeep
        ButtonPhase.ERROR -> Brand.Coral
    }

    // Every way to connect, in one list; one missing from this build is left out.
    val modes = listOfNotNull(
        ConnectionMode.AUTO to stringResource(R.string.mode_auto),
        ConnectionMode.MASQUE to stringResource(R.string.mode_masque),
        ConnectionMode.WARP to stringResource(R.string.mode_warp_short),
        ConnectionMode.FIREFOX to stringResource(R.string.mode_firefox_short),
        (ConnectionMode.XRAY to stringResource(R.string.mode_xray)).takeIf { avail.xray },
        (ConnectionMode.PSIPHON to stringResource(R.string.mode_psiphon)).takeIf { avail.psiphon },
        (ConnectionMode.TOR to stringResource(R.string.mode_tor)).takeIf { avail.tor },
        ConnectionMode.DNSTT to stringResource(R.string.mode_dnstt_short),
        ConnectionMode.SSH to stringResource(R.string.mode_ssh),
    )
    val modeName = modes.firstOrNull { it.first == settings.mode }?.second.orEmpty()

    Box(Modifier.fillMaxSize()) {
        GlassBackground(accent = accent)

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Large title, iOS style.
            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.logo), null, Modifier.size(34.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                GlassCircleButton(Ic.settings, stringResource(R.string.settings), onSettings)
            }

            Spacer(Modifier.height(18.dp))
            GlassPill(stringResource(R.string.mode_title), modeName, onClick = { modesOpen = true })

            AnimatedVisibility(firefox && strictDns, enter = expandVertically(spring()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column {
                    Spacer(Modifier.height(12.dp))
                    Hint(Ic.warning, stringResource(R.string.private_dns_hint), stringResource(R.string.open_settings)) {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            ConnectButton(
                phase = phase,
                label = stringResource(if (vpn.status == Status.DISCONNECTED && !finding) R.string.btn_connect else R.string.btn_disconnect),
                onClick = onToggle,
                size = 260.dp,
            )
            StatusLine(vpn, finding)
            Spacer(Modifier.height(22.dp))

            AnimatedVisibility(vpn.errorRes != 0, enter = expandVertically(spring()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column {
                    Hint(
                        Ic.warning,
                        if (vpn.errorRes != 0) stringResource(vpn.errorRes) + (if (vpn.errorDetail.isNotBlank()) "\n" + vpn.errorDetail else "") else "",
                        stringResource(R.string.dismiss),
                    ) { vm.clearError() }
                    Spacer(Modifier.height(12.dp))
                }
            }

            if (firefox && (coreError.isNotEmpty() || (accountsLoaded && accounts.isEmpty()))) {
                SignInCard(coreError, onSignIn)
                Spacer(Modifier.height(12.dp))
            }

            // Exit location: the live one while connected, else the chosen one.
            val live = vpn.status == Status.CONNECTED && vpn.mode == settings.mode && vpn.server.isNotBlank()
            val (code, label) = when {
                live -> vpn.serverCode to vpn.server
                settings.mode == ConnectionMode.AUTO -> "warp" to (
                    if (vpn.status == Status.CONNECTING && autoStep.isNotEmpty()) {
                        stringResource(R.string.auto_trying, stepName(autoStep))
                    } else {
                        stringResource(R.string.auto_hint_short)
                    }
                )
                settings.mode == ConnectionMode.XRAY -> "warp" to (
                    settings.xrayConfigs.firstOrNull { it.link == settings.xrayPick }?.name
                        ?: stringResource(R.string.xray_best_count, settings.xrayConfigs.size)
                )
                settings.mode == ConnectionMode.PSIPHON -> "warp" to (
                    settings.psiphonRegion.takeIf { it.isNotEmpty() }?.let { Countries.label(context, it, "", it) }
                        ?: stringResource(R.string.psiphon_best)
                )
                settings.mode == ConnectionMode.TOR -> "warp" to stringResource(R.string.mode_tor) + (if (settings.torOverMasque) " · MASQUE" else "")
                settings.mode == ConnectionMode.DNSTT -> "warp" to settings.dnsttDomain.ifEmpty { stringResource(R.string.not_set_up) }
                settings.mode == ConnectionMode.SSH -> "warp" to settings.sshHost.ifEmpty { stringResource(R.string.not_set_up) }
                settings.mode == ConnectionMode.MASQUE -> "warp" to stringResource(R.string.mode_masque) + " · " + settings.masqueSni
                !firefox -> "warp" to (settings.warpEndpoint.ifEmpty { stringResource(R.string.warp_fastest) })
                settings.mozFastest -> "" to stringResource(if (finding) R.string.status_finding_fastest else R.string.moz_fastest_choice)
                settings.mozLocation.isEmpty() -> "" to stringResource(R.string.moz_recommended)
                else -> {
                    val loc = locations.firstOrNull { it.code.equals(settings.mozLocation, ignoreCase = true) }
                    settings.mozLocation to Countries.label(context, settings.mozLocation, loc?.city.orEmpty(), settings.mozLocationName)
                }
            }
            GlassCard {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onServers)
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedContent(code, transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(150)) }, label = "flag") { c ->
                        when {
                            !firefox -> Sym(Ic.bolt, tint = MaterialTheme.colorScheme.primary, size = 32.dp)
                            c.isEmpty() && settings.mozFastest -> Sym(Ic.bolt, tint = Brand.Amber, size = 32.dp)
                            c.isEmpty() -> Sym(Ic.globe, tint = MaterialTheme.colorScheme.primary, size = 32.dp)
                            else -> Flag(c, size = 32.dp)
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                when {
                                    firefox -> R.string.location
                                    settings.mode.stream -> R.string.mode_settings
                                    else -> R.string.warp_servers
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium, color = extra.muted,
                        )
                        AnimatedContent(
                            label,
                            transitionSpec = {
                                (slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn(tween(220))) togetherWith
                                    (slideOutVertically(tween(160)) { -it / 2 } + fadeOut(tween(120)))
                            },
                            label = "location",
                        ) { l -> Text(l, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    Sym(Ic.chevron, tint = extra.muted, size = 20.dp)
                }
            }

            ExitChip(vm)

            Spacer(Modifier.height(12.dp))
            AnimatedVisibility(
                vpn.status == Status.CONNECTED,
                enter = slideInVertically(spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow)) { it / 3 } + fadeIn(),
                exit = slideOutVertically { it / 3 } + fadeOut(),
            ) { Stats(vpnState) }

            if (!firefox && warpPlus) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.warp_plus), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
            }
            // Room for the floating bar.
            Spacer(Modifier.height(130.dp))
        }

        FadeEdge()

        // The actions live where the thumb is: a floating glass bar.
        val tabs = listOf(
            TabItem(Ic.bolt, stringResource(R.string.mode_title)),
            TabItem(Ic.servers, stringResource(R.string.servers)),
            TabItem(Ic.settings, stringResource(R.string.settings)),
        )
        GlassTabBar(
            tabs, selected = if (modesOpen) 0 else -1,
            onClick = { i ->
                when (i) {
                    0 -> modesOpen = true
                    1 -> onServers()
                    else -> onSettings()
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        GlassSheet(visible = modesOpen, title = stringResource(R.string.mode_title), onDismiss = { modesOpen = false }) {
            GlassTiles(options = modes, selected = settings.mode) {
                vm.setMode(it)
                modesOpen = false
            }
        }
    }
}

// Where the traffic leaves from while connected: the flag, the country in
// the app's language and the public address, asked through the VPN. A long
// press copies the address; after a failure a tap asks again.
@Composable
private fun ExitChip(vm: MainViewModel) {
    val exit by vm.exit.collectAsStateWithLifecycle()
    val effects = LocalEffects.current
    val shown = exit != ExitUi.Hidden
    // The last thing shown stays while the chip leaves (a plain holder: no
    // state written during composition).
    val held = remember { arrayOf<ExitUi>(ExitUi.Loading) }
    if (shown) held[0] = exit
    val last = if (shown) exit else held[0]
    AnimatedVisibility(
        shown,
        enter = if (effects.motion) expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(220)) else EnterTransition.None,
        exit = if (effects.motion) shrinkVertically(tween(180)) + fadeOut(tween(150)) else ExitTransition.None,
    ) {
        Column {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                ExitPill(last, onRetry = vm::retryExit)
            }
        }
    }
}

@Composable
private fun ExitPill(state: ExitUi, onRetry: () -> Unit) {
    val context = LocalContext.current
    val extra = LocalExtra.current
    val effects = LocalEffects.current
    val haptics = LocalHapticFeedback.current
    val copied = stringResource(R.string.exit_ip_copied)
    val label = stringResource(R.string.exit_ip)
    val shape = RoundedCornerShape(50)
    val ready = state as? ExitUi.Ready
    Row(
        Modifier
            .glass(shape, extra.dark)
            .clip(shape)
            .combinedClickable(
                onClick = { if (state == ExitUi.Failed) onRetry() },
                onLongClick = {
                    if (ready != null) {
                        Haptics.confirm(haptics)
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(label, ready.ip))
                        // Android 13+ shows its own note for a copy.
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                    }
                },
                onLongClickLabel = stringResource(R.string.exit_ip_copy),
            )
            .padding(horizontal = 16.dp, vertical = 9.dp)
            .animateContentSize(if (effects.motion) spring(stiffness = Spring.StiffnessMediumLow) else snap()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state) {
            is ExitUi.Ready -> {
                val flag = Countries.emoji(state.country)
                if (flag.isNotEmpty()) {
                    Text(flag, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.width(8.dp))
                } else {
                    Sym(Ic.globe, tint = MaterialTheme.colorScheme.primary, size = 18.dp)
                    Spacer(Modifier.width(8.dp))
                }
                if (state.country.isNotEmpty()) {
                    Text(
                        Countries.anyName(context, state.country), style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp),
                    )
                    Text("  ·  ", style = MaterialTheme.typography.labelLarge, color = extra.muted)
                }
                // An address reads left to right in Persian too.
                Text(
                    "\u2066${state.ip}\u2069", style = MaterialTheme.typography.labelLarge, color = extra.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            ExitUi.Failed -> {
                Sym(Ic.refresh, tint = extra.muted, size = 16.dp)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.exit_ip_failed), style = MaterialTheme.typography.labelLarge, color = extra.muted)
            }
            else -> {
                Sym(Ic.globe, tint = extra.muted, size = 16.dp)
                Spacer(Modifier.width(8.dp))
                ExitShimmer(effects.ambient)
            }
        }
    }
}

// The address being asked: a soft bar that shimmers on capable phones and
// stands still (a muted "…") on light effects.
@Composable
private fun ExitShimmer(animate: Boolean) {
    val extra = LocalExtra.current
    val base = if (extra.dark) Color.White else Color.Black
    if (!animate) {
        Text("…", style = MaterialTheme.typography.labelLarge, color = extra.muted, modifier = Modifier.width(120.dp))
        return
    }
    val t = rememberInfiniteTransition(label = "exitShimmer")
    val x by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "x")
    Box(
        Modifier
            .size(width = 140.dp, height = 12.dp)
            .clip(RoundedCornerShape(50))
            .drawBehind {
                drawRect(base.copy(alpha = 0.08f))
                val w = size.width * 0.45f
                val start = -w + (size.width + w) * x
                drawRect(
                    Brush.horizontalGradient(
                        listOf(Color.Transparent, base.copy(alpha = 0.16f), Color.Transparent),
                        startX = start, endX = start + w,
                    ),
                )
            },
    )
}

@Composable
private fun StatusLine(vpn: UiState, finding: Boolean) {
    val text = if (finding) stringResource(R.string.status_finding_fastest) else when (vpn.status) {
        Status.DISCONNECTED -> stringResource(R.string.status_tap_to_connect)
        Status.STARTING -> stringResource(R.string.status_starting_engine)
        Status.CONNECTING -> stringResource(R.string.status_connecting)
        Status.CONNECTED -> stringResource(R.string.status_connected)
        Status.RECONNECTING -> stringResource(if (vpn.blocked) R.string.status_blocked else R.string.status_reconnecting)
        Status.DISCONNECTING -> stringResource(R.string.status_disconnecting)
    }
    AnimatedContent(
        text,
        transitionSpec = {
            (slideInVertically(spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn()) togetherWith
                (slideOutVertically { -it / 2 } + fadeOut())
        },
        label = "status",
    ) {
        Text(
            it, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
            color = if (vpn.status == Status.CONNECTED) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (vpn.status == Status.CONNECTED && vpn.connectedSince > 0) {
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(vpn.connectedSince) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1_000)
            }
        }
        RollingText(
            Format.duration(now - vpn.connectedSince), style = MaterialTheme.typography.bodyMedium,
            color = LocalExtra.current.muted,
        )
    }
}

// The live figures: they change every second, and only this recomposes
// for them; each number rolls to its new value.
@Composable
private fun Stats(state: State<UiState>) {
    val vpn = state.value
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Stat(Ic.down, stringResource(R.string.download), Format.speed(vpn.downSpeed), Format.bytes(vpn.downTotal), MaterialTheme.colorScheme.tertiary, Modifier.weight(1f))
        Stat(Ic.up, stringResource(R.string.upload), Format.speed(vpn.upSpeed), Format.bytes(vpn.upTotal), MaterialTheme.colorScheme.secondary, Modifier.weight(1f))
        Stat(
            Ic.signal, stringResource(R.string.ping),
            if (vpn.pingMs > 0) stringResource(R.string.ms, vpn.pingMs.toInt()) else "-", "",
            MaterialTheme.colorScheme.primary, Modifier.weight(1f),
        )
    }
}

@Composable
private fun Stat(@DrawableRes icon: Int, title: String, value: String, total: String, tint: Color, modifier: Modifier) {
    GlassCard(modifier) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(icon, tint = tint, size = 18.dp)
                Spacer(Modifier.width(4.dp))
                Text(title, style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(4.dp))
            RollingText(value, style = MaterialTheme.typography.titleSmall)
            if (total.isNotEmpty()) {
                RollingText(total, style = MaterialTheme.typography.labelSmall, color = LocalExtra.current.muted)
            }
        }
    }
}

@Composable
private fun SignInCard(coreError: String, onSignIn: () -> Unit) {
    GlassCard {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(Ic.account, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.sign_in_needed_title), style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                coreError.ifEmpty { stringResource(R.string.sign_in_needed_body) },
                style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
            )
            if (coreError.isEmpty()) {
                Spacer(Modifier.height(10.dp))
                Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sign_in)) }
            } else {
                TextButton(onClick = onSignIn) { Text(stringResource(R.string.sign_in)) }
            }
        }
    }
}

@Composable
fun PingText(ping: Long) {
    val color = when {
        ping <= 0 -> LocalExtra.current.muted
        ping < 150 -> MaterialTheme.colorScheme.tertiary
        ping < 400 -> Brand.Amber
        else -> MaterialTheme.colorScheme.error
    }
    Text(
        when {
            ping > 0 -> stringResource(R.string.ms, ping.toInt())
            ping < 0 -> stringResource(R.string.ping_failed)
            else -> ""
        },
        style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1,
    )
}

// Auto's step as the user reads it.
@Composable
private fun stepName(step: String): String = when (step) {
    "masque" -> stringResource(R.string.mode_masque)
    "warp" -> stringResource(R.string.mode_warp_short)
    "xray" -> stringResource(R.string.mode_xray)
    "psiphon" -> stringResource(R.string.mode_psiphon)
    "tor-masque" -> stringResource(R.string.mode_tor) + " · MASQUE"
    "tor" -> stringResource(R.string.mode_tor)
    "dnstt" -> stringResource(R.string.mode_dnstt_short)
    "ssh" -> stringResource(R.string.mode_ssh)
    else -> step
}
