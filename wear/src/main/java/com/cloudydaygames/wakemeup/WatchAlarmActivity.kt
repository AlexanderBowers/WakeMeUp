package com.cloudydaygames.wakemeup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/** Full-screen alarm on the watch with one big "I'm awake" button. */
class WatchAlarmActivity : ComponentActivity() {

    private val stopped = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AlertPlayer.ringing) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dp = resources.displayMetrics.density

        val title = TextView(this).apply {
            text = "Wake up!"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val button = Button(this).apply {
            text = "I'm awake"
            textSize = 18f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams((150 * dp).toInt(), (70 * dp).toInt()).apply {
                topMargin = (14 * dp).toInt()
            }
            setOnClickListener {
                AlertPlayer.stop(this@WatchAlarmActivity)
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(140, 20, 20))
            addView(title)
            addView(button)
        })
        ContextCompat.registerReceiver(this, stopped, IntentFilter(AlertPlayer.ACTION_STOPPED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(stopped) }
        super.onDestroy()
    }
}
