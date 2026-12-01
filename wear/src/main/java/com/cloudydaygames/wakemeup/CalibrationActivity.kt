package com.cloudydaygames.wakemeup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * Measures the wearer's own resting *awake* heart rate: sit comfortably, awake, for two
 * minutes. The median of the readings becomes the reference the detector compares against.
 * Nothing here assumes a "normal" heart rate.
 */
class CalibrationActivity : ComponentActivity(), SensorEventListener {

    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var hrText: TextView
    private lateinit var button: Button

    private val samples = mutableListOf<Float>()
    private var measuring = false
    private var startedAt = 0L
    private var timer: CountDownTimer? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else body.text = "Heart-rate permission is needed to calibrate."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        title = TextView(this).apply { textSize = 15f; gravity = Gravity.CENTER; text = "Calibrate" }
        body = TextView(this).apply {
            textSize = 12f; gravity = Gravity.CENTER
            text = "Sit comfortably, awake, and keep still for 2 minutes."
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        hrText = TextView(this).apply { textSize = 26f; gravity = Gravity.CENTER; text = "" }
        button = Button(this).apply {
            text = "Start"; isAllCaps = false
            setOnClickListener { if (measuring) cancel() else startClicked() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
            addView(title); addView(body); addView(hrText); addView(button)
        })
        restingHr(this)?.let { body.text = "Current resting heart rate: ${it.roundToInt()} bpm.\n\n" + body.text }
    }

    private fun startClicked() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED) begin()
        else permission.launch(Manifest.permission.BODY_SENSORS)
    }

    private fun begin() {
        val hr = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        if (hr == null) { body.text = "No heart-rate sensor available."; return }
        samples.clear()
        measuring = true
        startedAt = System.currentTimeMillis()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sensorManager.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL)
        button.text = "Cancel"
        body.text = "Stay relaxed and awake. Measuring…"
        timer = object : CountDownTimer(WARMUP_MS + MEASURE_MS, 1000) {
            override fun onTick(left: Long) {
                title.text = "%d:%02d".format(left / 60_000, (left / 1000) % 60)
            }
            override fun onFinish() = finishMeasurement()
        }.start()
    }

    private fun cancel() {
        stop()
        title.text = "Calibrate"
        body.text = "Cancelled. Sit comfortably, awake, and keep still for 2 minutes."
        button.text = "Start"
    }

    private fun stop() {
        measuring = false
        timer?.cancel()
        sensorManager.unregisterListener(this)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun finishMeasurement() {
        stop()
        title.text = "Calibrate"
        button.text = "Again"
        if (samples.size < MIN_SAMPLES) {
            body.text = "Not enough readings (${samples.size}). Make sure the watch is snug on your wrist and try again."
            return
        }
        val resting = samples.sorted()[samples.size / 2].toDouble()
        saveRestingHr(this, resting)
        DebugLog.event(this, "calibrated", "resting=${resting.roundToInt()} samples=${samples.size}")
        hrText.text = "${resting.roundToInt()} bpm"
        body.text = "Your resting heart rate is saved. Sleep is detected relative to this."
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!measuring || event.sensor.type != Sensor.TYPE_HEART_RATE) return
        val bpm = event.values[0]
        if (bpm < 30f || event.accuracy < SensorManager.SENSOR_STATUS_ACCURACY_LOW) return
        hrText.text = "${bpm.roundToInt()} bpm"
        if (System.currentTimeMillis() - startedAt >= WARMUP_MS) samples += bpm
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    companion object {
        /** Ignore the first readings while the sensor settles. */
        private const val WARMUP_MS = 20_000L
        private const val MEASURE_MS = 120_000L
        private const val MIN_SAMPLES = 40

        private fun prefs(context: Context) =
            context.getSharedPreferences("wake_me_up_watch_state", Context.MODE_PRIVATE)

        fun restingHr(context: Context): Double? {
            val p = prefs(context)
            if (p.getString("restingSource", null) != "calibrated") return null
            return p.getFloat("restingHr", 0f).takeIf { it > 0f }?.toDouble()
        }

        fun restingSource(context: Context): String? = prefs(context).getString("restingSource", null)

        fun saveRestingHr(context: Context, bpm: Double) {
            prefs(context).edit()
                .putFloat("restingHr", bpm.toFloat())
                .putInt("restingSchema", 2)
                .putString("restingSource", "calibrated")
                .putLong("calibratedAt", System.currentTimeMillis())
                .apply()
        }
    }
}
