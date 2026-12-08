/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import org.microg.gms.constellation.proto.Challenge
import org.microg.gms.constellation.proto.ChallengeId
import org.microg.gms.constellation.proto.ChallengeType
import org.microg.gms.constellation.proto.ClockSkew
import org.microg.gms.constellation.proto.DroidGuardToken
import org.microg.gms.constellation.proto.GetConsentRequest
import org.microg.gms.constellation.proto.GetConsentResponse
import org.microg.gms.constellation.proto.KeyValue
import org.microg.gms.constellation.proto.PendingInfo
import org.microg.gms.constellation.proto.ProceedRequest
import org.microg.gms.constellation.proto.ProceedResponse
import org.microg.gms.constellation.proto.PublicKeyAck
import org.microg.gms.constellation.proto.PublicKeyStatus
import org.microg.gms.constellation.proto.ResponseHeader
import org.microg.gms.constellation.proto.SetConsentRequest
import org.microg.gms.constellation.proto.SetConsentResponse
import org.microg.gms.constellation.proto.SyncRequest
import org.microg.gms.constellation.proto.SyncResponse
import org.microg.gms.constellation.proto.SyncTiming
import org.microg.gms.constellation.proto.UnverifiedInfo
import org.microg.gms.constellation.proto.UnverifiedReason
import org.microg.gms.constellation.proto.Verification
import org.microg.gms.constellation.proto.VerificationResult
import org.microg.gms.constellation.proto.VerificationState
import org.microg.gms.constellation.proto.VerifiedInfo

internal const val TEST_NOW = 1_700_000_000_000L

/** A SIM as a Pixel on T-Mobile would report it (synthetic identifiers). */
internal fun testSim(subscriptionId: Int = 1, slotIndex: Int = 0, imsi: String? = "310260000000001") = SimSnapshot(
    subscriptionId = subscriptionId,
    slotIndex = slotIndex,
    imsi = imsi,
    iccid = "8901260000000000001",
    msisdn = "+15555550100",
    simCountryIso = "us",
    simOperator = "310260",
    simOperatorName = "T-Mobile",
    networkCountryIso = "us",
    networkOperator = "310260",
    networkOperatorName = "T-Mobile",
    carrierId = 1,
)

internal val ACKED = ResponseHeader(public_key_ack = PublicKeyAck(status = PublicKeyStatus.PUBLIC_KEY_STATUS_ACKED))

internal fun challenge(type: ChallengeType, id: String = "c1", build: (Challenge) -> Challenge = { it }) = build(
    Challenge(
        challenge_id = ChallengeId(id = id),
        type = type,
        expiry = SyncTiming(target_time = timestampOf(TEST_NOW + 300_000L), server_time = timestampOf(TEST_NOW)),
    )
)

internal fun Verification.pendingWith(challenge: Challenge) =
    copy(state = VerificationState.VERIFICATION_STATE_PENDING, pending = PendingInfo(challenge = challenge), verified = null, unverified = null)

internal fun Verification.verifiedAs(number: String, idToken: String? = "id-token-1", method: ChallengeType = ChallengeType.CHALLENGE_TYPE_MT_SMS) = copy(
    state = VerificationState.VERIFICATION_STATE_VERIFIED,
    verified = VerifiedInfo(phone_number = number, verification_time = timestampOf(TEST_NOW - 5_000L), method = method),
    pending = null,
    unverified = null,
    params = listOfNotNull(idToken?.let { KeyValue(key = "id_token", value_ = it) }),
)

internal fun Verification.unverifiedFor(reason: UnverifiedReason) = copy(
    state = VerificationState.VERIFICATION_STATE_NONE, unverified = UnverifiedInfo(reason = reason), pending = null, verified = null
)

/** Answers with scripted responses and records every request. */
internal class FakeTransport : PhoneDeviceVerificationTransport {
    val syncs = mutableListOf<SyncRequest>()
    val proceeds = mutableListOf<ProceedRequest>()
    val getConsents = mutableListOf<GetConsentRequest>()
    val setConsents = mutableListOf<SetConsentRequest>()

    /** The Sync answer for the proposals; the default verifies every SIM. */
    var onSync: (SyncRequest) -> SyncResponse = { request ->
        SyncResponse(results = request.verifications.map { VerificationResult(verification = it.verifiedAs("+15555550100")) }, header_ = ACKED)
    }
    /** Errors thrown by the next Sync calls, in order. */
    val syncErrors = ArrayDeque<PdvRpcException>()
    var onProceed: (ProceedRequest) -> ProceedResponse = { ProceedResponse(verification = it.verification!!.verifiedAs("+15555550100")) }
    var consent: GetConsentResponse = GetConsentResponse()
    var getConsentError: PdvRpcException? = null

    override suspend fun sync(request: SyncRequest): SyncResponse {
        syncs += request
        syncErrors.removeFirstOrNull()?.let { throw it }
        return onSync(request)
    }

