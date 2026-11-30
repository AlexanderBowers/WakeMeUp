package com.cloudydaygames.wakemeup

import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import com.cloudydaygames.wakemeup.shared.SettingsStore
import com.cloudydaygames.wakemeup.shared.SleepEvent

/** Receives Wear OS Health Services' own "user is asleep" signal. */
class SleepListenerService : PassiveListenerService() {

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        DebugLog.event(this, "system_activity", info.userActivityState.toString())
        if (info.userActivityState != UserActivityState.USER_ACTIVITY_ASLEEP) return
        if (!SettingsStore(this).load().useSystemSleepSignal) return
        AlertDispatcher.trigger(this, SleepEvent.SOURCE_SYSTEM, "Wear OS reported the wearer is asleep")
    }
}
