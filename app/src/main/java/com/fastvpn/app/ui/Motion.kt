package com.fastvpn.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// The app's springs, iOS-like: critically damped pushes, a little bounce on
// things that pop.
object Motion {
    // Durations (ms): quick feedback, a state change, a larger move.
    const val SHORT = 150
    const val MEDIUM = 250
    const val LONG = 350

    // Material's emphasized curves: things arrive decelerating and leave
    // accelerating, so a change reads as one motion.
    val decelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val accelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    fun <T> enter(ms: Int = MEDIUM) = tween<T>(ms, easing = decelerate)
    fun <T> exit(ms: Int = SHORT) = tween<T>(ms, easing = accelerate)
    fun <T> change(ms: Int = MEDIUM) = tween<T>(ms, easing = emphasized)

    val push = spring(dampingRatio = 1f, stiffness = 420f, visibilityThreshold = IntOffset(1, 1))
    val pop = spring<Float>(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)
    val settle = spring<Float>(dampingRatio = 0.85f, stiffness = Spring.StiffnessLow)
    val digit = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium, visibilityThreshold = IntOffset(1, 1))
}

// A number that rolls: each digit that changes slides out as the new one
// slides in, like iOS's numeric text. Digits are keyed from the end, so the
// last digits and the unit keep their places as the number grows. Runs of
// other characters stay whole (Persian letters must not be split). Always
// laid out left to right, as numbers read.
@Composable
fun RollingText(text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    if (!LocalEffects.current.motion) {
        Text(text, style = style, color = color, maxLines = 1, modifier = modifier)
        return
    }
    val tokens = remember(text) { tokenize(text) }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            tokens.forEachIndexed { i, tok ->
                key(tokens.size - i) {
                    if (tok.length == 1 && tok[0].isDigit()) {
                        AnimatedContent(
                            targetState = tok[0],
                            transitionSpec = {
                                val up = targetState > initialState
                                (slideInVertically(Motion.digit) { h -> if (up) h / 2 else -h / 2 } + fadeIn(tween(160))) togetherWith
                                    (slideOutVertically(Motion.digit) { h -> if (up) -h / 2 else h / 2 } + fadeOut(tween(120))) using
                                    SizeTransform(clip = false)
                            },
                            label = "digit",
                        ) { c -> Text(c.toString(), style = style, color = color, maxLines = 1) }
                    } else {
                        Text(tok, style = style, color = color, maxLines = 1)
                    }
                }
            }
        }
    }
}

// Each digit alone, every other run whole.
private fun tokenize(s: String): List<String> {
    val out = ArrayList<String>()
    val run = StringBuilder()
    for (ch in s) {
        if (ch.isDigit()) {
            if (run.isNotEmpty()) {
                out.add(run.toString())
                run.setLength(0)
            }
            out.add(ch.toString())
        } else {
            run.append(ch)
        }
    }
    if (run.isNotEmpty()) out.add(run.toString())
    return out
}

// Remembers which list items have already appeared, so an item scrolled
// back into view does not play its entrance again.
class AppearState {
    internal val seen = HashSet<Any>()
}

@Composable
fun rememberAppearState(): AppearState = remember { AppearState() }

// An item that rises and fades in the first time it is shown; the first
// screenful staggers.
@Composable
fun Appear(state: AppearState, key: Any, index: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val effects = LocalEffects.current
    val first = remember(key) { effects.motion && state.seen.add(key) }
    val progress = remember(key) { Animatable(if (first) 0f else 1f) }
    if (first) {
        LaunchedEffect(key) {
            if (index < STAGGERED) delay(index * STAGGER_MS)
            progress.animateTo(1f, Motion.settle)
        }
    }
    Box(
        modifier.graphicsLayer {
            val p = progress.value
            alpha = p.coerceIn(0f, 1f)
            translationY = (1f - p) * 22.dp.toPx()
            val s = 0.96f + 0.04f * p
            scaleX = s
            scaleY = s
        },
    ) { content() }
}

private const val STAGGERED = 10
private const val STAGGER_MS = 32L
