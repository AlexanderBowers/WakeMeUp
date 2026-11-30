package com.cloudydaygames.wakemeup

import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState

/** Receives user-activity state changes from Health Services. */
class SleepListenerService : PassiveListenerService() {

    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        if (info.userActivityState != UserActivityState.USER_ACTIVITY_ASLEEP) return

        val config = AlertScheduleConfig(this)
        if (!config.isMonitoringEnabled) return
        if (!config.isAlertPermittedNow()) return
        if (config.isInCooldown()) return

        config.markAlerted()
        AlertPlayer.play(applicationContext, config, "Sleep detected")
    }
}
