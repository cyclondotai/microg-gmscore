/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.google.android.gms.asterism.AsterismClient
import com.google.android.gms.constellation.PhoneNumberVerification
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.constellation.proto.ApiRequestInfo
import org.microg.gms.constellation.proto.AppSmsToken
import org.microg.gms.constellation.proto.ChallengeResponse
import org.microg.gms.constellation.proto.ChallengeType
import org.microg.gms.constellation.proto.ClientCapabilities
import org.microg.gms.constellation.proto.ConsentClient
import org.microg.gms.constellation.proto.ConsentValue
import org.microg.gms.constellation.proto.DeviceId
import org.microg.gms.constellation.proto.GetConsentRequest
import org.microg.gms.constellation.proto.GetConsentResponse
import org.microg.gms.constellation.proto.IdTokenRequestInfo
import org.microg.gms.constellation.proto.ImsiRequestInfo
import org.microg.gms.constellation.proto.KeyValue
import org.microg.gms.constellation.proto.PnvConsent
import org.microg.gms.constellation.proto.PnvConsentSource
import org.microg.gms.constellation.proto.PnvConsentVersion
import org.microg.gms.constellation.proto.ProceedRequest
import org.microg.gms.constellation.proto.SetConsentRequest
import org.microg.gms.constellation.proto.SyncRequest
import org.microg.gms.constellation.proto.SyncResponse
import org.microg.gms.constellation.proto.Verification
import org.microg.gms.constellation.proto.VerificationState
import java.util.UUID

private const val TAG = "ConstellationVerify"

/** Play services' attempts at one SIM's verification (`max_verification_attempt_count`). */
internal const val MAX_VERIFICATION_ATTEMPTS = 3

/** Overall wall-clock cap for a single full verification run so the process mutex is never held indefinitely. */
internal const val VERIFICATION_RUN_TIMEOUT_MILLIS = 300_000L

/** The extra that makes Play services check the RCS consent instead of Constellation's. */
internal const val EXTRA_REQUIRED_CONSUMER_CONSENT = "required_consumer_consent"

/** What an app's full verification asks for (VerifyPhoneNumberRequest, or the first API's bundle). */
internal data class FullVerificationRequest(
    val policyId: String?,
    val callingPackage: String,
    val certificateHash: String? = null,
    val tokenNonce: String? = null,
    val requestValue: Long = 0L,
    val imsiRequests: List<Pair<String, String>> = emptyList(),
    /** The request's extras as strings; sent as Verification.params like Play services does. */
    val extras: Map<String, String> = emptyMap(),
) {
    // null means unscoped. A selector with no usable IMSI must never expand to all active SIMs.
    val requestedRcsImsis: Set<String>? =
        if (imsiRequests.isNotEmpty() && extras[EXTRA_REQUIRED_CONSUMER_CONSENT].equals("RCS", ignoreCase = true)) {
            imsiRequests.mapNotNull { (imsi, _) -> imsi.takeIf { it.isNotBlank() } }.toSet()
        } else null

    companion object {
        fun from(request: VerifyPhoneNumberRequest?, callingPackage: String) = FullVerificationRequest(
            policyId = request?.policyId,
            callingPackage = callingPackage,
            certificateHash = request?.idTokenRequest?.certificateHash,
            tokenNonce = request?.idTokenRequest?.tokenNonce,
            requestValue = request?.unknownLong2 ?: 0L,
            imsiRequests = request?.imsiRequests.orEmpty().map { it?.imsi.orEmpty() to it?.unknownString2.orEmpty() },
            extras = bundleStrings(request?.extras),
        )

        fun fromBundle(extras: Bundle?, callingPackage: String) = FullVerificationRequest(
            policyId = extras?.getString(EXTRA_POLICY_ID),
            callingPackage = callingPackage,
            certificateHash = extras?.getString(EXTRA_CERTIFICATE_HASH),
            tokenNonce = extras?.getString(EXTRA_TOKEN_NONCE),
            extras = bundleStrings(extras),
        )

        @Suppress("DEPRECATION")
        private fun bundleStrings(bundle: Bundle?): Map<String, String> = runCatching {
            bundle?.keySet().orEmpty().mapNotNull { key -> bundle?.get(key)?.toString()?.let { key to it } }.toMap()
        }.getOrDefault(emptyMap())
    }
}

/** Runs Play services' full verification (Sync, challenges, Proceed) and returns the numbers it verified. */
internal fun interface FullVerifier {
    suspend fun verify(request: FullVerificationRequest): List<VerifiedNumber>
}

