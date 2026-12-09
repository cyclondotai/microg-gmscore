/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Bundle
import com.google.android.gms.constellation.GetIidTokenRequest
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest
import com.google.android.gms.constellation.IdTokenRequest
import com.google.android.gms.constellation.PhoneNumberVerification
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.Signature

/** What Constellation answers for each call, with Google's backends replaced by fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationOperationsTest {
    private val registrar = FakeRegistrar()
    private val deviceKey = ConstellationDeviceKey(testPrefs())
    private val store = VerifiedNumberStore(testPrefs())
    private val reads = mutableListOf<ReadRequest>()
    private var serverNumbers: List<VerifiedNumber> = emptyList()
    private var readFailure: Exception? = null
    private var sims: () -> List<ActiveSim> = { emptyList() }

    private val operations = ConstellationOperations(
        iidTokens = ConstellationIidTokens(testPrefs(), registrar),
        signer = { token -> deviceKey.sign(token) },
        reader = VerifiedNumbersReader { request -> reads += request; readFailure?.let { throw it }; serverNumbers },
        store = store,
        activeSims = { sims() },
    )

    private fun request(policyId: String, mode: Int, selection: List<Int>? = null, idToken: IdTokenRequest? = null) =
        VerifyPhoneNumberRequest(policyId, 0L, idToken, Bundle(), null, true, mode, selection)

    @Test
    fun iidTokenIsSignedByTheDeviceKey() = runBlocking {
        val (status, response) = operations.getIidToken(GetIidTokenRequest(ConstellationProjects.MESSAGES_RCS, false))
        assertTrue(status.isSuccess)
        response!!
        assertEquals("466216207879", registrar.registrations.single().first)
        assertTrue(response.iidToken!!.startsWith("${response.instanceId}:"))
        val seconds = Math.floorDiv(response.signatureTimeMillis, 1000L)
        val nanos = Math.floorMod(response.signatureTimeMillis, 1000L) * 1_000_000L
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(deviceKey.keyPair.public)
            update("${response.iidToken}:$seconds:$nanos".toByteArray())
        }
        assertTrue(verifier.verify(response.clientSignature))
    }

    @Test
    fun iidTokenWithoutProjectUsesTheDefaultProject() = runBlocking {
        operations.getIidToken(GetIidTokenRequest(null, false))
        assertEquals("496232013492", registrar.registrations.single().first)
    }

    @Test
    fun iidTokenFailureIs5004() = runBlocking {
        registrar.failure = IOException("PHONE_REGISTRATION_ERROR")
        val (status, response) = operations.getIidToken(GetIidTokenRequest(ConstellationProjects.MESSAGES_RCS, false))
        assertEquals(ConstellationStatusCodes.IID_FAILED, status.statusCode)
        assertNull(response)
    }

    @Test
    fun fullVerificationWithoutAVerifiedNumberIsUnavailableNotRetryable() = runBlocking {
        val (status, response) = operations.verifyPhoneNumber(request("am_profiles", VerifyPhoneNumberRequest.MODE_ONE), "com.google.android.apps.messaging")
        assertEquals(ConstellationStatusCodes.API_DISABLED, status.statusCode)
        assertEquals(ConstellationOperations.FULL_VERIFICATION_UNAVAILABLE, status.statusMessage)
        assertEquals(0, response.verifications!!.size)
        assertEquals(listOf(1), reads.single().selections)
    }

    /** Google Messages' UPI step retries these codes forever instead of falling back to carrier provisioning. */
    private val messagesUpiRetryCodes = setOf(7, 8, 20, 5002)

    @Test
    fun messagesUpiVerificationFallsBackWhenNoNumberIsVerified() = runBlocking {
        // VerifyMsisdnState: default mode, a UPI policy, IMSI and session in the extras.
        val upi = VerifyPhoneNumberRequest("upi-carrier-tos-ts43", 0L, IdTokenRequest("cert", "nonce"), Bundle().apply {
            putString("IMSI", "310260000000000")
            putString("required_consumer_consent", "RCS")
        }, null, false, VerifyPhoneNumberRequest.MODE_DEFAULT, null)
        val (status, _) = operations.verifyPhoneNumber(upi, "com.google.android.apps.messaging")
        assertTrue(status.statusCode !in messagesUpiRetryCodes)
        readFailure = IOException("UNAVAILABLE")
        val (failed, _) = operations.verifyPhoneNumber(upi, "com.google.android.apps.messaging")
        assertEquals(ConstellationStatusCodes.API_DISABLED, failed.statusCode)
    }

    @Test
    fun firstApiFullVerificationWithoutANumberIsUnavailable() = runBlocking {
        val (status, numbers) = operations.verifyPhoneNumberV1(Bundle().apply { putString(EXTRA_POLICY_ID, "upi-ts43-only") }, "app")
        assertEquals(ConstellationStatusCodes.API_DISABLED, status.statusCode)
        assertTrue(numbers.isEmpty())
    }

    @Test
    fun fullVerificationReturnsNumbersTheServerAlreadyVerified() = runBlocking {
        serverNumbers = listOf(VerifiedNumber("+15555550100", 42L, "id-token", 1))
        val (status, response) = operations.verifyPhoneNumber(
            request("am_profiles", VerifyPhoneNumberRequest.MODE_ONE, listOf(1, 2), IdTokenRequest("cert", "nonce")),
            "com.google.android.apps.messaging"
        )
        assertTrue(status.isSuccess)
        val verification = response.verifications!!.single()
        assertEquals("+15555550100", verification.phoneNumber)
        assertEquals(PhoneNumberVerification.STATUS_VERIFIED, verification.verificationStatus)
        assertEquals(ReadRequest(listOf(1, 2), "cert", "com.google.android.apps.messaging", "nonce"), reads.single())
        assertEquals("+15555550100", store.load().single().phoneNumber)
    }

    @Test
    fun readOnlyFailureIs5002() = runBlocking {
        readFailure = IOException("UNAUTHENTICATED")
        val (status, response) = operations.verifyPhoneNumber(request("business_voice", VerifyPhoneNumberRequest.MODE_DEFAULT), "app")
        assertEquals(ConstellationStatusCodes.READ_FAILED, status.statusCode)
        assertEquals(0, response.verifications!!.size)
    }

    @Test
    fun readOnlyWithNoNumbersSucceedsEmpty() = runBlocking {
        val (status, response) = operations.verifyPhoneNumber(request("am_profiles", VerifyPhoneNumberRequest.MODE_READ_ONLY), "app")
        assertTrue(status.isSuccess)
        assertEquals(0, response.verifications!!.size)
    }

    @Test
    fun localReadAnswersFromStoredNumbersWithoutTheServer() = runBlocking {
        store.save(listOf(VerifiedNumber("+15555550100", 42L, null, 1)))
        val (status, response) = operations.verifyPhoneNumber(request("hint", VerifyPhoneNumberRequest.MODE_LOCAL_READ), "app")
        assertTrue(status.isSuccess)
        assertEquals("+15555550100", response.verifications!!.single().phoneNumber)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun firstApiReadsWithBundleOptions() = runBlocking {
        serverNumbers = listOf(VerifiedNumber("+15555550100", 42L, "id-token", 1))
        val extras = Bundle().apply {
            putString(EXTRA_POLICY_ID, "verifiedsmsconsent")
            putString(EXTRA_RCS_READ_OPTION, "READ_PROVISIONED_ONLY")
            putString(EXTRA_CERTIFICATE_HASH, "cert")
            putString(EXTRA_TOKEN_NONCE, "nonce")
        }
        val (status, numbers) = operations.verifyPhoneNumberV1(extras, "app")
        assertTrue(status.isSuccess)
        assertEquals(ReadRequest(listOf(2), "cert", "app", "nonce"), reads.single())
        assertEquals("id-token", numbers.single().extras!!.getString(EXTRA_ID_TOKEN))
    }

    @Test
    fun pnvCapabilitiesWithoutPhonePermissionIs5000() {
        sims = { throw SecurityException("READ_PHONE_STATE") }
        val (status, response) = operations.getPnvCapabilities(GetPnvCapabilitiesRequest("p", listOf(9), null))
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, status.statusCode)
        assertNull(response)
    }
}
