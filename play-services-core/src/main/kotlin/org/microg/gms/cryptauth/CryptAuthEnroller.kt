/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cryptauth

import android.util.Log
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import cryptauthv2.ClientAppMetadata
import cryptauthv2.ClientMetadata
import cryptauthv2.EnrollKeysRequest
import cryptauthv2.EnrollKeysResponse
import cryptauthv2.KeyType
import cryptauthv2.SyncKeysRequest
import cryptauthv2.SyncKeysResponse
import google.cryptauth.enrollment.v1.EnrollmentClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.Response
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.microg.gms.auth.authzen.AuthZenKeyRegistry
import org.microg.gms.auth.authzen.AuthZenKeyType
import org.microg.gms.common.Constants
import org.microg.gms.gcm.createGrpcClient
import java.io.IOException
import java.security.SecureRandom

private const val TAG = "CryptAuthEnroller"
private const val CRYPTAUTH_GRPC_BASE_URL = "https://cryptauthenrollment.googleapis.com"
private const val CRYPTAUTH_API_KEY = "AIzaSyAP-gfH3qvi6vgHZbSYwQ_XHqV_mXHhzIk"
private const val CRYPTAUTH_CLIENT_VERSION = "1.0.0"

internal interface CryptAuthEnrollmentTransport {
    suspend fun syncKeys(request: SyncKeysRequest): SyncKeysResponse
    suspend fun enrollKeys(request: EnrollKeysRequest): EnrollKeysResponse
}

/**
 * Thrown when CryptAuth returns gRPC `FAILED_PRECONDITION` (`code 9`), matching GMS `atfk.java:72`:
 * the cached `16502139086` Instance ID token was rejected and must be dropped/refreshed.
 */
