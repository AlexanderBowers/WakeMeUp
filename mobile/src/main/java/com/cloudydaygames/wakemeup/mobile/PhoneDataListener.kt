package com.cloudydaygames.wakemeup.mobile

import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.HistoryStore
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.WakeSettings
import com.cloudydaygames.wakemeup.shared.WatchStatus
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.flow.MutableStateFlow

/** Bumped whenever something from the watch changes, so an open UI can reload. */
object PhoneState {
    val version = MutableStateFlow(0L)
    fun changed() { version.value = System.nanoTime() }
}

class PhoneDataListener : WearableListenerService() {

    override fun onDataChanged(events: DataEventBuffer) {
        val store = SettingsStore(this)
        var changed = false
        events.forEach { e ->
            if (e.type != DataEvent.TYPE_CHANGED) return@forEach
            val map = DataMapItem.fromDataItem(e.dataItem).dataMap
            when (e.dataItem.uri.path) {
                DataLayer.PATH_SETTINGS -> changed = store.saveIfNewer(WakeSettings.fromDataMap(map)) || changed
                DataLayer.PATH_STATUS -> {
                    val incoming = WatchStatus.fromDataMap(map)
                    appendLog(
                        "status", incoming.updatedAt, incoming.inWindow, incoming.detectorRunning,
                        incoming.lastHeartRate, incoming.baselineHeartRate, incoming.stillMinutes, incoming.problem
                    )
                    if (incoming.updatedAt >= (store.loadStatus()?.updatedAt ?: 0L)) {
                        store.saveStatus(incoming)
                        changed = true
                    }
                }
                DataLayer.PATH_EVENT -> {
                    val event = SleepEvent.fromDataMap(map)
                    appendLog("event", event.timeMillis, event.source, event.detail, event.isTest)
                    if (HistoryStore(this).add(event)) {
                        changed = true
                        val fresh = System.currentTimeMillis() - event.timeMillis < FRESH_MILLIS
                        if (fresh && store.load().phoneAlarm) PhoneAlarm.ring(this, event)
                    }
                }
            }
        }
        if (changed) PhoneState.changed()
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == DataLayer.MSG_DISMISS) {
            PhoneAlarm.stop(this, notifyWatch = false)
            appendLog("dismissed_on_watch")
        }
    }

    /** Debug: every status/event received from the watch, in files/watch_updates.csv. */
    private fun appendLog(kind: String, vararg fields: Any?) {
        runCatching {
            val f = java.io.File(filesDir, "watch_updates.csv")
            if (!f.exists()) f.writeText("received,kind,fields...\n")
            val now = java.time.LocalDateTime.now().withNano(0)
            f.appendText(listOf(now, kind, *fields).joinToString(",") { it.toString().replace(',', ';') } + "\n")
        }
    }

    companion object {
        /** Events that arrive later than this (phone was out of range) are logged but don't ring. */
        const val FRESH_MILLIS = 3 * 60_000L
    }
}
