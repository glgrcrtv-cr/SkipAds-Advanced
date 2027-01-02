package com.vindroid.skipads

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vindroid.skipads.data.engine.SwipePlayer
import com.vindroid.skipads.lab.ScrollLabActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the shipped scroll behaviour on a real Android list. INTENTOS.md has the earlier sweeps. */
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

    private fun position(s: ActivityScenario<ScrollLabActivity>): Int {
        var v = 0
        s.onActivity { v = it.scrolled }
        return v
    }

    private fun reset(s: ActivityScenario<ScrollLabActivity>) {
        s.onActivity { it.list.stopScroll(); it.list.scrollToPosition(200) }
        settle(s)
    }

    /** The values the app ships with must move the feed by what was asked, every time. */
    @Test fun exactScrollNeverOvershoots() {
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
            val bad = ArrayList<String>()
            for ((duration, hold) in listOf(60L to 100L, 90L to 120L, 150L to 120L, 250L to 120L, 150L to 160L)) {
                var worst = 0
                var over = 0
                repeat(5) {
                    for (distance in listOf(60, 150, 320, 450, 700, 900, 1100)) {
                        reset(s)
                        val before = position(s)
                        swipe(x, bottom, bottom - distance - slop, duration, hold)
                        settle(s)
                        val extra = position(s) - before - distance
                        if (kotlin.math.abs(extra) > kotlin.math.abs(worst)) worst = extra
                        if (kotlin.math.abs(extra) > 20) over++
                    }
                }
                Log.i("SCROLLLAB", "candidate dur=$duration hold=$hold worst=$worst over20=$over/35")
            }
            repeat(5) {
                for (distance in listOf(60, 150, 320, 450, 700, 900, 1100)) {
                    reset(s)
                    val before = position(s)
                    swipe(x, bottom, bottom - distance - slop, SwipePlayer.EXACT_DURATION_MS, SwipePlayer.EXACT_HOLD_MS)
                    settle(s)
                    val extra = position(s) - before - distance
                    Log.i("SCROLLLAB", "exact dist=$distance extra=$extra")
                    if (kotlin.math.abs(extra) > 20) bad.add("dist=$distance extra=$extra")
                }
            }
            assertTrue("overshoot: $bad", bad.isEmpty())
        }
    }

    private fun scrollForward(pager: Boolean) {
        ActivityScenario.launch<ScrollLabActivity>(intent(pager)).use { s ->
            SystemClock.sleep(1500)
            var h = 0
            s.onActivity { h = it.list.height }
            repeat(5) {
                reset(s)
                val before = position(s)
                var ok = false
                s.onActivity {
                    ok = it.list.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
                }
                SystemClock.sleep(300)
                settle(s)
                val pages = (position(s) - before) / h.toFloat()
                Log.i("SCROLLLAB", "forward pager=$pager ok=$ok pages=$pages")
                assertTrue("pages=$pages", ok && pages > 0.9f && pages < 1.1f)
            }
        }
    }

    @Test fun scrollForwardMovesOnePageInReels() = scrollForward(true)

    @Test fun scrollForwardMovesOneScreenInFeed() = scrollForward(false)
}
