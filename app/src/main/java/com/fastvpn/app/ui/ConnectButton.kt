package com.fastvpn.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class ButtonPhase { OFF, BUSY, ON, ERROR }

// The connect button and its little film: a glass orb holding a wireframe
// globe, with
//  OFF:   a slow idle pulse and the power glyph;
//  BUSY:  satellites on tilted orbits, a sweeping ring, ripples, the glyph
//         spinning;
//  ON:    a shield traced around the orb, a burst of particles, the glyph
//         closing into a ring around a check;
//  ERROR: the orb turns coral and shakes, the shield breaks, a cross.
// Every moving value is read in the draw or layer phase: the button never
// recomposes per frame, and its frames are drawn in its own layer. The
// frame clock only runs while something moves (LocalEffects decides how
// much does).
@Composable
fun ConnectButton(
    phase: ButtonPhase,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 236.dp,
) {
    val extra = LocalExtra.current
    val effects = LocalEffects.current
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val colorSpec: AnimationSpec<Color> = if (effects.motion) tween(700, easing = FastOutSlowInEasing) else snap()
    val c1 = animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> extra.off
            ButtonPhase.BUSY -> Brand.Amber
            ButtonPhase.ON -> Brand.Green
            ButtonPhase.ERROR -> Brand.Coral
        }, colorSpec, label = "c1",
    )
    val c2 = animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> extra.offDeep
            ButtonPhase.BUSY -> Brand.Violet
            ButtonPhase.ON -> Brand.Cyan
            ButtonPhase.ERROR -> Brand.VioletDeep
        }, colorSpec, label = "c2",
    )
    val glow = animateColorAsState(
        when (phase) {
            ButtonPhase.OFF -> Brand.Violet.copy(alpha = if (extra.dark) 0.20f else 0.13f)
            ButtonPhase.BUSY -> Brand.Amber.copy(alpha = 0.36f)
            ButtonPhase.ON -> Brand.Teal.copy(alpha = 0.46f)
            ButtonPhase.ERROR -> Brand.Coral.copy(alpha = 0.40f)
        }, colorSpec, label = "glow",
    )
    fun floatSpec(s: AnimationSpec<Float>): AnimationSpec<Float> = if (effects.motion) s else snap()
    val morph = animateFloatAsState(
        if (phase == ButtonPhase.ON) 1f else 0f,
        floatSpec(spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessLow)), label = "morph",
    )
    val busy = animateFloatAsState(if (phase == ButtonPhase.BUSY) 1f else 0f, floatSpec(tween(450)), label = "busy")
    val err = animateFloatAsState(if (phase == ButtonPhase.ERROR) 1f else 0f, floatSpec(tween(350)), label = "err")
    val trace = animateFloatAsState(
        if (phase == ButtonPhase.ON) 1f else 0f,
        floatSpec(if (phase == ButtonPhase.ON) tween(1100, easing = FastOutSlowInEasing) else tween(300)), label = "trace",
    )
    val press = animateFloatAsState(
        if (pressed) 0.93f else 1f,
        floatSpec(spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)), label = "press",
    )
    // How fast the globe turns and the busy ring sweeps, eased between phases.
    val globeSpeed = animateFloatAsState(
        when (phase) {
            ButtonPhase.BUSY -> 1.6f
            ButtonPhase.ON -> 0.45f
            ButtonPhase.ERROR -> 0f
            ButtonPhase.OFF -> 0.18f
        }, floatSpec(tween(900)), label = "globeSpeed",
    )

    // Time and the two angles, advanced by the frame clock only while it runs.
    val time = remember { mutableFloatStateOf(0f) }
    val globe = remember { mutableFloatStateOf(0f) }
    val spin = remember { mutableFloatStateOf(0f) }
    val running = effects.motion && (phase == ButtonPhase.BUSY || effects.ambient)
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var last = -1L
        while (true) {
            withFrameNanos { now ->
                if (last >= 0) {
                    val dt = ((now - last) / 1_000_000_000f).coerceAtMost(0.1f)
                    time.floatValue = (time.floatValue + dt) % 3600f
                    globe.floatValue = (globe.floatValue + dt * globeSpeed.value) % (2f * PI.toFloat())
                    spin.floatValue = (spin.floatValue + dt * 300f * (0.25f + busy.value)) % 360f
                }
                last = now
            }
        }
    }

    // One-shot moments: the burst on connecting, the shake on an error.
    val burst = remember { Animatable(1f) }
    val shake = remember { Animatable(1f) }
    var shown by remember { mutableStateOf(phase) }
    LaunchedEffect(phase) {
        val before = shown
        shown = phase
        if (before == phase) return@LaunchedEffect
        when (phase) {
            ButtonPhase.ON -> {
                Haptics.confirm(haptics)
                if (effects.motion) {
                    burst.snapTo(0f)
                    burst.animateTo(1f, tween(1100, easing = LinearEasing))
                }
            }
            ButtonPhase.ERROR -> {
                Haptics.reject(haptics)
                if (effects.motion) {
                    shake.snapTo(0f)
                    shake.animateTo(1f, tween(520, easing = LinearEasing))
                }
            }
            else -> Unit
        }
    }

    val shakeDp = 12.dp
    Box(
        modifier
            .size(size)
            .graphicsLayer {
                val p = press.value
                scaleX = p
                scaleY = p
                val s = shake.value
                translationX = if (s < 1f) sin(s * PI.toFloat() * 7f) * (1f - s) * shakeDp.toPx() else 0f
            }
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                if (phase == ButtonPhase.OFF || phase == ButtonPhase.ERROR) Haptics.toggleOn(haptics) else Haptics.toggleOff(haptics)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        val frame = remember {
            Frame(c1, c2, glow, morph, busy, err, trace, time, globe, spin, burst)
        }
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { }
                .drawWithCache {
                    val geo = Geometry(this.size.width, this.size.height)
                    onDrawBehind { drawFilm(geo, frame, effects.ambient) }
                },
        )
    }
}

