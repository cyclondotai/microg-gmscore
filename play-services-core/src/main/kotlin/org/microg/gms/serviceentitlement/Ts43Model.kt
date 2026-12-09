/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

/** The `nai.epc` realm TS.43 uses in the EAP-AKA identity when the carrier names none. */
const val DEFAULT_EAP_AKA_REALM = "nai.epc"

/** Connect and read timeout when the carrier configuration names none. */
const val DEFAULT_TIMEOUT_SECONDS = 30

/**
 * The GSMA TS.43 parameters of one entitlement request (the engine's copy of `GmsTs43ServiceEntitlementRequest`).
 * Empty strings mean "not set"; [terminalId] and [gid1] then come from the SIM's phone.
 */
data class Ts43Parameters(
    val configurationVersion: Int = 0,
    val entitlementVersion: String = "",
    val authenticationToken: String = "",
    val temporaryToken: String = "",
    val terminalId: String = "",
    val terminalVendor: String = "",
    val terminalModel: String = "",
    val terminalSoftwareVersion: String = "",
    val appName: String = "",
    val appIds: List<String> = emptyList(),
    val appVersion: String = "",
    val acceptContentType: String = "",
    val boostType: String = "",
    val gid1: String = "",
) {
    override fun toString() = "Ts43Parameters(vers=$configurationVersion, entitlementVersion=$entitlementVersion, " +
            "appIds=$appIds, accept=$acceptContentType, authenticationToken=${authenticationToken.isNotEmpty()}, " +
            "temporaryToken=${temporaryToken.isNotEmpty()})"
}

/** A TS.43 ODSA operation (the engine's copy of `GmsTs43Operator`). Empty values are not sent. */
data class Ts43Operation(
    val operation: String,
    val operationType: Int = -1,
    val operationTargets: List<String> = emptyList(),
    val companionTerminalId: String = "",
    val companionTerminalVendor: String = "",
    val companionTerminalModel: String = "",
    val companionTerminalSoftwareVersion: String = "",
    val companionTerminalFriendlyName: String = "",
    val companionTerminalService: String = "",
    val companionTerminalIccid: String = "",
    val companionTerminalEid: String = "",
    val terminalIccid: String = "",
    val terminalEid: String = "",
    val targetTerminalId: String = "",
    val targetTerminalIds: List<String> = emptyList(),
    val targetTerminalIccid: String = "",
    val targetTerminalEid: String = "",
    val targetTerminalSerialNumber: String = "",
    val targetTerminalModel: String = "",
    val oldTerminalId: String = "",
    val oldTerminalIccid: String = "",
    val messageResponse: String = "",
    val messageButton: String = "",
) {
    override fun toString() = "Ts43Operation(operation=$operation, type=$operationType, targets=$operationTargets)"
}

/** The carrier's entitlement server and how to talk to it (the engine's copy of `GmsTs43CarrierConfig`). */
data class Ts43Server(
    val url: String,
    val clientTs43: String = "",
    val useHttpPost: Boolean = false,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val eapAkaRealm: String = DEFAULT_EAP_AKA_REALM,
    /** Sends all cookies in one `Cookie` header instead of one header per cookie. */
    val preflattenCookies: Boolean = false,
)

/** Error codes of a failed TS.43 exchange; [ServiceEntitlementStatusCodes.forTs43Error] maps them to status codes. */
object Ts43Error {
    const val UNKNOWN = 0
    /** Telephony could not give the IMSI or the SIM's operator (no SIM, or no READ_PRIVILEGED_PHONE_STATE). */
    const val PHONE_NOT_AVAILABLE = 10
    /** The SIM gave no usable answer to the EAP-AKA challenge, or the challenge could not be read. */
    const val ICC_AUTHENTICATION_NOT_AVAILABLE = 20
    const val EAP_AKA_SYNCHRONIZATION_FAILURE = 21
    const val EAP_AKA_FAILURE = 22
    const val SERVER_NOT_CONNECTABLE = 30
    const val HTTP_STATUS_NOT_SUCCESS = 31
    const val MALFORMED_HTTP_RESPONSE = 32
    /** The entitlement configuration held no authentication token. */
    const val EMPTY_AUTHENTICATION_TOKEN = 60
}

/** A failed TS.43 exchange. [httpStatus] is 0 when no HTTP response was involved. */
class Ts43Exception(
    val error: Int,
    message: String,
    val httpStatus: Int = 0,
    val retryAfter: String = "",
    val body: String = "",
    cause: Throwable? = null,
) : Exception(message, cause)
