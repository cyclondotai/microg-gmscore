/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.net.Uri
import android.util.Base64

/** What the recovery WebView was opened for, read from the GenericActivity extras. */
internal data class FolsomRecoveryRequest(
    val operation: Int,
    val domain: String,
    val sessionId: String,
    val offerReset: Boolean = false,
    val localKeyAvailable: Boolean = false,
    val inlineLskfConsentPossible: Boolean = false,
    val utmSource: String? = null,
    val utmMedium: String? = null,
    val utmCampaign: String? = null,
)

/**
 * The recovery page URL as GMS 26.45.31 builds it: a `kdi` KeyDeliveryInfo for key retrieval (operation 1),
 * the degraded-recoverability fix (2) and LSKF member enrollment of other domains (4), and Google Password
 * Manager's enrollment page for the initial password enrollment of `chromesync` (4).
 */
internal object FolsomRecoveryUrl {
    const val OPERATION_START_KEY_RETRIEVAL = 1
    const val OPERATION_DEGRADED_RECOVERABILITY_FIX = 2
    const val OPERATION_INITIAL_ENROLLMENT = 4
    const val OPERATION_LSKF_CONSENT = 5

    const val KEY_RETRIEVAL_URL = SECURITY_WEB_BASE_URL
    const val ENROLLMENT_URL = "https://passwords.google.com/embedded/encryption/enroll/intro"

    /** Unknown operations still carry the session, as in GMS ("Did not recognize operation."). */
    fun keyDeliveryInfo(request: FolsomRecoveryRequest): KeyDeliveryInfo = when (request.operation) {
        OPERATION_START_KEY_RETRIEVAL -> KeyDeliveryInfo(
            operationType = KeyDeliveryOperationType.START_KEY_RETRIEVAL,
            keyRetrieval = StartKeyRetrievalRequest(domain = request.domain, reset = request.offerReset),
            sessionId = request.sessionId
        )
        OPERATION_DEGRADED_RECOVERABILITY_FIX -> KeyDeliveryInfo(
            operationType = KeyDeliveryOperationType.DEGRADED_RECOVERABILITY_FIX,
            degradedFix = DegradedRecoverabilityFixRequest(domain = request.domain, available = request.localKeyAvailable),
            sessionId = request.sessionId
        )
        OPERATION_INITIAL_ENROLLMENT -> KeyDeliveryInfo(
            operationType = KeyDeliveryOperationType.LSKF_CONSENT,
            consentRequest = LskfConsentRequest(operation = LskfConsentOperation.LSKF_CONSENT_ADD_MEMBER, domain = request.domain),
            sessionId = request.sessionId
        )
        else -> KeyDeliveryInfo(sessionId = request.sessionId)
    }

    /**
     * The `kdi` bytes in field-number order, as Play services writes them. Wire would put the oneof operation
     * payload after the session id, so the session is encoded separately and appended.
     */
    fun keyDeliveryInfoBytes(request: FolsomRecoveryRequest): ByteArray {
        val info = keyDeliveryInfo(request)
        return info.copy(sessionId = null).encode() + KeyDeliveryInfo(sessionId = info.sessionId).encode()
    }

    fun build(request: FolsomRecoveryRequest, languageTag: String?, darkMode: Boolean): String {
        if (request.operation == OPERATION_INITIAL_ENROLLMENT && request.domain == "chromesync") {
            return Uri.parse(ENROLLMENT_URL).buildUpon().apply {
                if (!languageTag.isNullOrEmpty()) appendQueryParameter("hl", languageTag)
                appendQueryParameter("ilcp", request.inlineLskfConsentPossible.toString())
                if (request.utmSource != null && request.utmMedium != null && request.utmCampaign != null) {
                    appendQueryParameter("utm_source", request.utmSource)
                    appendQueryParameter("utm_medium", request.utmMedium)
                    appendQueryParameter("utm_campaign", request.utmCampaign)
                }
                if (darkMode) appendQueryParameter("color_scheme", "dark")
            }.build().toString()
        }
        val kdi = Base64.encodeToString(keyDeliveryInfoBytes(request), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return Uri.parse(KEY_RETRIEVAL_URL).buildUpon().apply {
            appendQueryParameter("kdi", kdi)
            if (!languageTag.isNullOrEmpty()) appendQueryParameter("hl", languageTag)
            if (darkMode) appendQueryParameter("color_scheme", "dark")
            appendQueryParameter("theme", "mn")
        }.build().toString()
    }
}
