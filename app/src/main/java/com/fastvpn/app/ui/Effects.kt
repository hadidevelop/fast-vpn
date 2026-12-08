package com.fastvpn.app.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

// How much motion and decoration the phone gets.
//  FULL: drifting background, ambient loops, particles.
//  LITE: low-end phones (little memory, 32-bit only, a low-RAM device):
//        a static background and the essential motion only (springs on
//        tap, page pushes, state morphs); nothing loops while idle.
//  OFF:  the system's "Remove animations" (animator duration scale 0):
//        no decorative motion at all.
enum class EffectsLevel { FULL, LITE, OFF }

@Immutable
data class Effects(val level: EffectsLevel) {
    // Any motion at all (page transitions, springs, morphs).
    val motion: Boolean get() = level != EffectsLevel.OFF

    // Loops that run while nothing happens, and particles.
    val ambient: Boolean get() = level == EffectsLevel.FULL
}

val LocalEffects = staticCompositionLocalOf { Effects(EffectsLevel.FULL) }

object DeviceEffects {
    // 4.5 GiB: phones such as a Galaxy A04s (3 or 4 GB, Exynos 850) fall
    // below it and get the light effects.
    private const val LOW_MEMORY_BYTES = 4_500L * 1024 * 1024

    @Volatile
    private var hardware: EffectsLevel? = null

    fun detect(context: Context): EffectsLevel {
        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        if (scale == 0f) return EffectsLevel.OFF
        return hardware ?: hardwareLevel(context).also { hardware = it }
    }

    // What the phone itself can take; it does not change while the app runs.
    private fun hardwareLevel(context: Context): EffectsLevel {
        val am = context.getSystemService(ActivityManager::class.java) ?: return EffectsLevel.LITE
        if (am.isLowRamDevice) return EffectsLevel.LITE
        if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) return EffectsLevel.LITE
        val mem = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(mem) }
        if (mem.totalMem in 1 until LOW_MEMORY_BYTES) return EffectsLevel.LITE
        return EffectsLevel.FULL
    }
}

// Haptics for the key moments, named for what happened.
object Haptics {
    fun tick(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.SegmentTick)
    fun toggleOn(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.ToggleOn)
    fun toggleOff(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.ToggleOff)
    fun confirm(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.Confirm)
    fun reject(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.Reject)
    fun press(h: HapticFeedback) = h.performHapticFeedback(HapticFeedbackType.VirtualKey)
}
