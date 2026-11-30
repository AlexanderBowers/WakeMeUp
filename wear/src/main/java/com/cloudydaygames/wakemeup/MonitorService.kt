package com.cloudydaygames.wakemeup

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.cloudydaygames.wakemeup.shared.Sensitivity
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.WatchStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import kotlin.math.sqrt

/**
 * Runs while monitoring is enabled, designed to let the watch sleep as much as possible.
 *
 * Outside the active window: nothing runs; an alarm wakes the service when the window opens.
 *
 * Inside the window:
 *  - Every [CHECK_INTERVAL_MS] an alarm wakes us briefly: we take a short accelerometer
 *    reading ([ACCEL_BURST_MS]), evaluate [SleepDetector], decide whether heart rate is
 *    needed, and go back to sleep.
 *  - The heart-rate sensor (the LED is the big battery cost) is only on when recent minutes
 *    look like you're settling down, plus a short reading every [AWAKE_HR_EVERY_MINUTES]
 *    while you're active so the detector knows your awake heart rate.
 */
class MonitorService : LifecycleService(), SensorEventListener {

    private val store by lazy { SettingsStore(this) }
    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val alarmManager by lazy { getSystemService(AlarmManager::class.java) }
    private val detector = SleepDetector(Sensitivity.MEDIUM)

