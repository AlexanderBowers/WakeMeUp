package com.cloudydaygames.wakemeup.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** App-lifetime scope for fire-and-forget Data Layer messages. */
val PhoneScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Rings the phone when the watch detects sleep: an "insistent" alarm-sound notification
 * (repeats until dismissed or 2 minutes pass) that opens a full-screen [AlarmActivity].
 */
object PhoneAlarm {
    // Channel settings (sound) can't change after creation, so bump the id if they ever need to.
    private const val CHANNEL_ID = "sleep_alarm_v1"
    const val NOTIFICATION_ID = 4001
    private const val TIMEOUT_MS = 2 * 60_000L
    /** With "keep alarming until I dismiss": same safety stop as the watch. */
    private const val PERSISTENT_TIMEOUT_MS = 30 * 60_000L

    fun ring(context: Context, event: SleepEvent) {
        val nm = context.getSystemService(NotificationManager::class.java)
        ensureChannel(nm)

        val fullScreen = PendingIntent.getActivity(
            context, 0,
            Intent(context, AlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(AlarmActivity.EXTRA_SOURCE, event.source)
                .putExtra(AlarmActivity.EXTRA_TEST, event.isTest),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val dismiss = PendingIntent.getBroadcast(
            context, 1, Intent(context, AlarmDismissReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(if (event.isTest) "Test: Wake up!" else "Wake up!")
            .setContentText("Your watch detected you falling asleep")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreen, true)
            .setContentIntent(fullScreen)
            .addAction(0, "I'm awake", dismiss)
            .setAutoCancel(true)
            .setTimeoutAfter(if (SettingsStore(context).load().persistentAlarm) PERSISTENT_TIMEOUT_MS else TIMEOUT_MS)
            .build()
            .apply { flags = flags or Notification.FLAG_INSISTENT }

        nm.notify(NOTIFICATION_ID, notification)
    }

    /** "I'm awake": silence the phone and (unless the watch told us) stop the watch alarm too. */
    fun stop(context: Context, notifyWatch: Boolean = true) {
        val app = context.applicationContext
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        if (notifyWatch) {
            PhoneScope.launch {
                DataLayer.sendMessage(app, DataLayer.CAPABILITY_WATCH_APP, DataLayer.MSG_DISMISS)
            }
        }
    }

    /** False on Android 14+ if the user hasn't allowed full-screen alarms for this app. */
    fun canUseFullScreen(context: Context): Boolean =
        Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Sleep alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Rings when your watch detects you falling asleep"
                setSound(
                    sound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 400, 800, 400, 800)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }
}

class AlarmDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PhoneAlarm.stop(context)
}

/** Full-screen "Wake up!" screen shown over the lock screen. */
class AlarmActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: ""
        val isTest = intent.getBooleanExtra(EXTRA_TEST, false)

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.errorContainer) {
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(if (isTest) "Test alarm" else "Wake up!", fontSize = 48.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(12.dp))
                        Text("Your watch thinks you dozed off.", style = MaterialTheme.typography.titleMedium)
                        if (source.isNotEmpty()) Text(source, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(48.dp))
                        Button(
                            onClick = { PhoneAlarm.stop(this@AlarmActivity); finish() },
                            modifier = Modifier.fillMaxWidth().height(72.dp)
                        ) { Text("I'm awake", fontSize = 24.sp) }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TEST = "test"
    }
}
