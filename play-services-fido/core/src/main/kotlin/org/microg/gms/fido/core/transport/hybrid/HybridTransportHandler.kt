/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.transport.hybrid

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.core.content.getSystemService
import androidx.core.os.bundleOf
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAssertionResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAttestationResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorSelectionCriteria
import com.google.android.gms.fido.fido2.api.common.ErrorCode
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.google.android.gms.fido.fido2.api.common.ResidentKeyRequirement
import com.google.android.gms.fido.fido2.api.common.UserVerificationRequirement
import com.upokecenter.cbor.CBORObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import org.microg.gms.fido.core.RequestHandlingException
import org.microg.gms.fido.core.RequestOptionsType
import org.microg.gms.fido.core.getClientDataAndHash
import org.microg.gms.fido.core.hybrid.HybridClientExtensions
import org.microg.gms.fido.core.hybrid.controller.HybridClientController
import org.microg.gms.fido.core.hybrid.controller.HybridClientSession
import org.microg.gms.fido.core.hybrid.generateEcKeyPair
import org.microg.gms.fido.core.hybrid.model.QrCodeData
import org.microg.gms.fido.core.protocol.AnyAttestationObject
import org.microg.gms.fido.core.protocol.AuthenticatorData
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorLargeBlobsRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorLargeBlobsResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorMakeCredentialRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorMakeCredentialResponse
import org.microg.gms.fido.core.registerOptions
import org.microg.gms.fido.core.signOptions
import org.microg.gms.fido.core.transport.AuthenticatorResponseWithUser
import org.microg.gms.fido.core.transport.CtapStatus
import org.microg.gms.fido.core.transport.Transport
import org.microg.gms.fido.core.transport.TransportHandler
import org.microg.gms.fido.core.transport.TransportHandlerCallback
import org.microg.gms.fido.core.type