/** The phone number verification consent an app recorded through Asterism, as the server's SetConsent takes it. */
internal fun interface LocalPnvConsents {
    fun pnvConsent(callingPackage: String): PnvConsent?
}

/** Consents Google Messages recorded (`is_pnv_consent`, e.g. source AM_PROFILES); only a given PNV consent is returned. */
internal class AsterismPnvConsents(private val store: AsterismConsentStore) : LocalPnvConsents {
    override fun pnvConsent(callingPackage: String): PnvConsent? {
        for (owner in listOf(callingPackage, "")) {
            for (client in listOf(AsterismClient.MESSAGES, AsterismClient.CLIENT_2)) {
                val consent = store.getPnvConsent(client, owner) ?: continue
                if (consent.value != AsterismClient.CONSENT_CONSENTED) continue
                return PnvConsent(
                    value_ = ConsentValue.CONSENT_VALUE_CONSENTED,
                    source = pnvConsentSource(consent.source) ?: PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES,
                    version = pnvConsentVersion(consent.version)
                        ?: PnvConsentVersion.PNV_CONSENT_VERSION_PHONE_VERIFICATION_INTL_SMS_CALLS,
                )
            }
        }
        return null
    }
}

/** The server's consent source for an Asterism extra ("AM_PROFILES", "am-profiles-pnvr", or its number). */
internal fun pnvConsentSource(value: String?): PnvConsentSource? {
    if (value.isNullOrEmpty()) return null
    value.toIntOrNull()?.let { return PnvConsentSource.fromValue(it) }
    val normalized = value.trim().uppercase().replace('-', '_')
    PnvConsentSource.values().firstOrNull { it.name == "PNV_CONSENT_SOURCE_$normalized" }?.let { return it }
    return when {
        normalized == "AM_PROFILES" || normalized.startsWith("AM_PROFILES_PNV") -> PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES
        normalized.startsWith("MEET") -> PnvConsentSource.PNV_CONSENT_SOURCE_MEET_ON_DEMAND_CONSENT
        normalized.startsWith("GPAY") -> PnvConsentSource.PNV_CONSENT_SOURCE_GPAY_ON_DEMAND_CONSENT
        else -> null
    }
}

/** The server's consent version for an Asterism extra ("PHONE_VERIFICATION_INTL_SMS_CALLS" or its number). */
internal fun pnvConsentVersion(value: String?): PnvConsentVersion? {
    if (value.isNullOrEmpty()) return null
    value.toIntOrNull()?.let { return PnvConsentVersion.fromValue(it) }
    val normalized = value.trim().uppercase().replace('-', '_')
    return PnvConsentVersion.values().firstOrNull { it.name == "PNV_CONSENT_VERSION_$normalized" }
}

/** PhoneNumberVerification's method code of a challenge type (Play services' mapping). */
internal fun verificationMethodOf(type: ChallengeType?): Int = when (type) {
    ChallengeType.CHALLENGE_TYPE_MO_SMS -> 1
    ChallengeType.CHALLENGE_TYPE_MT_SMS -> 2
    ChallengeType.CHALLENGE_TYPE_CARRIER_ID -> 3
    ChallengeType.CHALLENGE_TYPE_IMSI_LOOKUP -> 5
    ChallengeType.CHALLENGE_TYPE_REGISTERED_SMS -> 7
    ChallengeType.CHALLENGE_TYPE_FLASH_CALL -> 8
    ChallengeType.CHALLENGE_TYPE_TS43 -> 9
    else -> PhoneNumberVerification.METHOD_UNKNOWN
}

internal fun Map<String, String>.toKeyValues(): List<KeyValue> = map { (key, value) -> KeyValue(key = key, value_ = value) }

/** The verification Play services proposes for [sim] in Sync. */
internal fun proposedVerification(sim: SimSnapshot, request: FullVerificationRequest, appSmsToken: String?): Verification = Verification(
    association = sim.toAssociation(),
    state = VerificationState.VERIFICATION_STATE_NONE,
    telephony = sim.toTelephonyInfo(),
    params = request.extras.toKeyValues(),
    capabilities = ClientCapabilities(
        app_sms_token = appSmsToken?.takeIf { it.isNotEmpty() }?.let { AppSmsToken(token = it) }
    ),
    api_request = ApiRequestInfo(
        policy_id = request.policyId.orEmpty(),
        request_value = request.requestValue,
        id_token_request = if (!request.certificateHash.isNullOrEmpty() || !request.tokenNonce.isNullOrEmpty()) {
            IdTokenRequestInfo(certificate_hash = request.certificateHash.orEmpty(), token_nonce = request.tokenNonce.orEmpty())
        } else null,
        calling_package = request.callingPackage,
        imsi_requests = request.imsiRequests.map { (imsi, value) -> ImsiRequestInfo(imsi = imsi, value_ = value) },
    ),
)

