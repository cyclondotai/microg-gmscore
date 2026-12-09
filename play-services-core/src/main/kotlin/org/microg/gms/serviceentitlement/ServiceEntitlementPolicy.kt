/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import java.net.URI

/** The status codes service 359 reports, with Play services' messages. */
object ServiceEntitlementStatusCodes {
    const val UNKNOWN = 51500
    const val APPLICATION_NAME_MISMATCH = 51501
    const val OIDC_REQUIRED = 51502
    const val SERVICE_NOT_AVAILABLE = 51503
    const val SIM_NOT_RESPONDING = 51504
    const val EAP_AKA_SYNCHRONIZATION_FAILURE = 51505
    const val EAP_AKA_ATTEMPTS_EXHAUSTED = 51506
    const val HTTP_FAILURE_STATUS = 51507
    const val MALFORMED_HTTP_RESPONSE = 51508
    const val MALFORMED_REQUEST = 51509
    const val INVALID_JUSTIFICATION = 51510
    const val INVALID_SUBSCRIPTION_ID = 51511
    const val INVALID_ES_URL = 51512

    fun message(code: Int): String = when (code) {
        APPLICATION_NAME_MISMATCH -> "Application name does not match that of the calling application."
        OIDC_REQUIRED -> "Must use OIDC authentication instead of EAP-AKA authentication."
        SERVICE_NOT_AVAILABLE -> "Service not available."
        SIM_NOT_RESPONDING -> "SIM is not returning a response to the challenge."
        EAP_AKA_SYNCHRONIZATION_FAILURE -> "EAP-AKA synchronization failure."
        EAP_AKA_ATTEMPTS_EXHAUSTED -> "Maximum number of EAP-AKA attempts failed."
        HTTP_FAILURE_STATUS -> "HTTP response contains a failure status code."
        MALFORMED_HTTP_RESPONSE -> "HTTP response was malformed."
        MALFORMED_REQUEST -> "Authentication request parameters were malformed."
        INVALID_JUSTIFICATION -> "Justification flags are invalid."
        INVALID_SUBSCRIPTION_ID -> "Invalid subscription ID."
        INVALID_ES_URL -> "Invalid ES URL."
        else -> "Unknown error."
    }

    /** The status code Play services reports for a [Ts43Error]. */
    fun forTs43Error(error: Int): Int = when (error) {
        Ts43Error.PHONE_NOT_AVAILABLE, Ts43Error.SERVER_NOT_CONNECTABLE -> SERVICE_NOT_AVAILABLE
        Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE -> SIM_NOT_RESPONDING
        Ts43Error.EAP_AKA_SYNCHRONIZATION_FAILURE -> EAP_AKA_SYNCHRONIZATION_FAILURE
        Ts43Error.EAP_AKA_FAILURE -> EAP_AKA_ATTEMPTS_EXHAUSTED
        Ts43Error.HTTP_STATUS_NOT_SUCCESS -> HTTP_FAILURE_STATUS
        Ts43Error.MALFORMED_HTTP_RESPONSE, Ts43Error.EMPTY_AUTHENTICATION_TOKEN -> MALFORMED_HTTP_RESPONSE
        else -> UNKNOWN
    }
}

/**
 * Who may use service 359's temporary-token call and which requests it takes. The call answers SIM challenges and
 * returns the carrier's raw response, so it is limited to Google-signed Google Messages and microG itself (its
 * Constellation verifier), like Play services. Play services also limits the server to its own allowlist of carrier
 * entitlement URLs; microG takes any http(s) URL from these callers, so carriers missing from Google's list work too.
 */
object ServiceEntitlementPolicy {
    const val MESSAGES_PACKAGE = "com.google.android.apps.messaging"
    const val OPERATION_ACQUIRE_TEMPORARY_TOKEN = "AcquireTemporaryToken"
    val ALLOWED_OPERATION_TARGETS = setOf("GetPhoneNumber", "VerifyPhoneNumber", "GetSubscriberInfo")

    /** Justification flags Play services accepts; Google Messages sends 1. */
    const val JUSTIFICATION_FLAGS = 0xF

    fun isAllowedCaller(packageName: String?, isGoogleSigned: Boolean, ownPackageName: String): Boolean =
        packageName == ownPackageName || (packageName == MESSAGES_PACKAGE && isGoogleSigned)

    /**
     * Checks a `requestRawResponseForGetPhoneNumber` call in Play services' order and returns the status code that
     * rejects it, or null when it may run. [isActiveSubscription] is asked only when the earlier checks pass.
     */
    fun rejectRawResponseRequest(
        callerAllowed: Boolean,
        justification: Int,
        operation: String?,
        operationTargets: List<String>?,
        hasRequestAndCarrierConfig: Boolean,
        isActiveSubscription: () -> Boolean,
        serverUrl: String?,
    ): Int? = when {
        !callerAllowed -> ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE
        justification and JUSTIFICATION_FLAGS.inv() != 0 -> ServiceEntitlementStatusCodes.INVALID_JUSTIFICATION
        !hasRequestAndCarrierConfig || operation != OPERATION_ACQUIRE_TEMPORARY_TOKEN ||
                !operationTargets.orEmpty().all { it in ALLOWED_OPERATION_TARGETS } -> ServiceEntitlementStatusCodes.MALFORMED_REQUEST
        !isActiveSubscription() -> ServiceEntitlementStatusCodes.INVALID_SUBSCRIPTION_ID
        !isEntitlementServerUrl(serverUrl) -> ServiceEntitlementStatusCodes.INVALID_ES_URL
        else -> null
    }

    fun isEntitlementServerUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = try {
            URI(url.trim())
        } catch (e: Exception) {
            return false
        }
        return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrEmpty()
    }
}
