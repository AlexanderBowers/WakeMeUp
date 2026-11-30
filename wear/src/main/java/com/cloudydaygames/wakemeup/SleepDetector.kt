package com.cloudydaygames.wakemeup

import com.cloudydaygames.wakemeup.shared.Sensitivity
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Mostly quiet + lower heart rate" sleep detector, in the spirit of wrist actigraphy.
 *
 * Pure Kotlin with no Android or vendor APIs, so the same logic can be reused on other
 * watch platforms: feed it heart-rate and accelerometer samples, call [evaluate].
 *
 * Samples are grouped into one-minute buckets. A minute is "quiet" when the wrist
 * accelerometer barely changes during it. Unlike a strict stillness streak, the decision
 * looks at the *share* of quiet minutes over a sliding window, so tossing and turning
 * (a few short, big movements between long quiet stretches) doesn't reset it, while desk
 * work (frequent small movements from typing / mouse) keeps the share low.
 *
 * Sleep is reported when, over the last [Sensitivity.windowMinutes]:
 *  1. at least [Sensitivity.quietPercent] of the minutes with motion data were quiet,
 *  2. you're not actively moving right now (last two motion readings both active), and
 *  3. average heart rate is at least [Sensitivity.hrDropPercent] below your awake baseline
 *     (median HR from recent minutes outside the window that weren't quiet).
 *
 * With no baseline yet, it falls back to: the same test over twice the window AND HR under [FALLBACK_MAX_HR].
 *
 * Motion data may be sparse (the low-power service only sees part of each check interval);
 * minutes without data are simply left out of the share.
 */
class SleepDetector(var sensitivity: Sensitivity) {

    data class Result(
        val triggered: Boolean,
        /** Estimated quiet minutes in the window (share × window length), for display. */
        val stillMinutes: Int,
        val quietPercent: Int,
        /** True when recent minutes look like you're settling down; used to switch heart rate on. */
        val settling: Boolean,
        val baselineHr: Int?,
        val recentHr: Int?,
        val detail: String
    )

    private class Minute(val index: Long) {
        var hrSum = 0.0
        var hrCount = 0
        // Welford running variance of accelerometer magnitude
        var accN = 0
        var accMean = 0.0
        var accM2 = 0.0

        val hr: Double? get() = if (hrCount > 0) hrSum / hrCount else null
        val accStdDev: Double? get() = if (accN >= MIN_ACCEL_SAMPLES) sqrt(accM2 / (accN - 1)) else null
    }

    private val minutes = ArrayDeque<Minute>()
    /** Minutes before this index are ignored (set after an alert so one doze alerts once). */
    private var floorIdx = Long.MIN_VALUE

    private fun bucket(timeMillis: Long): Minute {
        val idx = timeMillis / 60_000L
        val last = minutes.lastOrNull()
        if (last != null && last.index == idx) return last
        if (last != null && idx < last.index) {
            // Late (batched) sample: find its bucket if we still have it.
            return minutes.lastOrNull { it.index == idx } ?: last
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

    /** Call after an alert so the same doze doesn't immediately re-trigger. */
    fun markTriggered(nowMillis: Long) {
        floorIdx = nowMillis / 60_000L
    }

    fun reset() {
        minutes.clear()
        floorIdx = Long.MIN_VALUE
    }

    /** Raw stats for the most recent completed minute, for the debug log. */
    data class MinuteSummary(val hr: Double?, val hrSamples: Int, val motionStdDev: Double?, val accelSamples: Int)

    fun lastCompletedMinute(nowMillis: Long): MinuteSummary? {
        val m = minutes.lastOrNull { it.index == nowMillis / 60_000L - 1 } ?: return null
        return MinuteSummary(m.hr, m.hrCount, m.accStdDev, m.accN)
    }

    /** Minutes since the most recent heart-rate reading taken while not quiet (null = never). */
    fun minutesSinceAwakeHr(nowMillis: Long): Long? {
        val m = minutes.lastOrNull { it.hr != null && isQuiet(it) != true } ?: return null
        return nowMillis / 60_000L - m.index
    }

    val lastHeartRate: Int?
        get() = minutes.lastOrNull { it.hr != null }?.hr?.roundToInt()

    private fun isQuiet(m: Minute): Boolean? = m.accStdDev?.let { it < sensitivity.motionThreshold }

    /** Quiet share over minutes [fromIdx, toIdx) that have motion data. */
    private data class Window(val minutes: List<Minute>, val dataMinutes: Int, val quietShare: Double)

    private fun window(fromIdx: Long, toIdx: Long): Window {
        val ms = minutes.filter { it.index in fromIdx until toIdx }
        val flags = ms.mapNotNull { isQuiet(it) }
        val share = if (flags.isEmpty()) 0.0 else flags.count { it }.toDouble() / flags.size
        return Window(ms, flags.size, share)
    }

    fun evaluate(nowMillis: Long): Result {
        val nowIdx = nowMillis / 60_000L
        val len = sensitivity.windowMinutes
        val needShare = sensitivity.quietPercent / 100.0

        // Most recent motion readings (newest first), for "moving right now" and "settling".
        val recentData = minutes.filter { it.index < nowIdx && it.index >= floorIdx && isQuiet(it) != null }.asReversed()
        val movingNow = recentData.size >= 2 && recentData.take(2).all { isQuiet(it) == false } &&
            nowIdx - recentData[1].index <= MOVING_NOW_LOOKBACK_MINUTES
        val settle = window(maxOf(nowIdx - SETTLE_MINUTES, floorIdx), nowIdx)
        val settling = settle.dataMinutes >= 1 && settle.quietShare >= SETTLE_SHARE && !movingNow

        val start = nowIdx - len
        val w = window(start, nowIdx)
        val windowHr = w.minutes.mapNotNull { it.hr }
        val recentHr = if (windowHr.isNotEmpty()) windowHr.average() else null

        // Awake baseline: your *resting* awake heart rate, not your active one. Activity
        // (carrying a child, walking) raises HR, and comparing against that makes a normal
        // resting HR look like a sleepy drop. So: lower quartile of this session's awake
        // readings (needs enough of them, from more than one reading session), and never
        // higher than the long-term resting value remembered from previous days.
        val session = sessionRestingHr(start)
        val baseline = when {
            session != null && longTermRestingHr != null -> minOf(session, longTermRestingHr!!)
            else -> session ?: longTermRestingHr
        }

        val quietPct = (w.quietShare * 100).roundToInt()
        fun result(triggered: Boolean, detail: String) = Result(
            triggered, (w.quietShare * len).roundToInt(), quietPct, settling,
            baseline?.roundToInt(), recentHr?.roundToInt() ?: lastHeartRate, detail
        )

        if (start < floorIdx) return result(false, "Recently alerted")
        if (w.dataMinutes < minDataMinutes(len)) return result(false, "Not enough motion data yet (${w.dataMinutes} min)")
        if (movingNow) return result(false, "Moving ($quietPct% quiet)")
        if (w.quietShare < needShare) return result(false, "$quietPct% quiet of ${sensitivity.quietPercent}% needed")
        if (recentHr == null || windowHr.size < MIN_WINDOW_HR_MINUTES) return result(false, "Quiet $quietPct%, waiting for heart rate")

        if (baseline != null) {
            val limit = baseline * (1 - sensitivity.hrDropPercent / 100.0)
            // The drop has to hold: most heart-rate minutes in the window below the limit, not just the average.
            val belowShare = windowHr.count { it <= limit }.toDouble() / windowHr.size
            return if (recentHr <= limit && belowShare >= HR_BELOW_SHARE) {
                result(true, "Quiet $quietPct% over $len min, HR ${recentHr.roundToInt()} vs resting ${baseline.roundToInt()} bpm")
            } else {
                result(false, "Quiet $quietPct%, HR ${recentHr.roundToInt()} not reliably below ${limit.roundToInt()} bpm")
            }
        }

        // No baseline yet: be more conservative.
        val long = window(maxOf(nowIdx - len * 2, floorIdx), nowIdx)
        return if (nowIdx - len * 2 >= floorIdx && long.dataMinutes >= minDataMinutes(len * 2) &&
            long.quietShare >= needShare && recentHr <= FALLBACK_MAX_HR
        ) {
            result(true, "Quiet ${(long.quietShare * 100).roundToInt()}% over ${len * 2} min, HR ${recentHr.roundToInt()} bpm (no baseline yet)")
        } else {
            result(false, "Quiet $quietPct%, learning your awake heart rate")
        }
    }

    private fun minDataMinutes(windowLen: Int) = maxOf(3, windowLen / 4)

    /**
     * Long-term resting awake heart rate (e.g. remembered across days by the caller).
     * When set, the baseline is never higher than this.
     */
    var longTermRestingHr: Double? = null

    /**
     * This session's resting awake heart rate: lower quartile of heart-rate minutes before
     * [beforeIdx] (last couple of hours) that weren't quiet. Null until there are at least
     * [MIN_BASELINE_MINUTES] such minutes from at least [MIN_BASELINE_SESSIONS] separate readings.
     */
    fun sessionRestingHr(beforeIdx: Long = Long.MAX_VALUE): Double? {
        val lastIdx = minutes.lastOrNull()?.index ?: return null
        val until = minOf(beforeIdx, lastIdx + 1)
        val awake = minutes
            .filter { it.index in (until - BASELINE_WINDOW_MINUTES) until until }
            .filter { it.hr != null && isQuiet(it) != true }
        if (awake.size < MIN_BASELINE_MINUTES) return null
        // Count separate readings (groups of minutes separated by a gap).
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
        /** Awake heart-rate minutes needed before trusting this session's resting baseline... */
        const val MIN_BASELINE_MINUTES = 8
        /** ...taken across at least this many separate readings. */
        const val MIN_BASELINE_SESSIONS = 2
        const val SESSION_GAP_MINUTES = 5
        /** ...unless one continuous reading is at least this long. */
        const val MIN_BASELINE_MINUTES_SINGLE = 20
        /** Minutes with heart-rate data needed inside the window before deciding. */
        const val MIN_WINDOW_HR_MINUTES = 4
        /** Share of heart-rate minutes in the window that must be below the limit. */
        const val HR_BELOW_SHARE = 0.67
        /** "Settling down" = this share of motion readings in the last [SETTLE_MINUTES] were quiet. */
        const val SETTLE_MINUTES = 6
        const val SETTLE_SHARE = 0.6
        /** Two active readings within this many minutes = moving right now. */
        const val MOVING_NOW_LOOKBACK_MINUTES = 5
        /** A minute's motion reading only counts with at least this many samples (~8 s at the sampling rate). */
        const val MIN_ACCEL_SAMPLES = 50
        const val MIN_VALID_HR = 30f
        const val MAX_VALID_HR = 220f
        const val FALLBACK_MAX_HR = 60.0
    }
}