    override suspend fun proceed(request: ProceedRequest): ProceedResponse {
        proceeds += request
        return onProceed(request)
    }

    override suspend fun getConsent(request: GetConsentRequest): GetConsentResponse {
        getConsents += request
        getConsentError?.let { throw it }
        return consent
    }

    override suspend fun setConsent(request: SetConsentRequest): SetConsentResponse {
        setConsents += request
        return SetConsentResponse()
    }
}

/** DroidGuard that answers `dg(<rpc>)` and records its inputs. */
internal class FakeDroidGuardRunner : DroidGuardRunner {
    val runs = mutableListOf<Pair<String, Map<String, String>>>()
    var failure: Exception? = null
    override suspend fun run(flow: String, data: Map<String, String>): String {
        runs += flow to data
        failure?.let { throw it }
        return "dg(${data["rpc"]})"
    }
}

/** Delivers [messages] to waits and hands out `token-<subscription>`. */
internal class FakeSmsInbox(var receivable: Boolean = true) : SmsInbox {
    val messages = mutableListOf<IncomingSms>()
    val waits = mutableListOf<Pair<String, Long>>()
    var opened = 0
    var closed = 0
    override fun open(sims: List<SimSnapshot>) { opened++ }
    override fun close() { closed++ }
    override fun appSmsToken(subscriptionId: Int): String? = if (receivable) "token-$subscriptionId" else null
    override fun canReceive(subscriptionId: Int) = receivable
    override suspend fun await(subscriptionId: Int, match: String, timeoutMillis: Long): IncomingSms? {
        waits += match to timeoutMillis
        return messages.firstOrNull { it.body.contains(match) }
    }
}

internal val TEST_ENVIRONMENT = ClientEnvironment(
    identity = DeviceIdentity(primaryAndroidId = 0x1234L, userSerial = 0L, userAndroidId = 0x1234L),
    locale = "en_US",
    gmsVersionCode = 264531035,
    gmsVersionName = "26.45.31 (260400-1020418964)",
    sdkInt = 36,
    model = "Pixel 7a",
    manufacturer = "Google",
    fingerprint = "google/lynx/lynx:16/TEST/1:user/release-keys",
    managedProfile = false,
    networks = emptyList(),
)

/** A verifier wired to fakes; tests change the pieces through the fields. */
internal class VerifierHarness(
    val transport: FakeTransport = FakeTransport(),
    val sims: MutableList<SimSnapshot> = mutableListOf(testSim()),
    val inbox: FakeSmsInbox = FakeSmsInbox(),
    var localConsent: org.microg.gms.constellation.proto.PnvConsent? = null,
    handlers: Map<ChallengeType, ChallengeHandler>? = null,
) {
    var now = TEST_NOW
    val deviceKey = ConstellationDeviceKey(testPrefs()) { now }
    val droidGuardRunner = FakeDroidGuardRunner()
    val droidGuard = ConstellationDroidGuard(testPrefs(), droidGuardRunner, now = { now })
    val headers = RequestHeaderFactory(deviceKey, droidGuard, { TEST_ENVIRONMENT }) { now }
    val sleeps = mutableListOf<Long>()
    val sent = mutableListOf<Triple<String, Int?, String>>()
    var sendResult = org.microg.gms.constellation.proto.MoChallengeResponse(status = org.microg.gms.constellation.proto.MoSmsStatus.MO_SMS_STATUS_SENT, result_code = -1)
    val authentications = mutableListOf<List<Any>>()
    var iccAnswer: () -> String? = { "3RYbNdA=" }

    val verifier = ConstellationVerifier(
        iidToken = { "fid12345678:iid-token-496232013492" },
        sims = { sims.toList() },
        transport = transport,
        headers = headers,
        deviceKey = deviceKey,
        droidGuard = droidGuard,
        consents = { localConsent },
        inbox = inbox,
        handlers = handlers ?: mapOf(
            ChallengeType.CHALLENGE_TYPE_MT_SMS to MtSmsChallengeHandler(inbox) { now },
            ChallengeType.CHALLENGE_TYPE_MO_SMS to MoSmsChallengeHandler(
                { _, destination, port, body, _ -> sent += Triple(destination, port, body); sendResult },
                { now },
                { ms -> sleeps += ms; now += ms },
            ),
            ChallengeType.CHALLENGE_TYPE_CARRIER_ID to CarrierIdChallengeHandler { subscriptionId, appType, authType, data ->
                authentications += listOf(subscriptionId, appType, authType, data)
                iccAnswer()
            },
        ),
        now = { now },
        newSessionId = { "session-1" },
    )
}

internal fun rpcError(code: Int) = PdvRpcException(code, "test status $code")

internal fun droidGuardToken(token: String, expiresInMillis: Long) =
    DroidGuardToken(token = token, expire_time = timestampOf(TEST_NOW + expiresInMillis))

internal fun clockSkew(serverMillis: Long) = ClockSkew(server_time = timestampOf(serverMillis))
