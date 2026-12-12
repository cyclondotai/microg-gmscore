/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.UserManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import org.microg.gms.constellation.proto.Association
import org.microg.gms.constellation.proto.Capability
import org.microg.gms.constellation.proto.OperatorInfo
import org.microg.gms.constellation.proto.PhoneType
import org.microg.gms.constellation.proto.SimAssociation
import org.microg.gms.constellation.proto.SimIds
import org.microg.gms.constellation.proto.SimReadiness
import org.microg.gms.constellation.proto.SimSlot
import org.microg.gms.constellation.proto.SmsCapability
import org.microg.gms.constellation.proto.TelephonyInfo
import org.microg.gms.constellation.proto.TelephonyNumber
import org.microg.gms.constellation.proto.TelephonyNumberSource

private const val TAG = "ConstellationSims"

/**
 * What the verification backend is told about one active SIM (Play services sends the same per SIM in Sync). Each
 * value is read separately and left empty when Android refuses it: the IMSI, ICCID, IMEI, GID1 and EAP-AKA need
 * READ_PRIVILEGED_PHONE_STATE, the SIM's numbers READ_PHONE_NUMBERS.
 */
internal data class SimSnapshot(
    val subscriptionId: Int,
    val slotIndex: Int,
    val imsi: String? = null,
    val iccid: String? = null,
    val msisdn: String? = null,
    val telephonyNumbers: List<Pair<String, TelephonyNumberSource>> = emptyList(),
    val phoneType: Int = TelephonyManager.PHONE_TYPE_GSM,
    val groupIdLevel1: String? = null,
    val simCountryIso: String? = null,
    val simOperator: String? = null,
    val simOperatorName: String? = null,
    val networkCountryIso: String? = null,
    val networkOperator: String? = null,
    val networkOperatorName: String? = null,
    val roaming: Boolean = false,
    val smsCapability: SmsCapability = SmsCapability.SMS_CAPABILITY_NO_PERMISSION,
    val activeSubscriptionCount: Int = 1,
    val maxSubscriptionCount: Int = 1,
    val eapAkaCapable: Boolean = false,
    val sendSmsWithoutConfirmation: Boolean = false,
    val simReady: Boolean = true,
    val imei: String? = null,
    val embedded: Boolean = false,
    val carrierId: Int = -1,
) {
    fun toAssociation(): Association = Association(
        sim = SimAssociation(
            sim_ids = SimIds(
                imsi = listOfNotNull(imsi?.takeIf { it.isNotEmpty() }?.lowercase()),
                msisdn = msisdn?.takeIf { it.isNotEmpty() },
                telephony_numbers = telephonyNumbers.map { (number, source) -> TelephonyNumber(number = number, source = source) },
                iccid = iccid?.takeIf { it.isNotEmpty() },
            ),
            slot = SimSlot(slot_index = slotIndex, subscription_id = subscriptionId),
        )
    )

    fun toTelephonyInfo(): TelephonyInfo = TelephonyInfo(
        phone_type = when (phoneType) {
            TelephonyManager.PHONE_TYPE_GSM -> PhoneType.PHONE_TYPE_GSM
            TelephonyManager.PHONE_TYPE_CDMA -> PhoneType.PHONE_TYPE_CDMA
            TelephonyManager.PHONE_TYPE_SIP -> PhoneType.PHONE_TYPE_SIP
            else -> PhoneType.PHONE_TYPE_UNKNOWN
        },
        group_id_level1 = groupIdLevel1?.takeIf { it.isNotEmpty() },
        sim_operator = OperatorInfo(country_iso = simCountryIso.orEmpty(), operator_code = simOperator.orEmpty(), name = simOperatorName.orEmpty()),
        network_operator = OperatorInfo(country_iso = networkCountryIso.orEmpty(), operator_code = networkOperator.orEmpty(), name = networkOperatorName.orEmpty()),
        roaming = capability(roaming),
        sms_capability = smsCapability,
        active_subscription_count = activeSubscriptionCount,
        max_subscription_count = maxSubscriptionCount,
        eap_aka_capable = capability(eapAkaCapable),
        send_sms_without_confirmation = capability(sendSmsWithoutConfirmation),
        sim_state = if (simReady) SimReadiness.SIM_READINESS_READY else SimReadiness.SIM_READINESS_NOT_READY,
        imei = imei?.takeIf { it.isNotEmpty() },
        embedded = embedded,
        carrier_id = carrierId.toLong(),
    )

    private fun capability(value: Boolean) = if (value) Capability.CAPABILITY_YES else Capability.CAPABILITY_NO
}

/** SMS capability reported to the backend: checks RECEIVE_SMS and SEND_SMS permissions before the radio's capability. */
internal fun smsCapability(hasReceiveSms: Boolean, hasSendSms: Boolean, smsRestricted: Boolean, smsCapable: Boolean): SmsCapability = when {
    !hasReceiveSms || !hasSendSms -> SmsCapability.SMS_CAPABILITY_NO_PERMISSION
    smsRestricted -> SmsCapability.SMS_CAPABILITY_RESTRICTED
    smsCapable -> SmsCapability.SMS_CAPABILITY_CAPABLE
    else -> SmsCapability.SMS_CAPABILITY_NOT_CAPABLE
}