/** The number a verified [Verification] carries, with the ID token the server put in its params. */
internal fun Verification.toVerifiedNumber(sim: SimSnapshot?, nowMillis: Long): VerifiedNumber? {
    if (state != VerificationState.VERIFICATION_STATE_VERIFIED && verified == null) return null
    val info = verified ?: return null
    val number = info.phone_number?.takeIf { it.isNotEmpty() } ?: return null
    val params = params.associate { it.key.orEmpty() to it.value_.orEmpty() }
    return VerifiedNumber(
        phoneNumber = number,
        verificationTimeMillis = info.verification_time.toMillis() ?: nowMillis,
        idToken = params[EXTRA_ID_TOKEN]?.takeIf { it.isNotEmpty() },
        rcsState = params[EXTRA_RCS_STATE]?.toIntOrNull() ?: -1,
        method = verificationMethodOf(info.method),
        slotIndex = sim?.slotIndex ?: -1,
    )
}

/** Scoped results must identify the selected line, even when the server reorders or adds results. */
private fun Verification.matchesLine(line: SimSnapshot): Boolean {
    val sim = association?.sim ?: return false
    if (line.imsi !in sim.sim_ids?.imsi.orEmpty()) return false
    val slot = sim.slot ?: return true
    return (slot.subscription_id == null || slot.subscription_id == line.subscriptionId) &&
        (slot.slot_index == null || slot.slot_index == line.slotIndex)
}

/** The SIM a Sync result belongs to: by subscription, then IMSI, then position. */
internal fun simFor(verification: Verification?, sims: List<SimSnapshot>, index: Int): SimSnapshot? {
    val association = verification?.association?.sim
    association?.slot?.subscription_id?.let { id -> sims.firstOrNull { it.subscriptionId == id }?.let { return it } }
    association?.sim_ids?.imsi?.firstOrNull()?.let { imsi -> sims.firstOrNull { it.imsi.equals(imsi, ignoreCase = true) }?.let { return it } }
    return sims.getOrNull(index)
}

/**
 * Play services' full phone number verification (`PhoneDeviceVerification`, UPI mode 5 and Google Messages'
 * am_profiles):
 *
 * 1. Consent: GetConsent; when the server has none and the app recorded the user's consent through Asterism,
 *    SetConsent with it. Neither blocks: the server judges Sync.
 * 2. Sync with one proposed Verification per active SIM. The first Sync registers the device key (ClientInfo.public_key);
 *    the answer acknowledges it and later calls are signed. UNAUTHENTICATED makes a new key and retries once.
 * 3. Each SIM the server left PENDING runs its challenge (MT SMS, MO SMS or carrier ID) and answers it with Proceed,
 *    up to [MAX_VERIFICATION_ATTEMPTS] challenges. Unsupported challenges (flash call, registered SMS, TS.43) end it.
 * 4. VERIFIED SIMs give their number, with the ID token the server minted for the caller.
 *
 * Runs are serialized; a failure of Sync itself is thrown to the caller.
 */
