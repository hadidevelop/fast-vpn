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
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fastvpn.app.AwgConf
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.ExitCache
import com.fastvpn.app.NetOperator
import com.fastvpn.app.Suggest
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
    // After a failure: switch to the offered mode and connect.
    onTryMode: (ConnectionMode) -> Unit = {},
) {
    val context = LocalContext.current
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
    var errorOpen by rememberSaveable { mutableStateOf(false) }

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

    // Every way to connect, in three groups; one missing from this build is
    // left out. WARP over WireGuard and MASQUE are one entry, Cloudflare
    // (MASQUE by default; WireGuard is chosen inside it). SSH is for
    // people with their own server.
    val cloudflare = stringResource(R.string.mode_cloudflare)
    val recommended = listOfNotNull(
        ConnectionMode.AUTO to stringResource(R.string.mode_auto),
        ConnectionMode.MASQUE to cloudflare,
        ConnectionMode.FIREFOX to stringResource(R.string.mode_firefox_short),
        (ConnectionMode.DIRECT to stringResource(R.string.mode_direct_short)).takeIf { avail.xray },
    )
    val yours = listOfNotNull(
        (ConnectionMode.XRAY to stringResource(R.string.mode_xray_configs)).takeIf { avail.xray },
        ConnectionMode.SSH to stringResource(R.string.mode_own_server),
        ConnectionMode.AWG to stringResource(R.string.mode_awg),
        ConnectionMode.DNSTT to stringResource(R.string.mode_dnstt_short),
    )
    val advanced = listOfNotNull(
        (ConnectionMode.PSIPHON to stringResource(R.string.mode_psiphon)).takeIf { avail.psiphon },
        (ConnectionMode.TOR to stringResource(R.string.mode_tor)).takeIf { avail.tor },
    )
    val modes = recommended + yours + advanced + (ConnectionMode.WARP to "$cloudflare · WireGuard")
    // A chain shows its modes from the inside out: "Xray ⟵ MASQUE".
    val chainNames = settings.chainHops.reversed().map { chainModeName(it) }
    val modeName = if (settings.chainActive) {
        chainNames.joinToString(" ⟵ ")
    } else {
        modes.firstOrNull { it.first == settings.mode }?.second.orEmpty()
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
        settings.mode == ConnectionMode.AWG -> "warp" to (AwgConf.parse(settings.awgConf)?.endpoint ?: stringResource(R.string.not_set_up))
        settings.mode == ConnectionMode.MASQUE -> "warp" to stringResource(R.string.mode_masque) + " · " + settings.masqueSni
        settings.mode == ConnectionMode.DIRECT -> "warp" to stringResource(R.string.direct_card)
        !firefox -> "warp" to (settings.warpEndpoint.ifEmpty { stringResource(R.string.warp_fastest) })
        settings.mozFastest -> "" to stringResource(if (finding) R.string.status_finding_fastest else R.string.moz_fastest_choice)
        settings.mozLocation.isEmpty() -> "" to stringResource(R.string.moz_recommended)
        else -> {
            val loc = locations.firstOrNull { it.code.equals(settings.mozLocation, ignoreCase = true) }
            settings.mozLocation to Countries.label(context, settings.mozLocation, loc?.city.orEmpty(), settings.mozLocationName)
        }
    }
    val showSignIn = firefox && (coreError.isNotEmpty() || (accountsLoaded && accounts.isEmpty()))
    val buttonLabel = stringResource(if (vpn.status == Status.DISCONNECTED && !finding) R.string.btn_connect else R.string.btn_disconnect)

    // A new version waits: the Settings button wears a dot.
    val update by com.fastvpn.app.Updater.availableVersion.collectAsStateWithLifecycle()
    // Settings sits at the top left on screen in both directions: in a
    // right-to-left layout that is the row's end, else its start.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    Box(Modifier.fillMaxSize()) {
        GlassBackground(accent = accent)

        // One fixed screen, never scrolled: the connect button takes what
        // the rest leaves, so everything fits from a 720x1600 phone up.
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                // Room for the floating bar.
                .padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
        ) {
            val compact = maxHeight < COMPACT_HEIGHT
            val wide = maxWidth > maxHeight && maxHeight < WIDE_MAX_HEIGHT
            val gap = if (compact) 8.dp else 12.dp

            val top: @Composable () -> Unit = {
                // Large title, iOS style, with Settings at the top left.
                val settingsButton: @Composable () -> Unit = {
                    GlassCircleButton(
                        Ic.settings,
                        stringResource(R.string.settings) + if (update.isNotEmpty()) " · " + stringResource(R.string.update_notif_new, update) else "",
                        badge = update.isNotEmpty(),
                        // 48 dp on every phone: the touch target guidelines.
                        size = 48.dp,
                        onClick = onSettings,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = if (compact) 8.dp else 14.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!rtl) {
                        settingsButton()
                        Spacer(Modifier.width(12.dp))
                    }
                    Image(painterResource(R.drawable.logo), null, Modifier.size(if (compact) 28.dp else 34.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.app_name),
                        style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.weight(1f), maxLines = 1, softWrap = false,
                        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = (if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium).fontSize),
                    )
                    if (rtl) {
                        Spacer(Modifier.width(12.dp))
                        settingsButton()
                    }
                }
                Spacer(Modifier.height(if (compact) 6.dp else 12.dp))
                GlassPill(stringResource(R.string.mode_title), modeName, onClick = { modesOpen = true })
                AnimatedVisibility(firefox && strictDns, enter = expandVertically(spring()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Column {
                        Spacer(Modifier.height(gap))
                        Hint(Ic.warning, stringResource(R.string.private_dns_hint), stringResource(R.string.open_settings), maxLines = 2) {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    }
                }
            }

            val button: @Composable (Modifier) -> Unit = { mod ->
                // The button is as large as the space allows, up to 260 dp.
                BoxWithConstraints(mod.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val statusSpace = if (compact) 50.dp else 62.dp
                    val size = minOf(maxHeight - statusSpace - 8.dp, maxWidth * 0.8f, 260.dp).coerceAtLeast(84.dp)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        ConnectButton(phase = phase, label = buttonLabel, onClick = onToggle, size = size)
                        StatusLine(vpn, finding, compact)
                    }
                }
            }

            val bottom: @Composable () -> Unit = {
                AnimatedVisibility(vpn.errorRes != 0, enter = expandVertically(spring()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Column {
                        // Short here; a tap shows all of it, with Copy.
                        Hint(
                            Ic.warning,
                            if (vpn.errorRes != 0) stringResource(vpn.errorRes) + (if (vpn.errorDetail.isNotBlank()) "\n" + vpn.errorDetail else "") else "",
                            stringResource(R.string.error_details),
                            maxLines = if (compact) 2 else 3,
                        ) { errorOpen = true }
                        Spacer(Modifier.height(gap))
                    }
                }
                // "MASQUE didn't connect on Irancell. Try Xray?"
                val next = if (vpn.status == Status.DISCONNECTED && vpn.errorRes != 0) {
                    Suggest.next(
                        vpn.failedMode, vpn.failedModes, settings,
                        Suggest.Can(avail.xray, avail.psiphon, avail.tor, accounts.any { it.enabled }),
                    )
                } else {
                    null
                }
                AnimatedVisibility(next != null, enter = expandVertically(spring()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    val failed = vpn.failedMode
                    if (next != null && failed != null) {
                        Column {
                            TryNext(
                                stringResource(
                                    R.string.suggest_try,
                                    modes.firstOrNull { it.first == failed }?.second.orEmpty(),
                                    NetOperator.name(context, vpn.failedNet),
                                    modes.firstOrNull { it.first == next }?.second.orEmpty(),
                                ),
                                stringResource(R.string.suggest_button, modes.firstOrNull { it.first == next }?.second.orEmpty()),
                                compact,
                            ) { onTryMode(next) }
                            Spacer(Modifier.height(gap))
                        }
                    }
                }
                if (showSignIn) {
                    SignInCard(coreError, compact, onSignIn)
                    Spacer(Modifier.height(gap))
                }
                ServerCard(code, label, firefox, settings.mozFastest, settings.mode.stream, compact, onServers)
                ExitChip(vm, compact)
                AnimatedVisibility(
                    vpn.status == Status.CONNECTED,
                    enter = slideInVertically(spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow)) { it / 3 } + fadeIn(),
                    exit = slideOutVertically { it / 3 } + fadeOut(),
                ) {
                    Column {
                        Spacer(Modifier.height(gap))
                        Stats(vpnState, compact)
                    }
                }
                if (!firefox && warpPlus) {
                    Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
                    Text(
                        stringResource(R.string.warp_plus), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.tertiary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (wide) {
                // Landscape or a short window: the button beside the rest.
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    button(Modifier.weight(1f).fillMaxHeight())
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1.2f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                        top()
                        Spacer(Modifier.height(gap))
                        bottom()
                    }
                }
            } else {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    top()
                    button(Modifier.weight(1f).padding(vertical = if (compact) 4.dp else 8.dp))
                    bottom()
                }
            }
        }

        val errorText = if (vpn.errorRes != 0) stringResource(vpn.errorRes) + (if (vpn.errorDetail.isNotBlank()) "\n\n" + vpn.errorDetail else "") else ""
        GlassSheet(visible = errorOpen && vpn.errorRes != 0, title = stringResource(R.string.error_title), onDismiss = { errorOpen = false }) {
            ErrorDetails(
                errorText,
                onDismissError = {
                    errorOpen = false
                    vm.clearError()
                },
            )
        }

        GlassSheet(visible = modesOpen, title = stringResource(R.string.mode_title), onDismiss = { modesOpen = false }) {
            // WireGuard is Cloudflare's other way in: its tile stays lit.
            val lit = if (settings.mode == ConnectionMode.WARP) ConnectionMode.MASQUE else settings.mode
            val pick: (ConnectionMode) -> Unit = {
                if (!(it == ConnectionMode.MASQUE && settings.mode == ConnectionMode.WARP)) vm.setMode(it)
                modesOpen = false
            }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                listOf(
                    R.string.mode_group_recommended to recommended,
                    R.string.mode_group_yours to yours,
                    R.string.mode_group_advanced to advanced,
                ).filter { it.second.isNotEmpty() }.forEachIndexed { i, (title, group) ->
                    if (i > 0) Spacer(Modifier.height(14.dp))
                    Text(
                        stringResource(title), style = MaterialTheme.typography.labelLarge, color = LocalExtra.current.muted,
                        modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 8.dp),
                    )
                    GlassTiles(options = group, selected = lit, columns = if (group.size == 4) 2 else 3, onSelect = pick)
                }
            }
        }
    }
}

