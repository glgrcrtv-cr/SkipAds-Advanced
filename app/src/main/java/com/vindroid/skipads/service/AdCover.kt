package com.vindroid.skipads.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator

/**
 * Touch-through panel drawn over an ad card (accessibility overlay: no extra permission).
 * It hides the menu flicker of the tap sequence and, together with the exact scroll, makes the ad
 * look like it vanished. Call every method on the main thread.
 */
class AdCover(private val service: AccessibilityService) {
    private var view: View? = null

    private val wm: WindowManager
        get() = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    fun show(rect: Rect, color: Int) {
        hideNow()
        val v = View(service).apply {
            setBackgroundColor(color)
            alpha = 0f
        }
        val params = WindowManager.LayoutParams(
            rect.width(),
            rect.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }
        if (runCatching { wm.addView(v, params) }.isSuccess) {
            view = v
            v.animate().alpha(1f).setDuration(80L).start()
        }
    }

    /** Moves the panel up with the content while the exact scroll runs, then removes it. */
    fun slideUpAndHide(distancePx: Float, durationMs: Long) {
        val v = view ?: return
        v.animate().cancel()
        v.animate()
            .translationY(-distancePx)
            .setDuration(durationMs)
            .setInterpolator(LinearInterpolator())
            .withEndAction { hideNow() }
            .start()
    }

    fun fadeOut(durationMs: Long = 150L) {
        val v = view ?: return
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(durationMs).withEndAction { hideNow() }.start()
    }

    fun hideNow() {
        val v = view ?: return
        view = null
        v.animate().cancel()
        runCatching { wm.removeView(v) }
    }
}
