package com.cloudydaygames.wakemeup.shared

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.tasks.await

/**
 * The contract between the watch and phone apps over the Wearable Data Layer.
 *
 * Both apps MUST share the same applicationId and signing key, or Google Play
 * services will not deliver data between them.
 *
 *  - [PATH_SETTINGS]  written by either side when the user edits settings; newest `updatedAt` wins
 *  - [PATH_STATUS]    written by the watch when its monitoring state changes
 *  - [PATH_EVENT]     written by the watch each time it detects sleep (phone rings + logs it)
 *  - [MSG_TEST_ALERT] / [MSG_REQUEST_STATUS] are one-shot messages from phone to watch
 */
object DataLayer {
    private const val TAG = "WakeMeUpDataLayer"

    const val PATH_SETTINGS = "/wakemeup/settings"
    const val PATH_STATUS = "/wakemeup/status"
    const val PATH_EVENT = "/wakemeup/event"
    const val MSG_TEST_ALERT = "/wakemeup/test_alert"
    const val MSG_REQUEST_STATUS = "/wakemeup/request_status"
    /** "I'm awake" pressed on one device: stop the alarm on the other. Sent both ways. */
    const val MSG_DISMISS = "/wakemeup/dismiss"

    /** Declared in the watch app's res/values/wear.xml. */
    const val CAPABILITY_WATCH_APP = "wakemeup_watch_app"
    /** Declared in the phone app's res/values/wear.xml. */
    const val CAPABILITY_PHONE_APP = "wakemeup_phone_app"

    suspend fun putSettings(context: Context, s: WakeSettings) = put(context, PATH_SETTINGS, s.toDataMap())
    suspend fun putStatus(context: Context, s: WatchStatus) = put(context, PATH_STATUS, s.toDataMap())
    suspend fun putEvent(context: Context, e: SleepEvent) = put(context, PATH_EVENT, e.toDataMap())

    private suspend fun put(context: Context, path: String, map: DataMap) {
        try {
            val req = PutDataMapRequest.create(path).apply { dataMap.putAll(map) }
                .asPutDataRequest()
                .setUrgent()
            Wearable.getDataClient(context).putDataItem(req).await()
        } catch (e: Exception) {
            Log.w(TAG, "put $path failed", e)
        }
    }

    /** Reads [path] from every connected node (including this one). */
    private suspend fun readAll(context: Context, path: String): List<DataMap> = try {
        val uri = Uri.Builder().scheme("wear").authority("*").path(path).build()
        val buffer = Wearable.getDataClient(context).getDataItems(uri).await()
        try {
            buffer.map { DataMapItem.fromDataItem(it).dataMap }
        } finally {
            buffer.release()
        }
    } catch (e: Exception) {
        Log.w(TAG, "read $path failed", e)
        emptyList()
    }

    suspend fun newestSettings(context: Context): WakeSettings? =
        readAll(context, PATH_SETTINGS).map { WakeSettings.fromDataMap(it) }.maxByOrNull { it.updatedAt }

    suspend fun newestStatus(context: Context): WatchStatus? =
        readAll(context, PATH_STATUS).map { WatchStatus.fromDataMap(it) }.maxByOrNull { it.updatedAt }

    /** Sends a one-shot message to every reachable node that has [capability]. Returns how many got it. */
    suspend fun sendMessage(context: Context, capability: String, path: String, data: ByteArray = ByteArray(0)): Int = try {
        val nodes = Wearable.getCapabilityClient(context)
            .getCapability(capability, CapabilityClient.FILTER_REACHABLE).await().nodes
        val client = Wearable.getMessageClient(context)
        nodes.count { node ->
            runCatching { client.sendMessage(node.id, path, data).await() }.isSuccess
        }
    } catch (e: Exception) {
        Log.w(TAG, "sendMessage $path failed", e)
        0
    }

    /** Display names of connected nodes that have [capability] installed. */
    suspend fun nodesWith(context: Context, capability: String): List<String> = try {
        Wearable.getCapabilityClient(context)
            .getCapability(capability, CapabilityClient.FILTER_REACHABLE).await()
            .nodes.map { it.displayName }
    } catch (e: Exception) {
        emptyList()
    }

    /** Display names of all currently connected nodes, app installed or not. */
    suspend fun connectedNodes(context: Context): List<String> = try {
        Wearable.getNodeClient(context).connectedNodes.await().map { it.displayName }
    } catch (e: Exception) {
        emptyList()
    }
}
