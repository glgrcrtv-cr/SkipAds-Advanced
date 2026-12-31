package com.vindroid.skipads.service

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.core.graphics.ColorUtils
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

    /**
     * @param effect "fold" (snapshot folds up), "blur" (snapshot blurred, or blur-behind),
     *               "shimmer" (loading skeleton), "fade" (soft breathing tint), anything else = plain fill.
     */
    fun show(rect: Rect, color: Int, snapshot: Bitmap?, effect: String = "fold") {
        hideNow()
        val layout = FrameLayout(service).apply { setBackgroundColor(color) }
        var img: ImageView? = null
        var blurBehind = false
        when (effect) {
            "shimmer" -> layout.addView(ShimmerView(service, color), FrameLayout.LayoutParams(rect.width(), rect.height()))
            "fade" -> layout.addView(PulseView(service, color), FrameLayout.LayoutParams(rect.width(), rect.height()))
            "blur" -> if (snapshot == null && Build.VERSION.SDK_INT >= 31 && wm.isCrossWindowBlurEnabled) {
                // No snapshot: let the compositor blur whatever is behind the window.
                blurBehind = true
                layout.setBackgroundColor(0x1AFFFFFF)
            }
        }
        val useSnapshot = snapshot != null && (effect == "fold" || effect == "blur")
        if (useSnapshot && snapshot != null) {
            img = ImageView(service).apply {
                setImageBitmap(snapshot)
                scaleType = ImageView.ScaleType.FIT_XY
                pivotX = rect.width() / 2f
                pivotY = 0f
            }
            layout.addView(img, FrameLayout.LayoutParams(rect.width(), rect.height()))
            if (effect == "blur" && Build.VERSION.SDK_INT >= 31) {
                val target = img
                ValueAnimator.ofFloat(0.5f, 40f).apply {
                    duration = 220L
                    addUpdateListener {
                        val r = it.animatedValue as Float
                        target.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
                    }
                    start()
                }
            }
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
            if (blurBehind && Build.VERSION.SDK_INT >= 31) {
                flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                blurBehindRadius = 35
            }
        }
        if (runCatching { wm.addView(layout, lp) }.isSuccess) {
            root = layout
            image = img
            params = lp
            // With a snapshot the overlay is identical to the ad, so it appears at once; without it
            // the plain fill fades in.
            if (!useSnapshot) layout.animate().alpha(1f).setDuration(if (effect == "fade") 250L else 80L).start()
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


/** Loading-skeleton look (avatar, text lines, media block) with a light sweep running over it. */
private class ShimmerView(context: Context, private val base: Int) : View(context) {
    private val block = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweep = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val rect = RectF()
    private var phase = -0.5f
    private val animator = ValueAnimator.ofFloat(-0.5f, 1.5f).apply {
        duration = 1200L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        val light = ColorUtils.calculateLuminance(base) > 0.5
        block.color = if (light) ColorUtils.blendARGB(base, Color.BLACK, 0.07f) else ColorUtils.blendARGB(base, Color.WHITE, 0.10f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = resources.displayMetrics.density
        val pad = 16f * d
        canvas.drawCircle(pad + 20f * d, pad + 20f * d, 20f * d, block)
        rect.set(pad + 52f * d, pad + 8f * d, pad + 52f * d + w * 0.45f, pad + 20f * d)
        canvas.drawRoundRect(rect, 6f * d, 6f * d, block)
        rect.set(pad + 52f * d, pad + 26f * d, pad + 52f * d + w * 0.3f, pad + 36f * d)
        canvas.drawRoundRect(rect, 6f * d, 6f * d, block)
        rect.set(pad, pad + 56f * d, w - pad, (h - pad).coerceAtLeast(pad + 80f * d))
        canvas.drawRoundRect(rect, 12f * d, 12f * d, block)

        if (sweep.shader == null) {
            sweep.shader = LinearGradient(
                0f, 0f, w * 0.5f, 0f,
                intArrayOf(0x00FFFFFF, 0x40FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        matrix.setTranslate(w * phase, 0f)
        sweep.shader.setLocalMatrix(matrix)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 16f * d, 16f * d, sweep)
    }
}

/** Soft "breathing": a faint tint that slowly brightens and dims over the fill. */
private class PulseView(context: Context, base: Int) : View(context) {
    private val tint = if (ColorUtils.calculateLuminance(base) > 0.5) Color.BLACK else Color.WHITE
    private var level = 0f
    private val animator = ValueAnimator.ofFloat(0f, 0.10f).apply {
        duration = 900L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener {
            level = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(ColorUtils.setAlphaComponent(tint, (level * 255).toInt()))
    }
}