// The animated values the film reads while drawing.
private class Frame(
    val c1: State<Color>,
    val c2: State<Color>,
    val glow: State<Color>,
    val morph: State<Float>,
    val busy: State<Float>,
    val err: State<Float>,
    val trace: State<Float>,
    val time: State<Float>,
    val globe: State<Float>,
    val spin: State<Float>,
    val burst: Animatable<Float, AnimationVector1D>,
)

// What depends on the size only, made once per size.
private class Geometry(w: Float, h: Float) {
    val center = Offset(w / 2f, h / 2f)
    val r = min(w, h) / 2f
    val orb = r * 0.6f
    val orbClip = Path().apply {
        addOval(Rect(center, orb))
    }
    val shield: Path = shieldPath(center, r * 0.9f)
    val shieldMeasure = PathMeasure().apply { setPath(shield, false) }
    val shieldLength = shieldMeasure.length
    val segment = Path()
    val check = Path().apply {
        val g = orb * 0.42f
        moveTo(center.x - g * 0.45f, center.y + g * 0.02f)
        lineTo(center.x - g * 0.1f, center.y + g * 0.36f)
        lineTo(center.x + g * 0.48f, center.y - g * 0.3f)
    }
    val checkMeasure = PathMeasure().apply { setPath(check, false) }
    val checkSegment = Path()
    val crack = Path().apply {
        val x = center.x + r * 0.74f
        moveTo(x - r * 0.10f, center.y - r * 0.30f)
        lineTo(x + r * 0.04f, center.y - r * 0.18f)
        lineTo(x - r * 0.06f, center.y - r * 0.06f)
        lineTo(x + r * 0.06f, center.y + r * 0.06f)
    }
}

private fun shieldPath(c: Offset, s: Float) = Path().apply {
    moveTo(c.x, c.y - s)
    cubicTo(c.x + s * 0.5f, c.y - s * 0.80f, c.x + s * 0.82f, c.y - s * 0.74f, c.x + s * 0.84f, c.y - s * 0.62f)
    lineTo(c.x + s * 0.84f, c.y - s * 0.05f)
    cubicTo(c.x + s * 0.84f, c.y + s * 0.50f, c.x + s * 0.44f, c.y + s * 0.84f, c.x, c.y + s)
    cubicTo(c.x - s * 0.44f, c.y + s * 0.84f, c.x - s * 0.84f, c.y + s * 0.50f, c.x - s * 0.84f, c.y - s * 0.05f)
    lineTo(c.x - s * 0.84f, c.y - s * 0.62f)
    cubicTo(c.x - s * 0.82f, c.y - s * 0.74f, c.x - s * 0.5f, c.y - s * 0.80f, c.x, c.y - s)
    close()
}

private const val TAU = (2 * PI).toFloat()