// Height below which Home uses its compact sizes (a 720x1600 phone with
// three-button navigation has about 640 dp here).
private val COMPACT_HEIGHT = 680.dp

// Height below which a window wider than tall puts the button beside the rest.
private val WIDE_MAX_HEIGHT = 520.dp

@Composable
private fun ServerCard(
    code: String,
    label: String,
    firefox: Boolean,
    mozFastest: Boolean,
    stream: Boolean,
    compact: Boolean,
    onServers: () -> Unit,
) {
    val extra = LocalExtra.current
    val iconSize = if (compact) 26.dp else 32.dp
    val openLabel = stringResource(R.string.open_choice)
    GlassCard {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onServers)
                .heightIn(min = if (compact) 56.dp else 68.dp)
                .padding(horizontal = if (compact) 14.dp else 18.dp, vertical = if (compact) 10.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedContent(
                code,
                transitionSpec = {
                    (fadeIn(Motion.enter()) + scaleIn(Motion.enter(), initialScale = 0.8f)) togetherWith
                        (fadeOut(Motion.exit()) + scaleOut(Motion.exit(), targetScale = 0.8f))
                },
                label = "flag",
            ) { c ->
                when {
                    !firefox -> Sym(Ic.bolt, tint = MaterialTheme.colorScheme.primary, size = iconSize)
                    c.isEmpty() && mozFastest -> Sym(Ic.bolt, tint = Brand.Amber, size = iconSize)
                    c.isEmpty() -> Sym(Ic.globe, tint = MaterialTheme.colorScheme.primary, size = iconSize)
                    else -> Flag(c, size = iconSize)
                }
            }
            Spacer(Modifier.width(if (compact) 10.dp else 14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        when {
                            firefox -> R.string.location
                            stream -> R.string.mode_settings
                            else -> R.string.warp_servers
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium, color = extra.muted,
                )
                AnimatedContent(
                    label,
                    transitionSpec = {
                        (slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn(Motion.enter(220))) togetherWith
                            (slideOutVertically(Motion.exit(160)) { -it / 2 } + fadeOut(Motion.exit(120))) using
                            androidx.compose.animation.SizeTransform(clip = false)
                    },
                    label = "location",
                ) { l -> FitText(l, style = MaterialTheme.typography.titleMedium) }
            }
            Sym(Ic.chevron, tint = extra.muted, size = 20.dp)
        }
    }
}

