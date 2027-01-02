package com.vindroid.skipads.data.engine

import android.view.MotionEvent

/**
 * The timing of one synthetic drag, shared by the Shizuku injector and the emulator lab so the
 * lab measures exactly what runs on the phone.
 *
 * With [holdMs] >= 0 the finger rests on the end point before lifting, sending stationary MOVE
 * events the whole time. A silent pause does not work: the velocity is computed from the last
 * MOVE samples and the UP event is ignored, so the list still flings. Negative lifts at once.
 */
object SwipePlayer {
    private const val HOLD_SAMPLE_MS = 10L

    /** Measured in the scroll lab: 0 px error in 35 of 35 runs, 60 to 1100 px (see INTENTOS.md). */
    const val EXACT_DURATION_MS = 250L
    const val EXACT_HOLD_MS = 120L
    const val EXACT_STEPS = 10

    fun play(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        steps: Int,
        holdMs: Long,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        inject: (action: Int, x: Float, y: Float) -> Boolean
    ): Boolean {
        val stepDelay = (durationMs / steps).coerceAtLeast(1L)
        if (!inject(MotionEvent.ACTION_DOWN, startX, startY)) return false
        for (step in 1..steps) {
            sleep(stepDelay)
            val p = step.toFloat() / steps
            inject(MotionEvent.ACTION_MOVE, startX + (endX - startX) * p, startY + (endY - startY) * p)
        }
        var held = 0L
        while (held < holdMs) {
            sleep(HOLD_SAMPLE_MS)
            held += HOLD_SAMPLE_MS
            inject(MotionEvent.ACTION_MOVE, endX, endY)
        }
        return inject(MotionEvent.ACTION_UP, endX, endY)
    }
}