internal class ConstellationVerifier(
    private val iidToken: suspend () -> String,
    private val sims: () -> List<SimSnapshot>,
    private val transport: PhoneDeviceVerificationTransport,
    private val headers: RequestHeaderFactory,
    private val deviceKey: ConstellationDeviceKey,
    private val droidGuard: ConstellationDroidGuard,
    private val consents: LocalPnvConsents,
    private val inbox: SmsInbox,
    private val handlers: Map<ChallengeType, ChallengeHandler>,
    private val now: () -> Long = System::currentTimeMillis,
    private val newSessionId: () -> String = { UUID.randomUUID().toString() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val runTimeoutMillis: Long = VERIFICATION_RUN_TIMEOUT_MILLIS,
) : FullVerifier {
    private val lock = Mutex()

    override suspend fun verify(request: FullVerificationRequest): List<VerifiedNumber> = withContext(ioDispatcher) {
        lock.withLock {
            val verified = mutableListOf<VerifiedNumber>()
            val completed = withTimeoutOrNull(runTimeoutMillis) {
                verifyLocked(request, verified)
            }
            if (completed == null) {
                Log.w(TAG, "Phone number verification timed out after ${runTimeoutMillis}ms (${verified.size} SIM(s) verified)")
            }
            verified
        }
    }

    private suspend fun verifyLocked(request: FullVerificationRequest, verified: MutableList<VerifiedNumber>) {
        val requested = request.requestedRcsImsis
        val sims = sims().filter { requested == null || it.imsi in requested }
        if (sims.isEmpty()) {
            Log.i(TAG, "No active SIM to verify")
            return
        }
        val session = VerificationSession(newSessionId(), iidToken(), sims)
        inbox.open(sims)
        try {
            ensureConsent(session, request)
            val proposals = sims.map { proposedVerification(it, request, inbox.appSmsToken(it.subscriptionId)) }
            val response = sync(session, proposals)
            response.results.forEachIndexed { index, result ->
                val verification = result.verification ?: return@forEachIndexed
                val sim = if (requested == null) {
                    simFor(verification, sims, index)
                } else {
                    val line = sims.singleOrNull { verification.matchesLine(it) } ?: return@forEachIndexed
                    if (verified.any { it.slotIndex == line.slotIndex }) return@forEachIndexed
                    line
                }
                result.status?.code?.takeIf { it != 0 }?.let { Log.w(TAG, "Sync result $index: status $it") }
                val final = if (verification.state == VerificationState.VERIFICATION_STATE_PENDING && sim != null) {
                    runChallenges(session, sim, verification, scoped = requested != null)
                } else verification
                val number = final.toVerifiedNumber(sim, now())
                if (number != null) {
                    Log.i(TAG, "SIM in slot ${sim?.slotIndex} verified by ${final.verified?.method}")
                    verified += number
                } else {
                    Log.i(TAG, "SIM in slot ${sim?.slotIndex} not verified: ${final.state} ${final.unverified?.reason}")
                }
            }
        } finally {
            inbox.close()
        }
    }

    private suspend fun runChallenges(session: VerificationSession, sim: SimSnapshot, pending: Verification, scoped: Boolean): Verification {
        var current = pending
        var attempts = 0
        // A challenge's deadline and per-challenge budgets are kept for this SIM so sends and retries never repeat.
        val deadlines = mutableMapOf<String, Long>()
        val challengeState = ChallengeSessionState()
        while (current.state == VerificationState.VERIFICATION_STATE_PENDING && attempts < MAX_VERIFICATION_ATTEMPTS) {
            val challenge = current.pending?.challenge ?: break
            val deadline = deadlines.getOrPut(challenge.challenge_id?.id.orEmpty()) { challengeDeadline(challenge, now()) }
            if (deadline <= now()) {
                Log.i(TAG, "Challenge ${challenge.type} expired")
                break
            }
            val handler = handlers[challenge.type]
            if (handler == null) {
                Log.i(TAG, "Unsupported challenge ${challenge.type}")
                break
            }
            Log.i(TAG, "Running challenge ${challenge.type} for slot ${sim.slotIndex}")
            val context = ChallengeContext(sim, current, challenge, deadline, challengeState) { response ->
                proceed(session, current, response).also {
                    if (scoped && !it.matchesLine(sim)) throw PdvRpcException(0, "Proceed returned a different SIM")
                    current = it
                }
            }
            val result = try {
                handler.run(context)
            } catch (e: PdvRpcException) {
                Log.w(TAG, "Proceed failed: ${e.message}")
                break
            } ?: break
            current = result
            attempts++
        }
        return current
    }

    private suspend fun sync(session: VerificationSession, proposals: List<Verification>): SyncResponse {
        suspend fun attempt() = transport.sync(
            SyncRequest(verifications = proposals, header_ = headers.build(session, DroidGuardRpc.SYNC, withClientAuth = true, withDroidGuard = true))
        )
        val hadAck = deviceKey.isPublicKeyAcked
        val response = try {
            attempt()
        } catch (e: PdvRpcException) {
            droidGuard.onRejected(e.code)
            val shouldResetKey = e.code == GrpcCodes.UNAUTHENTICATED || (hadAck && e.code == GrpcCodes.INVALID_ARGUMENT)
            if (!shouldResetKey) throw e
            // Play services re-signs with the server's time when the error carries it, else starts over with a new key.
            Log.w(TAG, "Sync rejected (code=${e.code}), registering a new device key")
            deviceKey.reset()
            try {
                attempt()
            } catch (retry: PdvRpcException) {
                droidGuard.onRejected(retry.code)
                throw retry
            }
        }
        headers.onResponseHeader(response.header_)
        droidGuard.onToken(response.droidguard_token)
        return response
    }

    private suspend fun proceed(session: VerificationSession, verification: Verification, response: ChallengeResponse): Verification {
        val answer = try {
            transport.proceed(
                ProceedRequest(
                    verification = verification,
                    challenge_response = response,
                    header_ = headers.build(session, DroidGuardRpc.PROCEED, withClientAuth = true, withDroidGuard = true),
                )
            )
        } catch (e: PdvRpcException) {
            droidGuard.onRejected(e.code)
            throw e
        }
        headers.onResponseHeader(answer.header_)
        droidGuard.onToken(answer.droidguard_token)
        return answer.verification ?: throw PdvRpcException(0, "Proceed answered without a verification")
    }

    private suspend fun ensureConsent(session: VerificationSession, request: FullVerificationRequest) {
        val client = if (request.extras[EXTRA_REQUIRED_CONSUMER_CONSENT].equals("RCS", ignoreCase = true)) {
            ConsentClient.CONSENT_CLIENT_RCS
        } else ConsentClient.CONSENT_CLIENT_CONSTELLATION
        val consented = try {
            val response = transport.getConsent(
                GetConsentRequest(
                    device_id = DeviceId(iid_token = session.iidToken),
                    header_ = headers.build(session, DroidGuardRpc.GET_CONSENT, withClientAuth = false, withDroidGuard = true),
                    params = request.extras.toKeyValues(),
                    client = client,
                    api_request = ApiRequestInfo(policy_id = request.policyId.orEmpty(), calling_package = request.callingPackage),
                    include_client_consents = true,
                )
            )
            droidGuard.onToken(response.droidguard_token)
            isConsented(response, client)
        } catch (e: PdvRpcException) {
            droidGuard.onRejected(e.code)
            Log.w(TAG, "GetConsent failed, continuing with Sync: ${e.message}")
            return
        }
        if (consented) return
        val local = consents.pnvConsent(request.callingPackage)
        if (local == null) {
            Log.i(TAG, "No consent on the server and none recorded on the phone; Sync decides")
            return
        }
        try {
            transport.setConsent(
                SetConsentRequest(
                    header_ = headers.build(session, DroidGuardRpc.SET_CONSENT, withClientAuth = false, withDroidGuard = true),
                    client = ConsentClient.CONSENT_CLIENT_CONSTELLATION,
                    pnv_consent = local,
                )
            )
            Log.i(TAG, "Sent the recorded phone number verification consent (${local.source}, ${local.version})")
        } catch (e: PdvRpcException) {
            droidGuard.onRejected(e.code)
            Log.w(TAG, "SetConsent failed, continuing with Sync: ${e.message}")
        }
    }

    companion object {
        fun isConsented(response: GetConsentResponse, client: ConsentClient): Boolean =
            response.device_consent?.value_ == ConsentValue.CONSENT_VALUE_CONSENTED ||
                    response.client_consents.any { it.client == client && it.value_ == ConsentValue.CONSENT_VALUE_CONSENTED }

        fun create(context: Context): ConstellationVerifier {
            val app = context.applicationContext
            val deviceKey = ConstellationDeviceKey.get(app)
            val droidGuard = ConstellationDroidGuard(app.getSharedPreferences(DROIDGUARD_PREFS, Context.MODE_PRIVATE), MicrogDroidGuardRunner(app))
            val iidTokens = ConstellationIidTokens.get(app)
            // One inbox per run: it is opened before Sync, so the MT handler must read the same one.
            val inbox = AndroidSmsInbox(app)
            return ConstellationVerifier(
                iidToken = { iidTokens.token(ConstellationProjects.DEFAULT).token },
                sims = { readSimSnapshots(app) },
                transport = GrpcPhoneDeviceVerificationTransport(),
                headers = RequestHeaderFactory(deviceKey, droidGuard, { readClientEnvironment(app) }),
                deviceKey = deviceKey,
                droidGuard = droidGuard,
                consents = AsterismPnvConsents(AsterismConsentStore.get(app)),
                inbox = inbox,
                handlers = mapOf(
                    ChallengeType.CHALLENGE_TYPE_MT_SMS to MtSmsChallengeHandler(inbox),
                    ChallengeType.CHALLENGE_TYPE_MO_SMS to MoSmsChallengeHandler(AndroidSmsSender(app)),
                    ChallengeType.CHALLENGE_TYPE_CARRIER_ID to CarrierIdChallengeHandler(AndroidIccAuthenticator(app)),
                ),
            )
        }

        /** One verifier per process, so concurrent requests share its lock. */
        fun get(context: Context): ConstellationVerifier = instance ?: synchronized(this) {
            instance ?: create(context).also { instance = it }
        }

        @Volatile
        private var instance: ConstellationVerifier? = null

        private const val DROIDGUARD_PREFS = "constellation_droidguard"
    }
}
