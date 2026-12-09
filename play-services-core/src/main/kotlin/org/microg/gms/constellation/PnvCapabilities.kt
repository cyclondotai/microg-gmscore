/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest
import com.google.android.gms.constellation.GetPnvCapabilitiesResponse
import com.google.android.gms.constellation.SimCapability
import com.google.android.gms.constellation.VerificationCapability
import java.security.MessageDigest

private const val TAG = "ConstellationPnv"

/**
 * Android carrier IDs whose carriers support TS.43 (carrier-token) phone number verification, from Play services
 * 26.45's default list. A server flag can change the list in Play services; this copy is fixed.
 */
internal val TS43_CARRIER_IDS = setOf(
    3, 18, 19, 20, 23, 25, 28, 32, 34, 678, 787, 1453, 1454, 1630, 1632, 1633, 1904, 1974, 1975, 2092, 2360, 2361, 2557
)

/** What [pnvCapabilities] needs to know about one active SIM. */
internal data class ActiveSim(
    val slotIndex: Int,
    val subscriberId: String?,
    val carrierId: Int,
    val operatorName: String?,
    val countryIso: String?,
    val simState: Int,
)

/**
 * The capabilities Play services reports for [sims]: every SIM in [GetPnvCapabilitiesRequest.simSlotIndexes] (all when
 * null), with one entry per requested method it knows. Play services 26.45 only knows TS.43 ([VerificationCapability.METHOD_TS43]).
 */
internal fun pnvCapabilities(sims: List<ActiveSim>, request: GetPnvCapabilitiesRequest?): GetPnvCapabilitiesResponse {
    val slots = request?.simSlotIndexes
    val methods = request?.verificationMethods.orEmpty()
    val capabilities = sims.filter { slots == null || it.slotIndex in slots }.map { sim ->
        SimCapability(
            sim.slotIndex,
            imsiHash(sim.subscriberId),
            sim.carrierId,
            sim.operatorName.orEmpty(),
            methods.distinct().mapNotNull { method -> capabilityFor(method, sim) },
            sim.countryIso.orEmpty(),
        )
    }
    return GetPnvCapabilitiesResponse(capabilities)
}

private fun capabilityFor(method: Int?, sim: ActiveSim): VerificationCapability? = when (method) {
    VerificationCapability.METHOD_TS43 -> VerificationCapability(
        method,
        when {
            sim.carrierId !in TS43_CARRIER_IDS -> VerificationCapability.STATUS_CARRIER_NOT_SUPPORTED
            sim.simState == TelephonyManager.SIM_STATE_READY -> VerificationCapability.STATUS_SUPPORTED
            else -> VerificationCapability.STATUS_SIM_NOT_READY
        }
    )
    else -> null
}

/** Base64 (no wrap) of SHA-256 over the subscriber ID, empty when there is none. */
internal fun imsiHash(subscriberId: String?): String {
    if (subscriberId.isNullOrEmpty()) return ""
    val digest = MessageDigest.getInstance("SHA-256").digest(subscriberId.toByteArray(Charsets.UTF_8))
    return Base64.encodeToString(digest, Base64.NO_WRAP)
}

/**
 * The phone's active SIMs. Needs READ_PHONE_STATE (the subscriber ID also needs READ_PRIVILEGED_PHONE_STATE, which
 * microG holds as a system app); a [SecurityException] reaches the caller.
 */
@SuppressLint("MissingPermission", "HardwareIds")
internal fun readActiveSims(context: Context): List<ActiveSim> {
    if (Build.VERSION.SDK_INT < 24) return emptyList()
    val subscriptionManager = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
    val telephonyManager = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
    return subscriptionManager.activeSubscriptionInfoList.orEmpty().map { info ->
        val sim = telephonyManager.createForSubscriptionId(info.subscriptionId)
        ActiveSim(
            slotIndex = info.simSlotIndex,
            subscriberId = runCatching { sim.subscriberId }.onFailure { Log.d(TAG, "No subscriber ID for slot ${info.simSlotIndex}") }.getOrNull(),
            carrierId = if (Build.VERSION.SDK_INT >= 28) sim.simCarrierId else -1, // TelephonyManager.UNKNOWN_CARRIER_ID
            operatorName = sim.simOperatorName,
            countryIso = sim.simCountryIso,
            simState = if (Build.VERSION.SDK_INT >= 26) telephonyManager.getSimState(info.simSlotIndex) else sim.simState,
        )
    }
}
