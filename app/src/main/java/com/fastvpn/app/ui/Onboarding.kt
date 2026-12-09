package com.fastvpn.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fastvpn.app.ConnectionMode
import com.fastvpn.app.R
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue

@Composable
fun OnboardingScreen(
    engineAvailable: Boolean,
    bypassIran: Boolean,
    onIranChoice: (Boolean) -> Unit,
    onDone: (ConnectionMode) -> Unit,
) {
    val extra = LocalExtra.current
    // Pages: welcome, the two ways, Iranian sites (direct or through the
    // VPN), then how to connect.
    val pager = rememberPagerState { PAGES }
    val scope = rememberCoroutineScope()
    Column(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(extra.bgTop, extra.bgBottom)))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            // Skipping still stops at the choice for Iranian sites.
            if (pager.currentPage < IRAN_PAGE) {
                TextButton(onClick = { scope.launch { pager.animateScrollToPage(IRAN_PAGE) } }) { Text(stringResource(R.string.skip)) }
            }
        }
        HorizontalPager(state = pager, modifier = Modifier.weight(1f)) { page ->
            Column(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val offset = ((pager.currentPage - page) + pager.currentPageOffsetFraction).absoluteValue
                        alpha = 1f - offset.coerceIn(0f, 1f) * 0.6f
                        val s = 1f - offset.coerceIn(0f, 1f) * 0.12f
                        scaleX = s; scaleY = s
                    }
                    // Small screens and large fonts scroll instead of clipping.
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                when (page) {
                    0 -> Hero { Image(painterResource(R.drawable.logo), null, Modifier.size(150.dp)) }
                    1 -> Hero { Sym(Ic.bolt, tint = Brand.Amber, size = 96.dp) }
                    IRAN_PAGE -> Hero(small = true) { Sym(Ic.location, tint = Brand.Amber, size = 80.dp) }
                    else -> Hero { Sym(Ic.shieldLock, tint = MaterialTheme.colorScheme.primary, size = 104.dp) }
                }
                Spacer(Modifier.height(if (page == IRAN_PAGE) 16.dp else 28.dp))
                Text(
                    stringResource(listOf(R.string.ob1_title, R.string.ob2_title, R.string.ob_iran_title, R.string.ob3_title)[page]),
                    style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(listOf(R.string.ob1_body, R.string.ob2_body, R.string.ob_iran_body, R.string.ob3_body)[page]),
                    style = if (page == IRAN_PAGE) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                if (page == IRAN_PAGE) {
                    Spacer(Modifier.height(18.dp))
                    ChoiceButton(Ic.shieldLock, stringResource(R.string.ob_iran_all), !bypassIran, true, stringResource(R.string.ob_iran_all_hint)) {
                        onIranChoice(false)
                        scope.launch { pager.animateScrollToPage(IRAN_PAGE + 1) }
                    }
                    Spacer(Modifier.height(10.dp))
                    ChoiceButton(Ic.location, stringResource(R.string.ob_iran_direct), bypassIran, true, stringResource(R.string.ob_iran_direct_hint)) {
                        onIranChoice(true)
                        scope.launch { pager.animateScrollToPage(IRAN_PAGE + 1) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.ob_iran_later), style = MaterialTheme.typography.bodySmall,
                        color = extra.muted, textAlign = TextAlign.Center,
                    )
                }
                if (page == PAGES - 1) {
                    Spacer(Modifier.height(28.dp))
                    ChoiceButton(Ic.account, stringResource(R.string.ob_choose_mozilla), true, engineAvailable) { onDone(ConnectionMode.FIREFOX) }
                    Spacer(Modifier.height(12.dp))
                    ChoiceButton(Ic.bolt, stringResource(R.string.ob_choose_warp), false, true) { onDone(ConnectionMode.WARP) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            repeat(PAGES) { i ->
                val selected = pager.currentPage == i
                val w by animateDpAsState(if (selected) 28.dp else 8.dp, spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow), label = "dot")
                val c by animateColorAsState(if (selected) MaterialTheme.colorScheme.primary else extra.off, tween(350), label = "dotc")
                Box(Modifier.height(8.dp).width(w).clip(CircleShape).background(c))
            }
        }
        Spacer(Modifier.height(18.dp))
        if (pager.currentPage < PAGES - 1) {
            Button(
                onClick = { scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp),
            ) { Text(stringResource(R.string.next), fontWeight = FontWeight.Bold) }
        } else {
            Spacer(Modifier.height(54.dp))
        }
    }
}

private const val PAGES = 4
private const val IRAN_PAGE = 2

@Composable
private fun Hero(small: Boolean = false, content: @Composable () -> Unit) {
    val inf = rememberInfiniteTransition(label = "hero")
    val float by inf.animateFloat(-8f, 8f, infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "f")
    Box(
        Modifier
            .size(if (small) 150.dp else 240.dp)
            .graphicsLayer { translationY = float * density }
            .background(Brush.radialGradient(listOf(Brand.Violet.copy(alpha = 0.35f), Color.Transparent)), CircleShape),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun ChoiceButton(@DrawableRes icon: Int, text: String, primary: Boolean, enabled: Boolean, hint: String? = null, onClick: () -> Unit) {
    val extra = LocalExtra.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                if (primary) Brush.horizontalGradient(listOf(Brand.Violet, Brand.VioletDeep))
                else Brush.horizontalGradient(listOf(extra.card, extra.card)),
            )
            .border(1.dp, if (primary) Color.Transparent else extra.cardBorder, RoundedCornerShape(20.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Sym(icon, tint = if (primary) Color.White else MaterialTheme.colorScheme.primary, size = 26.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text, style = MaterialTheme.typography.titleMedium,
                color = if (primary) Color.White else MaterialTheme.colorScheme.onSurface,
            )
            if (hint != null) {
                Text(
                    hint, style = MaterialTheme.typography.bodySmall,
                    color = if (primary) Color.White.copy(alpha = 0.85f) else extra.muted,
                )
            }
        }
    }
}

// The choice for Iranian sites, asked once of users who updated from a
// version that did not ask it in onboarding.
@Composable
fun IranChoiceDialog(onAll: () -> Unit, onDirect: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = {},
        icon = { Sym(Ic.location, tint = Brand.Amber) },
        title = { Text(stringResource(R.string.iran_choice_dialog_title), textAlign = TextAlign.Center) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.ob_iran_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.ob_iran_later), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
        },
        confirmButton = { TextButton(onClick = onAll) { Text(stringResource(R.string.ob_iran_all)) } },
        dismissButton = { TextButton(onClick = onDirect) { Text(stringResource(R.string.iran_choice_keep)) } },
    )
}
