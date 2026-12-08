package com.fastvpn.app.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

// iOS-style "liquid glass": a soft translucent fill, a bright hairline rim
// that fades downward, and a specular sheen along the top edge.
fun Modifier.glass(shape: Shape, dark: Boolean, strong: Boolean = false): Modifier {
    val fillTop = if (dark) Color.White.copy(alpha = if (strong) 0.20f else 0.13f) else Color.White.copy(alpha = if (strong) 0.86f else 0.62f)
    val fillBottom = if (dark) Color.White.copy(alpha = if (strong) 0.10f else 0.05f) else Color.White.copy(alpha = if (strong) 0.70f else 0.40f)
    val rimTop = if (dark) Color.White.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.95f)
    val rimBottom = if (dark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.06f)
    return this
        .clip(shape)
        .background(Brush.verticalGradient(listOf(fillTop, fillBottom)))
        .border(1.dp, Brush.verticalGradient(listOf(rimTop, rimBottom)), shape)
}

private val CardShape = RoundedCornerShape(28.dp)

@Composable
fun GlassCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val dark = LocalExtra.current.dark
    Column(modifier.fillMaxWidth().glass(CardShape, dark), content = content)
}

// Slowly drifting colour blobs behind everything, so the glass has
// something to refract. Each blob is drawn once into its own layer and only
// the layer moves: the drift costs no recomposition and no redraw, just a
// layer offset per frame. Low-end phones and "Remove animations" get the
// blobs standing still (LocalEffects).
@Composable
fun GlassBackground(modifier: Modifier = Modifier, accent: Color) {
    val extra = LocalExtra.current
    val effects = LocalEffects.current
    val a = if (extra.dark) 0.55f else 0.42f
    val glow = animateColorAsState(
        accent.copy(alpha = a), if (effects.motion) tween(900) else snap(), label = "accent",
    )
    val top = extra.bgTop
    val bottom = extra.bgBottom
    Box(
        modifier
            .fillMaxSize()
            .drawWithCache {
                val bg = Brush.verticalGradient(listOf(top, bottom))
                onDrawBehind { drawRect(bg) }
            },
    ) {
        if (effects.ambient) {
            val inf = rememberInfiniteTransition(label = "bg")
            val t = inf.animateFloat(0f, 6.2832f, infiniteRepeatable(tween(24_000, easing = LinearEasing), RepeatMode.Restart), label = "drift")
            val blobs = remember(a, glow) {
                listOf(
                    Blob({ Brand.Violet.copy(alpha = a) }, 0.15f, 0.16f, 0.75f) { v -> Offset(0.08f * cos(v), 0.04f * sin(v)) },
                    Blob({ Brand.Cyan.copy(alpha = a * 0.8f) }, 0.90f, 0.42f, 0.70f) { v -> Offset(0.06f * sin(v * 1.3f), 0.05f * cos(v)) },
                    Blob({ glow.value }, 0.45f, 0.86f, 0.85f) { v -> Offset(0.10f * sin(v * 0.7f), 0.03f * cos(v * 1.1f)) },
                )
            }
            blobs.forEach { DriftLayer(t, it) }
        } else {
            // Two blobs, still: drawn once and kept.
            val violet = Brand.Violet.copy(alpha = a * 0.9f)
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithCache {
                        val g = glow.value
                        val w = size.width
                        val h = size.height
                        val c1 = Offset(w * 0.18f, h * 0.15f)
                        val c2 = Offset(w * 0.50f, h * 0.88f)
                        val b1 = Brush.radialGradient(listOf(violet, Color.Transparent), c1, w * 0.75f)
                        val b2 = Brush.radialGradient(listOf(g, Color.Transparent), c2, w * 0.85f)
                        onDrawBehind {
                            drawCircle(b1, w * 0.75f, c1)
                            drawCircle(b2, w * 0.85f, c2)
                        }
                    },
            )
        }
    }
}

// One blob of the background: where it rests (fractions of the screen), its
// radius (a fraction of the width), and how it drifts with the phase.
private class Blob(
    val color: () -> Color,
    val x: Float,
    val y: Float,
    val radius: Float,
    val drift: (Float) -> Offset,
)

@Composable
private fun DriftLayer(phase: State<Float>, blob: Blob) {
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                // Read in the layer block: only the layer's offset changes.
                val d = blob.drift(phase.value)
                translationX = d.x * size.width
                translationY = d.y * size.height
            }
            .drawWithCache {
                val c = Offset(size.width * blob.x, size.height * blob.y)
                val r = size.width * blob.radius
                val brush = Brush.radialGradient(listOf(blob.color(), Color.Transparent), c, r)
                onDrawBehind { drawCircle(brush, r, c) }
            },
    )
}

