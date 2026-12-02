@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.cloudydaygames.wakemeup.mobile

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudydaygames.wakemeup.shared.AlertMode
import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.HistoryStore
import com.cloudydaygames.wakemeup.shared.Sensitivity
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.VibrationPattern
import com.cloudydaygames.wakemeup.shared.WakeSettings
import com.cloudydaygames.wakemeup.shared.WatchStatus
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                WakeMeUpScreen()
            }
        }
    }
}

private enum class WatchLink { CHECKING, CONNECTED, NO_APP, NO_WATCH }

@Composable
private fun WakeMeUpScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SettingsStore(context) }
    val history = remember { HistoryStore(context) }

    var settings by remember { mutableStateOf(store.load()) }
    var status by remember { mutableStateOf(store.loadStatus()) }
    var events by remember { mutableStateOf(history.all()) }
    var link by remember { mutableStateOf(WatchLink.CHECKING) }
    var watchName by remember { mutableStateOf("") }
    var fullScreenOk by remember { mutableStateOf(PhoneAlarm.canUseFullScreen(context)) }
    val version by PhoneState.version.collectAsState()

    fun reload() {
        settings = store.load(); status = store.loadStatus(); events = history.all()
        fullScreenOk = PhoneAlarm.canUseFullScreen(context)
    }

    fun edit(change: (WakeSettings) -> WakeSettings) {
        val updated = change(settings).copy(updatedAt = System.currentTimeMillis())
        store.save(updated)
        settings = updated
        scope.launch { DataLayer.putSettings(context, updated) }
    }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // Initial sync with the watch.
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        DataLayer.newestSettings(context)?.let { store.saveIfNewer(it) }
        DataLayer.newestStatus(context)?.let { if (it.updatedAt >= (store.loadStatus()?.updatedAt ?: 0)) store.saveStatus(it) }
        reload()
        val withApp = DataLayer.nodesWith(context, DataLayer.CAPABILITY_WATCH_APP)
        link = when {
            withApp.isNotEmpty() -> { watchName = withApp.first(); WatchLink.CONNECTED }
            DataLayer.connectedNodes(context).isNotEmpty() -> WatchLink.NO_APP
            else -> WatchLink.NO_WATCH
        }
        if (link == WatchLink.CONNECTED) DataLayer.sendMessage(context, DataLayer.CAPABILITY_WATCH_APP, DataLayer.MSG_REQUEST_STATUS)
    }
    LaunchedEffect(version) { if (version != 0L) reload() }

    Scaffold(topBar = { TopAppBar(title = { Text("Wake Me Up") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                StatusCard(
                    settings, status, link, watchName,
                    onToggle = { edit { it.copy(monitoringEnabled = !it.monitoringEnabled) } },
                    onTestWatch = {
                        scope.launch { DataLayer.sendMessage(context, DataLayer.CAPABILITY_WATCH_APP, DataLayer.MSG_TEST_ALERT) }
                    }
                )
            }
            if (!fullScreenOk) item {
                Section("Allow full-screen alarms") {
                    Text("So the phone alarm can wake the screen like a clock alarm.", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = {
                        if (Build.VERSION.SDK_INT >= 34) context.startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))
                        )
                    }) { Text("Open settings") }
                }
            }
            item { ScheduleSection(settings, ::edit) }
            item { DetectionSection(settings, ::edit) }
            item {
                AlertSection(settings, ::edit, onTestPhone = {
                    PhoneAlarm.ring(context, SleepEvent(System.currentTimeMillis(), SleepEvent.SOURCE_TEST, isTest = true))
                })
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("History", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (events.isNotEmpty()) TextButton(onClick = { history.clear(); events = emptyList() }) { Text("Clear") }
                }
            }
            if (events.isEmpty()) item {
                Text("No detections yet.", style = MaterialTheme.typography.bodyMedium)
            }
            items(events, key = { it.timeMillis }) { HistoryRow(it) }
        }
    }
}

