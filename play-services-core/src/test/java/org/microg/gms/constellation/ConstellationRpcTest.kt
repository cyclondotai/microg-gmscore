/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.constellation.proto.DeviceType
import org.microg.gms.constellation.proto.SyncTrigger
import org.microg.gms.constellation.proto.UserProfileType
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey

/** RequestHeader, ClientAuth and DroidGuard attachment of the PhoneDeviceVerification calls. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationRpcTest {
    private val harness = VerifierHarness()
    private val session = VerificationSession("session-1", "fid12345678:iid-token-496232013492", listOf(testSim()))

    @Test
    fun iidHashIsTheFirst24BytesOfSha256InStandardBase64() {
        val token = "fid12345678:iid-token-496232013492"
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
        val expected = Base64.encodeToString(digest.copyOf(24), Base64.NO_WRAP)
        assertEquals(expected, constellationIidHash(token))
        assertEquals(32, constellationIidHash(token).length)
        // Known vector: SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad.
        assertEquals("ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qc", constellationIidHash("abc"))
    }

    @Test
    fun timestampsSplitMillisLikePlayServices() {
        assertEquals(1L, timestampOf(1500L).seconds)
        assertEquals(500_000_000, timestampOf(1500L).nanos)
        assertEquals(1500L, timestampOf(1500L).toMillis())
        assertNull(null.toMillis())
    }

    /** ECDSA P-256 over `<token>:<seconds>:<nanos>`, DER encoded, verifiable with the registered public key. */
    @Test
    fun clientSignatureVector() {
        val key = ConstellationDeviceKey(testPrefs())
        val signature = key.sign("tok", 1_700_000_000_123L)
        assertEquals("tok:1700000000:123000000", ConstellationDeviceKey.signedPayload("tok", signature.seconds, signature.nanos))
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(key.keyPair.public)
            update("tok:1700000000:123000000".toByteArray())
        }
        assertTrue(verifier.verify(signature.signature))
        assertEquals(0x30, signature.signature[0].toInt() and 0xff) // DER SEQUENCE
        assertEquals("secp256r1 public key", 256, (key.keyPair.public as ECPublicKey).params.curve.field.fieldSize)
        assertEquals("X.509 SubjectPublicKeyInfo", 91, key.publicKey.size)
    }

    @Test
    fun firstSyncCarriesThePublicKeyButNoClientAuth() = runBlocking {
        val header = harness.headers.build(session, DroidGuardRpc.SYNC, withClientAuth = true, withDroidGuard = true)
        val info = header.client_info!!
        assertNull(header.client_auth)
        assertEquals(harness.deviceKey.publicKey.toList(), info.public_key!!.toByteArray().toList())
        assertEquals("session-1", header.session_id)
        assertEquals(SyncTrigger.SYNC_TRIGGER_API_CALL, header.trigger!!.trigger)
        assertEquals("fid12345678:iid-token-496232013492", info.device_id!!.iid_token)
        assertEquals(0x1234L, info.device_id!!.primary_device_android_id)
        assertEquals(264531, info.gmscore_version)
        assertEquals("en_US", info.locale)
        assertEquals(DeviceType.DEVICE_TYPE_PHONE, info.device_type)
        assertEquals(UserProfileType.USER_PROFILE_TYPE_REGULAR, info.profile_type)
        assertEquals(listOf("us"), info.countries!!.sim_country_iso)
    }

    @Test
    fun ackedKeySignsTheIidTokenWithTheSignatureTime() = runBlocking {
        harness.headers.onResponseHeader(ACKED)
        assertTrue(harness.deviceKey.isPublicKeyAcked)
        val header = harness.headers.build(session, DroidGuardRpc.PROCEED, withClientAuth = true, withDroidGuard = false, signatureTimeMillis = 1_700_000_000_250L)
        val auth = header.client_auth!!
        assertEquals(session.iidToken, auth.device_id!!.iid_token)
        assertEquals(1_700_000_000L, auth.signature_time!!.seconds)
        assertEquals(250_000_000, auth.signature_time!!.nanos)
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(harness.deviceKey.keyPair.public)
            update("${session.iidToken}:1700000000:250000000".toByteArray())
        }
        assertTrue(verifier.verify(auth.signature!!.toByteArray()))
        assertNull(header.client_info!!.device_signals)
    }

    @Test
    fun consentCallsAreNeverSigned() = runBlocking {
        harness.headers.onResponseHeader(ACKED)
        assertNull(harness.headers.build(session, DroidGuardRpc.GET_CONSENT, withClientAuth = false, withDroidGuard = true).client_auth)
    }

    @Test
    fun aNewKeyIsNotAcked() {
        harness.deviceKey.markPublicKeyAcked()
        val before = harness.deviceKey.publicKey.toList()
        harness.deviceKey.reset()
        assertFalse(harness.deviceKey.isPublicKeyAcked)
        assertNotEquals(before, harness.deviceKey.publicKey.toList())
    }

    @Test
    fun ackSurvivesAReload() {
        val prefs = testPrefs()
        val first = ConstellationDeviceKey(prefs)
        val publicKey = first.publicKey.toList()
        first.markPublicKeyAcked()
        val second = ConstellationDeviceKey(prefs)
        assertTrue(second.isPublicKeyAcked)
        assertEquals(publicKey, second.publicKey.toList())
    }

    @Test
    fun droidGuardResultIsBoundToTheIidHashAndRpc() = runBlocking {
        val signals = harness.headers.build(session, DroidGuardRpc.SYNC, withClientAuth = true, withDroidGuard = true).client_info!!.device_signals!!
        assertEquals("dg(sync)", signals.droidguard_result)
        assertNull(signals.droidguard_token)
        val (flow, data) = harness.droidGuardRunner.runs.single()
        assertEquals("constellation_verify", flow)
        assertEquals(mapOf("iidHash" to constellationIidHash(session.iidToken), "rpc" to "sync"), data)
    }

    @Test
    fun storedDroidGuardTokenReplacesResultsUntilItExpires() = runBlocking {
        harness.droidGuard.onToken(droidGuardToken("server-token", expiresInMillis = 60_000L))
        val signals = harness.droidGuard.signals(session.iidToken, DroidGuardRpc.PROCEED)
        assertEquals("server-token", signals.droidguard_token)
        assertNull(signals.droidguard_result)
        assertTrue(harness.droidGuardRunner.runs.isEmpty())
        harness.now += 60_000L
        assertEquals("dg(proceed)", harness.droidGuard.signals(session.iidToken, DroidGuardRpc.PROCEED).droidguard_result)
    }

    @Test
    fun rejectedRequestsDropTheStoredToken() = runBlocking {
        harness.droidGuard.onToken(droidGuardToken("server-token", expiresInMillis = 60_000L))
        harness.droidGuard.onRejected(GrpcCodes.UNAVAILABLE)
        assertEquals("server-token", harness.droidGuard.storedToken())
        harness.droidGuard.onRejected(GrpcCodes.PERMISSION_DENIED)
        assertNull(harness.droidGuard.storedToken())
    }

    @Test
    fun droidGuardFailureStillSendsTheRequest() = runBlocking {
        harness.droidGuardRunner.failure = IllegalStateException("no VM")
        val signals = harness.droidGuard.signals(session.iidToken, DroidGuardRpc.SYNC)
        assertNull(signals.droidguard_result)
        assertNull(signals.droidguard_token)
    }
}
