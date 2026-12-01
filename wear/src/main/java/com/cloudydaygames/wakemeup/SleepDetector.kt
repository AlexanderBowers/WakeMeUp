package com.cloudydaygames.wakemeup

import com.cloudydaygames.wakemeup.shared.Sensitivity
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Mostly quiet + lower heart rate" sleep detector, in the spirit of wrist actigraphy.
 *
 * Pure Kotlin with no Android or vendor APIs, so the same logic can be reused on other
 * watch platforms: feed it heart-rate and movement data, call [evaluate].
 *
 * Everything is relative to the wearer. There are no population heart-rate numbers:
 * the reference is the wearer's own resting *awake* heart rate, either measured in a
 * short calibration ([longTermRestingHr]) or learned from readings taken while clearly
 * awake. Until one exists, the heart-rate detector does not alert.
 *
 * Movement arrives either as raw samples ([onAccelerometer]) or as one summarized reading
 * per check ([onMotionReading]). A minute is "quiet" when the wrist barely moved. The
 * decision looks at the *share* of quiet readings over a sliding window, so tossing and
 * turning doesn't reset it, while desk work keeps the share low.
 *
 * Sleep is reported when, over the last [Sensitivity.windowMinutes]:
 *  1. at least [Sensitivity.quietPercent] of the movement readings were quiet,
 *  2. you're not actively moving right now (last two readings both active), and
 *  3. heart rate is at least [Sensitivity.hrDropPercent] below your resting awake rate,
 *     for most of the window (not just on average).
 *
 * With [hrFlat] (for people whose heart rate barely changes, e.g. on some medications),
 * condition 3 is dropped and condition 1 instead needs a longer, quieter window.
 */
class SleepDetector(var sensitivity: Sensitivity) {

    data class Result(
        val triggered: Boolean,
        /** Estimated quiet minutes in the window (share × window length), for display. */
        val stillMinutes: Int,
        val quietPercent: Int,
        /** True when recent readings look like you're settling down; used to switch heart rate on. */
        val settling: Boolean,
        val baselineHr: Int?,
        val recentHr: Int?,
        val detail: String
    )

    private class Minute(val index: Long) {
        var hrSum = 0.0
        var hrCount = 0
        // Welford running variance of raw accelerometer magnitude
        var accN = 0
        var accMean = 0.0
        var accM2 = 0.0
        // Or a pre-summarized reading for this minute
        var readingStd: Double? = null
        var readingN = 0

        val hr: Double? get() = if (hrCount > 0) hrSum / hrCount else null
        val accStdDev: Double?
            get() = readingStd ?: if (accN >= MIN_ACCEL_SAMPLES) sqrt(accM2 / (accN - 1)) else null
        val accSamples: Int get() = if (readingStd != null) readingN else accN
    }

    private val minutes = ArrayDeque<Minute>()
    /** Minutes before this index are ignored for the decision (set after an alert). */
    private var floorIdx = Long.MIN_VALUE
    /** Minute indices of recent alerts (from any source); HR right after one is excluded from learning. */
    private val alertIdxs = ArrayDeque<Long>()

    /** Wearer's resting awake HR from calibration or previous days. Null = unknown. */
    var longTermRestingHr: Double? = null

    /** Wearer says their heart rate barely changes: decide on movement only. */
    var hrFlat: Boolean = false

    private fun bucket(timeMillis: Long): Minute {
        val idx = timeMillis / 60_000L
        val last = minutes.lastOrNull()
        if (last != null && last.index == idx) return last
        if (last != null && idx < last.index) {
            // Late (batched) sample: find its bucket, or insert one in order.
            minutes.lastOrNull { it.index == idx }?.let { return it }
            val m = Minute(idx)
            val pos = minutes.indexOfFirst { it.index > idx }.let { if (it < 0) minutes.size else it }
            minutes.add(pos, m)
            return m
        }
        return Minute(idx).also {
            minutes.addLast(it)
            while (minutes.size > HISTORY_MINUTES) minutes.removeFirst()
        }
    }

    fun onHeartRate(bpm: Float, timeMillis: Long) {
        if (bpm < MIN_VALID_HR || bpm > MAX_VALID_HR) return
        bucket(timeMillis).apply { hrSum += bpm; hrCount++ }
    }

    /** [magnitude] = sqrt(x²+y²+z²) of one accelerometer sample, in m/s². */
    fun onAccelerometer(magnitude: Double, timeMillis: Long) {
        bucket(timeMillis).apply {
            accN++
            val d = magnitude - accMean
            accMean += d / accN
            accM2 += d * (magnitude - accMean)
        }
    }

    /** One summarized movement reading (std-dev of accelerometer magnitude over a short burst). */
    fun onMotionReading(stdDev: Double, samples: Int, timeMillis: Long) {
        if (samples < MIN_READING_SAMPLES) return
        bucket(timeMillis).apply { readingStd = stdDev; readingN = samples }
    }