private fun DrawScope.drawFilm(g: Geometry, f: Frame, ambient: Boolean) {
    val c = g.center
    val r = g.r
    val c1 = f.c1.value
    val c2 = f.c2.value
    val morph = f.morph.value
    val busy = f.busy.value
    val err = f.err.value
    val t = f.time.value
    val idle = (1f - busy) * (1f - morph) * (1f - err)

    // Halo, breathing a little.
    val breathe = if (ambient) 0.5f + 0.5f * sin(t * 2.4f) else 0.5f
    val haloR = r * (1f + 0.05f * breathe * (morph + busy))
    drawCircle(Brush.radialGradient(listOf(f.glow.value, Color.Transparent), c, haloR), haloR, c)

    // Idle pulse: two rings leaving the orb, slowly.
    if (ambient && idle > 0.01f) {
        for (i in 0 until 2) {
            val p = ((t / 3.2f) + i * 0.5f) % 1f
            drawCircle(
                c2.copy(alpha = (1f - p) * 0.30f * idle),
                radius = lerp(g.orb, r * 0.98f, p), center = c,
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }

    // Busy: ripples, then the back half of the orbits.
    if (busy > 0.01f) {
        for (i in 0 until 3) {
            val p = ((t / 2.2f) + i / 3f) % 1f
            drawCircle(
                c1.copy(alpha = (1f - p) * 0.40f * busy),
                radius = lerp(g.orb, r * 0.98f, p), center = c,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
        drawOrbits(g, f, front = false)
    }

    // The track ring, the sweep while busy.
    val trackR = g.orb + 14.dp.toPx()
    val track = (1f - morph) * (1f - err * 0.6f)
    if (track > 0.01f) {
        drawCircle(c2.copy(alpha = (0.18f + 0.2f * busy) * track), trackR, c, style = Stroke(width = 3.dp.toPx()))
    }
    if (busy > 0.01f) {
        rotate(f.spin.value, c) {
            drawArc(
                brush = Brush.sweepGradient(listOf(Color.Transparent, c1.copy(alpha = busy)), c),
                startAngle = 0f, sweepAngle = 300f, useCenter = false,
                topLeft = Offset(c.x - trackR, c.y - trackR), size = Size(trackR * 2, trackR * 2),
                style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
            )
        }
    }

    // Shield: traced on connecting, shimmering while connected, broken on an error.
    drawShield(g, f, morph, err, t, ambient)

    // The orb, its globe, its sheen.
    drawCircle(
        Brush.linearGradient(listOf(c1, c2), Offset(c.x - g.orb, c.y - g.orb), Offset(c.x + g.orb, c.y + g.orb)),
        radius = g.orb, center = c,
    )
    clipPath(g.orbClip) { drawGlobe(g, f.globe.value, 0.16f + 0.08f * morph) }
    drawCircle(
        Brush.radialGradient(
            listOf(Color.White.copy(alpha = 0.30f), Color.Transparent),
            Offset(c.x - g.orb * 0.35f, c.y - g.orb * 0.45f), g.orb * 0.9f,
        ),
        radius = g.orb, center = c,
    )
    drawCircle(Color.White.copy(alpha = 0.22f), g.orb, c, style = Stroke(width = 1.dp.toPx()))

    if (busy > 0.01f) drawOrbits(g, f, front = true)

    drawGlyph(g, morph, busy, err, f.spin.value)

    // The burst when the VPN connects.
    val b = f.burst.value
    if (b < 1f) {
        val ease = 1f - (1f - b) * (1f - b) * (1f - b)
        drawCircle(
            Brand.Green.copy(alpha = (1f - b) * 0.55f),
            radius = lerp(g.orb, r * 1.02f, ease), center = c,
            style = Stroke(width = lerp(6.dp.toPx(), 1.dp.toPx(), ease)),
        )
        val n = 16
        for (i in 0 until n) {
            val a = i * TAU / n + (i % 3) * 0.13f
            val reach = lerp(g.orb * 1.02f, r * (0.92f + (i % 4) * 0.035f), ease)
            val pc = Offset(c.x + cos(a) * reach, c.y + sin(a) * reach)
            val color = if (i % 2 == 0) Brand.Cyan else Brand.Green
            drawCircle(color.copy(alpha = (1f - b)), radius = lerp(3.5.dp.toPx(), 1.dp.toPx(), ease), center = pc)
        }
    }
}

// Two tilted orbits with a satellite each; the half behind the orb is drawn
// before it, the half in front after it.
private fun DrawScope.drawOrbits(g: Geometry, f: Frame, front: Boolean) {
    val c = g.center
    val busy = f.busy.value
    val rx = g.r * 0.86f
    val ry = g.r * 0.28f
    val tilts = floatArrayOf(28f, -34f)
    val base = f.spin.value / 360f * TAU
    for ((k, tilt) in tilts.withIndex()) {
        rotate(tilt, c) {
            if (!front) {
                drawOval(
                    Color.White.copy(alpha = 0.16f * busy),
                    topLeft = Offset(c.x - rx, c.y - ry), size = Size(rx * 2, ry * 2),
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            val theta0 = base * (1.1f + 0.3f * k) + k * PI.toFloat()
            for (j in 0 until 7) {
                val th = theta0 - j * 0.10f
                val behind = sin(th) < 0f
                if (behind == front) continue
                val p = Offset(c.x + cos(th) * rx, c.y + sin(th) * ry)
                val fade = (1f - j / 7f)
                val color = if (k == 0) Brand.Cyan else Brand.Amber
                drawCircle(color.copy(alpha = busy * fade * (if (behind) 0.45f else 1f)), radius = (3.2f - j * 0.35f).dp.toPx(), center = p)
            }
        }
    }
}

// A wireframe globe turning on its axis: meridians as ellipses whose width
// follows the angle, parallels as flat ellipses.
private fun DrawScope.drawGlobe(g: Geometry, angle: Float, alpha: Float) {
    val c = g.center
    val rad = g.orb * 0.92f
    val line = Stroke(width = 1.dp.toPx())
    val white = Color.White
    for (k in 0 until 6) {
        val a = angle + k * PI.toFloat() / 6f
        val w = rad * abs(cos(a))
        // Lines on the far side are fainter.
        val near = if (sin(a) >= 0f) 1f else 0.45f
        drawOval(white.copy(alpha = alpha * near), Offset(c.x - w, c.y - rad), Size(w * 2f, rad * 2f), style = line)
    }
    for (lat in floatArrayOf(-0.6f, -0.3f, 0f, 0.3f, 0.6f)) {
        val y = c.y + rad * lat
        val w = rad * sqrt(1f - lat * lat)
        val h = w * 0.16f
        drawOval(white.copy(alpha = alpha * 0.8f), Offset(c.x - w, y - h), Size(w * 2f, h * 2f), style = line)
    }
}

private fun DrawScope.drawShield(g: Geometry, f: Frame, morph: Float, err: Float, t: Float, ambient: Boolean) {
    val trace = f.trace.value
    val stroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
    if (trace > 0.01f) {
        val color = Brand.Green.copy(alpha = 0.85f * morph.coerceIn(0f, 1f))
        if (trace >= 0.999f) {
            drawPath(g.shield, color, style = stroke)
            drawPath(g.shield, Brand.Teal.copy(alpha = 0.10f * morph.coerceIn(0f, 1f)))
            if (ambient) {
                // A light running round the shield.
                val len = g.shieldLength
                val start = ((t / 3f) % 1f) * len
                g.segment.reset()
                g.shieldMeasure.getSegment(start, (start + len * 0.12f).coerceAtMost(len), g.segment, true)
                drawPath(g.segment, Color.White.copy(alpha = 0.7f * morph.coerceIn(0f, 1f)), style = stroke)
            }
        } else {
            g.segment.reset()
            g.shieldMeasure.getSegment(0f, g.shieldLength * trace, g.segment, true)
            drawPath(g.segment, color, style = stroke)
        }
    }
    if (err > 0.01f) {
        val color = Brand.Coral.copy(alpha = 0.8f * err)
        val len = g.shieldLength
        g.segment.reset()
        g.shieldMeasure.getSegment(0f, len * 0.08f, g.segment, true)
        drawPath(g.segment, color, style = stroke)
        g.segment.reset()
        g.shieldMeasure.getSegment(len * 0.22f, len, g.segment, true)
        drawPath(g.segment, color, style = stroke)
        drawPath(g.crack, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

// Power glyph → spinning arc → ring with a check; a cross on an error.
private fun DrawScope.drawGlyph(g: Geometry, morph: Float, busy: Float, err: Float, spin: Float) {
    val c = g.center
    val r = g.orb * 0.42f
    val stroke = Stroke(width = r * 0.16f, cap = StrokeCap.Round)
    val white = Color.White
    val m = morph.coerceIn(0f, 1f)
    val arcAlpha = 1f - err
    if (arcAlpha > 0.01f) {
        val gap = lerp(70f, 0f, m)
        rotate(busy * spin * 1.4f, c) {
            drawArc(
                white.copy(alpha = arcAlpha), startAngle = -90f + gap / 2f, sweepAngle = 360f - gap, useCenter = false,
                topLeft = Offset(c.x - r, c.y - r), size = Size(2 * r, 2 * r), style = stroke,
            )
        }
    }
    val bar = (1f - m) * (1f - busy) * (1f - err)
    if (bar > 0.01f) {
        drawLine(
            white.copy(alpha = bar),
            Offset(c.x, c.y - r * 1.15f),
            Offset(c.x, c.y - r * 1.15f + r * 1.05f * bar),
            strokeWidth = stroke.width, cap = StrokeCap.Round,
        )
    }
    if (m > 0.01f) {
        g.checkSegment.reset()
        g.checkMeasure.getSegment(0f, g.checkMeasure.length * m, g.checkSegment, true)
        drawPath(g.checkSegment, white, style = stroke)
    }
    if (err > 0.01f) {
        val d = r * 0.55f * err
        drawLine(white.copy(alpha = err), Offset(c.x - d, c.y - d), Offset(c.x + d, c.y + d), stroke.width, StrokeCap.Round)
        drawLine(white.copy(alpha = err), Offset(c.x + d, c.y - d), Offset(c.x - d, c.y + d), stroke.width, StrokeCap.Round)
    }
}