// The address chip: while connected, where the traffic leaves the VPN;
// while disconnected, the phone's own address, marked as such. It is
// always there (no space jumps): a shimmer while asked, a tap to try again
// after a failure, and a long press copies the address.
@Composable
private fun ExitChip(vm: MainViewModel, compact: Boolean) {
    val exit by vm.exit.collectAsStateWithLifecycle()
    val effects = LocalEffects.current
    val shown = exit != ExitUi.Hidden
    // The last thing shown stays while the chip leaves (a plain holder: no
    // state written during composition).
    val held = remember { arrayOf<ExitUi>(ExitUi.Loading(false)) }
    if (shown) held[0] = exit
    val last = if (shown) exit else held[0]
    AnimatedVisibility(
        shown,
        enter = if (effects.motion) expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(220)) else EnterTransition.None,
        exit = if (effects.motion) shrinkVertically(tween(180)) + fadeOut(tween(150)) else ExitTransition.None,
    ) {
        Column {
            Spacer(Modifier.height(if (compact) 8.dp else 10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                ExitPill(last, compact, onRetry = vm::retryExit)
            }
        }
    }
}

@Composable
private fun ExitPill(state: ExitUi, compact: Boolean, onRetry: () -> Unit) {
    val context = LocalContext.current
    val extra = LocalExtra.current
    val effects = LocalEffects.current
    val haptics = LocalHapticFeedback.current
    val copied = stringResource(R.string.exit_ip_copied)
    val label = stringResource(R.string.exit_ip)
    val shape = RoundedCornerShape(50)
    val ready = state as? ExitUi.Ready
    val failed = state is ExitUi.Failed
    val retryLabel = stringResource(R.string.exit_ip_retry)
    Row(
        Modifier
            .glass(shape, extra.dark)
            .clip(shape)
            .combinedClickable(
                onClick = { if (failed) onRetry() },
                onClickLabel = if (failed) retryLabel else null,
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
            // 48 dp: it is tapped (retry) and long-pressed (copy).
            .heightIn(min = 48.dp)
            .padding(horizontal = if (compact) 14.dp else 16.dp, vertical = 6.dp)
            .animateContentSize(if (effects.motion) spring(stiffness = Spring.StiffnessMediumLow) else snap()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state) {
            is ExitUi.Ready -> {
                if (state.direct) {
                    Sym(Ic.warning, tint = Brand.Amber, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.exit_direct), style = MaterialTheme.typography.labelLarge, color = Brand.Amber,
                    )
                    Text("  ·  ", style = MaterialTheme.typography.labelLarge, color = extra.muted)
                }
                // Iran is known from the operator even when the source
                // named no country.
                val cc = if (com.fastvpn.app.Operators.isIran(state.country, state.asn, state.org)) "IR" else state.country
                val flag = Countries.flag(cc)
                val emoji = if (flag == null) Countries.emoji(cc) else ""
                when {
                    flag != null -> {
                        Flag(cc, size = 18.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    emoji.isNotEmpty() -> {
                        Text(emoji, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.width(8.dp))
                    }
                    !state.direct -> {
                        Sym(Ic.globe, tint = MaterialTheme.colorScheme.primary, size = 18.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                }
                // Two short lines instead of one long one: where (country
                // and operator) above, the address and who named it below.
                val place = exitPlace(state)
                val provider = ExitCache.providerName(state.source)
                val note = listOfNotNull(
                    stringResource(R.string.exit_last).takeIf { state.cached },
                    provider.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.exit_via, it) },
                ).joinToString(" · ")
                Column(Modifier.widthIn(max = if (state.direct) 180.dp else 240.dp)) {
                    if (place.isNotEmpty()) {
                        FitText(place, style = MaterialTheme.typography.labelLarge)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // An address reads left to right in Persian too.
                        Text(
                            "\u2066${state.ip}\u2069",
                            style = if (place.isNotEmpty()) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                            color = extra.muted, maxLines = 1, softWrap = false,
                        )
                        if (note.isNotEmpty()) {
                            FitText(
                                "  ·  $note", style = MaterialTheme.typography.labelSmall, color = extra.muted, minSize = 8.sp,
                            )
                        }
                    }
                }
            }
            is ExitUi.Failed -> {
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
private fun StatusLine(vpn: UiState, finding: Boolean, compact: Boolean) {
    val text = if (finding) stringResource(R.string.status_finding_fastest) else when (vpn.status) {
        Status.DISCONNECTED -> stringResource(R.string.status_tap_to_connect)
        Status.STARTING -> stringResource(R.string.status_starting_engine)
        Status.CONNECTING -> stringResource(R.string.status_connecting)
        Status.CONNECTED -> stringResource(R.string.status_connected)
        Status.RECONNECTING -> stringResource(if (vpn.blocked) R.string.status_blocked else R.string.status_reconnecting)
        Status.DISCONNECTING -> stringResource(R.string.status_disconnecting)
    }
    // The colour follows the state smoothly; the words roll to the new ones.
    val statusColor by androidx.compose.animation.animateColorAsState(
        when {
            vpn.status == Status.CONNECTED -> MaterialTheme.colorScheme.tertiary
            vpn.status == Status.RECONNECTING && vpn.blocked -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurface
        },
        Motion.change(Motion.LONG), label = "statusColor",
    )
    AnimatedContent(
        text,
        transitionSpec = {
            (slideInVertically(spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn(Motion.enter())) togetherWith
                (slideOutVertically(Motion.exit()) { -it / 2 } + fadeOut(Motion.exit()))
        },
        label = "status",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            it, style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
            color = statusColor,
            maxLines = 2, overflow = TextOverflow.Clip,
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                minFontSize = 12.sp,
                maxFontSize = (if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge).fontSize,
            ),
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
            Format.duration(now - vpn.connectedSince),
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            color = LocalExtra.current.muted,
        )
    }
}

// The live figures: they change every second, and only this recomposes
// for them; each number rolls to its new value.
@Composable
private fun Stats(state: State<UiState>, compact: Boolean) {
    val vpn = state.value
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)) {
        val mod = Modifier.weight(1f)
        Stat(Ic.down, stringResource(R.string.download), Format.speed(vpn.downSpeed), Format.bytes(vpn.downTotal), MaterialTheme.colorScheme.tertiary, compact, mod)
        Stat(Ic.up, stringResource(R.string.upload), Format.speed(vpn.upSpeed), Format.bytes(vpn.upTotal), MaterialTheme.colorScheme.secondary, compact, mod)
        // The ping's colour says how good it is, and changes smoothly.
        val pingTint by androidx.compose.animation.animateColorAsState(
            when {
                vpn.pingMs <= 0 -> MaterialTheme.colorScheme.primary
                vpn.pingMs < 150 -> MaterialTheme.colorScheme.tertiary
                vpn.pingMs < 400 -> Brand.Amber
                else -> MaterialTheme.colorScheme.error
            },
            Motion.change(Motion.LONG), label = "pingTint",
        )
        Stat(
            Ic.signal, stringResource(R.string.ping),
            if (vpn.pingMs > 0) Format.ping(vpn.pingMs) else "-", "",
            pingTint, compact, mod,
        )
    }
}

@Composable
private fun Stat(@DrawableRes icon: Int, title: String, value: String, total: String, tint: Color, compact: Boolean, modifier: Modifier) {
    // Read as one item: "Download, 1.2 MB/s, 34 MB".
    val spoken = listOf(title, value, total).filter { it.isNotEmpty() }.joinToString(", ")
    GlassCard(modifier.semantics(mergeDescendants = true) { contentDescription = spoken }) {
        Column(Modifier.padding(if (compact) 10.dp else 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(icon, tint = tint, size = 18.dp)
                Spacer(Modifier.width(4.dp))
                FitText(title, style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted, minSize = 8.sp)
            }
            Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
            RollingText(value, style = MaterialTheme.typography.titleSmall)
            if (total.isNotEmpty()) {
                RollingText(total, style = MaterialTheme.typography.labelSmall, color = LocalExtra.current.muted)
            }
        }
    }
}

@Composable
private fun SignInCard(coreError: String, compact: Boolean, onSignIn: () -> Unit) {
    GlassCard {
        Column(Modifier.padding(if (compact) 12.dp else 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Sym(Ic.account, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.sign_in_needed_title), style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                coreError.ifEmpty { stringResource(R.string.sign_in_needed_body) },
                style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                maxLines = if (compact) 2 else 4, overflow = TextOverflow.Ellipsis,
            )
            if (coreError.isEmpty()) {
                Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sign_in)) }
            } else {
                TextButton(onClick = onSignIn) { Text(stringResource(R.string.sign_in)) }
            }
        }
    }
}

