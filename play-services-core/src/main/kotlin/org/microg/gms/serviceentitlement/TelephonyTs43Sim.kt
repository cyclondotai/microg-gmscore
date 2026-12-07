/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.annotation.SuppressLint
import android.telephony.TelephonyManager

/**
 * [Ts43Sim] for one subscription, with a `TelephonyManager` from `createForSubscriptionId`. The IMSI and SIM
 * authentication need READ_PRIVILEGED_PHONE_STATE (microG gets it only through the image's privapp-permissions
 * allowlist); without it they throw [SecurityException], which [Ts43Client] reports as a failed exchange. The IMEI
 * and GID1 are optional and read as null when they cannot be read.
 */
@SuppressLint("MissingPermission", "HardwareIds")
class TelephonyTs43Sim(private val telephony: TelephonyManager) : Ts43Sim {
    override fun subscriberId(): String? = telephony.subscriberId

    override fun simOperator(): String? = telephony.simOperator

    override fun imei(): String? = try {
        telephony.imei
    } catch (e: SecurityException) {
        null
    } catch (e: UnsupportedOperationException) {
        null
    }

    override fun groupIdLevel1(): String? = try {
        telephony.groupIdLevel1
    } catch (e: SecurityException) {
        null
    }

    override fun iccAuthenticate(challenge: String): String? =
        telephony.getIccAuthentication(TelephonyManager.APPTYPE_USIM, TelephonyManager.AUTHTYPE_EAP_AKA, challenge)
}
