/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.gcm

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import org.microg.gms.gcm.GcmConstants.*
import org.microg.gms.gcm.mcs.DataMessageStanza
import java.lang.reflect.Method
import java.util.Locale

/**
 * Matches stock Play Services FCM broadcast construction and temporary allowlist delivery
 * (`cahj` / `bzys` / `jeyv` / `jeze` in GMS 26.11.36) so Google Messages (and other FCM clients)
 * receive exact priority metadata and foreground-service start exemptions for high-priority pushes.
 */
internal object McsDelivery {
    private const val TAG = "GmsGcmMcsDelivery"

    const val PRIORITY_NORMAL = 5
    const val PRIORITY_HIGH = 10
    const val PRIORITY_REDUCED = 17

    const val HIGH_PRIO_ALLOWLIST_DURATION_MS = 10_000L
    const val NORMAL_PRIO_FREEZE_DELAY_DURATION_MS = 20_000L

    // PowerExemptionManager constants used by stock GMS BroadcastOptions.setTemporaryAppAllowlist.
    const val TEMPORARY_ALLOW_LIST_TYPE_FOREGROUND_SERVICE_ALLOWED = 0
    const val TEMPORARY_ALLOW_LIST_TYPE_APP_FREEZING_DELAYED = 4
    const val REASON_PUSH_MESSAGING = 101
    const val REASON_PUSH_MESSAGING_OVER_QUOTA = 102
    const val REASON_PUSH_MESSAGING_DEFERRABLE = 105

    const val METADATA_FINISHED_AFTER_HANDLED = "com.google.android.gms.cloudmessaging.FINISHED_AFTER_HANDLED"
    const val PERMISSION_CHANGE_DEVICE_IDLE_TEMP_WHITELIST = "android.permission.CHANGE_DEVICE_IDLE_TEMP_WHITELIST"

    @Volatile
    private var allowlistMethodResolved = false

    @Volatile
    private var setTemporaryAppAllowlistMethod: Method? = null

    data class AllowlistSpec(
        val durationMs: Long,
        val allowlistType: Int,
        val reasonCode: Int,
        val reason: String,
    )

    @JvmStatic
    fun isHighOrReducedPriority(priority: Int?): Boolean {
        val value = priority ?: 0
        return value == PRIORITY_HIGH || value == PRIORITY_REDUCED
    }

    @JvmStatic
    fun populateMessageIntent(intent: Intent, msg: DataMessageStanza, wakeForDelivery: Boolean) {
        intent.action = ACTION_C2DM_RECEIVE
        intent.putExtra(EXTRA_FROM, msg.from)
        intent.putExtra(EXTRA_MESSAGE_ID, msg.id)
        msg.sent?.takeIf { it != 0L }?.let { intent.putExtra(EXTRA_SENT_TIME, it) }
        msg.ttl?.takeIf { it != 0 }?.let { intent.putExtra(EXTRA_TTL, it) }
        msg.persistent_id?.let { intent.putExtra(EXTRA_MESSAGE_ID, it) }
        msg.token?.let { intent.putExtra(EXTRA_COLLAPSE_KEY, it) }
        msg.raw_data?.let { raw ->
            val bytes = raw.toByteArray()
            intent.putExtra(EXTRA_RAWDATA_BASE64, Base64.encodeToString(bytes, Base64.DEFAULT))
            intent.putExtra(EXTRA_RAWDATA, bytes)
        }

        val priority = msg.priority ?: 0
        intent.putExtra(EXTRA_ORIGINAL_PRIORITY, if (priority >= PRIORITY_HIGH) "high" else "normal")
        intent.putExtra(
            EXTRA_DELIVERED_PRIORITY,
            if (priority < PRIORITY_HIGH || priority == PRIORITY_REDUCED) "normal" else "high"
        )
        msg.product_id?.takeIf { it != 0 }?.let {
            intent.putExtra(EXTRA_PRODUCT_ID, it)
        }

        if (wakeForDelivery) {
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        } else {
            intent.addFlags(Intent.FLAG_EXCLUDE_STOPPED_PACKAGES)
        }
        if (isHighOrReducedPriority(msg.priority)) {
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }

        for (appData in msg.app_data) {
            val rawKey = appData.key ?: continue
            val key = rawKey.lowercase(Locale.US)
            // Some keys are exclusively set by GMS and not the sender.
            if (key == EXTRA_FROM || (key.startsWith("google.") && !key.startsWith("google.c."))) continue
            intent.putExtra(rawKey, appData.value_)
        }
    }

