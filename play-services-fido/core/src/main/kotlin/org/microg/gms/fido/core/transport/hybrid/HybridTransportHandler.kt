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
            return hybridClientController.connectClientTunnel(eid, qrSecret) { session ->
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
            val peerSupportsRk = peerGetInfo.options?.residentKey != false
            val requirement = selection?.residentKeyRequirement
            return when {
                selection?.requireResidentKey == true || requirement == ResidentKeyRequirement.RESIDENT_KEY_REQUIRED -> {
                    if (!peerSupportsRk) {
                        throw RequestHandlingException(ErrorCode.CONSTRAINT_ERR, "Authenticator does not support resident keys")
                    }
                    true
                }
                requirement == ResidentKeyRequirement.RESIDENT_KEY_DISCOURAGED -> false
                else -> peerSupportsRk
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
                        readLargeBlobViaCtap2(session, peerGetInfo, result.largeBlobKey)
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

        /** Maps CTAP2 status bytes to WebAuthn [ErrorCode] values (matching GMS `chtc` / Chromium). */
        internal fun mapCtapStatusToErrorCode(status: Int): ErrorCode = when (status) {
            0x19 -> ErrorCode.INVALID_STATE_ERR // CTAP2_ERR_CREDENTIAL_EXCLUDED
            0x22 -> ErrorCode.TIMEOUT_ERR       // CTAP2_ERR_USER_ACTION_TIMEOUT
            0x27,                               // CTAP2_ERR_OPERATION_DENIED
            0x2E,                               // CTAP2_ERR_NO_CREDENTIALS
            0x31,                               // CTAP2_ERR_PIN_INVALID
            0x33,                               // CTAP2_ERR_PIN_AUTH_INVALID
            0x36,                               // CTAP2_ERR_PIN_REQUIRED
            0x3A,                               // CTAP2_ERR_KEEPALIVE_CANCEL
            0x3C,                               // CTAP2_ERR_UV_BLOCKED
            0x3F -> ErrorCode.NOT_ALLOWED_ERR   // CTAP2_ERR_UV_INVALID
            0x17,                               // CTAP2_ERR_KEY_STORE_FULL
            0x18 -> ErrorCode.CONSTRAINT_ERR    // CTAP2_ERR_LARGE_BLOB_STORAGE_FULL
            0x26,                               // CTAP2_ERR_UNSUPPORTED_ALGORITHM
            0x2B,                               // CTAP2_ERR_UNSUPPORTED_OPTION
            0x2C,                               // CTAP2_ERR_INVALID_OPTION
            0x2F -> ErrorCode.NOT_SUPPORTED_ERR // CTAP2_ERR_USER_ACTION_PENDING / unsupported
            0x01, 0x02, 0x11, 0x12, 0x14, 0x16 -> ErrorCode.DATA_ERR
            else -> ErrorCode.UNKNOWN_ERR
        }
    }
}
