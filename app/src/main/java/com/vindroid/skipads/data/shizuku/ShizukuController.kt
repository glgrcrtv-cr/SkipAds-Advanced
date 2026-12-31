package com.vindroid.skipads.data.shizuku

import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.vindroid.skipads.data.model.ShizukuState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Real Shizuku Binder integration for low-latency input injection.
 * Uses IInputManager.injectInputEvent over ShizukuBinderWrapper when Shizuku is running
 * and authorized — avoiding slow shell/rish subprocess spawning.
 * Gracefully reports UNAVAILABLE/PERMISSION_REQUIRED so the app falls back to AccessibilityService.
 */
object ShizukuController {
    private const val TAG = "SkipAds.Shizuku"
    private const val REQUEST_CODE_SHIZUKU = 4401
    private const val INJECT_MODE_ASYNC = 0

    private val _state = MutableStateFlow(ShizukuState.UNAVAILABLE)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val _shizukuUid = MutableStateFlow<Int?>(null)
    val shizukuUid: StateFlow<Int?> = _shizukuUid.asStateFlow()

    @Volatile
    private var cachedInputManager: Any? = null

    @Volatile
    private var cachedInjectMethod: Method? = null

    private var listenersRegistered = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        cachedInputManager = null
        cachedInjectMethod = null
        _shizukuUid.value = null
        _state.value = ShizukuState.UNAVAILABLE
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                _state.value = ShizukuState.READY
                _shizukuUid.value = runCatching { Shizuku.getUid() }.getOrNull()
            } else {
                _state.value = ShizukuState.PERMISSION_REQUIRED
            }
        }
    }

    fun registerListeners() {
        if (listenersRegistered) return
        listenersRegistered = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }.onFailure {
            Log.w(TAG, "Unable to attach Shizuku listeners: ${it.message}")
        }
        refreshState()
    }

    fun unregisterListeners() {
        if (!listenersRegistered) return
        listenersRegistered = false
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        }
    }

    fun refreshState(): ShizukuState {
        val next = runCatching {
            if (!Shizuku.pingBinder()) {
                _shizukuUid.value = null
                ShizukuState.UNAVAILABLE
            } else if (Shizuku.isPreV11()) {
                ShizukuState.UNAVAILABLE
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                _shizukuUid.value = runCatching { Shizuku.getUid() }.getOrNull()
                ShizukuState.READY
            } else {
                _shizukuUid.value = runCatching { Shizuku.getUid() }.getOrNull()
                ShizukuState.PERMISSION_REQUIRED
            }
        }.getOrElse {
            _shizukuUid.value = null
            ShizukuState.UNAVAILABLE
        }
        _state.value = next
        return next
    }

    fun requestPermission() {
        runCatching {
            if (!Shizuku.pingBinder()) {
                _state.value = ShizukuState.UNAVAILABLE
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                _state.value = ShizukuState.READY
                return
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
        }.onFailure {
            Log.w(TAG, "Shizuku permission request failed: ${it.message}")
            _state.value = ShizukuState.UNAVAILABLE
        }
    }

    fun isReady(): Boolean = _state.value == ShizukuState.READY && runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /**
     * Injects a single tap using Shizuku Binder IInputManager if authorized.
     * Validates finite screen coordinates to prevent malformed events.
     */
    fun injectTap(x: Float, y: Float, holdMs: Long = 35L): Boolean {
        if (!isReady() || !x.isFinite() || !y.isFinite() || x < 0f || y < 0f) return false
        val safeHold = holdMs.coerceIn(10L, 180L)
        return runCatching {
            val (manager, method) = resolveInputManager() ?: return false
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + safeHold, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try {
                val okDown = method.invoke(manager, down, INJECT_MODE_ASYNC) as? Boolean ?: false
                val okUp = method.invoke(manager, up, INJECT_MODE_ASYNC) as? Boolean ?: false
                okDown && okUp
            } finally {
                down.recycle()
                up.recycle()
            }
        }.onFailure {
            Log.w(TAG, "Shizuku tap injection failed, falling back: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * Injects a smooth vertical swipe using Shizuku Binder IInputManager if authorized.
     */
    fun injectSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 120L,
        steps: Int = 6,
        // >= 0: finish on the exact end point and hold still this long before lifting, so the list
        // stops there instead of flinging past it (used for the per-ad exact scroll).
        holdBeforeUpMs: Long = -1L
    ): Boolean {
        if (!isReady()) return false
        if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) return false
        if (startX < 0f || startY < 0f || endX < 0f || endY < 0f) return false

        val safeSteps = steps.coerceIn(3, 16)
        val safeDuration = durationMs.coerceIn(60L, 350L)
        val stepDelay = (safeDuration / safeSteps).coerceAtLeast(1L)
        return runCatching {
            val (manager, method) = resolveInputManager() ?: return false

            // Events carry real timestamps and are paced like `input swipe` does. Injecting the whole
            // gesture in one burst with future timestamps gives the pager a zero-duration drag that
            // many apps (Reels ViewPager) ignore instead of treating it as a fling.
            fun inject(action: Int, x: Float, y: Float, downTime: Long): Boolean {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                return try {
                    method.invoke(manager, event, INJECT_MODE_ASYNC) as? Boolean ?: false
                } finally {
                    event.recycle()
                }
            }

            val downTime = SystemClock.uptimeMillis()
            if (!inject(MotionEvent.ACTION_DOWN, startX, startY, downTime)) return false
            for (step in 1 until safeSteps) {
                Thread.sleep(stepDelay)
                val progress = step.toFloat() / safeSteps.toFloat()
                inject(
                    MotionEvent.ACTION_MOVE,
                    startX + (endX - startX) * progress,
                    startY + (endY - startY) * progress,
                    downTime
                )
            }
            if (holdBeforeUpMs >= 0L) {
                Thread.sleep(stepDelay)
                inject(MotionEvent.ACTION_MOVE, endX, endY, downTime)
                Thread.sleep(holdBeforeUpMs)
            } else {
                Thread.sleep(stepDelay)
            }
            inject(MotionEvent.ACTION_UP, endX, endY, downTime)
        }.onFailure {
            Log.w(TAG, "Shizuku swipe injection failed, falling back: ${it.message}")
        }.getOrDefault(false)
    }

    private fun resolveInputManager(): Pair<Any, Method>? {
        val existingManager = cachedInputManager
        val existingMethod = cachedInjectMethod
        if (existingManager != null && existingMethod != null) {
            return existingManager to existingMethod
        }
        val rawBinder = SystemServiceHelper.getSystemService("input") ?: return null
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val manager = asInterface.invoke(null, wrappedBinder) ?: return null
        val injectMethod = manager.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType
        )
        cachedInputManager = manager
        cachedInjectMethod = injectMethod
        return manager to injectMethod
    }
}