internal class CryptAuthInvalidInstanceIdTokenException(message: String?, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Wire gRPC transport for `/google.cryptauth.enrollment.v1.Enrollment/{SyncKeys,EnrollKeys}`,
 * matching GMS `26.45.31` `atcy.java` and `atfk.java`.
 */
internal class CryptAuthGrpcTransport(
    private val oauthToken: String,
    private val spatulaHeader: String? = null,
    private val baseUrl: String = CRYPTAUTH_GRPC_BASE_URL,
) : CryptAuthEnrollmentTransport {

    private fun client(): EnrollmentClient = createGrpcClient(
        baseUrl = baseUrl,
        interceptor = Interceptor { chain ->
            val builder = chain.request().newBuilder()
                .header("Authorization", "Bearer $oauthToken")
                .header("X-Goog-Api-Key", CRYPTAUTH_API_KEY)
                .header("X-Android-Package", Constants.GMS_PACKAGE_NAME)
                .header("X-Android-Cert", CERTIFICATE)
            if (!spatulaHeader.isNullOrEmpty()) {
                builder.header("X-Goog-Spatula", spatulaHeader)
            }
            chain.proceed(builder.build())
        },
    )

    override suspend fun syncKeys(request: SyncKeysRequest): SyncKeysResponse = withContext(Dispatchers.IO) {
        try {
            client().SyncKeys().executeBlocking(request)
        } catch (e: GrpcException) {
            throw mapGrpcException("SyncKeys", e)
        }
    }

    override suspend fun enrollKeys(request: EnrollKeysRequest): EnrollKeysResponse = withContext(Dispatchers.IO) {
        try {
            client().EnrollKeys().executeBlocking(request)
        } catch (e: GrpcException) {
            throw mapGrpcException("EnrollKeys", e)
        }
    }

    private fun mapGrpcException(method: String, e: GrpcException): IOException {
        return when (e.grpcStatus) {
            GrpcStatus.FAILED_PRECONDITION -> CryptAuthInvalidInstanceIdTokenException("$method: ${e.grpcStatus}", e)
            GrpcStatus.RESOURCE_EXHAUSTED -> CryptAuthHttpException(429, "$method: RESOURCE_EXHAUSTED")
            GrpcStatus.UNAUTHENTICATED -> CryptAuthHttpException(401, "$method: UNAUTHENTICATED")
            GrpcStatus.PERMISSION_DENIED -> CryptAuthHttpException(403, "$method: PERMISSION_DENIED")
            GrpcStatus.INVALID_ARGUMENT -> CryptAuthHttpException(400, "$method: INVALID_ARGUMENT")
            else -> CryptAuthHttpException(500, "$method: ${e.grpcStatus}")
        }
    }
}

internal interface CryptAuthPublicKeyStore {
    fun get(accountName: String): CryptAuthUserKey?
    fun save(accountName: String, key: CryptAuthUserKey)
    fun delete(accountName: String)
}

internal enum class CryptAuthEnrollmentOutcome {
    ENROLLED_NEW_KEYS,
    SYNCED_NO_NEW_KEYS,
    SERVER_OVERLOADED,
    FAILED,
}

internal data class CryptAuthEnrollmentResult(
    val outcome: CryptAuthEnrollmentOutcome,
    val publicKeyEnrolled: Boolean,
    val authzenKeyEnrolled: Boolean,
) {
    val succeeded: Boolean
        get() = outcome == CryptAuthEnrollmentOutcome.ENROLLED_NEW_KEYS ||
            outcome == CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS
}

/**
 * GMS `26.45.31` parity CryptAuth v2 enrollment state machine (`ahbl.java` + `ashn.java` + `atfl.java`).
 *
 * Enrolls both `"PublicKey"` (EC P-256, handle `"device_key"`) and `"authzen"` (symmetric `RAW256`/`RAW128`
 * derived via ephemeral P-256 ECDH + SHA-256 + HKDF-SHA256) with `FeatureMetadata(AUTHZEN)` in
 * `ClientAppMetadata`, applies server `KeyAction`s (`ACTIVATE`/`DEACTIVATE`/`DELETE`), and persists
 * server `ClientDirective` scheduling metadata.
 */
internal class CryptAuthEnroller(
    private val publicKeyStore: CryptAuthPublicKeyStore,
    private val authZenKeys: AuthZenKeyRegistry,
    private val stateStore: CryptAuthStateStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val logInfo: (String) -> Unit = { Log.i(TAG, it) },
) {
    suspend fun enroll(
        accountName: String,
        transport: CryptAuthEnrollmentTransport,
        clientAppMetadata: ClientAppMetadata,
        invocationReason: ClientMetadata.InvocationReason,
        gcmRegId: String,
        screenlock: Boolean,
    ): CryptAuthEnrollmentResult {
        val prevState = stateStore.read(accountName)
        val existingPublicKey = publicKeyStore.get(accountName)
        val existingAuthZenKeys = authZenKeys.keys(accountName)

        // Drop any unsent staged key; keep a sent pending key so SyncKeys settles whether Google accepted it.
        var pendingSentHandle: ByteArray? = null
        val pending = existingAuthZenKeys.pending
        if (pending != null) {
            if (pending.sent) {
                pendingSentHandle = pending.handle
            } else {
                authZenKeys.abort(accountName, force = false)
            }
        }

        val existingCommittedHandles = authZenKeys.keys(accountName).keys
            .sortedBy { if (it.status == org.microg.gms.auth.authzen.AuthZenKeyStatus.ACTIVE) 0 else 1 }
            .map { it.handle }
        val currentAuthZenHandles = buildList {
            if (pendingSentHandle != null && existingCommittedHandles.none { it.contentEquals(pendingSentHandle) }) {
                add(pendingSentHandle)
            }
            addAll(existingCommittedHandles)
        }

        val publicKeyHandles = if (existingPublicKey != null) listOf(existingPublicKey.handle) else emptyList()

        val keyRequests = listOf(
            SyncKeysRequest.SyncSingleKeyRequest(
                key_name = CryptAuthCrypto.KEY_NAME_PUBLIC_KEY,
                key_handles = publicKeyHandles.map { it.toByteString() },
            ),
            SyncKeysRequest.SyncSingleKeyRequest(
                key_name = CryptAuthCrypto.KEY_NAME_AUTHZEN,
                key_handles = currentAuthZenHandles.map { it.toByteString() },
            ),
        )

        val syncRequest = SyncKeysRequest(
            application_name = Constants.GMS_PACKAGE_NAME,
            client_version = CRYPTAUTH_CLIENT_VERSION,
            sync_single_key_requests = keyRequests,
            policy_reference = prevState?.policyReference(),
            client_metadata = ClientMetadata(
                retry_count = (prevState?.consecutiveFailures ?: 0).toLong(),
                invocation_reason = invocationReason,
            ),
            client_app_metadata = clientAppMetadata.encodeByteString(),
        )

        val syncResponse = transport.syncKeys(syncRequest)
        val nowMs = now()

        if (syncResponse.server_status == SyncKeysResponse.ServerStatus.SERVER_OVERLOADED) {
            val directive = syncResponse.client_directive
            stateStore.write(
                accountName,
                (prevState ?: CryptAuthAccountState()).copy(
                    policyName = directive?.policy_reference?.name?.takeIf { it.isNotEmpty() } ?: prevState?.policyName,
                    policyVersion = directive?.policy_reference?.version ?: prevState?.policyVersion ?: 0L,
                    retryAttempts = directive?.retry_attempts?.takeIf { it > 0 } ?: prevState?.retryAttempts ?: 3,
                    retryPeriodMillis = directive?.retry_period_millis?.takeIf { it > 0L }
                        ?: prevState?.retryPeriodMillis ?: CRYPTAUTH_DEFAULT_RETRY_PERIOD_MILLIS,
                    consecutiveFailures = (prevState?.consecutiveFailures ?: 0) + 1,
                    nextRetryAfterMillis = computeRetryAfterMillis(prevState, directive, rateLimited = false, nowMillis = nowMs),
                    lastOutcome = "server_overloaded",
                ),
            )
            return CryptAuthEnrollmentResult(
                outcome = CryptAuthEnrollmentOutcome.SERVER_OVERLOADED,
                publicKeyEnrolled = existingPublicKey != null,
                authzenKeyEnrolled = authZenKeys.keys(accountName).active != null,
            )
        }

        if (syncResponse.sync_single_key_responses.size != keyRequests.size) {
            throw IOException(
                "SyncSingleKeyResponses count mismatch: got=${syncResponse.sync_single_key_responses.size} expected=${keyRequests.size}"
            )
        }

        val sessionId = syncResponse.random_session_id.toByteArray()
        val pkResp = syncResponse.sync_single_key_responses[0]
        val azResp = syncResponse.sync_single_key_responses[1]

        // 1. Apply server KeyActions for existing PublicKey handles.
        var activePublicKey = existingPublicKey
        if (publicKeyHandles.isNotEmpty() && pkResp.key_actions.size == publicKeyHandles.size) {
            if (pkResp.key_actions[0] == SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DELETE) {
                publicKeyStore.delete(accountName)
                activePublicKey = null
            }
        }

        // 2. Apply server KeyActions for existing authzen handles (including settling any previously sent pending key).
        var pendingSettled = pendingSentHandle == null
        if (currentAuthZenHandles.isNotEmpty() && azResp.key_actions.size == currentAuthZenHandles.size) {
            val boundPkHandle = (activePublicKey?.handle
                ?: CryptAuthCrypto.PUBLIC_KEY_DEFAULT_HANDLE.toByteArray(Charsets.UTF_8))
            currentAuthZenHandles.forEachIndexed { idx, handle ->
                val action = azResp.key_actions[idx]
                if (pendingSentHandle != null && handle.contentEquals(pendingSentHandle)) {
                    when (action) {
                        SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE -> {
                            authZenKeys.commit(accountName, handle, boundPkHandle)
                        }
                        SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DEACTIVATE -> {
                            authZenKeys.commit(accountName, handle, boundPkHandle)
                            authZenKeys.deactivate(accountName, handle)
                        }
                        else -> authZenKeys.abort(accountName, force = true)
                    }
                    pendingSettled = true
                } else {
                    when (action) {
                        SyncKeysResponse.SyncSingleKeyResponse.KeyAction.ACTIVATE -> authZenKeys.activate(accountName, handle)
                        SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DEACTIVATE -> authZenKeys.deactivate(accountName, handle)
                        SyncKeysResponse.SyncSingleKeyResponse.KeyAction.DELETE -> authZenKeys.delete(accountName, handle)
                        else -> Unit
                    }
                }
            }
        }
        if (!pendingSettled && pendingSentHandle != null) {
            // Server did not return a matching KeyAction list for our sent pending handle; clear it before staging a new one.
            authZenKeys.abort(accountName, force = true)
        }

        // 3. Build EnrollSingleKeyRequests for keys the server asked to create.
        val enrollRequests = mutableListOf<EnrollKeysRequest.EnrollSingleKeyRequest>()
        var pendingPublicKey: CryptAuthUserKey? = null
        var stagedAuthZenHandle: ByteArray? = null
        var clientEphemeralDhBytes: ByteArray? = null

        val createPk = pkResp.key_creation == SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.ACTIVE ||
            pkResp.key_creation == SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.INACTIVE
        if (createPk) {
            if (pkResp.key_type != KeyType.P256 && pkResp.key_type != KeyType.KEY_TYPE_UNSPECIFIED) {
                throw IOException("Unsupported PublicKey key_type: ${pkResp.key_type}")
            }
            // Reuse existing key if still active (matching ahbl.java:798-815), normalizing any legacy
            // SHA-256 handle to GMS's standard "device_key" handle; otherwise generate a fresh P-256 key.
            val defaultHandle = CryptAuthCrypto.PUBLIC_KEY_DEFAULT_HANDLE.toByteArray(Charsets.UTF_8)
            val keyToEnroll = when {
                activePublicKey == null -> CryptAuthUserKey.generate()
                activePublicKey.handle.contentEquals(defaultHandle) -> activePublicKey
                else -> CryptAuthUserKey(activePublicKey.keyPair, defaultHandle)
            }
            pendingPublicKey = keyToEnroll
            enrollRequests.add(
                EnrollKeysRequest.EnrollSingleKeyRequest(
                    key_name = CryptAuthCrypto.KEY_NAME_PUBLIC_KEY,
                    new_key_handle = keyToEnroll.handle.toByteString(),
                    key_material = keyToEnroll.keyMaterial.toByteString(),
                    key_proof = keyToEnroll.computeKeyProof(sessionId).toByteString(),
                )
            )
        }

        val createAz = azResp.key_creation == SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.ACTIVE ||
            azResp.key_creation == SyncKeysResponse.SyncSingleKeyResponse.KeyCreation.INACTIVE
        if (createAz) {
            val azKeyType = when (azResp.key_type) {
                KeyType.RAW256 -> AuthZenKeyType.RAW256
                KeyType.RAW128 -> AuthZenKeyType.RAW128
                else -> throw IOException("Unsupported authzen key_type: ${azResp.key_type}")
            }
            val serverDhBytes = syncResponse.server_ephemeral_dh.toByteArray()
            if (serverDhBytes.isEmpty()) {
                throw IOException("SyncKeysResponse missing server_ephemeral_dh for authzen key creation")
            }
            val serverDhPub = CryptAuthCrypto.decodeEcPublicKey(serverDhBytes)
            val clientEphemeral = CryptAuthCrypto.generateP256KeyPair()
            clientEphemeralDhBytes = CryptAuthCrypto.encodeEcPublicKey(clientEphemeral.public)

            val sharedSecret = CryptAuthCrypto.deriveEcdhSharedSecret(clientEphemeral.private, serverDhPub)
            val masterKey = CryptAuthCrypto.deriveSymmetricKey(sharedSecret, CryptAuthCrypto.KEY_NAME_AUTHZEN, azKeyType.length)
            val newHandle = CryptAuthCrypto.generateSymmetricKeyHandle(CryptAuthCrypto.KEY_NAME_AUTHZEN, random)
            val keyProof = CryptAuthCrypto.computeSymmetricKeyProof(masterKey, CryptAuthCrypto.KEY_NAME_AUTHZEN, azKeyType.length, sessionId)

            authZenKeys.stage(accountName, azKeyType, masterKey, newHandle)
            stagedAuthZenHandle = newHandle

            enrollRequests.add(
                EnrollKeysRequest.EnrollSingleKeyRequest(
                    key_name = CryptAuthCrypto.KEY_NAME_AUTHZEN,
                    new_key_handle = newHandle.toByteString(),
                    // Verified in GMS 26.45.31 ahbl.a() and ahcb.g() DEX bytecode: symmetric key_material is populated.
                    key_material = masterKey.toByteString(),
                    key_proof = keyProof.toByteString(),
                )
            )
        }

        // 4. Send EnrollKeys only when new keys were requested (matching ahbl.java:491-494).
        val outcome = if (enrollRequests.isEmpty()) {
            CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS
        } else {
            val enrollRequest = EnrollKeysRequest(
                random_session_id = sessionId.toByteString(),
                client_ephemeral_dh = (clientEphemeralDhBytes ?: ByteArray(0)).toByteString(),
                enroll_single_key_requests = enrollRequests,
            )
            var sent = false
            try {
                stagedAuthZenHandle?.let { authZenKeys.markSent(accountName, it) }
                sent = true
                transport.enrollKeys(enrollRequest)
                // Server accepted: commit new keys durably.
                if (pendingPublicKey != null) {
                    publicKeyStore.save(accountName, pendingPublicKey)
                    activePublicKey = pendingPublicKey
                }
                if (stagedAuthZenHandle != null) {
                    val boundPkHandle = (activePublicKey?.handle
                        ?: CryptAuthCrypto.PUBLIC_KEY_DEFAULT_HANDLE.toByteArray(Charsets.UTF_8))
                    authZenKeys.commit(accountName, stagedAuthZenHandle, boundPkHandle)
                }
                CryptAuthEnrollmentOutcome.ENROLLED_NEW_KEYS
            } catch (e: Exception) {
                // Only abort a sent key on a definite server rejection; keep it as sent on uncertain network/5xx
                // failures so the next SyncKeys settles whether Google accepted it.
                if (stagedAuthZenHandle != null) {
                    val definiteRejection = !sent || isDefiniteEnrollRejection(e)
                    if (definiteRejection) {
                        runCatching { authZenKeys.abort(accountName, force = sent) }
                    }
                }
                throw e
            }
        }

        // 5. Persist ClientDirective & redacted parity state.
        val directive = syncResponse.client_directive
        val finalPublicKey = publicKeyStore.get(accountName)
        val finalAuthZenActive = authZenKeys.keys(accountName).active != null
        val pkHandleAscii = finalPublicKey?.handle?.let { bytes ->
            if (bytes.isNotEmpty() && bytes.all { it in 32..126 }) String(bytes, Charsets.US_ASCII) else null
        }
        val featureHex = clientAppMetadata.feature_metadata
            .firstOrNull { it.feature_type == cryptauthv2.FeatureMetadata.Feature.AUTHZEN }
            ?.encode()
            ?.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        stateStore.write(
            accountName,
            CryptAuthAccountState(
                regIdSha256 = CryptAuthCrypto.sha256Hex(gcmRegId),
                screenlock = screenlock,
                publicKeyEnrolled = finalPublicKey != null,
                publicKeyHandleAscii = pkHandleAscii,
                authzenKeyEnrolled = finalAuthZenActive,
                authzenFeatureMetadataHex = featureHex,
                lastSuccessMillis = nowMs,
                nextCheckinMillis = computeNextCheckinMillis(directive, nowMs),
                policyName = directive?.policy_reference?.name?.takeIf { it.isNotEmpty() } ?: prevState?.policyName,
                policyVersion = directive?.policy_reference?.version ?: prevState?.policyVersion ?: 0L,
                retryAttempts = directive?.retry_attempts?.takeIf { it > 0 } ?: prevState?.retryAttempts ?: 3,
                retryPeriodMillis = directive?.retry_period_millis?.takeIf { it > 0L }
                    ?: prevState?.retryPeriodMillis ?: CRYPTAUTH_DEFAULT_RETRY_PERIOD_MILLIS,
                consecutiveFailures = 0,
                nextRetryAfterMillis = 0L,
                lastOutcome = outcome.name.lowercase(),
            ),
        )
        logInfo(
            "CryptAuth enrollment completed: outcome=${outcome.name.lowercase()} publicKey=${finalPublicKey != null} authzen=$finalAuthZenActive",
        )
        return CryptAuthEnrollmentResult(
            outcome = outcome,
            publicKeyEnrolled = finalPublicKey != null,
            authzenKeyEnrolled = finalAuthZenActive,
        )
    }

    fun recordFailure(accountName: String, rateLimited: Boolean, outcomeTag: String) {
        val prev = stateStore.read(accountName)
        val nowMs = now()
        stateStore.write(
            accountName,
            (prev ?: CryptAuthAccountState()).copy(
                consecutiveFailures = (prev?.consecutiveFailures ?: 0) + 1,
                nextRetryAfterMillis = computeRetryAfterMillis(prev, directive = null, rateLimited = rateLimited, nowMillis = nowMs),
                lastOutcome = outcomeTag,
            ),
        )
    }

    private fun isDefiniteEnrollRejection(e: Exception): Boolean = when (e) {
        is CryptAuthInvalidInstanceIdTokenException -> true
        is CryptAuthHttpException -> e.code in setOf(400, 401, 403, 429)
        else -> false
    }
}
