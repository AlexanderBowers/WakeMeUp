package com.cloudydaygames.wakemeup

import com.cloudydaygames.wakemeup.shared.Sensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SleepDetectorTest {

    private val g = 9.81
    private val rnd = Random(42)

    /** Feeds [minutes] of data starting at [startMin]: 1 HR sample/5s, 10 accel samples/s. */
    private fun SleepDetector.feed(startMin: Int, minutes: Int, hr: Float, motion: Double) {
        for (m in startMin until startMin + minutes) {
            for (s in 0 until 60) {
                val t = m * 60_000L + s * 1000L
                if (s % 5 == 0) onHeartRate(hr + rnd.nextFloat() * 2 - 1, t)
                repeat(10) { onAccelerometer(g + (rnd.nextDouble() * 2 - 1) * motion, t + it * 100) }
            }
        }
    }

    private fun at(min: Int) = min * 60_000L + 1

    @Test
    fun awakeAndMoving_noAlert() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 60, hr = 75f, motion = 1.5)
        assertFalse(d.evaluate(at(60)).triggered)
    }

    @Test
    fun stillAtDeskWithNormalHeartRate_noAlert() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)   // working
        d.feed(30, 30, hr = 74f, motion = 0.05) // reading, very still, HR unchanged
        val r = d.evaluate(at(60))
        assertFalse(r.detail, r.triggered)
    }

    @Test
    fun stillWithDroppedHeartRate_alerts() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)   // working
        d.feed(30, 20, hr = 62f, motion = 0.05) // dozed off
        val r = d.evaluate(at(50))
        assertTrue(r.detail, r.triggered)
        assertEquals(75, r.baselineHr)
    }

    @Test
    fun notStillLongEnough_noAlert() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)
        d.feed(30, 8, hr = 62f, motion = 0.05)
        assertFalse(d.evaluate(at(38)).triggered)
    }

    @Test
    fun oneFidgetIsTolerated() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)
        d.feed(30, 8, hr = 62f, motion = 0.05)
        d.feed(38, 1, hr = 63f, motion = 1.0)   // shifts in chair
        d.feed(39, 10, hr = 61f, motion = 0.05)
        assertTrue(d.evaluate(at(49)).triggered)
    }

    @Test
    fun afterAlert_streakRestarts() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)
        d.feed(30, 20, hr = 62f, motion = 0.05)
        assertTrue(d.evaluate(at(50)).triggered)
        d.markTriggered(at(50))
        d.feed(50, 5, hr = 62f, motion = 0.05)
        assertFalse(d.evaluate(at(55)).triggered)
    }

    @Test
    fun offWrist_noHeartRate_noAlert() {
        val d = SleepDetector(Sensitivity.HIGH)
        for (m in 0 until 40) for (s in 0 until 60) repeat(10) { d.onAccelerometer(g, m * 60_000L + s * 1000L + it * 100) }
        assertFalse(d.evaluate(at(40)).triggered)
    }
}
