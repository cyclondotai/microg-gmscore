// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.internal.ClientIdentity
import com.google.android.gms.location.internal.RemoveGeofencingRequest
import kotlinx.coroutines.launch

/** Framework-only IPC for the platform Core APK. Shares the normal geofence manager and its owner checks. */
internal object CoreGeofences {
    const val ACTION = "ai.cyclon.core.GEOFENCES_V1"
    const val PACKAGE = "ai.cyclon.core"
    const val IDS = "ai.cyclon.core.geofence.ids"
    private val key = Regex("g-[0-9a-f]{12}")

    fun endpoint(service: GoogleLocationManagerService, locations: LocationManager) =
        Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (Build.VERSION.SDK_INT < 21) return@Handler true
            val uid = msg.sendingUid
            val reply = msg.replyTo ?: return@Handler true
            if (!allowed(service, uid)) return@Handler true
            val args = msg.data
            service.lifecycleScope.launch {
                val answer = runCatching {
                    locations.start()
                    respond(locations.geofenceManager, ClientIdentity(PACKAGE).apply { this.uid = uid }, args)
                }.getOrElse { Message.obtain(null, CommonStatusCodes.INTERNAL_ERROR) }
                runCatching { reply.send(answer) }
            }
            true
        }).binder

    private fun allowed(context: Context, uid: Int): Boolean {
        val pm = context.packageManager
        return uid >= 0 && pm.getPackagesForUid(uid)?.singleOrNull() == PACKAGE &&
            pm.checkSignatures(PACKAGE, "android") == PackageManager.SIGNATURE_MATCH
    }

    /**
     * The reply to one request: its status as `what`. `stats` (one fence per request) adds the fence's live
     * state as `data`: `ambiguousCount`, `pendingConfirm`, and when known `lastAccuracyM`, `lastDistanceM`,
     * `lastFixAt` (wall clock) and `inside`. A fence [owner] does not hold answers [CommonStatusCodes.ERROR].
     */
    internal suspend fun respond(manager: GeofenceManager, owner: ClientIdentity, args: Bundle): Message {
        if (args.getString("method") != "stats") return Message.obtain(null, request(manager, owner, args))
        val stats = manager.stats(owner, id(args)) ?: return Message.obtain(null, CommonStatusCodes.ERROR)
        return Message.obtain(null, CommonStatusCodes.SUCCESS).apply { data = stats }
    }

    private fun id(args: Bundle): String = requireNotNull(args.getString("id")).also { require(key.matches(it)) }

    @Suppress("DEPRECATION")
    internal suspend fun request(manager: GeofenceManager, owner: ClientIdentity, args: Bundle): Int {
        val id = id(args)
        return when (args.getString("method")) {
            "has" -> if (manager.contains(owner, id)) CommonStatusCodes.SUCCESS else CommonStatusCodes.ERROR
            "remove" -> manager.remove(owner, RemoveGeofencingRequest.byGeofenceIds(listOf(id)))
            "add" -> {
                val destination = requireNotNull(args.getParcelable<PendingIntent>("destination"))
                val fence = Geofence.Builder().setRequestId(id)
                    .setCircularRegion(args.getDouble("lat", Double.NaN), args.getDouble("lon", Double.NaN), args.getFloat("radiusM"))
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                    .setExpirationDuration(args.getLong("durationMs", Geofence.NEVER_EXPIRE))
                    .build()
                // Report both initial sides so Core can distinguish the baseline from a real crossing.
                val request = GeofencingRequest.Builder().addGeofence(fence)
                    .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT)
                    .build()
                manager.add(owner, request, destination)
            }
            else -> CommonStatusCodes.DEVELOPER_ERROR
        }
    }
}
