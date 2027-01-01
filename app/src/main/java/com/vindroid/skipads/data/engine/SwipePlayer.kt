package com.vindroid.skipads.data.engine

import android.view.MotionEvent

/**
 * The timing of one synthetic drag, shared by the Shizuku injector and the emulator lab so the
 * lab measures exactly what runs on the phone.
 *
 * With [holdMs] >= 0 the finger rests on the end point before lifting, which leaves the list with
 * no release velocity. With a negative value it lifts at once (a fling).
 */
object SwipePlayer {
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
        if (holdMs >= 0L) {
            sleep(holdMs)
        }
        return inject(MotionEvent.ACTION_UP, endX, endY)
    }
}
