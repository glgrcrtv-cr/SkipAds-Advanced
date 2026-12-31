package com.vindroid.skipads.service

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Touch-through overlay (accessibility window: no extra permission) that makes an ad look like it
 * folds away. Two layers, both the size of the ad card:
 *  - a fill in the feed's background colour that hides the real ad,
 *  - a snapshot of the ad on top that folds upward (scaleY to 0, pinned at its top edge).
 * The window itself can move up with the scroll. Call every method on the main thread.
 */
class AdCover(private val service: AccessibilityService) {
    private var root: FrameLayout? = null
    private var image: ImageView? = null
    private var params: WindowManager.LayoutParams? = null
    private var slide: ValueAnimator? = null

    private val wm: WindowManager
        get() = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    fun show(rect: Rect, color: Int, snapshot: Bitmap?) {
        hideNow()
        val layout = FrameLayout(service).apply { setBackgroundColor(color) }
        var img: ImageView? = null
        if (snapshot != null) {
            img = ImageView(service).apply {
                setImageBitmap(snapshot)
                scaleType = ImageView.ScaleType.FIT_XY
                pivotX = rect.width() / 2f
                pivotY = 0f
            }
            layout.addView(img, FrameLayout.LayoutParams(rect.width(), rect.height()))
        } else {
            layout.alpha = 0f
        }
        val lp = WindowManager.LayoutParams(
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
        if (runCatching { wm.addView(layout, lp) }.isSuccess) {
            root = layout
            image = img
            params = lp
            // With a snapshot the overlay is identical to the ad, so it appears at once; without it
            // the plain fill fades in.
            if (snapshot == null) layout.animate().alpha(1f).setDuration(80L).start()
        }
    }

    /** The ad snapshot folds upward and fades a little; the fill stays to hide the real ad. */
    fun fold(durationMs: Long) {
        val img = image ?: return
        img.animate().cancel()
        img.animate()
            .scaleY(0f)
            .alpha(0.35f)
            .setDuration(durationMs)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .start()
    }

    /** Moves the whole overlay up with the scrolling content, then removes it. */
    fun slideUpAndHide(distancePx: Float, durationMs: Long) {
        val lp = params ?: return
        val r = root ?: return
        val startY = lp.y
        slide?.cancel()
        slide = ValueAnimator.ofFloat(0f, distancePx).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener {
                lp.y = startY - (it.animatedValue as Float).toInt()
                runCatching { wm.updateViewLayout(r, lp) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    hideNow()
                }
            })
            start()
        }
    }

    fun fadeOut(durationMs: Long = 150L) {
        val r = root ?: return
        r.animate().cancel()
        r.animate().alpha(0f).setDuration(durationMs).withEndAction { hideNow() }.start()
    }

    fun hideNow() {
        slide?.cancel()
        slide = null
        val r = root ?: return
        root = null
        image = null
        params = null
        r.animate().cancel()
        runCatching { wm.removeView(r) }
    }
}
