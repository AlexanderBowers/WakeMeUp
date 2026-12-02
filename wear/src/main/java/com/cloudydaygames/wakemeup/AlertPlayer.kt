package com.cloudydaygames.wakemeup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.cloudydaygames.wakemeup.shared.AlertMode
import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.WakeSettings
import kotlinx.coroutines.launch

/**
 * Plays the wake-up alert on the watch.
 *
 * With [WakeSettings.persistentAlarm] (default, for heavy sleepers): vibration at full
 * strength, nearly continuous, plus looping alarm sound if sound is on, and a full-screen
 * "I'm awake" screen. It keeps going until dismissed on the watch or phone, with a
 * [MAX_ALARM_MS] safety stop. Otherwise: the chosen pattern a few times.
 */
object AlertPlayer {

    private const val CHANNEL_ID = "wake_me_up_alarm_v2"
    const val NOTIFICATION_ID = 1001
    const val ACTION_STOPPED = "com.cloudydaygames.wakemeup.ALARM_STOPPED"
    private const val SHORT_SOUND_MS = 8_000L
    private const val VIBRATION_REPEATS = 3
    /** Safety stop so a forgotten alarm can't drain the battery overnight. */
    private const val MAX_ALARM_MS = 30 * 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null

    @Volatile var ringing = false
        private set

    fun play(context: Context, settings: WakeSettings, text: String) {
        val app = context.applicationContext
        stopOutputs(app)
        ringing = settings.persistentAlarm
        val mode = settings.alertMode

        showNotification(app, text, settings.persistentAlarm)
        if (mode == AlertMode.VIBRATE_ONLY || mode == AlertMode.BOTH) vibrate(app, settings)
        if (mode == AlertMode.SOUND_ONLY || mode == AlertMode.BOTH) playSound(app, loop = settings.persistentAlarm)

        if (settings.persistentAlarm) {
            handler.postDelayed({ stop(app, notifyOther = false, reason = "safety timeout") }, MAX_ALARM_MS)
        } else {
            handler.postDelayed({ runCatching { ringtone?.stop() } }, SHORT_SOUND_MS)
        }
    }

    /** "I'm awake": stop everything here and (unless the other device told us) on the phone too. */
    fun stop(context: Context, notifyOther: Boolean = true, reason: String = "dismissed") {
        val app = context.applicationContext
        val wasRinging = ringing
        ringing = false
        stopOutputs(app)
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        app.sendBroadcast(Intent(ACTION_STOPPED).setPackage(app.packageName))
        if (wasRinging) DebugLog.event(app, "alarm_stopped", reason)
        if (notifyOther) {
            WatchScope.launch { DataLayer.sendMessage(app, DataLayer.CAPABILITY_PHONE_APP, DataLayer.MSG_DISMISS) }
        }
    }

    private fun stopOutputs(context: Context) {
        handler.removeCallbacksAndMessages(null)
        runCatching { vibrator(context).cancel() }
        runCatching { ringtone?.stop() }
        ringtone = null
    }

    private fun showNotification(context: Context, text: String, persistent: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Wake Me Up alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)          // we drive sound and vibration ourselves
                enableVibration(false)
                setBypassDnd(true)
            }
        )
        val screen = PendingIntent.getActivity(
            context, 0,
            Intent(context, WatchAlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val dismiss = PendingIntent.getBroadcast(
            context, 0, Intent(context, AlarmDismissReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Wake up!")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(screen)
            .addAction(0, "I'm awake", dismiss)
            .setDeleteIntent(dismiss)
        if (persistent) builder.setOngoing(true).setFullScreenIntent(screen, true) else builder.setAutoCancel(true)
        nm.notify(NOTIFICATION_ID, builder.build())
    }

    private fun vibrator(context: Context): Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

    private fun vibrate(context: Context, settings: WakeSettings) {
        val v = vibrator(context)
        val effect = if (settings.persistentAlarm) {
            // 1 s at full strength, 150 ms gap, repeat until cancelled.
            if (v.hasAmplitudeControl()) VibrationEffect.createWaveform(longArrayOf(0, 1000, 150), intArrayOf(0, 255, 0), 1)
            else VibrationEffect.createWaveform(longArrayOf(0, 1000, 150), 1)
        } else {
            val p = settings.vibrationPattern
            val timings = (1..VIBRATION_REPEATS).flatMap { i ->
                p.timings.mapIndexed { idx, t -> if (idx == 0 && i > 1) 400L else t }
            }.toLongArray()
            val amps = (1..VIBRATION_REPEATS).flatMap { p.amplitudes.toList() }.toIntArray()
            if (v.hasAmplitudeControl()) VibrationEffect.createWaveform(timings, amps, -1)
            else VibrationEffect.createWaveform(timings, -1)
        }
        // Alarm usage so it keeps vibrating with the screen off / app in the background.
        if (Build.VERSION.SDK_INT >= 33) {
            v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        }
    }

    private fun playSound(context: Context, loop: Boolean) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val r = RingtoneManager.getRingtone(context, uri) ?: return
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (loop) r.isLooping = true
            r.play()
            ringtone = r
        } catch (_: Exception) {
        }
    }
}

/** "I'm awake" from the notification (or the notification being swiped away). */
class AlarmDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AlertPlayer.stop(context)
}
