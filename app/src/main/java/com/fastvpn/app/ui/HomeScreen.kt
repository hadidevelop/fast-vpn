package com.fastvpn.app.ui

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.MozAccount
import com.fastvpn.app.R
import com.fastvpn.app.SettingsSnapshot
import com.fastvpn.app.Status
import com.fastvpn.app.UiState
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    settings: SettingsSnapshot,
    vpn: UiState,
    serverLabel: String,
    serverFlag: String,
    accounts: List<MozAccount>,
    coreError: String,
    onToggle: () -> Unit,
    onMode: (ConnectionMode) -> Unit,
    onOpenServers: () -> Unit,
    onOpenSettings: () -> Unit,
    onSignIn: () -> Unit,
    onDismissError: () -> Unit,
) {
    val phase = when (vpn.status) {
        Status.DISCONNECTED -> ButtonPhase.OFF
        Status.CONNECTED -> ButtonPhase.ON
        else -> ButtonPhase.BUSY
    }
    val extra = LocalExtra.current
    val accentTarget = when (phase) {
        ButtonPhase.OFF -> MaterialTheme.colorScheme.primary
        ButtonPhase.BUSY -> Brand.Amber
        ButtonPhase.ON -> Brand.Green
    }
    // Read only in draw / leaf composables so the colour crossfade does not recompose the whole screen.
    val accent = animateColorAsState(accentTarget, tween(700, easing = FastOutSlowInEasing), label = "accent")

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(extra.bgTop, extra.bgBottom))),
    ) {
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .offset(y = 120.dp)
                .size(420.dp)
                .drawBehind { drawRect(Brush.radialGradient(listOf(accent.value.copy(alpha = 0.16f), Color.Transparent))) },
        )
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TopBar(onOpenSettings)
            Spacer(Modifier.height(12.dp))
            ModeSwitch(settings.mode, onMode)
            Spacer(Modifier.height(18.dp))

            ConnectButton(
                phase = phase,
                label = stringResource(if (phase == ButtonPhase.OFF) R.string.btn_connect else R.string.btn_disconnect),
                onClick = onToggle,
            )

            StatusText(vpn, accent)
            Spacer(Modifier.height(6.dp))
            SessionTimer(vpn)

            ErrorBanner(vpn, onDismissError)

            Spacer(Modifier.height(14.dp))
            AnimatedVisibility(
                visible = vpn.status == Status.CONNECTED,
                enter = fadeIn(tween(400)) + expandVertically(spring(stiffness = Spring.StiffnessLow)),
                exit = fadeOut(tween(250)) + shrinkVertically(),
            ) {
                StatsRow(vpn)
            }
            Spacer(Modifier.height(12.dp))

            val needsAccount = settings.mode == ConnectionMode.MOZILLA && accounts.isEmpty()
            AnimatedContent(
                targetState = needsAccount,
                transitionSpec = { (fadeIn(tween(350)) + slideInVertically { it / 3 }) togetherWith fadeOut(tween(200)) },
                label = "card",
            ) { need ->
                if (need) {
                    SignInCard(coreError, onSignIn)
                } else {
                    Column {
                        ServerCard(
                            title = stringResource(if (settings.mode == ConnectionMode.MOZILLA) R.string.location else R.string.server),
                            label = serverLabel,
                            flag = serverFlag,
                            ping = if (vpn.status == Status.CONNECTED) vpn.pingMs else 0,
                            onClick = onOpenServers,
                        )
                        val account = accounts.firstOrNull { it.active } ?: accounts.firstOrNull()
                        if (settings.mode == ConnectionMode.MOZILLA && account != null) {
                            Spacer(Modifier.height(10.dp))
                            AccountCard(account, onSignIn)
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun TopBar(onOpenSettings: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.drawable.logo), null, Modifier.size(40.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onOpenSettings) {
            Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.settings))
        }
    }
}

