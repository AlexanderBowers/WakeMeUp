package com.cloudydaygames.wakemeup

import com.cloudydaygames.wakemeup.shared.DataLayer
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent
import com.cloudydaygames.wakemeup.shared.WakeSettings
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/** Receives settings edits and commands from the phone app. */
class WatchDataListener : WearableListenerService() {

    override fun onDataChanged(events: DataEventBuffer) {
        val store = SettingsStore(this)
        events.forEach { e ->
            if (e.type != DataEvent.TYPE_CHANGED) return@forEach
            if (e.dataItem.uri.path != DataLayer.PATH_SETTINGS) return@forEach
            val incoming = WakeSettings.fromDataMap(DataMapItem.fromDataItem(e.dataItem).dataMap)
            if (store.saveIfNewer(incoming)) Monitoring.apply(this, incoming)
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            DataLayer.MSG_TEST_ALERT ->
                AlertDispatcher.trigger(this, SleepEvent.SOURCE_TEST, "Sent from phone", isTest = true)
            DataLayer.MSG_REQUEST_STATUS -> Monitoring.publishStatus(this)
            DataLayer.MSG_DISMISS -> AlertPlayer.stop(this, notifyOther = false, reason = "dismissed on phone")
        }
    }
}
