package com.vindroid.skipads.data.engine

import com.vindroid.skipads.data.engine.ScrollTuner.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollTunerTest {
    @Test fun twoHitsInARowSpeedUp() {
        var p = Profile()
        p = ScrollTuner.update(p, 5)
        assertEquals(Profile().msPer100px, p.msPer100px)
        p = ScrollTuner.update(p, -8)
        assertTrue(p.msPer100px < Profile().msPer100px)
        assertTrue(p.holdMs < Profile().holdMs)
        assertEquals(0, p.streak)
    }

    @Test fun speedNeverGoesBelowFloors() {
        var p = Profile()
        repeat(200) { p = ScrollTuner.update(p, 0) }
        assertTrue(p.msPer100px >= 6)
        assertTrue(p.minDurationMs >= 30)
        assertEquals(0, p.holdMs)
        assertEquals(30L, ScrollTuner.duration(p, 10f))
    }

    @Test fun missSlowsDownAndCorrectsDistance() {
        val p = ScrollTuner.update(Profile(streak = 1), -60)
        assertTrue(p.msPer100px > Profile().msPer100px)
        assertTrue(p.holdMs > Profile().holdMs)
        assertEquals(-30, p.biasPx)
        assertEquals(0, p.streak)
        val q = ScrollTuner.update(Profile(), 90)
        assertEquals(45, q.biasPx)
    }

    @Test fun limitsHold() {
        var p = Profile()
        repeat(50) { p = ScrollTuner.update(p, 100) }
        assertEquals(80, p.holdMs)
        assertEquals(150, p.biasPx)
        assertTrue(p.minDurationMs <= 160)
    }

    @Test fun durationScalesWithDistanceAndIsCapped() {
        val p = Profile(msPer100px = 24, minDurationMs = 60)
        assertEquals(60L, ScrollTuner.duration(p, 100f))
        assertEquals(240L, ScrollTuner.duration(p, 1000f))
        assertEquals(380L, ScrollTuner.duration(Profile(msPer100px = 60), 1235f))
    }

    @Test fun profileRoundTrips() {
        val p = Profile(12, 40, 10, -20, 1, 7)
        assertEquals(p, Profile.decode(p.encode()))
        assertNull(Profile.decode("1,2,3"))
        assertNull(Profile.decode(null))
        assertNotNull(Profile.decode("24,60,30,0,0,0"))
    }
}
