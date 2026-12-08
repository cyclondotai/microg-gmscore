/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.content.SharedPreferences
import com.google.android.gms.asterism.AsterismClient
import com.google.android.gms.asterism.GetAsterismConsentRequest
import com.google.android.gms.asterism.SetAsterismConsentRequest

/** Extras Google Messages puts on its phone number verification consent. */
internal const val EXTRA_IS_PNV_CONSENT = "is_pnv_consent"
internal const val EXTRA_PNV_CONSENT_SOURCE = "device_pnv_consent_source"
internal const val EXTRA_PNV_CONSENT_VERSION = "device_pnv_consent_version"

/** Why Play services 26.45 would refuse [request] with [AsterismStatusCodes.INVALID_ARGUMENT], or null. */
internal fun asterismProblemWith(request: GetAsterismConsentRequest?): String? = when {
    request == null -> "Request is missing"
    !AsterismClient.isKnown(request.asterismClient) -> "Unknown Asterism client ${request.asterismClient}"
    else -> null
}

/** Why Play services 26.45 would refuse [request] with [AsterismStatusCodes.INVALID_ARGUMENT], or null. */
internal fun asterismProblemWith(request: SetAsterismConsentRequest?): String? {
    if (request == null) return "Request is missing"
    if (!AsterismClient.isKnown(request.asterismClient)) return "Unknown Asterism client ${request.asterismClient}"
    if (storedConsentValue(request.consentValue) == null) return "Unknown consent value ${request.consentValue}"
    return when (request.consentType) {
        SetAsterismConsentRequest.CONSENT_TYPE_1, SetAsterismConsentRequest.CONSENT_TYPE_2 -> when {
            request.asterismClient == AsterismClient.CLIENT_2 && request.unknownInt17 in setOf(2, 3, 5) -> null
            request.messageId.isNullOrEmpty() || request.unknownString11.isNullOrEmpty() -> "Consent type ${request.consentType} needs fields 10 and 11"
            else -> null
        }
        SetAsterismConsentRequest.CONSENT_TYPE_ACCOUNT -> when {
            listOf(request.messageId, request.unknownString11, request.accountName, request.consentSource, request.callingPackageTag)
                .any { it.isNullOrEmpty() } -> "Account consent needs fields 10, 11, 14, 15 and 16"
            else -> null
        }
        else -> if (request.consentIds?.isNotEmpty() != true) "Consent IDs are missing" else null
    }
}

/** The value a consent answer is stored as: consented, or not consented for both declining values. */
internal fun storedConsentValue(consentValue: Int): Int? = when (consentValue) {
    AsterismClient.CONSENT_CONSENTED -> AsterismClient.CONSENT_CONSENTED
    AsterismClient.CONSENT_NOT_CONSENTED, AsterismClient.CONSENT_NOT_CONSENTED_ALT -> AsterismClient.CONSENT_NOT_CONSENTED
    else -> null
}

/** A recorded consent answer. */
internal data class StoredConsent(val value: Int, val version: Int, val timeMillis: Long, val source: String?)

/** A recorded phone number verification (PNV) consent answer, stored separately from account-terms consents. */
internal data class StoredPnvConsent(val value: Int, val timeMillis: Long, val source: String?, val version: String?)

/** Whether [this] Asterism consent request is specifically a phone-number verification (PNV) consent. */
internal fun SetAsterismConsentRequest.isPnvConsent(): Boolean {
    @Suppress("DEPRECATION")
    val flag = extras?.get(EXTRA_IS_PNV_CONSENT)
    if (flag is Boolean) return flag
    if (flag is String && flag.isNotEmpty()) return flag.equals("true", ignoreCase = true)
    if (flag is Number) return flag.toInt() != 0
    return !extras?.getString(EXTRA_PNV_CONSENT_SOURCE).isNullOrEmpty() ||
        @Suppress("DEPRECATION") (extras?.get(EXTRA_PNV_CONSENT_VERSION) != null) ||
        pnvConsentSource(consentSource) != null
}