@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class HybridTransportHandler(private val context: Context, callback: TransportHandlerCallback? = null) :
    TransportHandler(Transport.HYBRID, callback) {
    override val isSupported: Boolean
        get() = context.getSystemService<BluetoothManager>()?.adapter != null

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    override suspend fun start(
        options: RequestOptions, callerPackage: String, pinRequested: Boolean, pin: String?, credentialIdString: String?
    ): AuthenticatorResponseWithUser<*> {
        val staticKey = generateEcKeyPair()
        val qrSecret = newQrSecret()
        val flowHint = when (options.type) {
            RequestOptionsType.REGISTER -> FLOW_HINT_MAKE_CREDENTIAL
            RequestOptionsType.SIGN -> FLOW_HINT_GET_ASSERTION
        }
        val hybridClientController = HybridClientController(context, staticKey)
        try {
            callback?.onStatusChanged(
                Transport.HYBRID, "QR_CODE_READY",
                bundleOf("qrCodeBitmap" to QrCodeData.generateQrCode(staticKey.first, qrSecret, flowHint))
            )
            val eid = hybridClientController.startBluetoothScan(qrSecret)
            callback?.onStatusChanged(Transport.HYBRID, "CONNECTING", null)

            val (clientData, clientDataHash) = getClientDataAndHash(context, options, callerPackage)
            return hybridClientController.connectClientTunnel(eid, qrSecret, resolveCeremonyTimeoutMs(options)) { session ->
                executeSession(session, options, clientData, clientDataHash)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "startHybrid error", e)
            throw e
        } finally {
            hybridClientController.release()
        }
    }

    companion object {
        private const val TAG = "HybridTransportHandler"
        internal const val QR_SECRET_BYTES = 16
        internal const val FLOW_HINT_GET_ASSERTION = "ga"
        internal const val FLOW_HINT_MAKE_CREDENTIAL = "mc"
        private const val LARGE_BLOB_READ_OVERHEAD = 64
        private const val DEFAULT_MAX_MSG_SIZE = 1024
        private const val MIN_CEREMONY_TIMEOUT_MS = 30_000L
        private const val MAX_CEREMONY_TIMEOUT_MS = 300_000L

        internal fun resolveCeremonyTimeoutMs(options: RequestOptions): Long {
            val requestedMs = options.timeoutSeconds?.takeIf { it.isFinite() && it > 0.0 }?.times(1000.0)?.toLong()
                ?: HybridClientController.DEFAULT_CEREMONY_TIMEOUT_MS
            return requestedMs.coerceIn(MIN_CEREMONY_TIMEOUT_MS, MAX_CEREMONY_TIMEOUT_MS)
        }

        /** Fresh 16-byte caBLE v2 QR secret per session (Chromium rejects non-16-byte secrets). */
        internal fun newQrSecret(random: SecureRandom = SecureRandom()): ByteArray =
            ByteArray(QR_SECRET_BYTES).also { random.nextBytes(it) }

        internal fun requiresResidentKey(selection: AuthenticatorSelectionCriteria): Boolean =
            selection.requireResidentKey == true ||
                selection.residentKeyRequirement == ResidentKeyRequirement.RESIDENT_KEY_REQUIRED

        internal fun resolveResidentKey(
            selection: AuthenticatorSelectionCriteria?,
            peerGetInfo: AuthenticatorGetInfoResponse,
        ): Boolean {
            val peerSupportsRk = peerGetInfo.options?.residentKey == true
            val requirement = selection?.residentKeyRequirement
            return when {
                requirement == ResidentKeyRequirement.RESIDENT_KEY_REQUIRED -> {
                    if (peerGetInfo.options?.residentKey == false) {
                        throw RequestHandlingException(ErrorCode.CONSTRAINT_ERR, "Authenticator does not support resident keys")
                    }
                    true
                }
                requirement == ResidentKeyRequirement.RESIDENT_KEY_DISCOURAGED -> false
                requirement == ResidentKeyRequirement.RESIDENT_KEY_PREFERRED -> peerSupportsRk
                selection?.requireResidentKey == true -> {
                    if (peerGetInfo.options?.residentKey == false) {
                        throw RequestHandlingException(ErrorCode.CONSTRAINT_ERR, "Authenticator does not support resident keys")
                    }
                    true
                }
                else -> false
            }
        }

        internal fun resolveUserVerification(
            requirement: UserVerificationRequirement?,
            peerGetInfo: AuthenticatorGetInfoResponse,
        ): Boolean {
            val peerSupportsUv = peerGetInfo.options?.userVerification == true
            return when (requirement) {
                UserVerificationRequirement.REQUIRED -> {
                    if (peerGetInfo.options?.userVerification == false) {
                        throw RequestHandlingException(ErrorCode.CONSTRAINT_ERR, "Authenticator does not support user verification")
                    }
                    true
                }
                UserVerificationRequirement.DISCOURAGED -> false
                UserVerificationRequirement.PREFERRED, null -> peerSupportsUv
            }
        }

        internal suspend fun executeSession(
            session: HybridClientSession,
            options: RequestOptions,
            clientData: ByteArray,
            clientDataHash: ByteArray,
        ): AuthenticatorResponseWithUser<*> {
            val peerGetInfo = session.peerGetInfo
            val parsedExt = HybridClientExtensions.parseRequestExtensions(options)
            val largeBlobMode = HybridClientExtensions.selectLargeBlobMode(peerGetInfo)

            return when (options.type) {
                RequestOptionsType.REGISTER -> {
                    val reg = options.registerOptions
                    val rk = resolveResidentKey(reg.authenticatorSelection, peerGetInfo)
                    val uv = resolveUserVerification(reg.authenticatorSelection?.requireUserVerification, peerGetInfo)
                    val ctapExtensions = HybridClientExtensions.buildMakeCredentialExtensions(parsedExt, peerGetInfo)
                    val request = AuthenticatorMakeCredentialRequest(
                        clientDataHash = clientDataHash,
                        rp = reg.rp,
                        user = reg.user,
                        pubKeyCredParams = reg.parameters,
                        excludeList = reg.excludeList.orEmpty(),
                        extensions = ctapExtensions,
                        options = AuthenticatorMakeCredentialRequest.Companion.Options(
                            residentKey = rk,
                            userVerification = uv,
                        ),
                        attestationFormatsPreference = reg.attestationFormats.orEmpty(),
                    )
                    val rawResp = session.transact(byteArrayOf(request.commandByte) + request.encodeParameters())
                    val cbor = decodeCtapPayloadOrThrow(rawResp)
                    val result = AuthenticatorMakeCredentialResponse.decodeFromCbor(cbor)
                    val credentialId = AuthenticatorData.decode(result.authData).attestedCredentialData?.id
                        ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Missing attested credential ID")
                    val extOutputs = HybridClientExtensions.parseMakeCredentialOutputs(result, parsedExt, rk, largeBlobMode)
                    val transports = peerGetInfo.transports
                        ?.takeIf { it.isNotEmpty() }
                        ?.map { if (it == "cable") "hybrid" else it }
                        ?.toTypedArray()
                        ?: arrayOf("hybrid", "internal")
                    AuthenticatorResponseWithUser(
                        AuthenticatorAttestationResponse(
                            credentialId,
                            clientData,
                            AnyAttestationObject(result.authData, result.fmt, result.attStmt).encode(),
                            transports,
                        ),
                        reg.user,
                        extOutputs,
                    )
                }

                RequestOptionsType.SIGN -> {
                    val sign = options.signOptions
                    val uv = resolveUserVerification(sign.requireUserVerification, peerGetInfo)
                    val ctapExtensions = HybridClientExtensions.buildGetAssertionExtensions(parsedExt, peerGetInfo)
                    val request = AuthenticatorGetAssertionRequest(
                        rpId = sign.rpId,
                        clientDataHash = clientDataHash,
                        allowList = sign.allowList.orEmpty(),
                        extensions = ctapExtensions,
                        options = if (uv) AuthenticatorGetAssertionRequest.Companion.Options(userVerification = true) else null,
                    )
                    val rawResp = session.transact(byteArrayOf(request.commandByte) + request.encodeParameters())
                    val cbor = decodeCtapPayloadOrThrow(rawResp)
                    val result = AuthenticatorGetAssertionResponse.decodeFromCbor(cbor)
                    val credentialId = result.credential?.id
                        ?: sign.allowList?.singleOrNull()?.id
                        ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Missing credential ID in assertion response")

                    val ctap2LargeBlob = if (parsedExt.largeBlobRead &&
                        largeBlobMode == HybridClientExtensions.LargeBlobMode.CTAP2_KEY &&
                        result.largeBlobKey != null
                    ) {
                        try {
                            readLargeBlobViaCtap2(session, peerGetInfo, result.largeBlobKey)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            // Best-effort optional read: preserve the signed assertion even if the peer
                            // closes the tunnel or the blob array fails integrity/inflation checks.
                            null
                        }
                    } else {
                        null
                    }

                    val extOutputs = HybridClientExtensions.parseGetAssertionOutputs(result, parsedExt, ctap2LargeBlob)
                    AuthenticatorResponseWithUser(
                        AuthenticatorAssertionResponse(
                            credentialId,
                            clientData,
                            result.authData,
                            result.signature,
                            result.user?.id,
                        ),
                        result.user,
                        extOutputs,
                    )
                }
            }
        }

        private suspend fun readLargeBlobViaCtap2(
            session: HybridClientSession,
            peerGetInfo: AuthenticatorGetInfoResponse,
            largeBlobKey: ByteArray,
        ): ByteArray? {
            val maxMsgSize = (peerGetInfo.maxMsgSize ?: DEFAULT_MAX_MSG_SIZE).coerceAtLeast(128)
            val maxFragment = (maxMsgSize - LARGE_BLOB_READ_OVERHEAD).coerceAtLeast(64)
            val maxTotal = (peerGetInfo.maxSerializedLargeBlobArray ?: HybridClientExtensions.MAX_LARGE_BLOB_READ_SIZE)
                .coerceAtMost(HybridClientExtensions.MAX_LARGE_BLOB_READ_SIZE)
            val collected = ByteArrayOutputStream()
            var offset = 0

            while (offset < maxTotal) {
                val toRead = minOf(maxFragment, maxTotal - offset)
                val req = AuthenticatorLargeBlobsRequest(get = toRead, offset = offset)
                val raw = session.transact(byteArrayOf(req.commandByte) + req.encodeParameters())
                if (raw.isEmpty() || (raw[0].toInt() and 0xFF) != 0) {
                    return null
                }
                val cbor = runCatching { CBORObject.DecodeFromBytes(raw.copyOfRange(1, raw.size)) }.getOrNull()
                    ?: return null
                val chunk = AuthenticatorLargeBlobsResponse.decodeFromCbor(cbor).config ?: return null
                if (chunk.size > toRead) return null
                collected.write(chunk)
                offset += chunk.size
                if (chunk.size < toRead) break
            }

            return HybridClientExtensions.decryptLargeBlobArray(collected.toByteArray(), largeBlobKey)
        }

        internal fun decodeCtapPayloadOrThrow(data: ByteArray): CBORObject {
            if (data.isEmpty()) {
                throw RequestHandlingException(ErrorCode.DATA_ERR, "Empty CTAP response")
            }
            val status = data[0].toInt() and 0xFF
            if (status != 0) {
                throw RequestHandlingException(mapCtapStatusToErrorCode(status), "CTAP error 0x${status.toString(16)}")
            }
            if (data.size <= 1) {
                throw RequestHandlingException(ErrorCode.DATA_ERR, "Missing CTAP response payload")
            }
            return try {
                CBORObject.DecodeFromBytes(data.copyOfRange(1, data.size))
            } catch (e: Exception) {
                throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid CTAP CBOR payload")
            }
        }

        /** Maps CTAP2 status bytes to WebAuthn [ErrorCode] values using [CtapStatus] / GMS `chvp`. */
        internal fun mapCtapStatusToErrorCode(status: Int): ErrorCode {
            if (status == 0x41) return ErrorCode.NOT_ALLOWED_ERR // CTAP2_ERR_CROSS_DEVICE_FALLBACK
            return when (CtapStatus.fromByte(status.toByte())) {
                CtapStatus.CTAP2_ERR_CREDENTIAL_EXCLUDED -> ErrorCode.INVALID_STATE_ERR
                CtapStatus.CTAP1_ERR_TIMEOUT,
                CtapStatus.CTAP2_ERR_USER_ACTION_TIMEOUT,
                CtapStatus.CTAP2_ERR_ACTION_TIMEOUT -> ErrorCode.TIMEOUT_ERR
                CtapStatus.CTAP2_ERR_KEEPALIVE_CANCEL -> ErrorCode.ABORT_ERR
                CtapStatus.CTAP2_ERR_OPERATION_DENIED,
                CtapStatus.CTAP2_ERR_NO_CREDENTIALS,
                CtapStatus.CTAP2_ERR_NOT_ALLOWED,
                CtapStatus.CTAP2_ERR_INVALID_CREDENTIAL,
                CtapStatus.CTAP2_ERR_PIN_INVALID,
                CtapStatus.CTAP2_ERR_PIN_BLOCKED,
                CtapStatus.CTAP2_ERR_PIN_AUTH_INVALID,
                CtapStatus.CTAP2_ERR_PIN_NOT_SET,
                CtapStatus.CTAP2_ERR_PUAT_REQUIRED,
                CtapStatus.CTAP2_ERR_UP_REQUIRED,
                CtapStatus.CTAP2_ERR_UNAUTHORIZED_PERMISSION,
                CtapStatus.CTAP1_ERR_OTHER -> ErrorCode.NOT_ALLOWED_ERR
                CtapStatus.CTAP2_ERR_KEY_STORE_FULL,
                CtapStatus.CTAP2_ERR_LARGE_BLOB_STORAGE_FULL,
                CtapStatus.CTAP2_ERR_FP_DATABASE_FULL,
                CtapStatus.CTAP2_ERR_PIN_AUTH_BLOCKED,
                CtapStatus.CTAP2_ERR_PIN_POLICY_VIOLATION,
                CtapStatus.CTAP2_ERR_UV_BLOCKED,
                CtapStatus.CTAP2_ERR_UV_INVALID -> ErrorCode.CONSTRAINT_ERR
                CtapStatus.CTAP1_ERR_INVALID_COMMAND,
                CtapStatus.CTAP2_ERR_UNSUPPORTED_ALGORITHM,
                CtapStatus.CTAP2_ERR_UNSUPPORTED_OPTION,
                CtapStatus.CTAP2_ERR_INVALID_OPTION,
                CtapStatus.CTAP2_ERR_INVALID_SUBCOMMAND -> ErrorCode.NOT_SUPPORTED_ERR
                CtapStatus.CTAP1_ERR_INVALID_PARAMETER,
                CtapStatus.CTAP2_ERR_CBOR_UNEXPECTED_TYPE,
                CtapStatus.CTAP2_ERR_INVALID_CBOR,
                CtapStatus.CTAP2_ERR_MISSING_PARAMETER,
                CtapStatus.CTAP2_ERR_LIMIT_EXCEEDED,
                CtapStatus.CTAP2_ERR_REQUEST_TOO_LARGE,
                CtapStatus.CTAP2_ERR_INTEGRITY_FAILURE -> ErrorCode.DATA_ERR
                else -> ErrorCode.UNKNOWN_ERR
            }
        }
    }
}
