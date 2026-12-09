@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.fastvpn.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fastvpn.app.R

val springSoft = spring<Float>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)

// iOS "inset grouped" cards: 24dp corners on the glass of Glass.kt.
private val GroupShape = RoundedCornerShape(24.dp)

// The hairline between rows of a group.
@Composable
private fun separatorColor(): Color =
    if (LocalExtra.current.dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f)

// The drifting colour background of Home, behind every sub-page.
@Composable
fun PageBackground(modifier: Modifier = Modifier) {
    GlassBackground(modifier, accent = Brand.VioletDeep)
}

// A floating glass bar: a round back button, the title, and optional actions.
@Composable
fun GlassTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val dark = LocalExtra.current.dark
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .glass(RoundedCornerShape(50), dark, strong = true)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val scale by animateFloatAsState(if (pressed) 0.9f else 1f, springSoft, label = "back")
        Box(
            Modifier
                .size(40.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = if (dark) 0.22f else 0.12f))
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) { Sym(Ic.back, description = stringResource(R.string.back), size = 22.dp) }
        Spacer(Modifier.width(12.dp))
        FitText(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), minSize = 14.sp)
        actions()
    }
}

@Composable
fun Page(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize()) {
        PageBackground()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            GlassTopBar(title, onBack)
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                content = content,
            )
        }
    }
}

// A Page whose content is a lazy list: only the rows on screen are composed
// and drawn, for lists of hundreds (Xray configs) on a slow phone.
@Composable
fun LazyPage(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    // With onRefresh, pulling the list down calls it (subscriptions).
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        PageBackground()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            GlassTopBar(title, onBack, actions)
            val list: @Composable () -> Unit = {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    content = content,
                )
            }
            if (onRefresh != null) {
                PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) { list() }
            } else {
                list()
            }
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = LocalExtra.current.muted,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 8.dp),
    )
}

// Lays a group's rows out top to bottom, like Arrangement.Top, and notes where
// one visible row ends and the next begins so the card can draw a hairline
// there. Rows a few dp tall or less (a progress bar, a hidden row) get none.
private class GroupArrangement : Arrangement.Vertical {
    var lines by mutableStateOf<List<Int>>(emptyList())

    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        val min = 4.dp.roundToPx()
        var y = 0
        var seen = false
        val out = ArrayList<Int>()
        for (i in sizes.indices) {
            outPositions[i] = y
            if (sizes[i] > min) {
                if (seen) out.add(y)
                seen = true
            }
            y += sizes[i]
        }
        if (out != lines) lines = out
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val dark = LocalExtra.current.dark
    val line = separatorColor()
    val arrangement = remember { GroupArrangement() }
    Column(
        modifier
            .fillMaxWidth()
            .glass(GroupShape, dark)
            .drawWithContent {
                drawContent()
                val inset = 16.dp.toPx()
                val stroke = 0.5.dp.toPx().coerceAtLeast(1f)
                arrangement.lines.forEach { y ->
                    val yy = y.toFloat()
                    if (layoutDirection == LayoutDirection.Rtl) {
                        drawLine(line, Offset(0f, yy), Offset(size.width - inset, yy), stroke)
                    } else {
                        drawLine(line, Offset(inset, yy), Offset(size.width, yy), stroke)
                    }
                }
            },
        verticalArrangement = arrangement,
        content = content,
    )
}

// A row that springs a little when pressed.
@Composable
fun Row2(
    @DrawableRes icon: Int?,
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.98f else 1f, springSoft, label = "press")
    val highlight by animateColorAsState(
        if (pressed) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f) else Color.Transparent,
        spring(stiffness = Spring.StiffnessMedium), label = "pressBg",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(highlight)
            .then(
                if (onClick != null) Modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.24f),
                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f),
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) { Sym(icon, tint = MaterialTheme.colorScheme.primary, size = 19.dp) }
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    subtitle, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

// An iOS-style capsule switch: green when on, a white knob, no outline.
@Composable
fun GlassSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true) {
    val extra = LocalExtra.current
    Switch(
        checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = Brand.Green,
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White,
            uncheckedTrackColor = extra.muted.copy(alpha = if (extra.dark) 0.35f else 0.30f),
            uncheckedBorderColor = Color.Transparent,
            disabledCheckedThumbColor = Color.White.copy(alpha = 0.8f),
            disabledCheckedTrackColor = Brand.Green.copy(alpha = 0.35f),
            disabledCheckedBorderColor = Color.Transparent,
            disabledUncheckedThumbColor = Color.White.copy(alpha = 0.6f),
            disabledUncheckedTrackColor = extra.muted.copy(alpha = 0.15f),
            disabledUncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
fun SwitchRow(@DrawableRes icon: Int?, title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val change: (Boolean) -> Unit = { on ->
        if (on) Haptics.toggleOn(haptics) else Haptics.toggleOff(haptics)
        onChange(on)
    }
    Row2(icon, title, subtitle, onClick = { if (enabled) change(!checked) }) {
        GlassSwitch(checked = checked, onCheckedChange = change, enabled = enabled)
    }
}

@Composable
fun NavRow(@DrawableRes icon: Int, title: String, subtitle: String? = null, onClick: () -> Unit) {
    Row2(icon, title, subtitle, onClick) { Sym(Ic.chevron, tint = LocalExtra.current.muted, size = 20.dp) }
}

// A capsule of choices; the chosen one glows in the brand gradient.
@Composable
fun <T> Choices(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    val dark = LocalExtra.current.dark
    val haptics = LocalHapticFeedback.current
    Row(
        modifier
            .fillMaxWidth()
            // Every choice as tall as the tallest: a label wraps, none is cut.
            .height(androidx.compose.foundation.layout.IntrinsicSize.Min)
            .glass(RoundedCornerShape(50), dark)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (value, label) ->
            val on = value == selected
            val glow by animateFloatAsState(if (on) 1f else 0f, spring(stiffness = Spring.StiffnessMediumLow), label = "choice")
            val fg by animateColorAsState(
                if (on) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                spring(stiffness = Spring.StiffnessMediumLow), label = "choiceFg",
            )
            val scale by animateFloatAsState(if (on) 1f else 0.96f, springSoft, label = "choiceScale")
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .clip(RoundedCornerShape(50))
                    .background(Brush.linearGradient(listOf(Brand.Violet, Brand.Cyan)), alpha = glow)
                    .clickable(role = Role.RadioButton) {
                        if (!on) Haptics.tick(haptics)
                        onSelect(value)
                    }
                    .padding(vertical = 10.dp, horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                FitText(label, style = MaterialTheme.typography.labelLarge, color = fg, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

@Composable
fun Hint(@DrawableRes icon: Int, text: String, action: String? = null, maxLines: Int = Int.MAX_VALUE, onAction: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f))
            .border(1.dp, MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.12f), shape)
            .then(if (onAction != null) Modifier.clickable(onClick = onAction) else Modifier)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Sym(icon, tint = MaterialTheme.colorScheme.onErrorContainer, size = 20.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            if (maxLines == Int.MAX_VALUE) {
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            } else {
                // Where room is short (Home): smaller type, never "…".
                FitText(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer, maxLines = maxLines, minSize = 9.sp)
            }
            if (action != null) {
                Spacer(Modifier.height(4.dp))
                Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}
