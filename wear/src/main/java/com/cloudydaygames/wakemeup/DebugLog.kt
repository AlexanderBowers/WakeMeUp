package com.cloudydaygames.wakemeup

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Append-only CSV log in the app's private files dir, for tuning the detector.
 * Pull it with:  adb exec-out run-as com.cloudydaygames.wakemeup cat files/detector_log.csv
 */
object DebugLog {
    private const val TAG = "WakeMeUpLog"
    private const val FILE = "detector_log.csv"
    private const val MAX_BYTES = 2_000_000L
    private const val HEADER =
        "time,kind,hr_last_min,hr_samples,motion_std,accel_samples,quiet_pct,baseline_hr,window_hr,triggered,detail"
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    @Synchronized
    fun write(context: Context, kind: String, vararg fields: Any?) {
        val line = buildString {
            append(LocalDateTime.now().format(fmt)).append(',').append(kind)
            fields.forEach { f ->
                append(',')
                val s = when (f) {
                    null -> ""
                    is Double -> "%.3f".format(f)
                    else -> f.toString()
                }
                append(if (s.contains(',') || s.contains('"')) "\"" + s.replace("\"", "\"\"") + "\"" else s)
            }
        }
        Log.i(TAG, line)
        try {
            val file = File(context.filesDir, FILE)
            if (file.exists() && file.length() > MAX_BYTES) {
                file.renameTo(File(context.filesDir, "$FILE.old"))
            }
            if (!file.exists()) file.writeText(HEADER + "\n")
            file.appendText(line + "\n")
        } catch (e: Exception) {
            Log.w(TAG, "write failed", e)
        }
    }

    /** One-off event with just a description. */
    fun event(context: Context, kind: String, detail: String) =
        write(context, kind, null, null, null, null, null, null, null, null, detail)
}
