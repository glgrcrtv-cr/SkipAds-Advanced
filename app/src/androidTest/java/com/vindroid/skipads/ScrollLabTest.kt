package com.vindroid.skipads

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vindroid.skipads.data.engine.SwipePlayer
import com.vindroid.skipads.lab.ScrollLabActivity
import org.junit.Test
import org.junit.runner.RunWith

/** Exhaustive sweep of gesture variants. Prints one line per variant with the measured overshoot. */
@RunWith(AndroidJUnit4::class)
class ScrollLabTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun swipe(x: Float, fromY: Float, toY: Float, duration: Long, hold: Long) {
        val down = SystemClock.uptimeMillis()
        SwipePlayer.play(x, fromY, x, toY, duration, 10, hold) { action, px, py ->
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, px, py, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            val ok = instrumentation.uiAutomation.injectInputEvent(e, false)
            e.recycle()
            ok
        }
    }

    private fun settle(s: ActivityScenario<ScrollLabActivity>) {
        var last = Int.MIN_VALUE
        var same = 0
        repeat(80) {
            SystemClock.sleep(50)
            var now = 0
            s.onActivity { now = it.scrolled }
            same = if (now == last) same + 1 else 0
            last = now
            if (same >= 3) return
        }
    }

    private fun intent(pager: Boolean) =
        Intent(instrumentation.targetContext, ScrollLabActivity::class.java).putExtra("pager", pager)

    @Test fun sweepFeed() {
        ActivityScenario.launch<ScrollLabActivity>(intent(false)).use { s ->
            SystemClock.sleep(1500)
            var x = 0f
            var bottom = 0f
            var slop = 0
            s.onActivity {
                val loc = IntArray(2)
                it.list.getLocationOnScreen(loc)
                x = loc[0] + it.list.width / 2f
                bottom = loc[1] + it.list.height - 60f
                slop = ViewConfiguration.get(it).scaledTouchSlop
            }
            for (hold in listOf(30L, 60L, 100L, 120L, 160L)) {
                for (duration in listOf(60L, 120L, 250L)) {
                    for (distance in listOf(150, 450, 900, 1100)) {
                        // Back to the middle of the list so no run hits an end.
                        s.onActivity { it.list.stopScroll(); it.list.scrollToPosition(200) }
                        settle(s)
                        var before = 0
                        s.onActivity { before = it.scrolled }
                        swipe(x, bottom, bottom - distance - slop, duration, hold)
                        settle(s)
                        var after = 0
                        s.onActivity { after = it.scrolled }
                        Log.i("SCROLLLAB", "feed hold=$hold dur=$duration dist=$distance moved=${after - before} extra=${after - before - distance}")
                    }
                }
            }
        }
    }

    @Test fun sweepPager() {
        ActivityScenario.launch<ScrollLabActivity>(intent(true)).use { s ->
            SystemClock.sleep(1500)
            var x = 0f
            var top = 0f
            var h = 0
            s.onActivity {
                val loc = IntArray(2)
                it.list.getLocationOnScreen(loc)
                x = loc[0] + it.list.width / 2f
                top = loc[1].toFloat()
                h = it.list.height
            }
            for (hold in listOf(-1L, 30L, 80L)) {
                for (duration in listOf(70L, 150L, 250L)) {
                    for (fraction in listOf(0.52f, 0.68f)) {
                        s.onActivity { it.list.stopScroll(); it.list.scrollToPosition(200) }
                        settle(s)
                        var before = 0
                        s.onActivity { before = it.scrolled }
                        swipe(x, top + h * 0.84f, top + h * (0.84f - fraction), duration, hold)
                        settle(s)
                        var after = 0
                        s.onActivity { after = it.scrolled }
                        Log.i("SCROLLLAB", "pager hold=$hold dur=$duration frac=$fraction pages=${(after - before) / h.toFloat()}")
                    }
                }
            }
        }
    }
}