private fun Context.holds(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private inline fun <T> readOrNull(what: String, block: () -> T?): T? = try {
    block()
} catch (e: SecurityException) {
    Log.d(TAG, "No $what: ${e.message}")
    null
} catch (e: RuntimeException) {
    Log.d(TAG, "No $what: ${e.javaClass.simpleName}")
    null
}

/** The phone's active SIMs as the verification backend sees them; empty without READ_PHONE_STATE. */
@SuppressLint("MissingPermission", "HardwareIds")
internal fun readSimSnapshots(context: Context): List<SimSnapshot> {
    val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
    val telephony = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
    val infos: List<SubscriptionInfo> = readOrNull("active subscriptions") { subscriptions.activeSubscriptionInfoList }.orEmpty()
    val sms = smsCapability(
        context.holds(Manifest.permission.RECEIVE_SMS),
        context.holds(Manifest.permission.SEND_SMS),
        context.getSystemService(UserManager::class.java)?.hasUserRestriction(UserManager.DISALLOW_SMS) == true,
        readOrNull("SMS capability") { telephony.isSmsCapable } ?: false,
    )
    val eapAka = context.holds("android.permission.READ_PRIVILEGED_PHONE_STATE")
    val withoutConfirmation = context.holds("android.permission.SEND_SMS_NO_CONFIRMATION")
    val maxCount = readOrNull("SIM count") { subscriptions.activeSubscriptionInfoCountMax } ?: infos.size
    return infos.map { info ->
        val sim = telephony.createForSubscriptionId(info.subscriptionId)
        val id = info.subscriptionId
        SimSnapshot(
            subscriptionId = id,
            slotIndex = info.simSlotIndex,
            imsi = readOrNull("subscriber ID") { sim.subscriberId },
            iccid = readOrNull("ICCID") { info.iccId },
            msisdn = readOrNull("line 1 number") { phoneNumber(subscriptions, id) },
            telephonyNumbers = telephonyNumbers(subscriptions, id),
            phoneType = readOrNull("phone type") { sim.phoneType } ?: TelephonyManager.PHONE_TYPE_NONE,
            groupIdLevel1 = readOrNull("GID1") { sim.groupIdLevel1 },
            simCountryIso = readOrNull("SIM country") { sim.simCountryIso },
            simOperator = readOrNull("SIM operator") { sim.simOperator },
            simOperatorName = readOrNull("SIM operator name") { sim.simOperatorName },
            networkCountryIso = readOrNull("network country") { sim.networkCountryIso },
            networkOperator = readOrNull("network operator") { sim.networkOperator },
            networkOperatorName = readOrNull("network operator name") { sim.networkOperatorName },
            roaming = readOrNull("roaming state") { sim.isNetworkRoaming } ?: false,
            smsCapability = sms,
            activeSubscriptionCount = infos.size,
            maxSubscriptionCount = maxCount,
            eapAkaCapable = eapAka,
            sendSmsWithoutConfirmation = withoutConfirmation,
            simReady = readOrNull("SIM state") { telephony.getSimState(info.simSlotIndex) } == TelephonyManager.SIM_STATE_READY,
            imei = readOrNull("IMEI") { telephony.getImei(info.simSlotIndex) },
            embedded = readOrNull("eUICC flag") { info.isEmbedded } ?: false,
            carrierId = readOrNull("carrier ID") { sim.simCarrierId } ?: -1,
        )
    }
}

@SuppressLint("MissingPermission")
private fun phoneNumber(subscriptions: SubscriptionManager, subscriptionId: Int): String? =
    subscriptions.getPhoneNumber(subscriptionId).takeIf { it.isNotEmpty() }

@SuppressLint("MissingPermission")
private fun telephonyNumbers(subscriptions: SubscriptionManager, subscriptionId: Int): List<Pair<String, TelephonyNumberSource>> {
    return listOf(
        SubscriptionManager.PHONE_NUMBER_SOURCE_CARRIER to TelephonyNumberSource.TELEPHONY_NUMBER_SOURCE_CARRIER,
        SubscriptionManager.PHONE_NUMBER_SOURCE_UICC to TelephonyNumberSource.TELEPHONY_NUMBER_SOURCE_UICC,
        SubscriptionManager.PHONE_NUMBER_SOURCE_IMS to TelephonyNumberSource.TELEPHONY_NUMBER_SOURCE_IMS,
    ).mapNotNull { (source, wire) ->
        readOrNull("phone number from source $source") { subscriptions.getPhoneNumber(subscriptionId, source) }
            ?.takeIf { it.isNotEmpty() }?.let { it to wire }
    }
}