    /** Call after an alert from this detector so the same doze doesn't immediately re-trigger. */
    fun markTriggered(nowMillis: Long) {
        floorIdx = nowMillis / 60_000L
        noteAlert(nowMillis)
    }

    /** Record an alert from any source (e.g. the system sleep signal) so post-alert HR isn't learned. */
    fun noteAlert(timeMillis: Long) {
        val idx = timeMillis / 60_000L
        if (alertIdxs.lastOrNull() == idx) return
        alertIdxs.addLast(idx)
        while (alertIdxs.size > 20) alertIdxs.removeFirst()
    }

    fun reset() {
        minutes.clear()
        alertIdxs.clear()
        floorIdx = Long.MIN_VALUE
    }

    /** Raw stats for the most recent minute with movement data, for the debug log. */
    data class MinuteSummary(val hr: Double?, val hrSamples: Int, val motionStdDev: Double?, val accelSamples: Int)

    fun lastCompletedMinute(nowMillis: Long): MinuteSummary? {
        val m = minutes.lastOrNull { it.index < nowMillis / 60_000L + 1 && it.accStdDev != null }
            ?: minutes.lastOrNull() ?: return null
        return MinuteSummary(m.hr, m.hrCount, m.accStdDev, m.accSamples)
    }

    /** Minutes since the most recent clearly-awake heart-rate reading (null = never). */
    fun minutesSinceAwakeHr(nowMillis: Long): Long? {
        val m = minutes.lastOrNull { isClearlyAwake(it) } ?: return null
        return nowMillis / 60_000L - m.index
    }

    /** Most recent minute that had any heart-rate data. */
    fun lastHeartRateMinute(): Long? = minutes.lastOrNull { it.hr != null }?.index

    val lastHeartRate: Int?
        get() = minutes.lastOrNull { it.hr != null }?.hr?.roundToInt()

    private fun isQuiet(m: Minute): Boolean? = m.accStdDev?.let { it < sensitivity.motionThreshold }

    /** Quiet share over minutes [fromIdx, toIdx) that have movement data. */
    private data class Window(val minutes: List<Minute>, val dataMinutes: Int, val quietShare: Double)

    private fun window(fromIdx: Long, toIdx: Long): Window {
        val ms = minutes.filter { it.index in fromIdx until toIdx }
        val flags = ms.mapNotNull { isQuiet(it) }
        val share = if (flags.isEmpty()) 0.0 else flags.count { it }.toDouble() / flags.size
        return Window(ms, flags.size, share)
    }

    /**
     * A heart-rate minute that's safe to learn "awake" from: not quiet itself, not inside
     * a mostly-quiet stretch (you might be dozing or asleep and just rolled over), and not
     * shortly after an alert (startled, elevated HR).
     */
    private fun isClearlyAwake(m: Minute): Boolean {
        if (m.hr == null || isQuiet(m) == true) return false
        if (alertIdxs.any { m.index >= it && m.index < it + POST_ALERT_EXCLUDE_MINUTES }) return false
        val around = window(m.index - AWAKE_CONTEXT_MINUTES, m.index + AWAKE_CONTEXT_MINUTES + 1)
        if (around.dataMinutes > 0 && around.quietShare >= AWAKE_CONTEXT_MAX_QUIET) return false
        return true
    }

    fun evaluate(nowMillis: Long): Result {
        val nowIdx = nowMillis / 60_000L
        val len = if (hrFlat) sensitivity.windowMinutes * 2 else sensitivity.windowMinutes
        val needPercent = if (hrFlat) minOf(sensitivity.quietPercent + 10, 95) else sensitivity.quietPercent
        val needShare = needPercent / 100.0

        // Most recent movement readings (newest first), for "moving right now" and "settling".
        val recentData = minutes.filter { it.index <= nowIdx && it.index >= floorIdx && isQuiet(it) != null }.asReversed()
        val movingNow = recentData.size >= 2 && recentData.take(2).all { isQuiet(it) == false } &&
            nowIdx - recentData[1].index <= MOVING_NOW_LOOKBACK_MINUTES
        val settle = window(maxOf(nowIdx - SETTLE_MINUTES, floorIdx), nowIdx + 1)
        val settling = settle.dataMinutes >= 1 && settle.quietShare >= SETTLE_SHARE && !movingNow

        // Window includes the current minute: a check's movement reading lands in it.
        val start = nowIdx - len + 1
        val w = window(start, nowIdx + 1)
        val windowHr = w.minutes.mapNotNull { it.hr }
        val recentHr = if (windowHr.isNotEmpty()) windowHr.average() else null

        // Only a calibrated resting rate. Readings the watch can take on its own while you're
        // awake are almost always taken while moving, so a learned value comes out too high
        // and makes ordinary sitting look like a sleepy drop (seen 2026-11-30 evening).
        val baseline = longTermRestingHr

        val quietPct = (w.quietShare * 100).roundToInt()
        fun result(triggered: Boolean, detail: String) = Result(
            triggered, (w.quietShare * len).roundToInt(), quietPct, settling,
            baseline?.roundToInt(), recentHr?.roundToInt() ?: lastHeartRate, detail
        )

        if (start < floorIdx) return result(false, "Recently alerted")
        if (w.dataMinutes < minReadings(len)) return result(false, "Not enough movement readings (${w.dataMinutes}/${minReadings(len)})")
        if (movingNow) return result(false, "Moving ($quietPct% quiet)")
        if (w.quietShare < needShare) return result(false, "$quietPct% quiet of $needPercent% needed")

        if (hrFlat) {
            return result(true, "Quiet $quietPct% over $len min (movement-only mode)")
        }

        if (baseline == null) return result(false, "Quiet $quietPct%, calibrate to enable heart-rate detection")
        if (recentHr == null || windowHr.size < MIN_WINDOW_HR_MINUTES) return result(false, "Quiet $quietPct%, waiting for heart rate")

        val limit = baseline * (1 - sensitivity.hrDropPercent / 100.0)
        // The drop has to hold: most heart-rate minutes in the window below the limit, not just the average.
        val belowShare = windowHr.count { it <= limit }.toDouble() / windowHr.size
        return if (recentHr <= limit && belowShare >= HR_BELOW_SHARE) {
            result(true, "Quiet $quietPct% over $len min, HR ${recentHr.roundToInt()} vs resting ${baseline.roundToInt()} bpm")
        } else {
            result(false, "Quiet $quietPct%, HR ${recentHr.roundToInt()} not reliably below ${limit.roundToInt()} bpm")
        }
    }

