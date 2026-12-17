/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cryptauth

import cryptauthv2.ApplicationSpecificMetadata
import cryptauthv2.ClientAppMetadata
import cryptauthv2.ClientDirective
import cryptauthv2.ClientMetadata
import cryptauthv2.EnrollKeysRequest
import cryptauthv2.EnrollKeysResponse
import cryptauthv2.FeatureMetadata
import cryptauthv2.KeyType
import cryptauthv2.PolicyReference
import cryptauthv2.SyncKeysRequest
import cryptauthv2.SyncKeysResponse
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.microg.gms.auth.authzen.AtomicFileStorage
import org.microg.gms.auth.authzen.AuthZenKeyRegistry
import org.microg.gms.auth.authzen.AuthZenKeyStatus
import org.microg.gms.auth.authzen.AuthZenKeyType
import org.microg.gms.auth.authzen.DirectoryFileLock
import org.microg.gms.auth.authzen.SecureGcm
import org.microg.gms.common.Constants
import securegcm.Type
import java.io.IOException
import java.security.SecureRandom
import java.security.Signature
import javax.crypto.spec.SecretKeySpec

/**
 * GMS `26.45.31 (264531035)` wire-contract and crypto parity tests for CryptAuth v2 enrollment
 * (`PublicKey` + `authzen` + `FeatureMetadata(AUTHZEN)`), verified against live stock GMS `cryptauthkeys.db`.
 */
class CryptAuthParityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        /** Exact 34-byte `feature_1` metadata observed in live stock GMS `cryptauthkeys.db`. */
        private const val STOCK_GMS_AUTHZEN_FEATURE_HEX =
            "0801121e1a1c0a16636f6d2e676f6f676c652e616e64726f69642e676d7312020802"
    }

    @Test
    fun authZenFeatureMetadataMatchesStockGmsBytesExactly() {
        val meta = CryptAuthCrypto.authZenFeatureMetadata()
        assertEquals(FeatureMetadata.Feature.AUTHZEN, meta.feature_type)
        val hex = meta.encode().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(STOCK_GMS_AUTHZEN_FEATURE_HEX, hex)
    }

    @Test
    fun droidGuardHashesMatchGuavaSha256LittleEndianSpec() {
        // SHA-256("test-iid")
        assertEquals(
            "3376724bc17a8f52e97cabc9a0da90f73c6b5dba1cd938087fce7de44cadf6e7",
            CryptAuthCrypto.droidGuardHashInstanceId("test-iid"),
        )
        // SHA-256(little-endian 8 bytes of 0x0102030405060708L = 08 07 06 05 04 03 02 01)
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(expected, CryptAuthCrypto.droidGuardHashDeviceId(0x0102030405060708L))
    }

    @Test
    fun ecPublicKeyRoundTripWorksForBothMinimalAndFixed33ByteEncoding() {
        val kp = CryptAuthCrypto.generateP256KeyPair()
        val minimal = CryptAuthCrypto.encodeEcPublicKey(kp.public, fixed33Bytes = false)
        val fixed = CryptAuthCrypto.encodeEcPublicKey(kp.public, fixed33Bytes = true)
        assertEquals(kp.public, CryptAuthCrypto.decodeEcPublicKey(minimal))
        assertEquals(kp.public, CryptAuthCrypto.decodeEcPublicKey(fixed))
    }

    @Test
    fun authZenSymmetricHandleIs32BytesWithClearedMsb() {
        repeat(64) {
            val handle = CryptAuthCrypto.generateSymmetricKeyHandle(CryptAuthCrypto.KEY_NAME_AUTHZEN)
            assertEquals(32, handle.size)
            assertEquals(0, (handle[0].toInt() ushr 7) and 1)
        }
    }

    @Test
    fun fullEnrollmentRoundTripWithSimulatedCryptAuthServerAndSecureGcmDecrypt() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen")),
            DirectoryFileLock(tempFolder.newFolder("locks1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state")),
            DirectoryFileLock(tempFolder.newFolder("locks2")),
        )
        var clock = 1_797_000_000_000L
        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, now = { clock }, logInfo = {})
        val server = FakeCryptAuthServer()
        val account = "test-owner@example.com"
        val gcmRegId = "dG123456789:APA91bGms745476177629Token"
        val cryptAuthToken = "dG123456789:APA91bCryptAuth16502139086Token"

        val metadata = ClientAppMetadata(
            application_specific_metadata = listOf(
                ApplicationSpecificMetadata(
                    gcm_registration_id = gcmRegId.toByteArray().toByteString(),
                    notification_enabled = true,
                    device_software_version = "26.45.31 (260400-0)",
                    device_software_version_code = 264531148L,
                    device_software_package = Constants.GMS_PACKAGE_NAME,
                )
            ),
            instance_id = "dG123456789",
            instance_id_token = cryptAuthToken,
            android_device_id = 42L,
            device_type = ClientAppMetadata.DeviceType.ANDROID,
            using_secure_screenlock = true,
            feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()),
        )

        // 1. Initial enrollment: server asks to create both PublicKey (P256) and authzen (RAW256).
        val first = enroller.enroll(
            accountName = account,
            transport = server,
            clientAppMetadata = metadata,
            invocationReason = ClientMetadata.InvocationReason.INITIALIZATION,
            gcmRegId = gcmRegId,
            screenlock = true,
        )
        assertEquals(CryptAuthEnrollmentOutcome.ENROLLED_NEW_KEYS, first.outcome)
        assertTrue(first.publicKeyEnrolled)
        assertTrue(first.authzenKeyEnrolled)
        assertEquals(1, server.syncCalls.size)
        assertEquals(1, server.enrollCalls.size)

        // Verify ClientAppMetadata wire contract sent on SyncKeys:
        val decodedAppMeta = ClientAppMetadata.ADAPTER.decode(server.syncCalls.single().client_app_metadata)
        assertEquals(gcmRegId, decodedAppMeta.application_specific_metadata.single().gcm_registration_id.utf8())
        assertEquals(cryptAuthToken, decodedAppMeta.instance_id_token)
        assertEquals(1, decodedAppMeta.feature_metadata.size)
        assertEquals(
            STOCK_GMS_AUTHZEN_FEATURE_HEX,
            decodedAppMeta.feature_metadata.single().encode().joinToString("") { "%02x".format(it.toInt() and 0xFF) },
        )

        // Verify server derived the exact same authzen key via ECDH + SHA-256 + HKDF and validated both proofs.
        val enrolledPk = pkStore.get(account)!!
        assertArrayEquals("device_key".toByteArray(), enrolledPk.handle)
        val enrolledAz = azKeys.keys(account).active!!
        assertEquals(AuthZenKeyType.RAW256, enrolledAz.type)
        assertEquals(32, enrolledAz.handle.size)
        assertEquals(0, (enrolledAz.handle[0].toInt() ushr 7) and 1)
        assertArrayEquals(server.derivedAuthZenKey, enrolledAz.material)
        assertArrayEquals(server.enrolledAuthZenHandle, enrolledAz.handle)

        // Cross-check: a SecureGcm server message encrypted with server's derived key decrypts cleanly with stored key!
        val serverMsg = SecureGcm.encryptServerMessageForTest(
            type = Type.TX_REQUEST,
            body = "hello-authzen".toByteArray(),
            keyHandle = server.enrolledAuthZenHandle!!,
            masterKey = SecretKeySpec(server.derivedAuthZenKey!!, "AES"),
        )
        val verified = SecureGcm.verifyDecryptServerMessage(serverMsg, azKeys.serverKey(account, enrolledAz.handle)!!)
        assertEquals(Type.TX_REQUEST, verified.type)
        assertArrayEquals("hello-authzen".toByteArray(), verified.body)

        // Verify persisted redacted state matches compare.py parity invariants.
        val savedState = stateStore.read(account)!!
        assertTrue(savedState.publicKeyEnrolled)
        assertTrue(savedState.authzenKeyEnrolled)
        assertEquals("device_key", savedState.publicKeyHandleAscii)
        assertEquals(STOCK_GMS_AUTHZEN_FEATURE_HEX, savedState.authzenFeatureMetadataHex)
        assertEquals("test-policy", savedState.policyName)
        assertEquals(7L, savedState.policyVersion)
        assertFalse(
            needsCryptAuthEnrollment(
                savedState, hasPublicKey = true, hasAuthZenKey = true,
                currentRegIdSha256 = CryptAuthCrypto.sha256Hex(gcmRegId),
                currentScreenlock = true, nowMillis = clock + 60_000L,
            )
        )

        // 2. When regId changes, enrollment becomes due; if server says NONE for both, EnrollKeys is skipped!
        val newRegId = "dG123456789:APA91bNewGmsToken"
        assertTrue(
            needsCryptAuthEnrollment(
                savedState, hasPublicKey = true, hasAuthZenKey = true,
                currentRegIdSha256 = CryptAuthCrypto.sha256Hex(newRegId),
                currentScreenlock = true, nowMillis = clock + 60_000L,
            )
        )
        // Dropped 16502139086 Instance ID token (e.g. CMD=SYNC) also triggers re-sync immediately.
        assertTrue(
            needsCryptAuthEnrollment(
                savedState, hasPublicKey = true, hasAuthZenKey = true,
                currentRegIdSha256 = CryptAuthCrypto.sha256Hex(gcmRegId),
                currentScreenlock = true, nowMillis = clock + 60_000L,
                hasCryptAuthIidToken = false,
            )
        )
        clock += 60_000L
        server.requestKeyCreation = false
        val second = enroller.enroll(
            accountName = account,
            transport = server,
            clientAppMetadata = metadata,
            invocationReason = ClientMetadata.InvocationReason.ADDRESS_CHANGE,
            gcmRegId = newRegId,
            screenlock = true,
        )
        assertEquals(CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS, second.outcome)
        assertEquals(2, server.syncCalls.size)
        assertEquals(1, server.enrollCalls.size) // No unnecessary EnrollKeys RPC!
        assertEquals(listOf("device_key".toByteArray().toByteString()), server.syncCalls[1].sync_single_key_requests[0].key_handles)
        assertEquals(listOf(enrolledAz.handle.toByteString()), server.syncCalls[1].sync_single_key_requests[1].key_handles)
    }

    @Test
    fun keyRotationDeactivatesOldAuthZenKeyAndServerOverloadedBacksOff() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen-rot")),
            DirectoryFileLock(tempFolder.newFolder("locks-rot1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state-rot")),
            DirectoryFileLock(tempFolder.newFolder("locks-rot2")),
        )
        var clock = 1_797_100_000_000L
        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, now = { clock }, logInfo = {})
        val server = FakeCryptAuthServer()
        val account = "rotate@example.com"
        val regId = "iid12345678:reg"
        val meta = ClientAppMetadata(
            instance_id = "iid12345678",
            instance_id_token = "iid12345678:ca",
            feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()),
        )

        enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.INITIALIZATION, regId, true)
        val firstHandle = azKeys.keys(account).active!!.handle

        // Server asks to DEACTIVATE old authzen key and CREATE a fresh one.
        server.authzenActionForExisting = SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DEACTIVATE
        server.requestKeyCreation = true
        clock += 1000L
        enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.PERIODIC, regId, true)
        val afterRotation = azKeys.keys(account)
        assertEquals(2, afterRotation.keys.size)
        assertFalse(afterRotation.active!!.handle.contentEquals(firstHandle))
        assertEquals(AuthZenKeyStatus.INACTIVE, afterRotation.keys.first { it.handle.contentEquals(firstHandle) }.status)
        assertNotNull(azKeys.serverKey(account, firstHandle)) // Retired key still decrypts in-flight messages!

        // Server overloaded -> no EnrollKeys call, backoff recorded.
        server.overloaded = true
        clock += 1000L
        val overloaded = enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.PERIODIC, regId, true)
        assertEquals(CryptAuthEnrollmentOutcome.SERVER_OVERLOADED, overloaded.outcome)
        assertFalse(
            needsCryptAuthEnrollment(
                stateStore.read(account), true, true, CryptAuthCrypto.sha256Hex(regId), true, clock + 60_000L
            )
        )
    }

    @Test
    fun rejectedEnrollKeysLeavesNoCommittedOrStuckPendingAuthZenKey() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen-fail")),
            DirectoryFileLock(tempFolder.newFolder("locks-fail1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state-fail")),
            DirectoryFileLock(tempFolder.newFolder("locks-fail2")),
        )
        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, logInfo = {})
        val server = FakeCryptAuthServer().apply {
            forceCreatePublicKey = true
            enrollFailure = CryptAuthHttpException(400, "INVALID_ARGUMENT")
        }
        val account = "fail@example.com"
        val meta = ClientAppMetadata(feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()))

        var threw = false
        try {
            enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.NEW_ACCOUNT, "iid:reg", true)
        } catch (e: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertNull(pkStore.get(account))
        assertNull(azKeys.keys(account).active)
        assertNull(azKeys.keys(account).pending)
    }

    @Test
    fun lostEnrollKeysResponseKeepsSentPendingKeyAndSettlesOnNextSync() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen-lost")),
            DirectoryFileLock(tempFolder.newFolder("locks-lost1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state-lost")),
            DirectoryFileLock(tempFolder.newFolder("locks-lost2")),
        )
        var clock = 1_797_100_000_000L
        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, now = { clock }, logInfo = {})
        val account = "lost@example.com"
        val meta = ClientAppMetadata(feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()))

        // 1. Response lost (network IOException after sending): pending sent key must be preserved.
        val server = FakeCryptAuthServer().apply {
            enrollFailure = IOException("connection reset after server write")
        }
        var threw = false
        try {
            enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.NEW_ACCOUNT, "iid:reg", true)
        } catch (e: IOException) {
            threw = true
        }
        assertTrue(threw)
        val pending = azKeys.keys(account).pending
        assertNotNull("Sent pending key must survive uncertain failure", pending)
        assertTrue(pending!!.sent)
        val pendingHandle = pending.handle

        // 2. Next SyncKeys includes the sent pending handle; server replies ACTIVATE + NONE -> commits surviving key.
        server.enrollFailure = null
        server.requestKeyCreation = false
        server.authzenActionForExisting = SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE
        clock += 1000L
        val settled = enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.PERIODIC, "iid:reg", true)
        assertEquals(CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS, settled.outcome)
        assertTrue(settled.authzenKeyEnrolled)
        assertNull(azKeys.keys(account).pending)
        assertArrayEquals(pendingHandle, azKeys.keys(account).active!!.handle)
        assertEquals(listOf(pendingHandle.toByteString()), server.syncCalls[1].sync_single_key_requests[1].key_handles)
    }

    @Test
    fun retiredAuthZenKeyReactivatesWhenServerSendsActivateAction() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen-react")),
            DirectoryFileLock(tempFolder.newFolder("locks-react1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state-react")),
            DirectoryFileLock(tempFolder.newFolder("locks-react2")),
        )
        var clock = 1_797_100_000_000L
        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, now = { clock }, logInfo = {})
        val server = FakeCryptAuthServer()
        val account = "reactivate@example.com"
        val meta = ClientAppMetadata(feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()))

        // Enroll key A, then rotate to key B (retiring key A to INACTIVE).
        enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.INITIALIZATION, "iid:reg", true)
        val handleA = azKeys.keys(account).active!!.handle

        server.authzenActionForExisting = SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DEACTIVATE
        clock += 1000L
        enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.PERIODIC, "iid:reg", true)
        val handleB = azKeys.keys(account).active!!.handle
        assertFalse(handleA.contentEquals(handleB))

        // Server now asks to DEACTIVATE key B (index 0, currently active) and ACTIVATE retired key A (index 1).
        server.requestKeyCreation = false
        server.authzenActionsOverride = listOf(
            SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DEACTIVATE,
            SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE,
        )
        clock += 1000L
        val res = enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.PERIODIC, "iid:reg", true)
        assertEquals(CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS, res.outcome)
        assertTrue(res.authzenKeyEnrolled)
        assertArrayEquals(handleA, azKeys.keys(account).active!!.handle)
        assertEquals(AuthZenKeyStatus.INACTIVE, azKeys.keys(account).keys.first { it.handle.contentEquals(handleB) }.status)
    }

    @Test
    fun nextCryptAuthScheduleTimeMillisPicksEarliestRetryOrCheckin() {
        val now = 1_797_100_000_000L
        assertNull(nextCryptAuthScheduleTimeMillis(emptyList(), now))
        val states = listOf(
            CryptAuthAccountState(nextCheckinMillis = now + 10_000_000L, nextRetryAfterMillis = 0L),
            CryptAuthAccountState(nextCheckinMillis = now + 20_000_000L, nextRetryAfterMillis = now + 600_000L),
            CryptAuthAccountState(nextCheckinMillis = now - 1000L, nextRetryAfterMillis = 0L),
        )
        assertEquals(now + 600_000L, nextCryptAuthScheduleTimeMillis(states, now))
        val checkinsOnly = listOf(
            CryptAuthAccountState(nextCheckinMillis = now + 10_000_000L),
            CryptAuthAccountState(nextCheckinMillis = now + 5_000_000L),
        )
        assertEquals(now + 5_000_000L, nextCryptAuthScheduleTimeMillis(checkinsOnly, now))
    }

    @Test
    fun legacySha256PublicKeyHandleNormalizesToDeviceKeyOnReEnrollment() = runBlocking {
        val pkStore = InMemoryPublicKeyStore()
        val azKeys = AuthZenKeyRegistry(
            AtomicFileStorage(tempFolder.newFolder("authzen-leg")),
            DirectoryFileLock(tempFolder.newFolder("locks-leg1")),
        )
        val stateStore = CryptAuthStateStore(
            CryptAuthJsonFileStorage(tempFolder.newFolder("state-leg")),
            DirectoryFileLock(tempFolder.newFolder("locks-leg2")),
        )
        val account = "legacy@example.com"
        val legacyKey = CryptAuthUserKey(CryptAuthCrypto.generateP256KeyPair(), storedHandle = null)
        assertEquals(32, legacyKey.handle.size)
        pkStore.save(account, legacyKey)

        val enroller = CryptAuthEnroller(pkStore, azKeys, stateStore, logInfo = {})
        val server = FakeCryptAuthServer().apply { forceCreatePublicKey = true }
        val meta = ClientAppMetadata(
            instance_id = "iid12345678",
            instance_id_token = "iid12345678:ca",
            feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()),
        )

        val result = enroller.enroll(account, server, meta, ClientMetadata.InvocationReason.INITIALIZATION, "iid12345678:reg", true)
        assertEquals(CryptAuthEnrollmentOutcome.ENROLLED_NEW_KEYS, result.outcome)
        val saved = pkStore.get(account)!!
        assertEquals("device_key", String(saved.handle, Charsets.UTF_8))
        assertArrayEquals(legacyKey.keyMaterial, saved.keyMaterial)
    }

    private class InMemoryPublicKeyStore : CryptAuthPublicKeyStore {
        private val map = mutableMapOf<String, CryptAuthUserKey>()
        override fun get(accountName: String): CryptAuthUserKey? = map[accountName]
        override fun save(accountName: String, key: CryptAuthUserKey) { map[accountName] = key }
        override fun delete(accountName: String) { map.remove(accountName) }
    }

    /**
     * Simulates Google's CryptAuth v2 Enrollment backend: generates an ephemeral server P-256 DH key,
     * independently derives the `authzen` master key from `client_ephemeral_dh`, and cryptographically
     * verifies both the ECDSA `PublicKey` proof and the HKDF+HMAC `authzen` proof.
     */
    private class FakeCryptAuthServer : CryptAuthEnrollmentTransport {
        val syncCalls = mutableListOf<SyncKeysRequest>()
        val enrollCalls = mutableListOf<EnrollKeysRequest>()
        var requestKeyCreation = true
        var forceCreatePublicKey = false
        var overloaded = false
        var enrollFailure: IOException? = null
        var authzenActionForExisting = SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE
        var authzenActionsOverride: List<SyncKeysResponse.SyncSingleKeyResponse.KeyAction>? = null

        private var serverDhKeyPair = CryptAuthCrypto.generateP256KeyPair()
        private var sessionId = ByteArray(32).also { SecureRandom().nextBytes(it) }

        var derivedAuthZenKey: ByteArray? = null
        var enrolledAuthZenHandle: ByteArray? = null

        override suspend fun syncKeys(request: SyncKeysRequest): SyncKeysResponse {
            syncCalls.add(request)
            if (overloaded) {
                return SyncKeysResponse(
                    server_status = SyncKeysResponse.ServerStatus.SERVER_OVERLOADED,
                    client_directive = ClientDirective(
                        policy_reference = PolicyReference(name = "test-policy", version = 7L),
                        checkin_delay_millis = 14L * 86_400_000L,
                        retry_attempts = 3,
                        retry_period_millis = 3_600_000L,
                    ),
                )
            }
            serverDhKeyPair = CryptAuthCrypto.generateP256KeyPair()
            sessionId = ByteArray(32).also { SecureRandom().nextBytes(it) }

            val responses = request.sync_single_key_requests.map { single ->
                val isPk = single.key_name == CryptAuthCrypto.KEY_NAME_PUBLIC_KEY
                val actions = if (!isPk && authzenActionsOverride != null) {
                    authzenActionsOverride!!
                } else {
                    single.key_handles.map {
                        if (isPk) SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE else authzenActionForExisting
                    }
                }
                val creation = if (requestKeyCreation && ((isPk && (single.key_handles.isEmpty() || forceCreatePublicKey)) || !isPk)) {
                    SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.ACTIVE
                } else {
                    SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.NONE
                }
                SyncKeysResponse.SyncSingleKeyResponse(
                    key_actions = actions,
                    key_creation = creation,
                    key_type = if (isPk) KeyType.P256 else KeyType.RAW256,
                )
            }

            return SyncKeysResponse(
                random_session_id = sessionId.toByteString(),
                server_ephemeral_dh = CryptAuthCrypto.encodeEcPublicKey(serverDhKeyPair.public).toByteString(),
                sync_single_key_responses = responses,
                client_directive = ClientDirective(
                    policy_reference = PolicyReference(name = "test-policy", version = 7L),
                    checkin_delay_millis = 19L * 86_400_000L,
                    retry_attempts = 3,
                    retry_period_millis = 43_200_000L,
                    create_time_millis = 1_797_000_000_000L,
                ),
                server_status = SyncKeysResponse.ServerStatus.SERVER_OK,
            )
        }

        override suspend fun enrollKeys(request: EnrollKeysRequest): EnrollKeysResponse {
            enrollCalls.add(request)
            enrollFailure?.let { throw it }
            assertArrayEquals(sessionId, request.random_session_id.toByteArray())

            for (single in request.enroll_single_key_requests) {
                when (single.key_name) {
                    CryptAuthCrypto.KEY_NAME_PUBLIC_KEY -> {
                        val pub = CryptAuthCrypto.decodeEcPublicKey(single.key_material.toByteArray())
                        val verifier = Signature.getInstance("SHA256withECDSA").apply {
                            initVerify(pub)
                            update(CryptAuthCrypto.KEY_PROOF_SALT_BYTES)
                            update(sessionId)
                        }
                        assertTrue("PublicKey ECDSA proof must verify", verifier.verify(single.key_proof.toByteArray()))
                    }
                    CryptAuthCrypto.KEY_NAME_AUTHZEN -> {
                        val clientDhPub = CryptAuthCrypto.decodeEcPublicKey(request.client_ephemeral_dh.toByteArray())
                        val shared = CryptAuthCrypto.deriveEcdhSharedSecret(serverDhKeyPair.private, clientDhPub)
                        val expectedMasterKey = CryptAuthCrypto.deriveSymmetricKey(shared, "authzen", 32)
                        val expectedProof = CryptAuthCrypto.computeSymmetricKeyProof(expectedMasterKey, "authzen", 32, sessionId)
                        assertArrayEquals("authzen key_material matches derived key", expectedMasterKey, single.key_material.toByteArray())
                        assertArrayEquals("authzen HMAC proof must verify", expectedProof, single.key_proof.toByteArray())
                        derivedAuthZenKey = expectedMasterKey
                        enrolledAuthZenHandle = single.new_key_handle.toByteArray()
                    }
                    else -> error("Unexpected key_name: ${single.key_name}")
                }
            }
            return EnrollKeysResponse()
        }
    }
}

/** Test helper using SecureMessageBuilder so we verify real SecureGcm interoperability with enrolled authzen keys. */
private fun SecureGcm.encryptServerMessageForTest(
    type: Type,
    body: ByteArray,
    keyHandle: ByteArray,
    masterKey: javax.crypto.SecretKey,
): securemessage.SecureMessage {
    val metadata = securegcm.GcmMetadata(type = type, version = 1).encode()
    return org.microg.gms.auth.authzen.SecureMessageBuilder(
        publicMetadata = metadata,
        verificationKeyId = keyHandle,
        decryptionKeyId = keyHandle,
    ).buildSignCrypted(
        signingKey = masterKey,
        sigType = org.microg.gms.auth.authzen.SigType.HMAC_SHA256,
        encryptionKey = masterKey,
        body = body,
    )
}