    @JvmStatic
    fun allowlistSpecFor(context: Context, targetIntent: Intent, priority: Int?, wakeForDelivery: Boolean): AllowlistSpec? {
        if (!wakeForDelivery) return null
        val value = priority ?: 0
        if (isHighOrReducedPriority(value)) {
            val reasonCode = if (value == PRIORITY_REDUCED) REASON_PUSH_MESSAGING_OVER_QUOTA else REASON_PUSH_MESSAGING
            return AllowlistSpec(
                durationMs = HIGH_PRIO_ALLOWLIST_DURATION_MS,
                allowlistType = TEMPORARY_ALLOW_LIST_TYPE_FOREGROUND_SERVICE_ALLOWED,
                reasonCode = reasonCode,
                reason = "high-prio FCM",
            )
        }
        if (hasFinishedAfterHandledMetadata(context, targetIntent)) {
            return null
        }
        return AllowlistSpec(
            durationMs = NORMAL_PRIO_FREEZE_DELAY_DURATION_MS,
            allowlistType = TEMPORARY_ALLOW_LIST_TYPE_APP_FREEZING_DELAYED,
            reasonCode = REASON_PUSH_MESSAGING_DEFERRABLE,
            reason = "normal-prio FCM",
        )
    }

    @JvmStatic
    fun hasFinishedAfterHandledMetadata(context: Context, targetIntent: Intent): Boolean {
        return try {
            val receivers = context.packageManager.queryBroadcastReceivers(targetIntent, PackageManager.GET_META_DATA)
            val metaData = receivers.firstOrNull()?.activityInfo?.metaData
            metaData != null && metaData.containsKey(METADATA_FINISHED_AFTER_HANDLED)
        } catch (e: RuntimeException) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("PrivateApi")
    private fun resolveSetTemporaryAppAllowlist(): Method? {
        if (!allowlistMethodResolved) {
            setTemporaryAppAllowlistMethod = try {
                BroadcastOptions::class.java.getMethod(
                    "setTemporaryAppAllowlist",
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
            } catch (e: Exception) {
                Log.w(TAG, "BroadcastOptions.setTemporaryAppAllowlist unavailable", e)
                null
            }
            allowlistMethodResolved = true
        }
        return setTemporaryAppAllowlistMethod
    }

    @JvmStatic
    fun buildBroadcastOptionsBundle(context: Context, targetIntent: Intent, priority: Int?, wakeForDelivery: Boolean): Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (context.checkSelfPermission(PERMISSION_CHANGE_DEVICE_IDLE_TEMP_WHITELIST) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val spec = allowlistSpecFor(context, targetIntent, priority, wakeForDelivery) ?: return null
        val method = resolveSetTemporaryAppAllowlist() ?: return null
        return try {
            val options = BroadcastOptions.makeBasic()
            method.invoke(options, spec.durationMs, spec.allowlistType, spec.reasonCode, spec.reason)
            options.toBundle()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to build BroadcastOptions allowlist bundle", e)
            null
        }
    }

    fun interface LegacyAllowlistFallback {
        fun addAllowlist(packageName: String, reasonCode: Int, reason: String, durationMs: Long)
    }

    @JvmStatic
    fun deliverOrderedBroadcast(
        context: Context,
        targetIntent: Intent,
        receiverPermission: String?,
        packageName: String,
        wakeForDelivery: Boolean,
        priority: Int?,
        legacyFallback: LegacyAllowlistFallback?,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val optionsBundle = buildBroadcastOptionsBundle(context, targetIntent, priority, wakeForDelivery)
            if (optionsBundle != null) {
                try {
                    context.sendOrderedBroadcast(targetIntent, receiverPermission, optionsBundle)
                    return
                } catch (e: SecurityException) {
                    Log.w(TAG, "BroadcastOptions delivery denied; falling back", e)
                }
            }
        }
        if (wakeForDelivery && legacyFallback != null) {
            val spec = allowlistSpecFor(context, targetIntent, priority, true)
            if (spec != null) {
                legacyFallback.addAllowlist(packageName, spec.reasonCode, spec.reason, spec.durationMs)
            }
        }
        context.sendOrderedBroadcast(targetIntent, receiverPermission)
    }
}