    private fun minReadings(windowLen: Int) = maxOf(2, windowLen / 5)

    /**
     * This session's resting awake heart rate: lower quartile of clearly-awake heart-rate
     * minutes before [beforeIdx] (last couple of hours). Null until there are at least
     * [MIN_BASELINE_MINUTES] such minutes from at least [MIN_BASELINE_SESSIONS] separate
     * readings, or one continuous reading of [MIN_BASELINE_MINUTES_SINGLE].
     */
    fun sessionRestingHr(beforeIdx: Long = Long.MAX_VALUE): Double? {
        val lastIdx = minutes.lastOrNull()?.index ?: return null
        val until = minOf(beforeIdx, lastIdx + 1)
        val awake = minutes
            .filter { it.index in (until - BASELINE_WINDOW_MINUTES) until until }
            .filter { isClearlyAwake(it) }
        if (awake.size < MIN_BASELINE_MINUTES) return null
        var sessions = 1
        awake.zipWithNext { a, b -> if (b.index - a.index > SESSION_GAP_MINUTES) sessions++ }
        if (sessions < MIN_BASELINE_SESSIONS && awake.size < MIN_BASELINE_MINUTES_SINGLE) return null
        return percentile(awake.map { it.hr!! }, 0.25)
    }

    private fun percentile(values: List<Double>, p: Double): Double {
        val s = values.sorted()
        val pos = p * (s.size - 1)
        val lo = s[pos.toInt()]
        val hi = s[minOf(pos.toInt() + 1, s.size - 1)]
        return lo + (hi - lo) * (pos - pos.toInt())
    }

    companion object {
        const val HISTORY_MINUTES = 180
        const val BASELINE_WINDOW_MINUTES = 120
        /** Clearly-awake heart-rate minutes needed before trusting this session's baseline... */
        const val MIN_BASELINE_MINUTES = 8
        /** ...taken across at least this many separate readings... */
        const val MIN_BASELINE_SESSIONS = 2
        const val SESSION_GAP_MINUTES = 5
        /** ...unless one continuous reading is at least this long. */
        const val MIN_BASELINE_MINUTES_SINGLE = 20
        /** Heart rate within this many minutes after any alert isn't learned as "awake". */
        const val POST_ALERT_EXCLUDE_MINUTES = 30
        /** A minute isn't "clearly awake" if the ±10 min around it were at least this quiet. */
        const val AWAKE_CONTEXT_MINUTES = 10
        const val AWAKE_CONTEXT_MAX_QUIET = 0.6
        /** Minutes with heart-rate data needed inside the window before deciding. */
        const val MIN_WINDOW_HR_MINUTES = 4
        /** Share of heart-rate minutes in the window that must be below the limit. */
        const val HR_BELOW_SHARE = 0.67
        /** "Settling down" = this share of movement readings in the last [SETTLE_MINUTES] were quiet. */
        const val SETTLE_MINUTES = 6
        const val SETTLE_SHARE = 0.6
        /** Two active readings within this many minutes = moving right now. */
        const val MOVING_NOW_LOOKBACK_MINUTES = 5
        /** Raw-sample minutes need this many samples to count. */
        const val MIN_ACCEL_SAMPLES = 50
        /** A summarized reading needs this many samples (~4 s at the sampling rate). */
        const val MIN_READING_SAMPLES = 25
        const val MIN_VALID_HR = 30f
        const val MAX_VALID_HR = 220f
    }
}
