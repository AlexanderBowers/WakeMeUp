package com.cloudydaygames.wakemeup

import android.content.Context
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.PassiveListenerConfig
import com.google.common.util.concurrent.ListenableFuture

/**
 * Registers for Wear OS Health Services user-activity updates, which report
 * when the watch decides the wearer is asleep (UserActivityState.USER_ACTIVITY_ASLEEP).
 */
object SleepMonitor {

    private val config = PassiveListenerConfig.builder()
        .setShouldUserActivityInfoBeRequested(true)
        .build()

    private fun client(context: Context) =
        HealthServices.getClient(context.applicationContext).passiveMonitoringClient

    fun start(context: Context): ListenableFuture<Void> =
        client(context).setPassiveListenerServiceAsync(SleepListenerService::class.java, config)

    fun stop(context: Context): ListenableFuture<Void> =
        client(context).clearPassiveListenerServiceAsync()
}
