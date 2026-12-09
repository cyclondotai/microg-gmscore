/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

/** The carrier's raw `AcquireTemporaryToken` response and how long the two exchanges took. */
class TemporaryTokenResult(val rawResponse: String, val authenticationMillis: Long, val temporaryTokenMillis: Long)

/**
 * A failed temporary-token request, as Google Messages needs it: the status code, the failing HTTP status (-1 for
 * none), `Retry-After`, the body and the [stage]. Messages treats some HTTP statuses and stages as "carrier not
 * eligible for TS.43" and carries on without a token, so these must be accurate.
 */
class TemporaryTokenFailure(
    val statusCode: Int,
    val httpStatus: Int,
    val retryAfter: String,
    message: String,
    val body: String,
    val stage: Int,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The two TS.43 exchanges behind `requestRawResponseForGetPhoneNumber`:
 *
 * 1. Entitlement configuration for the caller's app ID with full EAP-AKA authentication, asking for
 *    `text/vnd.wap.connectivity-xml`, to get the authentication token (`TOKEN`/`token`).
 * 2. The ODSA operation (Messages: `AcquireTemporaryToken` for `GetSubscriberInfo`) authenticated with that token,
 *    asking for the caller's content type. Its raw body is the result.
 */
object TemporaryTokenFlow {
    const val STAGE_NONE = 0
    const val STAGE_AUTHENTICATION = 1
    const val STAGE_TEMPORARY_TOKEN = 2

    fun run(
        client: Ts43Client,
        parameters: Ts43Parameters,
        operation: Ts43Operation,
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
    ): TemporaryTokenResult {
        val authenticationStart = clock()
        val token = try {
            val configuration = client.queryEntitlementStatus(parameters.copy(acceptContentType = CONTENT_TYPE_XML_CONNECTIVITY))
            // A configuration without a token is no HTTP failure: like Play services, no HTTP status (-1) and no
            // Retry-After, so Messages' ineligible-status list cannot match the 200 it came with.
            Ts43ResponseParser.authenticationToken(configuration.body)
                ?: throw Ts43Exception(Ts43Error.EMPTY_AUTHENTICATION_TOKEN, "Empty authentication token", body = configuration.body)
        } catch (e: Ts43Exception) {
            throw failure(e, STAGE_AUTHENTICATION)
        }
        val authenticationMillis = clock() - authenticationStart
        val tokenStart = clock()
        val response = try {
            client.performOdsaOperation(parameters.copy(authenticationToken = token, temporaryToken = ""), operation)
        } catch (e: Ts43Exception) {
            throw failure(e, STAGE_TEMPORARY_TOKEN)
        }
        return TemporaryTokenResult(response.body, authenticationMillis, clock() - tokenStart)
    }

    private fun failure(e: Ts43Exception, stage: Int) = TemporaryTokenFailure(
        statusCode = ServiceEntitlementStatusCodes.forTs43Error(e.error),
        httpStatus = e.httpStatus.takeIf { it > 0 } ?: -1,
        retryAfter = e.retryAfter,
        message = e.message.orEmpty(),
        body = e.body,
        stage = stage,
        cause = e,
    )
}
