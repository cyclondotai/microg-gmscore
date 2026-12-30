/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Bundle
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.constellation.GetIidTokenResponse
import com.google.android.gms.constellation.GetPnvCapabilitiesResponse
import com.google.android.gms.constellation.IdTokenRequest
import com.google.android.gms.constellation.ImsiRequest
import com.google.android.gms.constellation.PhoneNumberInfo
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import com.google.android.gms.constellation.VerifyPhoneNumberResponse
import com.google.android.gms.constellation.internal.IConstellationCallbacks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** The full verification route of [ConstellationOperations] (UPI mode 5, am_profiles) and its 5005 fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationFullVerificationTest {
    private val messages = "com.google.android.apps.messaging"
    private val store = VerifiedNumberStore(testPrefs())
    private var serverNumbers: List<VerifiedNumber> = emptyList()
    private var readFailure: Exception? = null
    private val reads = mutableListOf<ReadRequest>()
    private val fullRequests = mutableListOf<FullVerificationRequest>()
    private var verifierResult: () -> List<VerifiedNumber> = { emptyList() }

    private val operations = ConstellationOperations(
        iidTokens = ConstellationIidTokens(testPrefs(), FakeRegistrar()),
        signer = { token -> ConstellationDeviceKey(testPrefs()).sign(token) },
        reader = VerifiedNumbersReader { request -> reads += request; readFailure?.let { throw it }; serverNumbers },
        store = store,
        activeSims = { emptyList() },
        fullVerifier = { request -> fullRequests += request; verifierResult() },
    )

    private val verified = VerifiedNumber("+15555550100", 42L, "id-token", -1, method = 2, slotIndex = 0)

    /** Google Messages' UPI step retries these codes forever instead of falling back to carrier provisioning. */
    private val messagesUpiRetryCodes = setOf(7, 8, 20, 5002)

    private fun amProfiles(mode: Int = VerifyPhoneNumberRequest.MODE_ONE) = VerifyPhoneNumberRequest(
        "am_profiles", 7L, IdTokenRequest("cert", "nonce"),
        Bundle().apply { putString("session_id", "s-1"); putInt("an_int", 3) },
        listOf(ImsiRequest("310260000000001", "x")), true, mode, listOf(1)
    )

    @Test
    fun lineSpecificRcsVerificationSkipsDeviceWideNumbersAndPreservesTheCache() = runBlocking {
        val request = VerifyPhoneNumberRequest(
            "am_profiles", 0L, null, Bundle().apply { putString(EXTRA_REQUIRED_CONSUMER_CONSENT, "RCS") },
            listOf(ImsiRequest("310260000000002", "")), true, VerifyPhoneNumberRequest.MODE_ONE, listOf(1)
        )
        serverNumbers = listOf(verified)
        store.save(serverNumbers)
        verifierResult = { listOf(verified.copy(phoneNumber = "+15555550101", slotIndex = 1)) }
        val (status, response) = operations.verifyPhoneNumber(request, messages)
        assertTrue(status.isSuccess)
        assertEquals(1, response.verifications!!.single().simSlotIndex)
        assertEquals("+15555550100", store.load().single().phoneNumber)

        verifierResult = { emptyList() }
        val (unavailable, empty) = operations.verifyPhoneNumber(request, messages)
        assertEquals(ConstellationStatusCodes.API_DISABLED, unavailable.statusCode)
        assertTrue(empty.verifications!!.isEmpty())
        assertTrue(reads.isEmpty())
        assertEquals(2, fullRequests.size)
    }

    @Test
    fun fullVerificationRunsSyncWhenTheServerHasNoNumberYet() = runBlocking {
        verifierResult = { listOf(verified) }
        val (status, response) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertTrue(status.isSuccess)
        val verification = response.verifications!!.single()
        assertEquals("+15555550100", verification.phoneNumber)
        assertEquals(2, verification.verificationMethod)
        assertEquals(0, verification.simSlotIndex)
        assertEquals("id-token", verification.idToken)
        assertEquals(1, reads.size)
        val request = fullRequests.single()
        assertEquals("am_profiles", request.policyId)
        assertEquals(messages, request.callingPackage)
        assertEquals("cert", request.certificateHash)
        assertEquals("nonce", request.tokenNonce)
        assertEquals(7L, request.requestValue)
        assertEquals(listOf("310260000000001" to "x"), request.imsiRequests)
        assertEquals(mapOf("session_id" to "s-1", "an_int" to "3"), request.extras)
        // Later local reads answer from the stored number.
        assertEquals("+15555550100", store.load().single().phoneNumber)
    }

    @Test
    fun readFailureBeforeTheFirstSyncStillVerifies() = runBlocking {
        // A fresh instance's read fails until a Sync registered its device key ("could not verify iid_token").
        readFailure = IOException("INVALID_ARGUMENT: could not verify iid_token")
        verifierResult = { listOf(verified) }
        val (status, _) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertTrue(status.isSuccess)
        assertEquals(1, fullRequests.size)
    }

    @Test
    fun numbersTheServerAlreadyVerifiedSkipSync() = runBlocking {
        serverNumbers = listOf(VerifiedNumber("+15555550100", 42L, "id-token", 1))
        val (status, _) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertTrue(status.isSuccess)
        assertTrue(fullRequests.isEmpty())
    }

    @Test
    fun nothingVerifiedIs5005NeverARetryCode() = runBlocking {
        val (status, response) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertEquals(ConstellationStatusCodes.API_DISABLED, status.statusCode)
        assertEquals(0, response.verifications!!.size)
        verifierResult = { throw PdvRpcException(GrpcCodes.PERMISSION_DENIED, "DroidGuard verdict") }
        val (failed, _) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertEquals(ConstellationStatusCodes.API_DISABLED, failed.statusCode)
        verifierResult = { throw IOException("no network") }
        readFailure = IOException("UNAVAILABLE")
        val (offline, _) = operations.verifyPhoneNumber(amProfiles(), messages)
        assertEquals(ConstellationStatusCodes.API_DISABLED, offline.statusCode)
        assertTrue(listOf(status, failed, offline).none { it.statusCode in messagesUpiRetryCodes })
    }

    @Test
    fun upiModes4And6FallBackWithoutLooping() = runBlocking {
        // Messages' UPI policies: default mode with an upi-* policy (mode 4/6 flows) is a full verification.
        for (policy in listOf("upi-carrier-tos-ts43", "upi-ts43-only")) {
            val upi = VerifyPhoneNumberRequest(policy, 0L, IdTokenRequest("cert", "nonce"), Bundle(), null, false, VerifyPhoneNumberRequest.MODE_DEFAULT, null)
            val (status, _) = operations.verifyPhoneNumber(upi, messages)
            assertEquals(ConstellationStatusCodes.API_DISABLED, status.statusCode)
        }
        assertEquals(2, fullRequests.size)
    }

    @Test
    fun readOnlyAndLocalReadNeverRunSync() = runBlocking {
        readFailure = IOException("UNAUTHENTICATED")
        operations.verifyPhoneNumber(amProfiles(VerifyPhoneNumberRequest.MODE_READ_ONLY), messages)
        operations.verifyPhoneNumber(VerifyPhoneNumberRequest("hint", 0L, null, Bundle(), null, true, VerifyPhoneNumberRequest.MODE_LOCAL_READ, null), messages)
        assertTrue(fullRequests.isEmpty())
    }

    @Test
    fun firstApiRunsSyncWithTheBundle() = runBlocking {
        verifierResult = { listOf(verified) }
        val extras = Bundle().apply {
            putString(EXTRA_POLICY_ID, "am_profiles")
            putString(EXTRA_CERTIFICATE_HASH, "cert")
            putString(EXTRA_TOKEN_NONCE, "nonce")
        }
        val (status, numbers) = operations.verifyPhoneNumberV1(extras, messages)
        assertTrue(status.isSuccess)
        val info = numbers.single()
        assertEquals("id-token", info.extras!!.getString(EXTRA_ID_TOKEN))
        assertEquals("0", info.extras!!.getString(EXTRA_SIM_SLOT_INDEX))
        assertEquals("MT_SMS", info.extras!!.getString(EXTRA_VERIFICATION_METHOD))
        assertEquals("am_profiles", fullRequests.single().policyId)
        assertEquals("cert", fullRequests.single().certificateHash)
    }

    @Test
    fun withoutAVerifierFullVerificationIs5005() = runBlocking {
        val bare = ConstellationOperations(
            iidTokens = ConstellationIidTokens(testPrefs(), FakeRegistrar()),
            signer = { token -> ConstellationDeviceKey(testPrefs()).sign(token) },
            reader = { emptyList() },
            store = VerifiedNumberStore(testPrefs()),
            activeSims = { emptyList() },
        )
        assertEquals(ConstellationStatusCodes.API_DISABLED, bare.verifyPhoneNumber(amProfiles(), messages).first.statusCode)
    }

    private class Callbacks : IConstellationCallbacks.Stub() {
        var status: Status? = null
        override fun onPhoneNumberVerified(status: Status?, phoneNumbers: MutableList<PhoneNumberInfo>?, apiMetadata: ApiMetadata?) { this.status = status }
        override fun onPhoneNumberVerificationsCompleted(status: Status?, response: VerifyPhoneNumberResponse?, apiMetadata: ApiMetadata?) { this.status = status }
        override fun onIidTokenGenerated(status: Status?, response: GetIidTokenResponse?, apiMetadata: ApiMetadata?) { this.status = status }
        override fun onGetPnvCapabilitiesCompleted(status: Status?, response: GetPnvCapabilitiesResponse?, apiMetadata: ApiMetadata?) { this.status = status }
    }

    /** The first-party gate stays in front of the verification: an untrusted caller never reaches Sync. */
    @Test
    fun untrustedCallersNeverStartAVerification() {
        verifierResult = { listOf(verified) }
        val service = ConstellationServiceImpl(operations, "com.example.untrusted", resumedLifecycle(), authorizeCaller = { false })
        val second = Callbacks()
        service.verifyPhoneNumber(second, amProfiles(), ApiMetadata.DEFAULT)
        val first = Callbacks()
        service.verifyPhoneNumberV1(first, Bundle().apply { putString(EXTRA_POLICY_ID, "am_profiles") }, ApiMetadata.DEFAULT)
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, second.status!!.statusCode)
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, first.status!!.statusCode)
        assertTrue(fullRequests.isEmpty())
        assertTrue(reads.isEmpty())
    }

    @Test
    fun trustedCallersGetTheVerifiedNumber() {
        verifierResult = { listOf(verified) }
        val service = ConstellationServiceImpl(operations, messages, resumedLifecycle(), authorizeCaller = { true })
        val callbacks = Callbacks()
        service.verifyPhoneNumber(callbacks, amProfiles(), ApiMetadata.DEFAULT)
        awaitOnMain { callbacks.status != null }
        assertTrue(callbacks.status!!.isSuccess)
        assertEquals(1, fullRequests.size)
    }
}
