package com.cloudydaygames.wakemeup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.cloudydaygames.wakemeup.shared.AlertMode
import com.cloudydaygames.wakemeup.shared.WakeSettings

object AlertPlayer {

    private const val CHANNEL_ID = "wake_me_up_alerts"
    private const val NOTIFICATION_ID = 1001
    private const val SOUND_DURATION_MS = 8000L
    /** The vibration pattern is played this many times back to back. */
    private const val VIBRATION_REPEATS = 3

    fun play(context: Context, settings: WakeSettings, text: String) {
        val mode = settings.alertMode
        showNotification(context, text)
        if (mode == AlertMode.VIBRATE_ONLY || mode == AlertMode.BOTH) vibrate(context, settings)
        if (mode == AlertMode.SOUND_ONLY || mode == AlertMode.BOTH) playSound(context)
    }

    private fun showNotification(context: Context, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Wake Me Up alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)          // we handle sound and vibration ourselves
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)

        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Wake up!")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun vibrate(context: Context, settings: WakeSettings) {
        val pattern = settings.vibrationPattern
        val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        // Repeat the pattern with a short gap between repeats.
        val timings = (1..VIBRATION_REPEATS).flatMap { i ->
            pattern.timings.mapIndexed { idx, t -> if (idx == 0 && i > 1) 400L else t }
        }.toLongArray()
        val amplitudes = (1..VIBRATION_REPEATS).flatMap { pattern.amplitudes.toList() }.toIntArray()

        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(timings, amplitudes, -1)
        } else {
            VibrationEffect.createWaveform(timings, -1)
        }
        vibrator.vibrate(effect)
    }

    private fun playSound(context: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri) ?: return
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { ringtone.stop() } }, SOUND_DURATION_MS)
        } catch (_: Exception) {
        }
    }
}
