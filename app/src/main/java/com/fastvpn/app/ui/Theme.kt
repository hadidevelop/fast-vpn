package com.fastvpn.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fastvpn.app.R
import com.fastvpn.app.ThemeMode

val Vazirmatn = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.Normal),
    Font(R.font.vazirmatn_medium, FontWeight.Medium),
    Font(R.font.vazirmatn_bold, FontWeight.Bold),
)

object Brand {
    val Violet = Color(0xFF7C5CFF)
    val VioletDeep = Color(0xFF4B2FD6)
    val Cyan = Color(0xFF22D3EE)
    val Teal = Color(0xFF14C79A)
    val Green = Color(0xFF2BD4A0)
    val Amber = Color(0xFFFFB547)
    val Coral = Color(0xFFFF6B7A)
    val Night = Color(0xFF0A0920)
    val NightHigh = Color(0xFF16133A)
}

@Immutable
data class Extra(
    val bgTop: Color,
    val bgBottom: Color,
    val card: Color,
    val cardBorder: Color,
    val off: Color,
    val offDeep: Color,
    val muted: Color,
    val dark: Boolean,
)

val LocalExtra = staticCompositionLocalOf {
    Extra(Brand.Night, Brand.NightHigh, Color(0x14FFFFFF), Color(0x1FFFFFFF), Color(0xFF3B3A63), Color(0xFF24224A), Color(0xFF9C9AC4), true)
}

private val DarkScheme = darkColorScheme(
    primary = Brand.Violet,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF2C2370),
    onPrimaryContainer = Color(0xFFE5DEFF),
    secondary = Brand.Cyan,
    onSecondary = Color(0xFF00222A),
    tertiary = Brand.Green,
    background = Brand.Night,
    onBackground = Color(0xFFF1F0FF),
    surface = Color(0xFF13112E),
    onSurface = Color(0xFFF1F0FF),
    surfaceVariant = Color(0xFF221F4A),
    onSurfaceVariant = Color(0xFFB9B6E0),
    surfaceContainerLow = Color(0xFF15132F),
    surfaceContainer = Color(0xFF1A1838),
    surfaceContainerHigh = Color(0xFF211E44),
    outline = Color(0xFF4A4775),
    outlineVariant = Color(0xFF2D2A55),
    error = Brand.Coral,
    errorContainer = Color(0xFF4A1A24),
    onErrorContainer = Color(0xFFFFD9DD),
)

private val LightScheme = lightColorScheme(
    primary = Brand.VioletDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6E0FF),
    onPrimaryContainer = Color(0xFF1D1065),
    secondary = Color(0xFF0891B2),
    onSecondary = Color.White,
    tertiary = Color(0xFF0E9F77),
    background = Color(0xFFF6F5FF),
    onBackground = Color(0xFF15132B),
    surface = Color.White,
    onSurface = Color(0xFF15132B),
    surfaceVariant = Color(0xFFEDEBFA),
    onSurfaceVariant = Color(0xFF55527A),
    surfaceContainerLow = Color(0xFFF9F8FF),
    surfaceContainer = Color(0xFFF2F0FD),
    surfaceContainerHigh = Color(0xFFEAE7FA),
    outline = Color(0xFFBDB9DE),
    outlineVariant = Color(0xFFDCD9F0),
    error = Color(0xFFD93A4E),
    errorContainer = Color(0xFFFFE1E4),
    onErrorContainer = Color(0xFF5C0F1A),
)

// Built once: FastTheme recomposes with every settings change.
private val AppTypography by lazy { typography() }

private fun typography(): Typography {
    val base = Typography()
    fun TextStyle.v() = copy(fontFamily = Vazirmatn)
    return Typography(
        displayLarge = base.displayLarge.v(),
        displayMedium = base.displayMedium.v().copy(fontWeight = FontWeight.Bold),
        displaySmall = base.displaySmall.v().copy(fontWeight = FontWeight.Bold),
        headlineLarge = base.headlineLarge.v().copy(fontWeight = FontWeight.Bold),
        headlineMedium = base.headlineMedium.v().copy(fontWeight = FontWeight.Bold),
        headlineSmall = base.headlineSmall.v().copy(fontWeight = FontWeight.Bold),
        titleLarge = base.titleLarge.v().copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.v().copy(fontWeight = FontWeight.Medium),
        titleSmall = base.titleSmall.v().copy(fontWeight = FontWeight.Medium),
        bodyLarge = base.bodyLarge.v().copy(lineHeight = 28.sp),
        bodyMedium = base.bodyMedium.v().copy(lineHeight = 24.sp),
        bodySmall = base.bodySmall.v().copy(lineHeight = 20.sp),
        labelLarge = base.labelLarge.v().copy(fontWeight = FontWeight.Medium),
        labelMedium = base.labelMedium.v(),
        labelSmall = base.labelSmall.v(),
    )
}

// AMOLED: the dark theme on pure black, which OLED screens leave unlit.
private val AmoledScheme = DarkScheme.copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF07070D),
    surfaceContainer = Color(0xFF0C0B16),
    surfaceContainerHigh = Color(0xFF13121F),
    surfaceVariant = Color(0xFF15142A),
)

@Composable
fun FastTheme(mode: ThemeMode, amoled: Boolean = false, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val black = dark && amoled
    val extra = if (black) {
        Extra(Color.Black, Color.Black, Color(0x0FFFFFFF), Color(0x1AFFFFFF), Color(0xFF2E2C52), Color(0xFF1A1838), Color(0xFF9C9AC4), true)
    } else if (dark) {
        Extra(Brand.Night, Color(0xFF1A1446), Color(0x12FFFFFF), Color(0x1CFFFFFF), Color(0xFF3D3A6B), Color(0xFF22204A), Color(0xFF9C9AC4), true)
    } else {
        Extra(Color(0xFFF7F6FF), Color(0xFFE6E1FF), Color(0xFFFFFFFF), Color(0x14000000), Color(0xFFB9B5DA), Color(0xFF8E89BE), Color(0xFF6E6A93), false)
    }
    MaterialTheme(
        colorScheme = when {
            black -> AmoledScheme
            dark -> DarkScheme
            else -> LightScheme
        },
        typography = AppTypography,
        shapes = Shapes(
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(26.dp),
            extraLarge = RoundedCornerShape(32.dp),
        ),
    ) {
        CompositionLocalProvider(LocalExtra provides extra, content = content)
    }
}