/**
 * The consent answers Asterism clients recorded on this phone, one per client. Play services sends a phone number
 * verification consent to the verification backend right away (PhoneDeviceVerification.SetConsent); microG sends it
 * when a full verification finds the server without one ([AsterismPnvConsents], [ConstellationVerifier]).
 */
internal class AsterismConsentStore(private val prefs: SharedPreferences, private val now: () -> Long = System::currentTimeMillis) {

    private fun keyPrefix(client: Int, ownerPackage: String): String =
        if (ownerPackage.isEmpty()) "$client" else "$ownerPackage.$client"

    fun get(client: Int, ownerPackage: String = ""): StoredConsent? {
        val prefix = keyPrefix(client, ownerPackage)
        val value = prefs.getInt("$prefix.value", AsterismClient.CONSENT_UNKNOWN)
        if (value == AsterismClient.CONSENT_UNKNOWN) return null
        return StoredConsent(
            value,
            prefs.getInt("$prefix.version", 0),
            prefs.getLong("$prefix.time", 0L),
            prefs.getString("$prefix.source", null),
        )
    }

    /** Returns the recorded PNV consent for ([client], [ownerPackage]), isolated from account-terms consents. */
    fun getPnvConsent(client: Int, ownerPackage: String = ""): StoredPnvConsent? {
        val prefix = keyPrefix(client, ownerPackage)
        val value = prefs.getInt("$prefix.pnv.value", AsterismClient.CONSENT_UNKNOWN)
        if (value == AsterismClient.CONSENT_UNKNOWN) return null
        return StoredPnvConsent(
            value = value,
            timeMillis = prefs.getLong("$prefix.pnv.time", 0L),
            source = prefs.getString("$prefix.pnv.source", null),
            version = prefs.getString("$prefix.pnv.version", null),
        )
    }

    /** The consent version name (such as PHONE_VERIFICATION_INTL_SMS_CALLS) the app sent with its PNV consent, if any. */
    fun pnvConsentVersion(client: Int, ownerPackage: String = ""): String? =
        prefs.getString("${keyPrefix(client, ownerPackage)}.pnv.version", null)

    /** Records [request] (already checked with [asterismProblemWith]) scoped to [ownerPackage] and returns what was stored. */
    fun record(request: SetAsterismConsentRequest, ownerPackage: String = ""): StoredConsent {
        val prefix = keyPrefix(request.asterismClient, ownerPackage)
        val consent = StoredConsent(
            value = storedConsentValue(request.consentValue) ?: AsterismClient.CONSENT_NOT_CONSENTED,
            // The consent version names Messages sends (such as PHONE_VERIFICATION_INTL_SMS_CALLS) map to a server enum
            // whose numbers are not known; the version stays unspecified.
            version = 0,
            timeMillis = request.timestampMillis ?: now(),
            source = request.extras?.getString(EXTRA_PNV_CONSENT_SOURCE) ?: request.consentSource,
        )
        val editor = prefs.edit()
            .putInt("$prefix.value", consent.value)
            .putInt("$prefix.version", consent.version)
            .putLong("$prefix.time", consent.timeMillis)
            .putString("$prefix.source", consent.source)
        if (request.isPnvConsent()) {
            val pnvVersion = @Suppress("DEPRECATION") request.extras?.get(EXTRA_PNV_CONSENT_VERSION)?.toString()
            editor.putInt("$prefix.pnv.value", consent.value)
                .putLong("$prefix.pnv.time", consent.timeMillis)
                .putString("$prefix.pnv.source", consent.source)
                .putString("$prefix.pnv.version", pnvVersion)
        }
        editor.apply()
        return consent
    }

    companion object {
        private const val PREFS_NAME = "asterism_consents"

        fun get(context: Context) = AsterismConsentStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
