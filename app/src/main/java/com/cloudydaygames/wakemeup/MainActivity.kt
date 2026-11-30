package com.cloudydaygames.wakemeup

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import com.google.common.util.concurrent.ListenableFuture
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ExecutionException

class MainActivity : ComponentActivity() {

    private val config by lazy { AlertScheduleConfig(this) }

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var startText: TextView
    private lateinit var endText: TextView
    private lateinit var modeBtn: Button
    private lateinit var patternBtn: Button
    private val dayButtons = mutableMapOf<DayOfWeek, Button>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasActivityPermission()) startMonitoring()
        else toast("Physical activity permission is required")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        refresh()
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

    private fun buildUi(): ViewGroup {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(32), dp(20), dp(40))   // extra room for round screens
        }

        statusText = label(12f)
        toggleBtn = button("Start", dp(140)) { onToggleClicked() }

        startText = label(12f)
        endText = label(12f)

        modeBtn = button("", dp(150)) {
            val all = AlertMode.values()
            config.saveAlertMode(all[(config.getAlertMode().ordinal + 1) % all.size]); refresh()
        }
        patternBtn = button("", dp(150)) {
            val all = VibrationPattern.values()
            config.saveVibrationPattern(all[(config.getVibrationPattern().ordinal + 1) % all.size]); refresh()
        }

        column.addView(statusText)
        column.addView(toggleBtn)

        column.addView(sectionTitle("Active hours"))
        column.addView(row(
            button("-") { config.setStartHour(config.getStartHour() - 1); refresh() },
            startText,
            button("+") { config.setStartHour(config.getStartHour() + 1); refresh() }
        ))
        column.addView(row(
            button("-") { config.setEndHour(config.getEndHour() - 1); refresh() },
            endText,
            button("+") { config.setEndHour(config.getEndHour() + 1); refresh() }
        ))

        column.addView(sectionTitle("Active days"))
        val days = DayOfWeek.values().toList()
        listOf(days.subList(0, 4), days.subList(4, 7)).forEach { group ->
            column.addView(row(*group.map { d ->
                button(d.getDisplayName(TextStyle.SHORT, Locale.getDefault()), dp(44)) {
                    config.toggleDay(d); refresh()
                }.also { dayButtons[d] = it }
            }.toTypedArray()))
        }

        column.addView(sectionTitle("Alert"))
        column.addView(modeBtn)
        column.addView(patternBtn)
        column.addView(button("Test alert", dp(150)) {
            AlertPlayer.play(this, config, "Test alert")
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
        val on = config.isMonitoringEnabled
        statusText.text = if (on) "Watching for sleep" else "Off"
        toggleBtn.text = if (on) "Stop" else "Start"
        startText.text = "From %02d:00".format(config.getStartHour())
        endText.text = "Until %02d:00".format(config.getEndHour())
        modeBtn.text = config.getAlertMode().label
        patternBtn.text = "Pattern: ${config.getVibrationPattern().label}"
        patternBtn.isEnabled = config.getAlertMode() != AlertMode.SOUND_ONLY
        dayButtons.forEach { (day, btn) -> btn.alpha = if (config.isDayActive(day)) 1f else 0.35f }
    }

    // ---------------------------------------------------------------- Monitoring

    private fun onToggleClicked() {
        if (config.isMonitoringEnabled) stopMonitoring() else checkPermissionsAndStart()
    }

    private fun hasActivityPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (!hasActivityPermission()) needed += Manifest.permission.ACTIVITY_RECOGNITION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.POST_NOTIFICATIONS

        if (needed.isEmpty()) startMonitoring() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun startMonitoring() {
        SleepMonitor.start(this).onResult(
            onSuccess = {
                config.isMonitoringEnabled = true
                refresh()
                toast("Wake Me Up is on")
            },
            onFailure = { e ->
                statusText.text = "Couldn't start"
                toast("Error: ${e.message}")
            }
        )
    }

    private fun stopMonitoring() {
        SleepMonitor.stop(this).onResult(
            onSuccess = {
                config.isMonitoringEnabled = false
                refresh()
                toast("Wake Me Up is off")
            },
            onFailure = { e -> toast("Error: ${e.message}") }
        )
    }

    /** Runs [onSuccess] or [onFailure] on the main thread when the future completes. */
    private fun ListenableFuture<*>.onResult(onSuccess: () -> Unit, onFailure: (Throwable) -> Unit) {
        addListener({
            try {
                get()
                onSuccess()
            } catch (e: ExecutionException) {
                onFailure(e.cause ?: e)
            } catch (e: Exception) {
                onFailure(e)
            }
        }, ContextCompat.getMainExecutor(this@MainActivity))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
