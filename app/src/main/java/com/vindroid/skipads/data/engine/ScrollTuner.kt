package com.vindroid.skipads.data.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Trial-and-error loop for the exact-scroll gesture, run on the phone. After every scroll the
 * service measures how far the item after the ad ended up from the top of the list (error in px:
 * positive = ad still visible, negative = scrolled too far). Every few exact scrolls the gesture
 * gets faster; a miss slows it down and corrects the distance. The profile is kept per app.
 */
object ScrollTuner {
    const val TOLERANCE_PX = 20
    private const val SPEED_UP_AFTER = 2
    private const val MIN_MS_PER_100PX = 6
    private const val MAX_MS_PER_100PX = 60
    private const val MIN_DURATION_MS = 30
    private const val MAX_DURATION_MS = 160
    private const val MAX_HOLD_MS = 80
    private const val MAX_BIAS_PX = 150

    data class Profile(
        val msPer100px: Int = 24,
        val minDurationMs: Int = 60,
        val holdMs: Int = 30,
        val biasPx: Int = 0,
        val streak: Int = 0,
        val runs: Int = 0
    ) {
        fun encode() = "$msPer100px,$minDurationMs,$holdMs,$biasPx,$streak,$runs"

        companion object {
            fun decode(raw: String?): Profile? {
                val p = raw?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: return null
                if (p.size != 6) return null
                return Profile(p[0], p[1], p[2], p[3], p[4], p[5])
            }
        }
    }

    fun duration(profile: Profile, distancePx: Float): Long =
        (distancePx * profile.msPer100px / 100f).roundToInt()
            .coerceAtLeast(profile.minDurationMs)
            .coerceIn(MIN_DURATION_MS, 380)
            .toLong()

    fun update(profile: Profile, errorPx: Int): Profile {
        val runs = profile.runs + 1
        if (abs(errorPx) <= TOLERANCE_PX) {
            val streak = profile.streak + 1
            if (streak < SPEED_UP_AFTER) return profile.copy(streak = streak, runs = runs)
            return profile.copy(
                msPer100px = (profile.msPer100px * 0.8f).roundToInt().coerceAtLeast(MIN_MS_PER_100PX),
                minDurationMs = (profile.minDurationMs * 0.85f).roundToInt().coerceAtLeast(MIN_DURATION_MS),
                holdMs = (profile.holdMs - 10).coerceAtLeast(0),
                streak = 0,
                runs = runs
            )
        }
        return profile.copy(
            msPer100px = (profile.msPer100px * 1.25f + 1).roundToInt().coerceAtMost(MAX_MS_PER_100PX),
            minDurationMs = (profile.minDurationMs * 1.2f).roundToInt().coerceAtMost(MAX_DURATION_MS),
            holdMs = (profile.holdMs + 20).coerceAtMost(MAX_HOLD_MS),
            biasPx = (profile.biasPx + errorPx * 0.5f).roundToInt().coerceIn(-MAX_BIAS_PX, MAX_BIAS_PX),
            streak = 0,
            runs = runs
        )
    }
}