@Composable
fun ModeSwitch(mode: ConnectionMode, onMode: (ConnectionMode) -> Unit) {
    val extra = LocalExtra.current
    val items = listOf(ConnectionMode.VLESS to R.string.mode_vless, ConnectionMode.MOZILLA to R.string.mode_mozilla)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(extra.card)
            .border(1.dp, extra.cardBorder, RoundedCornerShape(26.dp))
            .padding(5.dp),
    ) {
        val w = maxWidth / 2
        val index = items.indexOfFirst { it.first == mode }
        val x by animateDpAsState(
            w * index, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow), label = "pill",
        )
        Box(
            Modifier
                .offset { IntOffset(x.roundToPx(), 0) }
                .width(w)
                .height(42.dp)
                .clip(RoundedCornerShape(21.dp))
                .background(Brush.horizontalGradient(listOf(Brand.Violet, Brand.VioletDeep))),
        )
        Row(Modifier.fillMaxSize()) {
            items.forEach { (m, res) ->
                val selected = m == mode
                val color by animateColorAsState(
                    if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant, tween(300), label = "t",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(21.dp))
                        .clickable { onMode(m) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(res), color = color,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusText(vpn: UiState, accent: State<Color>) {
    val res = when (vpn.status) {
        Status.DISCONNECTED -> R.string.status_tap_to_connect
        Status.FETCHING -> R.string.status_fetching
        Status.TESTING -> R.string.status_testing
        Status.CONNECTING -> R.string.status_connecting
        Status.CONNECTED -> R.string.status_connected
        Status.DISCONNECTING -> R.string.status_disconnecting
    }
    AnimatedContent(
        targetState = res,
        transitionSpec = {
            (slideInVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn(tween(300))) togetherWith
                (slideOutVertically { -it / 2 } + fadeOut(tween(200)))
        },
        label = "status",
    ) { r ->
        Text(
            stringResource(r),
            style = MaterialTheme.typography.headlineSmall,
            color = if (vpn.status == Status.DISCONNECTED) MaterialTheme.colorScheme.onBackground else accent.value,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SessionTimer(vpn: UiState) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val on = vpn.status == Status.CONNECTED && vpn.connectedSince > 0
    LaunchedEffect(on) {
        while (on) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    AnimatedContent(targetState = on, transitionSpec = { fadeIn(tween(400)) togetherWith fadeOut(tween(200)) }, label = "timer") { show ->
        if (show) {
            Text(
                Format.duration(now - vpn.connectedSince),
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 26.sp, letterSpacing = 2.sp),
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f),
            )
        } else {
            Text(
                stringResource(if (vpn.status == Status.DISCONNECTED) R.string.status_disconnected else R.string.btn_wait),
                style = MaterialTheme.typography.bodyMedium,
                color = LocalExtra.current.muted,
            )
        }
    }
}

@Composable
private fun ErrorBanner(vpn: UiState, onDismiss: () -> Unit) {
    // Keep the last error so the banner still has text while it animates out.
    var last by remember { mutableIntStateOf(0) }
    var lastDetail by remember { mutableStateOf("") }
    LaunchedEffect(vpn.errorRes, vpn.errorDetail) {
        if (vpn.errorRes != 0) {
            last = vpn.errorRes
            lastDetail = vpn.errorDetail
        }
    }
    val res = if (vpn.errorRes != 0) vpn.errorRes else last
    val detail = if (vpn.errorRes != 0) vpn.errorDetail else lastDetail
    AnimatedVisibility(
        visible = vpn.errorRes != 0,
        enter = fadeIn() + expandVertically(spring(stiffness = Spring.StiffnessLow)),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Row(
            Modifier
                .padding(top = 14.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (res != 0) {
                    Text(stringResource(res), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                }
                if (detail.isNotBlank()) {
                    Text(
                        detail, color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, stringResource(R.string.dismiss), tint = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

@Composable
private fun StatsRow(vpn: UiState) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatTile(Icons.Filled.KeyboardArrowDown, stringResource(R.string.download), Format.speed(vpn.downSpeed), Format.bytes(vpn.downTotal), Brand.Cyan, Modifier.weight(1f))
        StatTile(Icons.Filled.KeyboardArrowUp, stringResource(R.string.upload), Format.speed(vpn.upSpeed), Format.bytes(vpn.upTotal), Brand.Violet, Modifier.weight(1f))
    }
}

@Composable
private fun StatTile(icon: ImageVector, title: String, value: String, total: String, tint: Color, modifier: Modifier) {
    val extra = LocalExtra.current
    Column(
        modifier
            .clip(RoundedCornerShape(22.dp))
            .background(extra.card)
            .border(1.dp, extra.cardBorder, RoundedCornerShape(22.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(tint.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp)) }
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.labelMedium, color = extra.muted)
        }
        Spacer(Modifier.height(8.dp))
        AnimatedContent(targetState = value, transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(150)) }, label = "v") {
            Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Text(total, style = MaterialTheme.typography.labelSmall, color = extra.muted)
    }
}

@Composable
fun PingBadge(ping: Long) {
    AnimatedVisibility(
        visible = ping != 0L,
        enter = fadeIn(tween(220)) + scaleIn(spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow), initialScale = 0.7f),
        exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.8f),
    ) {
        val target = when {
            ping == -2L -> Brand.Violet
            ping < 0 -> Brand.Coral
            ping < 300 -> Brand.Green
            ping < 800 -> Brand.Amber
            else -> Brand.Coral
        }
        val color by animateColorAsState(target, tween(400, easing = FastOutSlowInEasing), label = "ping")
        val testing = ping == -2L
        val pulse = if (testing) {
            val t = rememberInfiniteTransition(label = "pp")
            t.animateFloat(0.45f, 1f, infiniteRepeatable(tween(650, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pa")
        } else null
        Box(
            Modifier
                .graphicsLayer { alpha = pulse?.value ?: 1f }
                .clip(RoundedCornerShape(10.dp))
                .drawBehind { drawRect(color.copy(alpha = 0.16f)) }
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            AnimatedContent(
                targetState = ping,
                transitionSpec = {
                    (fadeIn(tween(220, delayMillis = 60)) + slideInVertically { it / 2 }) togetherWith
                        (fadeOut(tween(120)) + slideOutVertically { -it / 2 })
                },
                label = "pingText",
            ) { p ->
                Text(
                    when {
                        p == -2L -> "…"
                        p < 0 -> stringResource(R.string.ping_failed)
                        else -> stringResource(R.string.ms, p.toInt())
                    },
                    color = color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ServerCard(title: String, label: String, flag: String, ping: Long, onClick: () -> Unit) {
    val extra = LocalExtra.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(extra.card)
            .border(1.dp, extra.cardBorder, RoundedCornerShape(22.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) { Text(flag, fontSize = 24.sp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = extra.muted)
            AnimatedContent(targetState = label, transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(150)) }, label = "srv") {
                Text(it, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        PingBadge(ping)
        Spacer(Modifier.width(6.dp))

        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = extra.muted)
    }
}

@Composable
private fun AccountCard(acc: MozAccount, onManage: () -> Unit) {
    val extra = LocalExtra.current
    val frac = if (acc.limit > 0) (acc.used.toFloat() / acc.limit).coerceIn(0f, 1f) else 0f
    val anim by animateFloatAsState(frac, tween(900), label = "quota")
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(extra.card)
            .border(1.dp, extra.cardBorder, RoundedCornerShape(22.dp))
            .clickable(onClick = onManage)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.AccountCircle, null, tint = Brand.Amber)
            Spacer(Modifier.width(10.dp))
            Text(acc.email, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    acc.limit < 0 -> stringResource(R.string.quota_unlimited)
                    acc.limit > 0 -> stringResource(R.string.quota_of, Format.bytes(acc.used), Format.bytes(acc.limit))
                    else -> ""
                },
                style = MaterialTheme.typography.labelMedium, color = extra.muted,
            )
        }
        if (acc.limit > 0) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                progress = { anim },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = if (frac > 0.9f) Brand.Coral else Brand.Green,
                trackColor = extra.cardBorder,
            )
        }
    }
}

@Composable
private fun SignInCard(coreError: String, onSignIn: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.linearGradient(listOf(Color(0xFFFF9500).copy(alpha = 0.22f), Brand.Violet.copy(alpha = 0.22f))))
            .padding(18.dp),
    ) {
        Text("🦊  " + stringResource(R.string.sign_in_needed_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.sign_in_needed_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (coreError.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(coreError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(16.dp)) {
            Text(stringResource(R.string.sign_in), fontWeight = FontWeight.Bold)
        }
    }
}