// The next method to try after a failure, with its button.
@Composable
private fun TryNext(text: String, button: String, compact: Boolean, onTry: () -> Unit) {
    val dark = LocalExtra.current.dark
    Row(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), dark).padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Sym(Ic.bolt, tint = Brand.Amber, size = 20.dp)
        Spacer(Modifier.width(10.dp))
        FitText(text, style = MaterialTheme.typography.bodySmall, maxLines = 3, minSize = 9.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        androidx.compose.material3.FilledTonalButton(onClick = onTry) { Text(button, maxLines = 1) }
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
            ping > 0 -> Format.ping(ping)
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

// The whole error, selectable, with Copy; Dismiss clears it from Home.
@Composable
private fun ErrorDetails(text: String, onDismissError: () -> Unit) {
    val context = LocalContext.current
    val copied = stringResource(R.string.error_copied)
    val label = stringResource(R.string.error_title)
    Column(Modifier.fillMaxWidth()) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(
                text, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
                    // Android 13+ shows its own note for a copy.
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
            ) {
                Sym(Ic.copy, tint = MaterialTheme.colorScheme.onPrimary, size = 18.dp)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.copy))
            }
            OutlinedButton(onClick = onDismissError, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.dismiss)) }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
internal fun chainModeName(m: ConnectionMode): String = when (m) {
    ConnectionMode.MASQUE -> stringResource(R.string.mode_masque)
    ConnectionMode.WARP -> stringResource(R.string.mode_warp_short)
    ConnectionMode.XRAY -> stringResource(R.string.mode_xray)
    ConnectionMode.PSIPHON -> stringResource(R.string.mode_psiphon)
    ConnectionMode.TOR -> stringResource(R.string.mode_tor)
    ConnectionMode.DNSTT -> stringResource(R.string.mode_dnstt_short)
    ConnectionMode.SSH -> stringResource(R.string.mode_ssh)
    ConnectionMode.DIRECT -> stringResource(R.string.mode_direct_short)
    ConnectionMode.AWG -> stringResource(R.string.mode_awg)
    ConnectionMode.FIREFOX -> stringResource(R.string.mode_firefox_short)
    ConnectionMode.AUTO -> stringResource(R.string.mode_auto)
}

// Where the address is, as the chip reads it: the country and the network,
// never a city (geolocation puts Tehran's phones in Qom or Karaj). In Iran
// the operator's name in the phone's language ("ایران · ایرانسل");
// elsewhere the network's own name, tidied.
@Composable
internal fun exitPlace(state: ExitUi.Ready): String {
    val context = LocalContext.current
    val iran = com.fastvpn.app.Operators.isIran(state.country, state.asn, state.org)
    val code = if (iran) "IR" else state.country
    val country = if (code.isNotEmpty()) Countries.anyName(context, code) else ""
    val net = when (val n = com.fastvpn.app.Operators.name(code, state.asn, state.org)) {
        is com.fastvpn.app.Operators.Name.Known -> stringResource(n.op.res)
        // Outside Iran, the network's own name; an unknown Iranian network
        // too (better than a wrong city).
        is com.fastvpn.app.Operators.Name.Raw -> n.text
        com.fastvpn.app.Operators.Name.None -> ""
    }
    return when {
        country.isNotEmpty() && net.isNotEmpty() -> stringResource(R.string.exit_place_op, country, net)
        else -> country.ifEmpty { net }
    }
}
