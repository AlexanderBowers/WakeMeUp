package com.cloudydaygames.wakemeup

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.cloudydaygames.wakemeup.shared.AlertMode
import com.cloudydaygames.wakemeup.shared.Sensitivity
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.VibrationPattern
import com.cloudydaygames.wakemeup.shared.WakeSettings
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val store by lazy { SettingsStore(this) }
    private val settings get() = store.load()

    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var startText: TextView
    private lateinit var endText: TextView
    private lateinit var sensitivityBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var patternBtn: Button
    private lateinit var bgPermBtn: Button
    private lateinit var exactBtn: Button
    private lateinit var persistBtn: Button
    private lateinit var restingText: TextView
    private val dayButtons = mutableMapOf<DayOfWeek, Button>()

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 5000) }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!has(Manifest.permission.BODY_SENSORS)) toast("Heart-rate permission is needed for sleep detection")
        startMonitoring()
    }

    private val bgPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        // If monitoring was turned on from the phone while we couldn't start, finish starting now.
        val s = settings
        if (s.monitoringEnabled && !MonitorService.running) Monitoring.apply(this, s)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(text: String, width: Int = WRAP_CONTENT, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 11f
        isAllCaps = false
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(dp(10), dp(4), dp(10), dp(4))
        layoutParams = LinearLayout.LayoutParams(width, dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
        setOnClickListener { onClick() }
    }

    private fun label(size: Float = 12f) = TextView(this).apply {
        textSize = size
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
    }

    private fun row(vararg views: android.view.View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        views.forEach { addView(it) }
    }

    private fun edit(change: (WakeSettings) -> WakeSettings) {
        Monitoring.updateFromWatch(this, change(settings))
        refresh()
    }

    private fun shiftMinutes(m: Int, delta: Int) = Math.floorMod(m + delta, 24 * 60)

    private fun buildUi(): ViewGroup {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(32), dp(20), dp(40))   // extra room for round screens
        }

        statusText = label(13f)
        detailText = label(10f).apply { alpha = 0.7f }
        toggleBtn = button("Start", dp(140)) { onToggleClicked() }
        bgPermBtn = button("Allow in background", dp(160)) {
            if (Build.VERSION.SDK_INT >= 33) bgPermissionLauncher.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        }

        startText = label(12f)
        endText = label(12f)

        sensitivityBtn = button("", dp(160)) {
            val all = Sensitivity.values()
            edit { it.copy(sensitivity = all[(it.sensitivity.ordinal + 1) % all.size]) }
        }
        modeBtn = button("", dp(150)) {
            val all = AlertMode.values()
            edit { it.copy(alertMode = all[(it.alertMode.ordinal + 1) % all.size]) }
        }
        patternBtn = button("", dp(150)) {
            val all = VibrationPattern.values()
            edit { it.copy(vibrationPattern = all[(it.vibrationPattern.ordinal + 1) % all.size]) }
        }

        restingText = label(10f).apply { alpha = 0.7f }
        exactBtn = button("Allow exact timing", dp(160)) {
            runCatching {
                startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .setData(android.net.Uri.parse("package:$packageName"))
                )
            }.onFailure {
                startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.parse("package:$packageName"))
                )
            }
        }

        column.addView(statusText)
        column.addView(detailText)
        column.addView(toggleBtn)
        column.addView(bgPermBtn)
        column.addView(exactBtn)
        column.addView(sectionTitle("Your heart rate"))
        column.addView(restingText)
        column.addView(button("Calibrate (2 min)", dp(160)) {
            startActivity(android.content.Intent(this, CalibrationActivity::class.java))
        })

        column.addView(sectionTitle("Active hours"))
        column.addView(row(
            button("-") { edit { it.copy(startMinute = shiftMinutes(it.startMinute, -30)) } },
            startText,
            button("+") { edit { it.copy(startMinute = shiftMinutes(it.startMinute, 30)) } }
        ))
        column.addView(row(
            button("-") { edit { it.copy(endMinute = shiftMinutes(it.endMinute, -30)) } },
            endText,
            button("+") { edit { it.copy(endMinute = shiftMinutes(it.endMinute, 30)) } }
        ))

        column.addView(sectionTitle("Active days"))
        val days = DayOfWeek.values().toList()
        listOf(days.subList(0, 4), days.subList(4, 7)).forEach { group ->
            column.addView(row(*group.map { d ->
                button(d.getDisplayName(TextStyle.SHORT, Locale.getDefault()), dp(44)) {
                    edit { it.withDayToggled(d) }
                }.also { dayButtons[d] = it }
            }.toTypedArray()))
        }

        column.addView(sectionTitle("Sensitivity"))
        column.addView(sensitivityBtn)

        persistBtn = button("", dp(160)) { edit { it.copy(persistentAlarm = !it.persistentAlarm) } }

        column.addView(sectionTitle("Alert"))
        column.addView(persistBtn)
        column.addView(modeBtn)
        column.addView(patternBtn)
        column.addView(button("Test alert", dp(150)) {
            AlertDispatcher.trigger(this, SleepEvent.SOURCE_TEST, "Pressed on watch", isTest = true)
        })

        return ScrollView(this).apply {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun sectionTitle(text: String) = label(10f).apply {
        this.text = text.uppercase()
        alpha = 0.6f
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun refresh() {
        val s = settings
        val st = MonitorService.latest
        val on = s.monitoringEnabled

        statusText.text = when {
            !on -> "Off"
            st.problem.isNotEmpty() -> "Needs attention"
            st.detectorRunning -> "Watching for sleep"
            st.inWindow -> "On (system signal only)"
            else -> "On · waiting for ${WakeSettings.fmt(s.startMinute)}"
        }
        detailText.text = when {
            !on -> "Active ${s.windowLabel()}"
            st.problem.isNotEmpty() -> st.problem
            st.detectorRunning -> buildString {
                append(if (st.lastHeartRate > 0) "HR ${st.lastHeartRate}" else "HR --")
                if (st.baselineHeartRate > 0) append(" · resting ${st.baselineHeartRate}")
                append(" · quiet ${st.stillMinutes}m")
            }
            else -> ""
        }
        toggleBtn.text = if (on) "Stop" else "Start"
        bgPermBtn.visibility = if (Build.VERSION.SDK_INT >= 33 && has(Manifest.permission.BODY_SENSORS) &&
            !has(Manifest.permission.BODY_SENSORS_BACKGROUND)) android.view.View.VISIBLE else android.view.View.GONE

        exactBtn.visibility = if (Build.VERSION.SDK_INT >= 31 &&
            !getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()
        ) android.view.View.VISIBLE else android.view.View.GONE
        val resting = CalibrationActivity.restingHr(this)
        restingText.text = when {
            s.hrFlat -> "Movement-only mode (set on phone)"
            resting == null -> "Not calibrated yet. Until then, only the Wear OS sleep signal can alert."
            else -> "Resting: ${resting.toInt()} bpm (${CalibrationActivity.restingSource(this) ?: "learned"})"
        }
        startText.text = "From ${WakeSettings.fmt(s.startMinute)}"
        endText.text = "Until ${WakeSettings.fmt(s.endMinute)}"
        sensitivityBtn.text = s.sensitivity.label
        modeBtn.text = s.alertMode.label
        patternBtn.text = "Pattern: ${s.vibrationPattern.label}"
        persistBtn.text = if (s.persistentAlarm) "Until I dismiss (max)" else "Short alert"
        patternBtn.isEnabled = s.alertMode != AlertMode.SOUND_ONLY && !s.persistentAlarm
        dayButtons.forEach { (day, btn) -> btn.alpha = if (s.isDayActive(day)) 1f else 0.35f }
    }

    // ---------------------------------------------------------------- Monitoring

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun onToggleClicked() {
        if (settings.monitoringEnabled) {
            edit { it.copy(monitoringEnabled = false) }
            toast("Wake Me Up is off")
        } else {
            val needed = buildList {
                if (!has(Manifest.permission.BODY_SENSORS)) add(Manifest.permission.BODY_SENSORS)
                if (!has(Manifest.permission.ACTIVITY_RECOGNITION)) add(Manifest.permission.ACTIVITY_RECOGNITION)
                if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (needed.isEmpty()) startMonitoring() else permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startMonitoring() {
        edit { it.copy(monitoringEnabled = true) }
        toast("Wake Me Up is on")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
