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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.WatchStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import kotlin.math.sqrt

/**
 * Runs while monitoring is enabled. Outside the active window it sits idle (no sensors,
 * no wake lock) and an alarm wakes it when the window opens. Inside the window it reads
 * the heart-rate sensor and accelerometer and feeds [SleepDetector] once a minute.
 */
class MonitorService : LifecycleService(), SensorEventListener {

    private val store by lazy { SettingsStore(this) }
    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val detector = SleepDetector(com.cloudydaygames.wakemeup.shared.Sensitivity.MEDIUM)

    private var sensorsOn = false
    private var tickJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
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
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        reconcile()
        return START_STICKY
    }

    override fun onDestroy() {
        stopSensors()
        cancelWindowAlarm()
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
            stopSelf()
            return
        }
        detector.sensitivity = s.sensitivity
        val now = ZonedDateTime.now()
        val inWindow = s.isActiveAt(now)

        if (inWindow && s.useHeartRateDetector) startSensors() else stopSensors()
        scheduleWindowAlarm(s.nextWindowChange(now))
        updateNotification(inWindow)
        publish(force = true)
    }

    private fun hasBodySensors() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED

    private fun startSensors() {
        if (sensorsOn) return
        val hr = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        problem = when {
            !hasBodySensors() -> "Heart-rate permission needed. Open Wake Me Up on the watch."
            hr == null -> "This watch has no heart-rate sensor available to apps."
            accel == null -> "This watch has no accelerometer available to apps."
            else -> ""
        }
        if (problem.isNotEmpty()) {
            Log.w(TAG, problem)
            return
        }

        detector.reset()
        sensorManager.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL, BATCH_LATENCY_US)
        sensorManager.registerListener(this, accel, ACCEL_PERIOD_US, BATCH_LATENCY_US)
        sensorsOn = true

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WakeMeUp:detector").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_MAX_MS)
        }

        tickJob = lifecycleScope.launch {
            while (isActive) {
                delay(TICK_MS)
                onTick()
            }
        }
        Log.i(TAG, "Sensors on")
    }

    private fun stopSensors() {
        if (!sensorsOn) return
        sensorManager.unregisterListener(this)
        tickJob?.cancel()
        tickJob = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        sensorsOn = false
        lastResult = null
        Log.i(TAG, "Sensors off")
    }

    private fun onTick() {
        val s = store.load()
        if (!s.monitoringEnabled || !s.isActiveAt(ZonedDateTime.now()) || !s.useHeartRateDetector) {
            reconcile()
            return
        }
        // Keep the wake lock alive for long windows.
        wakeLock?.acquire(WAKELOCK_MAX_MS)
        detector.sensitivity = s.sensitivity

        val now = System.currentTimeMillis()
        val r = detector.evaluate(now)
        lastResult = r
        if (r.triggered) {
            detector.markTriggered(now)
            AlertDispatcher.trigger(this, SleepEvent.SOURCE_DETECTOR, r.detail)
        }
        publish(force = r.triggered)
    }

    // ------------------------------------------------------------------ sensors

    override fun onSensorChanged(event: SensorEvent) {
        // Sensor timestamps are nanoseconds since boot; convert to wall-clock millis.
        val t = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L
        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                if (event.accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_LOW) detector.onHeartRate(event.values[0], t)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val (x, y, z) = event.values
                detector.onAccelerometer(sqrt((x * x + y * y + z * z).toDouble()), t)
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
            detectorRunning = sensorsOn,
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

    private fun windowPendingIntent(): PendingIntent = PendingIntent.getForegroundService(
        this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun scheduleWindowAlarm(at: ZonedDateTime?) {
        val am = getSystemService(AlarmManager::class.java)
        val pi = windowPendingIntent()
        if (at == null) { am.cancel(pi); return }
        val millis = at.toInstant().toEpochMilli() + 1000
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
    }

    private fun cancelWindowAlarm() {
        getSystemService(AlarmManager::class.java).cancel(windowPendingIntent())
    }

    companion object {
        private const val TAG = "WakeMeUpMonitor"
        const val ACTION_CHECK = "com.cloudydaygames.wakemeup.CHECK"
        const val ACTION_STOP = "com.cloudydaygames.wakemeup.STOP"
        private const val CHANNEL_ID = "wake_me_up_monitoring"
        private const val NOTIFICATION_ID = 2001

        private const val TICK_MS = 60_000L
        private const val STATUS_EVERY_MS = 5 * 60_000L
        private const val ACCEL_PERIOD_US = 100_000          // 10 Hz
        private const val BATCH_LATENCY_US = 10_000_000      // let the sensor hub batch up to 10 s
        private const val WAKELOCK_MAX_MS = 10 * 60_000L     // renewed every tick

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