@Composable
private fun StatusCard(
    s: WakeSettings, st: WatchStatus?, link: WatchLink, watchName: String,
    onToggle: () -> Unit, onTestWatch: () -> Unit
) {
    val on = s.monitoringEnabled
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                when (link) {
                    WatchLink.CHECKING -> "Looking for your watch…"
                    WatchLink.CONNECTED -> "Connected to $watchName"
                    WatchLink.NO_APP -> "Watch connected, but Wake Me Up isn't installed on it"
                    WatchLink.NO_WATCH -> "No watch connected. Changes will sync when it reconnects."
                },
                style = MaterialTheme.typography.labelLarge
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (on) "Monitoring on" else "Monitoring off",
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold
            )
            val detail = when {
                !on -> "Active ${s.windowLabel()} on selected days"
                st == null -> "Waiting for the watch to report in"
                st.problem.isNotEmpty() -> st.problem
                st.detectorRunning -> buildString {
                    append("Watching for sleep")
                    if (st.lastHeartRate > 0) append(" · HR ${st.lastHeartRate}")
                    if (st.baselineHeartRate > 0) append(" (resting ${st.baselineHeartRate})")
                    else if (!s.hrFlat) append(" · calibrate on the watch to enable heart-rate detection")
                    append(" · quiet ${st.stillMinutes} min")
                }
                st.inWindow -> "In active window (Wear OS sleep signal only)"
                else -> "Idle until ${WakeSettings.fmt(s.startMinute)}"
            }
            Text(detail, style = MaterialTheme.typography.bodyMedium)
            if (st != null && st.updatedAt > 0) {
                Text(
                    "Watch updated ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(st.updatedAt))}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onToggle) { Text(if (on) "Stop" else "Start") }
                OutlinedButton(onClick = onTestWatch, enabled = link == WatchLink.CONNECTED) { Text("Test watch alert") }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ScheduleSection(s: WakeSettings, edit: ((WakeSettings) -> WakeSettings) -> Unit) {
    val context = LocalContext.current
    fun pick(minute: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(context, { _, h, m -> onPicked(h * 60 + m) }, minute / 60, minute % 60,
            android.text.format.DateFormat.is24HourFormat(context)).show()
    }
    Section("Active hours") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { pick(s.startMinute) { v -> edit { it.copy(startMinute = v) } } }) {
                Text("From ${WakeSettings.fmt(s.startMinute)}")
            }
            FilledTonalButton(onClick = { pick(s.endMinute) { v -> edit { it.copy(endMinute = v) } } }) {
                Text("Until ${WakeSettings.fmt(s.endMinute)}")
            }
        }
        if (s.startMinute == s.endMinute) Text("Same start and end = all day", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DayOfWeek.values().forEach { d ->
                FilterChip(
                    selected = s.isDayActive(d),
                    onClick = { edit { it.withDayToggled(d) } },
                    label = { Text(d.getDisplayName(TextStyle.SHORT, Locale.getDefault())) }
                )
            }
        }
    }
}

@Composable
private fun DetectionSection(s: WakeSettings, edit: ((WakeSettings) -> WakeSettings) -> Unit) {
    Section("Detection") {
        SwitchRow("Heart rate + movement", "Lower heart rate while mostly quiet (tossing and turning is OK)", s.useHeartRateDetector) { v ->
            edit { it.copy(useHeartRateDetector = v) }
        }
        SwitchRow("Wear OS sleep detection", "The watch's own 'asleep' signal", s.useSystemSleepSignal) { v ->
            edit { it.copy(useSystemSleepSignal = v) }
        }
        SwitchRow(
            "My heart rate doesn't change much",
            "For example, because of some medications. Uses a longer, quieter stretch of movement instead.",
            s.hrFlat
        ) { v -> edit { it.copy(hrFlat = v) } }
        Text(
            "Heart rate is compared only with your own resting rate. Calibrate it on the watch: Wake Me Up → Calibrate.",
            style = MaterialTheme.typography.bodySmall
        )
        HorizontalDivider()
        Text("Sensitivity", style = MaterialTheme.typography.labelLarge)
        Sensitivity.values().forEach { level ->
            RadioRow(
                "${level.label}: ${level.quietPercent}% quiet over ${level.windowMinutes} min, HR ${level.hrDropPercent}% below awake",
                s.sensitivity == level
            ) { edit { it.copy(sensitivity = level) } }
        }
    }
}

@Composable
private fun AlertSection(s: WakeSettings, edit: ((WakeSettings) -> WakeSettings) -> Unit, onTestPhone: () -> Unit) {
    Section("Alerts") {
        SwitchRow(
            "Keep alarming until I dismiss",
            "Full-strength vibration (and sound, if on) until you tap \"I'm awake\". For heavy sleepers.",
            s.persistentAlarm
        ) { v -> edit { it.copy(persistentAlarm = v) } }
        Text("On the watch", style = MaterialTheme.typography.labelLarge)
        AlertMode.values().forEach { mode ->
            RadioRow(mode.label, s.alertMode == mode) { edit { it.copy(alertMode = mode) } }
        }
        if (s.alertMode != AlertMode.SOUND_ONLY && !s.persistentAlarm) {
            Text("Vibration pattern", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VibrationPattern.values().forEach { p ->
                    FilterChip(
                        selected = s.vibrationPattern == p,
                        onClick = { edit { it.copy(vibrationPattern = p) } },
                        label = { Text(p.label) }
                    )
                }
            }
        }
        HorizontalDivider()
        SwitchRow("Ring this phone too", "Full-screen alarm until you tap \"I'm awake\"", s.phoneAlarm) { v ->
            edit { it.copy(phoneAlarm = v) }
        }
        TextButton(onClick = onTestPhone) { Text("Test phone alarm") }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RadioRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun HistoryRow(e: SleepEvent) {
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            fmt.format(Date(e.timeMillis)) + if (e.isTest) "  (test)" else "",
            style = MaterialTheme.typography.bodyLarge
        )
        Text(e.source + if (e.detail.isNotEmpty()) " · ${e.detail}" else "", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider(Modifier.padding(top = 6.dp))
    }
}