    private var detecting = false
    private var hrOn = false
    private var checkInProgress = false
    private var lastPublished = 0L
    private var problem = ""
    private var lastResult: SleepDetector.Result? = null

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_TICK -> runCheck()
            else -> reconcile()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopDetection()
        alarmManager.cancel(windowPendingIntent())
        running = false
        latest = latest.copy(detectorRunning = false, inWindow = false, monitoringEnabled = store.load().monitoringEnabled, updatedAt = System.currentTimeMillis())
        Monitoring.publishStatus(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ state

    /** Brings sensors / alarms in line with current settings and time. */
    private fun reconcile() {
        val s = store.load()
        if (!s.monitoringEnabled) {
            DebugLog.event(this, "service_stop", "monitoring disabled")
            stopSelf()
            return
        }
        detector.sensitivity = s.sensitivity
        val now = ZonedDateTime.now()
        val inWindow = s.isActiveAt(now)
        DebugLog.event(
            this, "reconcile",
            "inWindow=$inWindow window=${s.windowLabel()} days=${s.daysMask} hrDetector=${s.useHeartRateDetector} system=${s.useSystemSleepSignal} exactAlarms=${canExact()}"
        )

        if (inWindow && s.useHeartRateDetector) startDetection() else stopDetection()
        scheduleWindowAlarm(s.nextWindowChange(now))
        updateNotification(inWindow)
        publish(force = true)
    }

    private fun hasBodySensors() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED

    private fun startDetection() {
        if (detecting) return
        val hr = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        problem = when {
            !hasBodySensors() -> "Heart-rate permission needed. Open Wake Me Up on the watch."
            hr == null -> "This watch has no heart-rate sensor available to apps."
            accel == null -> "This watch has no accelerometer available to apps."
            else -> ""
        }
        if (problem.isNotEmpty() || accel == null) {
            Log.w(TAG, problem)
            DebugLog.event(this, "problem", problem)
            return
        }

        detector.reset()
        detector.longTermRestingHr = loadRestingHr()
        detecting = true
        scheduleCheck()
        DebugLog.event(this, "detect_on", "sensitivity=${detector.sensitivity.name} restingHr=${detector.longTermRestingHr?.toInt()}")
    }

    private fun stopDetection() {
        if (!detecting) return
        sensorManager.unregisterListener(this)
        hrOn = false
        alarmManager.cancel(checkPendingIntent())
        detecting = false
        lastResult = null
        DebugLog.event(this, "detect_off", "")
    }

    private fun setHeartRate(on: Boolean, reason: String) {
        if (on == hrOn) return
        val hr = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE) ?: return
        if (on) {
            sensorManager.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL, HR_BATCH_US)
        } else {
            sensorManager.unregisterListener(this, hr)
        }
        hrOn = on
        if (on) hrOnSince = System.currentTimeMillis()
        DebugLog.event(this, if (on) "hr_on" else "hr_off", reason)
    }

    /** Woken by the check alarm: flush batched sensor data, evaluate, then let the watch sleep again. */
    private fun runCheck() {
        if (!detecting) { reconcile(); return }
        if (checkInProgress) return
        checkInProgress = true
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WakeMeUp:check").apply { acquire(CHECK_WAKELOCK_MS) }
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        lifecycleScope.launch {
            try {
                // Short, guaranteed movement reading. (Relying on the sensor hub's batch lost
                // most samples once the watch was in deep idle.)
                if (accel != null) {
                    burst = Burst(System.currentTimeMillis())
                    sensorManager.registerListener(this@MonitorService, accel, ACCEL_PERIOD_US)
                    delay(ACCEL_BURST_MS)
                    sensorManager.unregisterListener(this@MonitorService, accel)
                    burst?.let { b -> b.stdDev()?.let { detector.onMotionReading(it, b.n, b.startMillis) } }
                    lastBurstSamples = burst?.n ?: 0
                    burst = null
                }
                if (hrOn) {
                    sensorManager.flush(this@MonitorService)
                    delay(FLUSH_WAIT_MS)        // let batched heart-rate samples arrive
                }
                onTick()
            } finally {
                if (detecting) scheduleCheck()
                checkInProgress = false
                if (wl.isHeld) wl.release()
            }
        }
    }

    private fun onTick() {
        val s = store.load()
        if (!s.monitoringEnabled || !s.isActiveAt(ZonedDateTime.now()) || !s.useHeartRateDetector) {
            reconcile()
            return
        }
        detector.sensitivity = s.sensitivity
        detector.hrFlat = s.hrFlat
        detector.longTermRestingHr = loadRestingHr()      // may have changed via calibration
        // Alerts from any source (e.g. the Wear OS signal): don't learn startled HR as "awake".
        statePrefs.getLong("lastAlert", 0L).takeIf { it > 0 }?.let { detector.noteAlert(it) }

        val now = System.currentTimeMillis()
        val r = detector.evaluate(now)
        lastResult = r
        val m = detector.lastCompletedMinute(now)
        DebugLog.write(
            this, "tick",
            m?.hr, m?.hrSamples ?: 0, m?.motionStdDev, lastBurstSamples,
            r.quietPercent, r.baselineHr, r.recentHr, r.triggered, r.detail
        )
        if (r.triggered) {
            detector.markTriggered(now)
            AlertDispatcher.trigger(this, SleepEvent.SOURCE_DETECTOR, r.detail)
        }
        updateRestingHr(now)

        // Off-wrist: heart-rate sensor on for a while but nothing usable coming in.
        if (hrOn && now - hrOnSince > OFF_WRIST_AFTER_MS &&
            (detector.lastHeartRateMinute() ?: 0L) < hrOnSince / 60_000L
        ) {
            setHeartRate(false, "no heart-rate readings: watch off wrist?")
            offWristUntil = now + OFF_WRIST_RETRY_MS
            problem = "No heart rate. Is the watch on your wrist?"
            publish(force = true)
            return
        }
        if (now >= offWristUntil && problem.startsWith("No heart rate")) problem = ""

        // Heart rate only when it can matter (and not while it looks off-wrist; not needed in movement-only mode).
        val sinceAwakeHr = detector.minutesSinceAwakeHr(now)
        when {
            now < offWristUntil -> Unit
            s.hrFlat -> setHeartRate(false, "movement-only mode")
            r.triggered -> setHeartRate(false, "alerted")
            r.settling -> setHeartRate(true, "settling (${r.quietPercent}% quiet)")
            // Stay on through a toss-and-turn as long as the window is still mostly quiet.
            hrOn && r.quietPercent >= HR_KEEP_QUIET_PERCENT -> Unit
            sinceAwakeHr == null || sinceAwakeHr >= AWAKE_HR_EVERY_MINUTES ->
                setHeartRate(true, "awake reading (last ${sinceAwakeHr ?: "never"} min ago)")
            else -> setHeartRate(false, "not needed")
        }
        publish(force = r.triggered)
    }

    // ------------------------------------------------------------------ long-term resting HR

    private val statePrefs by lazy { getSharedPreferences("wake_me_up_watch_state", MODE_PRIVATE) }
    private var lastRestingUpdate = 0L

    private fun loadRestingHr(): Double? {
        // Earlier builds could learn sleeping HR as "awake"; discard values saved by them.
        if (statePrefs.getInt("restingSchema", 0) < RESTING_SCHEMA) {
            statePrefs.edit().remove("restingHr").putInt("restingSchema", RESTING_SCHEMA).apply()
            DebugLog.event(this, "resting_hr", "cleared value from older build")
        }
        return statePrefs.getFloat("restingHr", 0f).takeIf { it > 0f }?.toDouble()
    }

    /** Slowly blends this session's (clearly awake) resting HR into the value remembered across days. */
    private fun updateRestingHr(now: Long) {
        if (now - lastRestingUpdate < RESTING_UPDATE_EVERY_MS) return
        val session = detector.sessionRestingHr() ?: return
        val old = loadRestingHr()
        val updated = if (old == null) session else old * (1 - RESTING_BLEND) + session * RESTING_BLEND
        statePrefs.edit().putFloat("restingHr", updated.toFloat()).putString("restingSource", "learned").apply()
        detector.longTermRestingHr = updated
        lastRestingUpdate = now
        DebugLog.event(this, "resting_hr", "session=${session.toInt()} remembered=${updated.toInt()}")
    }

    // ------------------------------------------------------------------ movement bursts

    private class Burst(val startMillis: Long) {
        var n = 0
        private var mean = 0.0
        private var m2 = 0.0
        fun add(v: Double) { n++; val d = v - mean; mean += d / n; m2 += d * (v - mean) }
        fun stdDev(): Double? = if (n >= 2) sqrt(m2 / (n - 1)) else null
    }

    @Volatile private var burst: Burst? = null
    private var lastBurstSamples = 0
    private var hrOnSince = 0L
    private var offWristUntil = 0L

    // ------------------------------------------------------------------ sensors

    override fun onSensorChanged(event: SensorEvent) {
        // Sensor timestamps are nanoseconds since boot; convert to wall-clock millis.
        val t = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L
        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                if (event.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW) detector.onHeartRate(event.values[0], t)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val (x, y, z) = event.values
                burst?.add(sqrt((x * x + y * y + z * z).toDouble()))
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ------------------------------------------------------------------ status

    private fun publish(force: Boolean) {
        val now = System.currentTimeMillis()
        val s = store.load()
        val r = lastResult
        latest = WatchStatus(
            monitoringEnabled = s.monitoringEnabled,
            inWindow = s.isActiveAt(ZonedDateTime.now()),
            detectorRunning = detecting,
            lastHeartRate = detector.lastHeartRate ?: 0,
            baselineHeartRate = r?.baselineHr ?: 0,
            stillMinutes = r?.stillMinutes ?: 0,
            problem = problem,
            updatedAt = now
        )
        if (force || now - lastPublished >= STATUS_EVERY_MS) {
            lastPublished = now
            Monitoring.publishStatus(this)
        }
    }

    // ------------------------------------------------------------------ foreground + alarms

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(store.load().isActiveAt(ZonedDateTime.now())), type)
    }

    private fun updateNotification(inWindow: Boolean) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(inWindow))
    }

    private fun buildNotification(inWindow: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Monitoring", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val s = store.load()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Wake Me Up")
            .setContentText(if (inWindow) "Watching for sleep" else "On · active ${s.windowLabel()}")
            .setOngoing(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun canExact() = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()

    private fun servicePendingIntent(requestCode: Int, action: String): PendingIntent = PendingIntent.getForegroundService(
        this, requestCode, Intent(this, MonitorService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun windowPendingIntent() = servicePendingIntent(1, ACTION_CHECK)
    private fun checkPendingIntent() = servicePendingIntent(2, ACTION_TICK)

    private fun scheduleCheck() {
        val at = SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS
        if (canExact()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, checkPendingIntent())
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, checkPendingIntent())
        }
    }

    private fun scheduleWindowAlarm(at: ZonedDateTime?) {
        val pi = windowPendingIntent()
        if (at == null) { alarmManager.cancel(pi); return }
        val millis = at.toInstant().toEpochMilli() + 1000
        if (canExact()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
    }

    companion object {
        private const val TAG = "WakeMeUpMonitor"
        const val ACTION_CHECK = "com.cloudydaygames.wakemeup.CHECK"
        const val ACTION_TICK = "com.cloudydaygames.wakemeup.TICK"
        const val ACTION_STOP = "com.cloudydaygames.wakemeup.STOP"
        private const val CHANNEL_ID = "wake_me_up_monitoring"
        private const val NOTIFICATION_ID = 2001

        /** How often the watch wakes to look at the batched data. */
        private const val CHECK_INTERVAL_MS = 2 * 60_000L
        private const val FLUSH_WAIT_MS = 2_000L
        /** Length of the movement reading taken at each check. */
        private const val ACCEL_BURST_MS = 12_000L
        private const val CHECK_WAKELOCK_MS = 25_000L
        private const val RESTING_UPDATE_EVERY_MS = 20 * 60_000L
        /** How much one session's learned resting HR moves the remembered value. */
        private const val RESTING_BLEND = 0.1
        private const val RESTING_SCHEMA = 2
        /** Heart-rate sensor on this long with no readings = probably off wrist. */
        private const val OFF_WRIST_AFTER_MS = 3 * 60_000L
        /** Then don't try heart rate again for this long. */
        private const val OFF_WRIST_RETRY_MS = 15 * 60_000L
        private const val STATUS_EVERY_MS = 10 * 60_000L

        /** 6.25 Hz — the slowest rate this class of accelerometer supports. */
        private const val ACCEL_PERIOD_US = 160_000
        private const val HR_BATCH_US = 100_000_000

        /** Once on (because you were settling), keep heart rate on while the window is at least this quiet. */
        private const val HR_KEEP_QUIET_PERCENT = 50
        /** While active, take an "awake" heart-rate reading this often. */
        private const val AWAKE_HR_EVERY_MINUTES = 20L

        @Volatile var running = false
            private set

        /** Latest status snapshot, read by [Monitoring.publishStatus]. */
        @Volatile var latest = WatchStatus()

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MonitorService::class.java).setAction(ACTION_CHECK))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}
