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

    /**
     * Low-power mode: accelerometer data only for the last ~45 s of every 2-minute check,
     * heart rate only during short "awake" bursts and once you've been still a few minutes.
     */
    private fun SleepDetector.feedSparse(fromMin: Int, toMin: Int, motion: Double, hr: Float?, hrFromMin: Int = fromMin) {
        for (sec in fromMin * 60 until toMin * 60) {
            val t = sec * 1000L
            val inCheckBurst = sec % 120 >= 75
            if (inCheckBurst) repeat(6) { onAccelerometer(g + (rnd.nextDouble() * 2 - 1) * motion, t + it * 160) }
            if (hr != null && sec >= hrFromMin * 60) onHeartRate(hr + rnd.nextFloat() * 2 - 1, t)
        }
    }

    @Test
    fun sparseData_dozeIsDetected() {
        val d = SleepDetector(Sensitivity.HIGH)
        d.longTermRestingHr = 75.0          // learned on earlier days
        // Active at the desk; two short awake heart-rate bursts.
        d.feedSparse(0, 2, motion = 1.5, hr = 75f)
        d.feedSparse(2, 20, motion = 1.5, hr = null)
        d.feedSparse(20, 22, motion = 1.5, hr = 76f)
        d.feedSparse(22, 30, motion = 1.5, hr = null)
        // Dozes off at minute 30; HR sensor switches on ~4 minutes in.
        d.feedSparse(30, 44, motion = 0.05, hr = 64f, hrFromMin = 34)
        val r = d.evaluate(at(44))
        assertTrue(r.detail, r.triggered)
        assertTrue("baseline ${r.baselineHr}", r.baselineHr in 74..77)
    }

    @Test
    fun sparseData_stillButAwake_noAlert() {
        val d = SleepDetector(Sensitivity.HIGH)
        d.feedSparse(0, 2, motion = 1.5, hr = 75f)
        d.feedSparse(2, 20, motion = 1.5, hr = null)
        d.feedSparse(20, 22, motion = 1.5, hr = 76f)
        d.feedSparse(22, 30, motion = 1.5, hr = null)
        // Watching something, very still, heart rate unchanged.
        d.feedSparse(30, 50, motion = 0.05, hr = 75f, hrFromMin = 34)
        val r = d.evaluate(at(50))
        assertFalse(r.detail, r.triggered)
        assertTrue(r.detail, r.quietPercent >= 70)
    }

    /** Reproduces the 2026-11-30 01:40 false alarm: one short awake reading while busy with a child. */
    private fun SleepDetector.feedFeedingScenario() {
        for (m in 0 until 4) feed(m, 1, hr = 87f, motion = 1.2)     // single 4-min awake burst, HR raised by activity
        for (m in 4 until 18) {                                         // holding a bottle: wrist mostly still, some typing
            feed(m, 1, hr = if (m >= 10) 77f else 80f, motion = if (m % 4 == 0) 0.6 else 0.07)
        }
    }

    @Test
    fun feedingChild_firstNight_noAlert() {
        val d = SleepDetector(Sensitivity.HIGH)
        d.feedFeedingScenario()
        val r = d.evaluate(at(18))
        assertFalse(r.detail, r.triggered)
    }

    @Test
    fun feedingChild_withRememberedRestingHr_noAlert() {
        val d = SleepDetector(Sensitivity.HIGH)
        d.longTermRestingHr = 74.0
        d.feedFeedingScenario()
        val r = d.evaluate(at(18))
        assertFalse(r.detail, r.triggered)
        assertTrue("baseline ${r.baselineHr}", (r.baselineHr ?: 0) <= 74)
    }

    @Test
    fun activityInflatedReadings_dontRaiseBaseline() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 25, hr = 74f, motion = 1.5)          // normal desk work
        d.feed(25, 5, hr = 105f, motion = 2.5)         // carried something upstairs
        d.feed(30, 15, hr = 70f, motion = 0.05)        // sat back down, quiet, awake
        val r = d.evaluate(at(45))
        assertFalse(r.detail, r.triggered)
    }

    @Test
    fun tossingAndTurning_stillAlerts() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)          // working
        for (m in 30 until 45) {                        // dozing, rolling over every 4th minute
            d.feed(m, 1, hr = 63f, motion = if (m % 4 == 1) 1.5 else 0.05)
        }
        val r = d.evaluate(at(45))
        assertTrue(r.detail, r.triggered)
    }

    @Test
    fun deskWork_alternatingTypingAndPauses_noAlert() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)
        // Typing / pausing every other minute; even with a lower heart rate it's not mostly quiet.
        for (m in 30 until 50) d.feed(m, 1, hr = 66f, motion = if (m % 2 == 0) 0.6 else 0.05)
        val r = d.evaluate(at(50))
        assertFalse(r.detail, r.triggered)
    }

    @Test
    fun movingRightNow_noAlert() {
        val d = SleepDetector(Sensitivity.MEDIUM)
        d.feed(0, 30, hr = 75f, motion = 1.5)
        d.feed(30, 13, hr = 62f, motion = 0.05)
        d.feed(43, 2, hr = 64f, motion = 1.5)          // got up
        val r = d.evaluate(at(45))
        assertFalse(r.detail, r.triggered)
    }

    @Test
    fun offWrist_noHeartRate_noAlert() {
        val d = SleepDetector(Sensitivity.HIGH)
        for (m in 0 until 40) for (s in 0 until 60) repeat(10) { d.onAccelerometer(g, m * 60_000L + s * 1000L + it * 100) }
        assertFalse(d.evaluate(at(40)).triggered)
    }
}
