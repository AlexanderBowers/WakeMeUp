package com.cloudydaygames.wakemeup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat

object AlertPlayer {

    private const val CHANNEL_ID = "wake_me_up_alerts"
    private const val NOTIFICATION_ID = 1001
    private const val SOUND_DURATION_MS = 6000L

    /** Plays the configured alert. [onDone] is called once any sound has finished. */
    fun play(context: Context, config: AlertScheduleConfig, text: String, onDone: () -> Unit = {}) {
        val mode = config.getAlertMode()

        showNotification(context, text)

        if (mode == AlertMode.VIBRATE_ONLY || mode == AlertMode.BOTH) vibrate(context, config)

        if (mode == AlertMode.SOUND_ONLY || mode == AlertMode.BOTH) {
            playSound(context, onDone)
        } else {
            onDone()
        }
    }

    private fun showNotification(context: Context, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Wake Me Up alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)          // we handle sound and vibration ourselves
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Wake up!")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun vibrate(context: Context, config: AlertScheduleConfig) {
        val pattern = config.getVibrationPattern()
        val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(pattern.timings, pattern.amplitudes, -1)
        } else {
            VibrationEffect.createWaveform(pattern.timings, -1)
        }
        vibrator.vibrate(effect)
    }

    private fun playSound(context: Context, onDone: () -> Unit) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            if (ringtone == null) { onDone(); return }
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { ringtone.stop() }
                onDone()
            }, SOUND_DURATION_MS)
        } catch (_: Exception) {
            onDone()
        }
    }
}
