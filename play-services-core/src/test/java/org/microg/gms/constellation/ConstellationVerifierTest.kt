/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.telephony.TelephonyManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.constellation.proto.CarrierIdChallenge
import org.microg.gms.constellation.proto.CarrierIdError
import org.microg.gms.constellation.proto.ChallengeType
import org.microg.gms.constellation.proto.ClientConsent
import org.microg.gms.constellation.proto.ConsentClient
import org.microg.gms.constellation.proto.ConsentValue
import org.microg.gms.constellation.proto.DeviceConsent
import org.microg.gms.constellation.proto.GetConsentResponse
import org.microg.gms.constellation.proto.MoChallenge
import org.microg.gms.constellation.proto.MoChallengePort
import org.microg.gms.constellation.proto.MoSmsStatus
import org.microg.gms.constellation.proto.MtChallenge
import org.microg.gms.constellation.proto.PnvConsent
import org.microg.gms.constellation.proto.PnvConsentSource
import org.microg.gms.constellation.proto.PnvConsentVersion
import org.microg.gms.constellation.proto.ProceedResponse
import org.microg.gms.constellation.proto.SyncResponse
import org.microg.gms.constellation.proto.UnverifiedReason
import org.microg.gms.constellation.proto.VerificationResult
import org.microg.gms.constellation.proto.VerificationState
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Play services' Sync → challenge → Proceed state machine, with the backend, SMS and SIM replaced by fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationVerifierTest {
    private val messages = "com.google.android.apps.messaging"
    private val amProfiles = FullVerificationRequest(
        policyId = "am_profiles", callingPackage = messages, certificateHash = "cert-hash", tokenNonce = "nonce-1",
        extras = mapOf("session_id" to "s-1"),
    )
    private val h = VerifierHarness()

    /** Sync leaves every SIM pending on [challenge]. */
    private fun pendingSync(challenge: org.microg.gms.constellation.proto.Challenge) {
        h.transport.onSync = { request ->
            SyncResponse(results = request.verifications.map { VerificationResult(verification = it.pendingWith(challenge)) }, header_ = ACKED)
        }
    }

    private val secondLine = amProfiles.copy(
        extras = mapOf(EXTRA_REQUIRED_CONSUMER_CONSENT to "RCS"),
        imsiRequests = listOf("310260000000002" to ""),
    )

    @Test
    fun rcsSyncOnlyProposesAndReturnsTheRequestedLine() = runBlocking {
        h.sims += testSim(2, 1, "310260000000002")
        val number = h.verifier.verify(secondLine).single()
        assertEquals(1, number.slotIndex)
        val proposal = h.transport.syncs.single().verifications.single()
        assertEquals(2, proposal.association!!.sim!!.slot!!.subscription_id)
        assertEquals("token-2", proposal.capabilities!!.app_sms_token!!.token)
    }

    @Test
    fun missingOrBlankRequestedRcsLineNeverStartsVerification() = runBlocking {
        assertTrue(h.verifier.verify(secondLine).isEmpty())
        assertTrue(h.verifier.verify(secondLine.copy(imsiRequests = listOf("" to ""))).isEmpty())
        assertTrue(h.transport.syncs.isEmpty())
        assertEquals(0, h.inbox.opened)
    }

    @Test
    fun rcsSyncIgnoresUnrelatedPendingUnassociatedAndDuplicateResults() = runBlocking {
        h.sims += testSim(2, 1, "310260000000002")
        val other = proposedVerification(h.sims.first(), secondLine, null)
        val pending = other.pendingWith(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G-1")) })
        val wanted = proposedVerification(h.sims.last(), secondLine, null).verifiedAs("+15555550101")
        val unrelated = other.verifiedAs("+15555550100")
        val mismatched = unrelated.copy(association = unrelated.association!!.copy(
            sim = unrelated.association!!.sim!!.copy(slot = wanted.association!!.sim!!.slot)
        ))
        h.transport.onSync = {
            SyncResponse(results = listOf(pending, unrelated, unrelated.copy(association = null), mismatched, wanted, wanted)
                .map { VerificationResult(verification = it) }, header_ = ACKED)
        }
        assertEquals("+15555550101", h.verifier.verify(secondLine).single().phoneNumber)
        assertTrue(h.transport.proceeds.isEmpty())
        assertTrue(h.inbox.waits.isEmpty())
    }

    @Test
    fun rcsChallengeAcceptsTheRequestedImsiEvenWhenProceedOmitsSlotMetadata() = runBlocking {
        h.sims += testSim(2, 1, "310260000000002")
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G-1")) })
        h.inbox.messages += IncomingSms(2, "G-1 token-2", "+12345")
        h.transport.onProceed = {
            val result = it.verification!!.verifiedAs("+15555550101")
            val association = result.association!!
            ProceedResponse(verification = result.copy(association = association.copy(sim = association.sim!!.copy(slot = null))))
        }
        val number = h.verifier.verify(secondLine).single()
        assertEquals(1, number.slotIndex)
        assertEquals("+15555550101", number.phoneNumber)
        assertEquals(1, h.transport.proceeds.size)
    }

    @Test
    fun rcsProceedCannotSwitchToTheOtherLine() = runBlocking {
        h.sims += testSim(2, 1, "310260000000002")
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G-1")) })
        h.inbox.messages += IncomingSms(2, "G-1 token-2", "+12345")
        h.transport.onProceed = {
            ProceedResponse(verification = proposedVerification(h.sims.first(), secondLine, null).verifiedAs("+15555550100"))
        }
        assertTrue(h.verifier.verify(secondLine).isEmpty())
        assertEquals(1, h.transport.proceeds.size)
    }

    @Test
    fun alreadyVerifiedSimNeedsNoChallenge() = runBlocking {
        val numbers = h.verifier.verify(amProfiles)
        val number = numbers.single()
        assertEquals("+15555550100", number.phoneNumber)
        assertEquals("id-token-1", number.idToken)
        assertEquals(TEST_NOW - 5_000L, number.verificationTimeMillis)
        assertEquals(2, number.method)
        assertEquals(0, number.slotIndex)
        assertTrue(h.transport.proceeds.isEmpty())
        assertEquals(1, h.inbox.opened)
        assertEquals(1, h.inbox.closed)
    }

    @Test
    fun syncProposesOneVerificationPerSimWithTheRequest() = runBlocking {
        h.sims += testSim(subscriptionId = 2, slotIndex = 1, imsi = "310260000000002")
        h.verifier.verify(amProfiles.copy(imsiRequests = listOf("310260000000001" to "x")))
        val sync = h.transport.syncs.single()
        assertEquals(2, sync.verifications.size)
        val first = sync.verifications[0]
        assertEquals(VerificationState.VERIFICATION_STATE_NONE, first.state)
        assertEquals(listOf("310260000000001"), first.association!!.sim!!.sim_ids!!.imsi)
        assertEquals(1, first.association!!.sim!!.slot!!.subscription_id)
        assertEquals("token-1", first.capabilities!!.app_sms_token!!.token)
        assertEquals("token-2", sync.verifications[1].capabilities!!.app_sms_token!!.token)
        val api = first.api_request!!
        assertEquals("am_profiles", api.policy_id)
        assertEquals(messages, api.calling_package)
        assertEquals("cert-hash", api.id_token_request!!.certificate_hash)
        assertEquals("nonce-1", api.id_token_request!!.token_nonce)
        assertEquals("310260000000001", api.imsi_requests.single().imsi)
        assertEquals(mapOf("session_id" to "s-1"), first.params.associate { it.key to it.value_ })
        assertEquals("T-Mobile", first.telephony!!.sim_operator!!.name)
        assertTrue("Play services sends no preferred method by default", first.capabilities!!.preferred_methods.isEmpty())
        assertEquals(2, h.verifier.verify(amProfiles).size)
    }

    @Test
    fun noSimMeansNothingToVerify() = runBlocking {
        h.sims.clear()
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertTrue(h.transport.syncs.isEmpty())
    }

    @Test
    fun mtChallengeAnswersWithTheReceivedSms() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G-123456")) })
        h.inbox.messages += IncomingSms(1, "Your code G-123456 token-1", "+12345")
        val number = h.verifier.verify(amProfiles).single()
        assertEquals("+15555550100", number.phoneNumber)
        val proceed = h.transport.proceeds.single()
        assertEquals("Your code G-123456 token-1", proceed.challenge_response!!.mt!!.body)
        assertEquals("+12345", proceed.challenge_response!!.mt!!.sender)
        assertEquals(VerificationState.VERIFICATION_STATE_PENDING, proceed.verification!!.state)
        // Waits no longer than the challenge's expiry, measured on the server's clock.
        assertEquals("G-123456" to 300_000L, h.inbox.waits.single())
    }

    @Test
    fun mtChallengeWithoutAWayToReceiveAnswersEmptyAtOnce() = runBlocking {
        h.inbox.receivable = false
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G-1")) })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertTrue(h.inbox.waits.isEmpty())
        val response = h.transport.proceeds.single().challenge_response!!.mt!!
        assertNull(response.body)
        assertNull(h.transport.syncs.single().verifications.single().capabilities!!.app_sms_token)
    }

    @Test
    fun mtTimeoutProceedsEmptyLikePlayServices() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "never")) })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertNull(h.transport.proceeds.single().challenge_response!!.mt!!.body)
    }

    @Test
    fun moChallengeSendsThenPollsUntilVerified() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MO_SMS) {
            it.copy(mo = MoChallenge(destination = "+18005550000", body = "verify abc", ping_intervals = "1000,2000,3000"))
        })
        var polls = 0
        h.transport.onProceed = { request ->
            polls++
            ProceedResponse(verification = if (polls < 2) request.verification else request.verification!!.verifiedAs("+15555550100", method = ChallengeType.CHALLENGE_TYPE_MO_SMS))
        }
        val number = h.verifier.verify(amProfiles).single()
        assertEquals(1, number.method)
        assertEquals(listOf(Triple("+18005550000", null as Int?, "verify abc")), h.sent)
        assertEquals(listOf(1000L, 2000L), h.sleeps)
        assertEquals(2, h.transport.proceeds.size)
        assertEquals(MoSmsStatus.MO_SMS_STATUS_SENT, h.transport.proceeds.first().challenge_response!!.mo!!.status)
    }

    @Test
    fun moChallengeToADataPort() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MO_SMS) {
            it.copy(mo = MoChallenge(destination = "12345", data_port = MoChallengePort(port = 16001), body = "b"))
        })
        h.verifier.verify(amProfiles)
        assertEquals(16001, h.sent.single().second)
    }

    @Test
    fun failedMoSendIsReportedOnce() = runBlocking {
        h.sendResult = org.microg.gms.constellation.proto.MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_FAILED)
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MO_SMS) { it.copy(mo = MoChallenge(destination = "+1800", body = "b")) })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertEquals(MoSmsStatus.MO_SMS_STATUS_FAILED, h.transport.proceeds.single().challenge_response!!.mo!!.status)
        assertTrue(h.sleeps.isEmpty())
    }

    @Test
    fun moPollingStopsAtTheChallengeExpiry() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MO_SMS) {
            it.copy(mo = MoChallenge(destination = "+1800", body = "b", ping_intervals = "200000,200000,200000"))
        })
        h.transport.onProceed = { ProceedResponse(verification = it.verification) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        // 300 s expiry: one full interval, then the remaining 100 s, then no more polls; up to 3 attempts re-send.
        assertEquals(listOf(200_000L, 100_000L), h.sleeps)
        assertEquals(2, h.transport.proceeds.size)
        assertEquals(1, h.sent.size)
    }

    @Test
    fun moPingIntervalsParse() {
        assertEquals(listOf(4000L, 1000L), moPingIntervals("4000, 1000"))
        assertEquals(DEFAULT_MO_PING_INTERVALS, moPingIntervals(""))
        assertEquals(DEFAULT_MO_PING_INTERVALS, moPingIntervals("x,y"))
        assertEquals(14, DEFAULT_MO_PING_INTERVALS.size)
    }

    @Test
    fun carrierIdChallengeAnswersWithTheSimsEapAkaResponse() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) {
            it.copy(carrier_id = CarrierIdChallenge(challenge = "AQIDBA==", auth_type = TelephonyManager.AUTHTYPE_EAP_AKA, app_type = TelephonyManager.APPTYPE_USIM))
        })
        val number = h.verifier.verify(amProfiles).single()
        assertEquals("+15555550100", number.phoneNumber)
        assertEquals(listOf<Any>(1, TelephonyManager.APPTYPE_USIM, TelephonyManager.AUTHTYPE_EAP_AKA, "AQIDBA=="), h.authentications.single())
        assertEquals("3RYbNdA=", h.transport.proceeds.single().challenge_response!!.carrier_id!!.response)
    }

    @Test
    fun carrierIdWithoutPrivilegedPhoneStateReportsAnError() = runBlocking {
        h.iccAnswer = { throw SecurityException("READ_PRIVILEGED_PHONE_STATE") }
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) { it.copy(carrier_id = CarrierIdChallenge(challenge = "AQ==")) })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        val response = h.transport.proceeds.single().challenge_response!!.carrier_id!!
        assertEquals(CarrierIdError.CARRIER_ID_ERROR_OTHER, response.error)
        assertNull(response.response)
        // Defaults when the server leaves the types out: USIM, EAP-AKA.
        assertEquals(listOf<Any>(1, TelephonyManager.APPTYPE_USIM, TelephonyManager.AUTHTYPE_EAP_AKA, "AQ=="), h.authentications.single())
    }

    @Test
    fun carrierIdNullAnswerAndTs43AreErrors() = runBlocking {
        h.iccAnswer = { null }
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) { it.copy(carrier_id = CarrierIdChallenge(challenge = "AQ==")) })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)) }
        h.verifier.verify(amProfiles)
        assertEquals(CarrierIdError.CARRIER_ID_ERROR_NULL_RESPONSE, h.transport.proceeds.last().challenge_response!!.carrier_id!!.error)

        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) { it.copy(carrier_id = CarrierIdChallenge(challenge = "[ts43]AQ==")) })
        h.verifier.verify(amProfiles)
        assertEquals(CarrierIdError.CARRIER_ID_ERROR_NOT_SUPPORTED, h.transport.proceeds.last().challenge_response!!.carrier_id!!.error)
        assertEquals(1, h.authentications.size)
    }

    @Test
    fun repeatedCarrierIdChallengeIsAnsweredTwiceThenGivesUp() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) { it.copy(carrier_id = CarrierIdChallenge(challenge = "AQ==")) })
        h.transport.onProceed = { request ->
            val giveUp = request.challenge_response?.carrier_id?.error == CarrierIdError.CARRIER_ID_ERROR_MAX_ATTEMPTS
            ProceedResponse(verification = if (giveUp) request.verification!!.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED) else request.verification)
        }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertEquals(2, h.authentications.size)
        assertEquals(3, h.transport.proceeds.size)
        assertEquals(CarrierIdError.CARRIER_ID_ERROR_MAX_ATTEMPTS, h.transport.proceeds.last().challenge_response!!.carrier_id!!.error)
    }

    @Test
    fun followUpChallengeRunsAfterAFailedOne() = runBlocking {
        val mt = challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS, id = "c2") { it.copy(mt = MtChallenge(match_text = "G-9")) }
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID) { it.copy(carrier_id = CarrierIdChallenge(challenge = "AQ==")) })
        h.inbox.messages += IncomingSms(1, "G-9", null)
        h.transport.onProceed = { request ->
            ProceedResponse(verification = if (request.challenge_response?.carrier_id != null) request.verification!!.pendingWith(mt) else request.verification!!.verifiedAs("+15555550100"))
        }
        assertEquals(1, h.verifier.verify(amProfiles).size)
        assertEquals(2, h.transport.proceeds.size)
        assertNotNull(h.transport.proceeds.last().challenge_response!!.mt)
    }

    @Test
    fun challengesStopAfterThreeAttempts() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "x")) })
        var n = 0
        h.transport.onProceed = { request ->
            n++
            ProceedResponse(verification = request.verification!!.pendingWith(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS, id = "next-$n") { it.copy(mt = MtChallenge(match_text = "x")) }))
        }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertEquals(MAX_VERIFICATION_ATTEMPTS, h.transport.proceeds.size)
    }

    @Test
    fun unsupportedChallengesEndWithoutProceed() = runBlocking {
        for (type in listOf(ChallengeType.CHALLENGE_TYPE_FLASH_CALL, ChallengeType.CHALLENGE_TYPE_REGISTERED_SMS, ChallengeType.CHALLENGE_TYPE_TS43, ChallengeType.CHALLENGE_TYPE_IMSI_LOOKUP)) {
            pendingSync(challenge(type))
            assertTrue(h.verifier.verify(amProfiles).isEmpty())
        }
        assertTrue(h.transport.proceeds.isEmpty())
    }

    @Test
    fun unverifiedSyncResultGivesNothing() = runBlocking {
        h.transport.onSync = { request ->
            SyncResponse(results = request.verifications.map { VerificationResult(verification = it.unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_INELIGIBLE)) })
        }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
    }

    @Test
    fun syncAcksTheKeySoProceedIsSigned() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G")) })
        h.inbox.messages += IncomingSms(1, "G", null)
        h.verifier.verify(amProfiles)
        assertNull("the first Sync registers the key unsigned", h.transport.syncs.single().header_!!.client_auth)
        assertNotNull(h.transport.syncs.single().header_!!.client_info!!.public_key)
        assertTrue(h.deviceKey.isPublicKeyAcked)
        assertNotNull(h.transport.proceeds.single().header_!!.client_auth)
        assertEquals("session-1", h.transport.proceeds.single().header_!!.session_id)
        // The next run's Sync is signed too.
        h.verifier.verify(amProfiles)
        assertNotNull(h.transport.syncs.last().header_!!.client_auth)
    }

    @Test
    fun unauthenticatedSyncMakesANewKeyAndRetriesOnce() = runBlocking {
        h.deviceKey.markPublicKeyAcked()
        val oldKey = h.deviceKey.publicKey.toList()
        h.transport.syncErrors += rpcError(GrpcCodes.UNAUTHENTICATED)
        assertEquals(1, h.verifier.verify(amProfiles).size)
        assertEquals(2, h.transport.syncs.size)
        assertNotNull(h.transport.syncs[0].header_!!.client_auth)
        assertNull("the new key is registered unsigned", h.transport.syncs[1].header_!!.client_auth)
        assertNotEquals(oldKey, h.transport.syncs[1].header_!!.client_info!!.public_key!!.toByteArray().toList())
    }

    @Test
    fun syncFailuresReachTheCaller() {
        h.transport.syncErrors += rpcError(GrpcCodes.UNAUTHENTICATED)
        h.transport.syncErrors += rpcError(GrpcCodes.UNAUTHENTICATED)
        val error = assertThrows(PdvRpcException::class.java) { runBlocking { h.verifier.verify(amProfiles) } }
        assertEquals(GrpcCodes.UNAUTHENTICATED, error.code)
        assertEquals(2, h.transport.syncs.size)
        assertEquals(1, h.inbox.closed)

        h.transport.syncErrors += rpcError(GrpcCodes.PERMISSION_DENIED)
        assertThrows(PdvRpcException::class.java) { runBlocking { h.verifier.verify(amProfiles) } }
        assertEquals("other errors are not retried", 3, h.transport.syncs.size)
    }

    @Test
    fun serverDroidGuardTokenIsUsedForTheNextCalls() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "G")) })
        val pending = h.transport.onSync
        h.transport.onSync = { pending(it).copy(droidguard_token = droidGuardToken("dg-token", 3_600_000L)) }
        h.inbox.messages += IncomingSms(1, "G", null)
        h.verifier.verify(amProfiles)
        assertEquals("dg(sync)", h.transport.syncs.single().header_!!.client_info!!.device_signals!!.droidguard_result)
        val proceedSignals = h.transport.proceeds.single().header_!!.client_info!!.device_signals!!
        assertEquals("dg-token", proceedSignals.droidguard_token)
        assertNull(proceedSignals.droidguard_result)
        assertEquals(listOf("getConsent", "sync"), h.droidGuardRunner.runs.map { it.second["rpc"] })
    }

    @Test
    fun recordedConsentIsSentWhenTheServerHasNone() = runBlocking {
        h.localConsent = PnvConsent(
            value_ = ConsentValue.CONSENT_VALUE_CONSENTED,
            source = PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES,
            version = PnvConsentVersion.PNV_CONSENT_VERSION_PHONE_VERIFICATION_INTL_SMS_CALLS,
        )
        h.verifier.verify(amProfiles)
        val get = h.transport.getConsents.single()
        assertEquals(ConsentClient.CONSENT_CLIENT_CONSTELLATION, get.client)
        assertEquals("fid12345678:iid-token-496232013492", get.device_id!!.iid_token)
        assertEquals(true, get.include_client_consents)
        assertNull(get.header_!!.client_auth)
        assertEquals("dg(getConsent)", get.header_!!.client_info!!.device_signals!!.droidguard_result)
        val set = h.transport.setConsents.single()
        assertEquals(h.localConsent, set.pnv_consent)
        assertEquals(ConsentClient.CONSENT_CLIENT_CONSTELLATION, set.client)
        assertEquals("dg(setConsent)", set.header_!!.client_info!!.device_signals!!.droidguard_result)
        assertEquals(1, h.transport.syncs.size)
    }

    @Test
    fun noConsentCallWhenTheServerHasOne() = runBlocking {
        h.localConsent = PnvConsent(value_ = ConsentValue.CONSENT_VALUE_CONSENTED)
        h.transport.consent = GetConsentResponse(device_consent = DeviceConsent(value_ = ConsentValue.CONSENT_VALUE_CONSENTED))
        h.verifier.verify(amProfiles)
        assertTrue(h.transport.setConsents.isEmpty())
        h.transport.consent = GetConsentResponse(client_consents = listOf(ClientConsent(client = ConsentClient.CONSENT_CLIENT_CONSTELLATION, value_ = ConsentValue.CONSENT_VALUE_CONSENTED)))
        h.verifier.verify(amProfiles)
        assertTrue(h.transport.setConsents.isEmpty())
    }

    @Test
    fun consentIsNotABlocker() = runBlocking {
        // No consent anywhere: Sync still runs and the server decides.
        assertEquals(1, h.verifier.verify(amProfiles).size)
        assertTrue(h.transport.setConsents.isEmpty())
        // GetConsent failing does not stop the verification either.
        h.transport.getConsentError = rpcError(GrpcCodes.UNAVAILABLE)
        assertEquals(1, h.verifier.verify(amProfiles).size)
        assertEquals(2, h.transport.syncs.size)
    }

    @Test
    fun rcsConsentClientWhenTheCallerRequiresIt() = runBlocking {
        h.verifier.verify(amProfiles.copy(extras = mapOf(EXTRA_REQUIRED_CONSUMER_CONSENT to "RCS")))
        assertEquals(ConsentClient.CONSENT_CLIENT_RCS, h.transport.getConsents.single().client)
    }

    @Test
    fun syncResultsAreMatchedToTheirSims() {
        val sims = listOf(testSim(1, 0, "310260000000001"), testSim(2, 1, "310260000000002"))
        val second = proposedVerification(sims[1], amProfiles, null)
        assertEquals(sims[1], simFor(second, sims, 0))
        val byImsi = second.copy(association = second.association!!.copy(sim = second.association!!.sim!!.copy(slot = null)))
        assertEquals(sims[1], simFor(byImsi, sims, 0))
        assertEquals(sims[0], simFor(null, sims, 0))
    }

    @Test
    fun localConsentsFromAsterism() {
        val store = AsterismConsentStore(testPrefs())
        val consents = AsterismPnvConsents(store)
        assertNull(consents.pnvConsent(messages))
        store.record(asterismPnvConsent(value = 1), messages)
        val consent = consents.pnvConsent(messages)!!
        assertEquals(ConsentValue.CONSENT_VALUE_CONSENTED, consent.value_)
        assertEquals(PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES, consent.source)
        assertEquals(PnvConsentVersion.PNV_CONSENT_VERSION_PHONE_VERIFICATION_INTL_SMS_CALLS, consent.version)
        store.record(asterismPnvConsent(value = 2), messages)
        assertNull("a declined consent is never sent as given", consents.pnvConsent(messages))
        assertEquals(PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES, pnvConsentSource("6"))
        assertEquals(PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES, pnvConsentSource("am-profiles-pnvr"))
        assertNull(pnvConsentSource("am-profiles-tos"))
        assertNull(pnvConsentSource("unknown-source"))
        assertEquals(PnvConsentVersion.PNV_CONSENT_VERSION_PHONE_VERIFICATION_DEFAULT, pnvConsentVersion("phone_verification_default"))
    }

    @Test
    fun accountTermsConsentNeverBecomesOrOverwritesPnvConsent() {
        val store = AsterismConsentStore(testPrefs())
        val consents = AsterismPnvConsents(store)
        // Accepting non-PNV account terms alone must not become a PNV consent.
        val terms = com.google.android.gms.asterism.SetAsterismConsentRequest(
            5, com.google.android.gms.asterism.AsterismClient.MESSAGES, 3, null, TEST_NOW, 1,
            android.os.Bundle().apply { putBoolean(EXTRA_IS_PNV_CONSENT, false) },
            0, null, "msg-1", "s11", null, null, "user@example.com", "am-profiles-tos", messages, 0, 0, 0,
        )
        store.record(terms, messages)
        assertNull("non-PNV account terms must not be reported as PNV consent", consents.pnvConsent(messages))
        // Recording PNV consent and then recording account terms keeps the PNV consent intact.
        store.record(asterismPnvConsent(value = 1), messages)
        store.record(terms, messages)
        assertEquals(PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES, consents.pnvConsent(messages)?.source)
    }

    @Test
    fun moChallengeNeverResendsSmsAfterPingScheduleEnds() = runBlocking {
        pendingSync(challenge(ChallengeType.CHALLENGE_TYPE_MO_SMS, id = "mo-1") {
            it.copy(mo = MoChallenge(destination = "+18005550000", body = "verify abc", ping_intervals = "1000,1000"))
        })
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertEquals("MO SMS must be sent at most once for the same challenge", 1, h.sent.size)
        assertEquals(2, h.transport.proceeds.size)
    }

    @Test
    fun carrierIdNeverRestartsBudgetWhenServerStaysPendingAfterMaxAttempts() = runBlocking {
        val ch = challenge(ChallengeType.CHALLENGE_TYPE_CARRIER_ID, id = "cid-1") {
            it.copy(carrier_id = CarrierIdChallenge(challenge = "c1"))
        }
        pendingSync(ch)
        h.transport.onProceed = { ProceedResponse(verification = it.verification!!) }
        assertTrue(h.verifier.verify(amProfiles).isEmpty())
        assertEquals(CARRIER_ID_MAX_ATTEMPTS, h.authentications.size)
        assertEquals(CARRIER_ID_MAX_ATTEMPTS + 1, h.transport.proceeds.size)
        assertEquals(CarrierIdError.CARRIER_ID_ERROR_MAX_ATTEMPTS, h.transport.proceeds.last().challenge_response!!.carrier_id!!.error)
    }

    @Test
    fun invalidArgumentWithAckedKeyResetsAndRetriesOnce() = runBlocking {
        h.deviceKey.markPublicKeyAcked()
        h.transport.syncErrors += rpcError(GrpcCodes.INVALID_ARGUMENT)
        assertEquals(1, h.verifier.verify(amProfiles).size)
        assertEquals(2, h.transport.syncs.size)
        assertNotNull(h.transport.syncs[0].header_!!.client_auth)
        assertNull("retry after INVALID_ARGUMENT registers fresh key unsigned", h.transport.syncs[1].header_!!.client_auth)
    }

    @Test
    fun mtBlankMatchDoesNotMatchOrdinarySmsAndConsumesMatchesOnce() = runBlocking {
        val fakeInbox = object : SmsInbox {
            val msgs = mutableListOf(IncomingSms(1, "unrelated bank code", "+1999", viaAppToken = false))
            override fun open(sims: List<SimSnapshot>) {}
            override fun close() {}
            override fun appSmsToken(subscriptionId: Int): String? = null
            override fun canReceive(subscriptionId: Int): Boolean = true
            override suspend fun await(subscriptionId: Int, match: String, timeoutMillis: Long): IncomingSms? =
                msgs.firstOrNull { it.body.contains(match) }
        }
        val handler = MtSmsChallengeHandler(fakeInbox, now = { TEST_NOW })
        val ch = challenge(ChallengeType.CHALLENGE_TYPE_MT_SMS) { it.copy(mt = MtChallenge(match_text = "")) }
        var sentBody: String? = "unexpected"
        handler.run(ChallengeContext(testSim(), proposedVerification(testSim(), amProfiles, null).pendingWith(ch), ch, TEST_NOW + 60_000L) { resp ->
            sentBody = resp.mt?.body
            proposedVerification(testSim(), amProfiles, null).unverifiedFor(UnverifiedReason.UNVERIFIED_REASON_FAILED)
        })
        assertNull("blank match_text without app token must not submit unrelated SMS", sentBody)
    }

    @Test
    fun iidResetClearsDeviceKeyAck() = runBlocking {
        val deviceKey = ConstellationDeviceKey(testPrefs())
        deviceKey.markPublicKeyAcked()
        assertTrue(deviceKey.isPublicKeyAcked)
        var calls = 0
        val tokens = ConstellationIidTokens(
            prefs = testPrefs(),
            registrar = object : IidRegistrar {
                override suspend fun androidId(): Long = 1234L
                override suspend fun register(sender: String, extras: Map<String, String>): String {
                    calls++
                    return if (calls == 1) "RST" else "${extras["appid"]}:fresh-token"
                }
            },
            onIdentityReset = { deviceKey.clearAck() },
        )
        tokens.token(ConstellationProjects.DEFAULT)
        assertEquals(false, deviceKey.isPublicKeyAcked)
    }

    private fun asterismPnvConsent(value: Int) = com.google.android.gms.asterism.SetAsterismConsentRequest(
        5, com.google.android.gms.asterism.AsterismClient.MESSAGES, 2, intArrayOf(0), TEST_NOW, value,
        android.os.Bundle().apply {
            putBoolean(EXTRA_IS_PNV_CONSENT, true)
            putString(EXTRA_PNV_CONSENT_SOURCE, "AM_PROFILES")
            putString(EXTRA_PNV_CONSENT_VERSION, "PHONE_VERIFICATION_INTL_SMS_CALLS")
        },
        0, "messages.android_20261113_00_RC05", null, null, null, null, null, null, messages, 0, 0, 0
    )
}