@Composable
private fun pressScale(interaction: MutableInteractionSource): Float {
    val pressed by interaction.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.92f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), label = "press")
    return s
}

// A capsule that floats over the bottom of the screen, like the iOS tab bar.
@Composable
fun GlassTabBar(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val dark = LocalExtra.current.dark
    Row(
        modifier
            .navigationBarsPadding()
            .padding(bottom = 14.dp)
            .glass(RoundedCornerShape(50), dark, strong = true)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
fun GlassTab(@DrawableRes icon: Int, label: String, selected: Boolean = false, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = pressScale(interaction)
    val bg by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent, tween(250), label = "tab",
    )
    Column(
        Modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 18.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Sym(icon, description = label, tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, size = 22.dp)
        Spacer(Modifier.height(2.dp))
        Text(
            label, style = MaterialTheme.typography.labelSmall, maxLines = 1,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// A pill that shows the current choice and opens the picker.
@Composable
fun GlassPill(title: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val dark = LocalExtra.current.dark
    val interaction = remember { MutableInteractionSource() }
    val scale = pressScale(interaction)
    Row(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glass(RoundedCornerShape(50), dark)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(start = 18.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiary))
        Spacer(Modifier.width(10.dp))
        Text(title, style = MaterialTheme.typography.labelLarge, color = LocalExtra.current.muted)
        Spacer(Modifier.width(6.dp))
        Text(value, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Sym(Ic.chevron, tint = LocalExtra.current.muted, size = 18.dp)
    }
}

@Composable
fun GlassCircleButton(@DrawableRes icon: Int, description: String, onClick: () -> Unit) {
    val dark = LocalExtra.current.dark
    val interaction = remember { MutableInteractionSource() }
    val scale = pressScale(interaction)
    Box(
        Modifier
            .size(44.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glass(CircleShape, dark)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Sym(icon, description = description, size = 22.dp) }
}

// An iOS-style sheet that slides up from the bottom over a dimmed backdrop.
@Composable
fun GlassSheet(visible: Boolean, title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val dark = LocalExtra.current.dark
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(220)), exit = fadeOut(tween(200))) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (dark) 0.5f else 0.28f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
            exit = slideOutVertically(tween(220)) { it } + fadeOut(tween(220)),
        ) {
            // Drag the sheet down to close it, like iOS.
            val drag = remember { Animatable(0f) }
            val scope = rememberCoroutineScope()
            LaunchedEffect(Unit) { drag.snapTo(0f) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(0, drag.value.roundToInt()) }
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            scope.launch { drag.snapTo((drag.value + delta).coerceAtLeast(0f)) }
                        },
                        onDragStopped = { velocity ->
                            if (drag.value > 160f || velocity > 1400f) {
                                onDismiss()
                            } else {
                                scope.launch { drag.animateTo(0f, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMedium)) }
                            }
                        },
                    )
                    .clip(RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp))
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = if (dark) 0.94f else 0.97f))
                    .glass(RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp), dark)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.width(38.dp).height(5.dp).clip(RoundedCornerShape(50)).background(LocalExtra.current.muted.copy(alpha = 0.5f)))
                Spacer(Modifier.height(14.dp))
                Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                content()
                Spacer(Modifier.height(18.dp))
            }
        }
    }
}

// A grid of large glass tiles; the chosen one glows in the brand gradient.
@Composable
fun <T> GlassTiles(options: List<Pair<T, String>>, selected: T, columns: Int = 3, onSelect: (T) -> Unit) {
    val dark = LocalExtra.current.dark
    val haptics = LocalHapticFeedback.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        options.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { (value, label) ->
                    val on = value == selected
                    val interaction = remember { MutableInteractionSource() }
                    val scale = pressScale(interaction)
                    val shape = RoundedCornerShape(22.dp)
                    Box(
                        Modifier
                            .weight(1f)
                            .height(64.dp)
                            .graphicsLayer { scaleX = scale; scaleY = scale }
                            .then(
                                if (on) Modifier.clip(shape).background(Brush.linearGradient(listOf(Brand.Violet, Brand.Cyan)))
                                else Modifier.glass(shape, dark),
                            )
                            .clickable(interactionSource = interaction, indication = null, role = Role.RadioButton) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(value)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (on) Color.White else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
fun BoxScope.FadeEdge() {
    // Soft fade under the floating bar so scrolled content does not collide with it.
    val extra = LocalExtra.current
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(120.dp)
            .background(Brush.verticalGradient(listOf(Color.Transparent, extra.bgBottom.copy(alpha = 0.85f)))),
    )
}
