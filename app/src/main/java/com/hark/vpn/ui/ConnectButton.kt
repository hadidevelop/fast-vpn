package com.hark.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.min

enum class ButtonPhase { OFF, BUSY, ON }

/**
 * The big connect button. Off: calm, muted orb with a power glyph. Busy: amber/violet orb, a spinning comet arc
 * and ripples flowing out. On: teal/cyan orb that breathes, the power glyph morphs into a closed ring with a tick.
 */
@Composable
fun ConnectButton(
    phase: ButtonPhase,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 236.dp,
) {
    val extra = LocalExtra.current
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val spec = tween<Color>(700, easing = FastOutSlowInEasing)
    val c1 by animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> extra.off
            ButtonPhase.BUSY -> Brand.Amber
            ButtonPhase.ON -> Brand.Green
        }, spec, label = "c1",
    )
    val c2 by animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> extra.offDeep
            ButtonPhase.BUSY -> Brand.Violet
            ButtonPhase.ON -> Brand.Cyan
        }, spec, label = "c2",
    )
    val glow by animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> Brand.Violet.copy(alpha = if (extra.dark) 0.18f else 0.12f)
            ButtonPhase.BUSY -> Brand.Amber.copy(alpha = 0.35f)
            ButtonPhase.ON -> Brand.Teal.copy(alpha = 0.45f)
        }, spec, label = "glow",
    )
    val morph by animateFloatAsState(
        if (phase == ButtonPhase.ON) 1f else 0f,
        spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessLow), label = "morph",
    )
    val busyAlpha by animateFloatAsState(if (phase == ButtonPhase.BUSY) 1f else 0f, tween(500), label = "busy")
    val press by animateFloatAsState(
        if (pressed) 0.93f else 1f,
        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium), label = "press",
    )

    val inf = rememberInfiniteTransition(label = "inf")
    val spin by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "spin")
    val ripple by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(2200, easing = LinearEasing)), label = "ripple")
    val breathe by inf.animateFloat(
        0f, 1f, infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe",
    )

    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = press; scaleY = press }
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) {
            val r = min(this.size.width, this.size.height) / 2f
            val orb = r * 0.62f
            val center = this.center

            // Ambient glow (breathes while connected).
            val glowScale = 1f + morph * 0.07f * breathe
            drawCircle(
                Brush.radialGradient(listOf(glow, Color.Transparent), center, r * glowScale),
                radius = r * glowScale, center = center,
            )

            // Ripples flowing out while connecting.
            if (busyAlpha > 0.01f) {
                for (i in 0 until 3) {
                    val t = (ripple + i / 3f) % 1f
                    drawCircle(
                        color = c1.copy(alpha = (1f - t) * 0.45f * busyAlpha),
                        radius = lerp(orb, r * 0.98f, t),
                        center = center,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            // Track ring.
            val trackR = orb + 14.dp.toPx()
            drawCircle(
                color = c2.copy(alpha = 0.18f + 0.25f * morph),
                radius = trackR, center = center,
                style = Stroke(width = 3.dp.toPx()),
            )
            // Comet arc while connecting.
            if (busyAlpha > 0.01f) {
                rotate(spin, center) {
                    drawArc(
                        brush = Brush.sweepGradient(listOf(Color.Transparent, c1.copy(alpha = busyAlpha)), center),
                        startAngle = 0f, sweepAngle = 300f, useCenter = false,
                        topLeft = Offset(center.x - trackR, center.y - trackR), size = Size(trackR * 2, trackR * 2),
                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // The orb.
            drawCircle(
                Brush.linearGradient(
                    listOf(c1, c2),
                    start = Offset(center.x - orb, center.y - orb),
                    end = Offset(center.x + orb, center.y + orb),
                ),
                radius = orb, center = center,
            )
            // Soft top highlight.
            drawCircle(
                Brush.radialGradient(
                    listOf(Color.White.copy(alpha = 0.28f), Color.Transparent),
                    Offset(center.x - orb * 0.35f, center.y - orb * 0.45f), orb * 0.9f,
                ),
                radius = orb, center = center,
            )

            drawGlyph(center, orb * 0.42f, morph)
        }
    }
}

/** Power symbol (morph 0) -> closed ring with a tick (morph 1). */
private fun DrawScope.drawGlyph(c: Offset, r: Float, morph: Float) {
    val stroke = Stroke(width = r * 0.16f, cap = StrokeCap.Round)
    val white = Color.White
    // Ring: the gap at the top closes as it morphs.
    val gap = lerp(70f, 0f, morph)
    drawArc(
        white, startAngle = -90f + gap / 2f, sweepAngle = 360f - gap, useCenter = false,
        topLeft = Offset(c.x - r, c.y - r), size = Size(2 * r, 2 * r), style = stroke,
    )
    // Power bar shrinks away.
    val bar = 1f - morph
    if (bar > 0.01f) {
        drawLine(
            white.copy(alpha = bar),
            Offset(c.x, c.y - r * 1.15f),
            Offset(c.x, c.y - r * 1.15f + r * 1.05f * bar),
            strokeWidth = stroke.width, cap = StrokeCap.Round,
        )
    }
    // Tick draws itself in.
    if (morph > 0.01f) {
        val tick = Path().apply {
            moveTo(c.x - r * 0.45f, c.y + r * 0.02f)
            lineTo(c.x - r * 0.1f, c.y + r * 0.36f)
            lineTo(c.x + r * 0.48f, c.y - r * 0.3f)
        }
        val pm = PathMeasure().apply { setPath(tick, false) }
        val seg = Path()
        pm.getSegment(0f, pm.length * morph.coerceIn(0f, 1f), seg, true)
        drawPath(seg, white, style = stroke)
    }
}
