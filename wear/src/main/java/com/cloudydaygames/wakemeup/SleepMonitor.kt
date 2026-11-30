package com.cloudydaygames.wakemeup

import android.content.Context
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.PassiveListenerConfig
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors

/**
 * Registers for Wear OS Health Services user-activity updates, which report
 * when the watch decides the wearer is asleep (UserActivityState.USER_ACTIVITY_ASLEEP).
 */
object SleepMonitor {
    private const val TAG = "WakeMeUpSleepMonitor"

    private val config = PassiveListenerConfig.builder()
        .setShouldUserActivityInfoBeRequested(true)
        .build()

    private fun client(context: Context) =
        HealthServices.getClient(context.applicationContext).passiveMonitoringClient

    fun start(context: Context): ListenableFuture<Void> =
        client(context).setPassiveListenerServiceAsync(SleepListenerService::class.java, config).logFailure("register")

    fun stop(context: Context): ListenableFuture<Void> =
        client(context).clearPassiveListenerServiceAsync().logFailure("clear")

    private fun <T> ListenableFuture<T>.logFailure(what: String): ListenableFuture<T> = also { f ->
        f.addListener({
            runCatching { f.get() }.onFailure { Log.w(TAG, "Passive $what failed", it) }
        }, MoreExecutors.directExecutor())
    }
}
