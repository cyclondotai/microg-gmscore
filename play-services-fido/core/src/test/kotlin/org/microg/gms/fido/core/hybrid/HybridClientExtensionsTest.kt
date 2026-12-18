/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.hybrid

import com.google.android.gms.fido.common.Transport
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensions
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAssertionResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAttestationResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorSelectionCriteria
import com.google.android.gms.fido.fido2.api.common.ErrorCode
import com.google.android.gms.fido.fido2.api.common.PrfExtension
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialDescriptor
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialParameters
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialRequestOptions
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialRpEntity
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialUserEntity
import com.google.android.gms.fido.fido2.api.common.ResidentKeyRequirement
import com.google.android.gms.fido.fido2.api.common.UserVerificationRequirement
import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.fido.core.Base64Url
import org.microg.gms.fido.core.ClientExtensionOutputs
import org.microg.gms.fido.core.RequestHandlingException
import org.microg.gms.fido.core.WebAuthnJson
import org.microg.gms.fido.core.hybrid.controller.HybridClientSession
import org.microg.gms.fido.core.hybrid.model.QrCodeData
import org.microg.gms.fido.core.protocol.AnyAttestationObject
import org.microg.gms.fido.core.protocol.decodeAsPublicKeyCredentialDescriptor
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorLargeBlobsResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorMakeCredentialResponse
import org.microg.gms.fido.core.protocol.msgs.Ctap2CommandCode
import org.microg.gms.fido.core.transport.hybrid.HybridTransportHandler
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class HybridClientExtensionsTest {

    private val clientData = """{"type":"webauthn.get","challenge":"AQID","origin":"https://appleid.apple.com"}""".toByteArray()
    private val clientDataHash = MessageDigest.getInstance("SHA-256").digest(clientData)
    private val aaguid = ByteArray(16) { 0x11 }
    private val sampleAuthData = ByteArray(37) { 0x22 }
    private val sampleSig = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02)

    private fun fakeSession(
        getInfo: AuthenticatorGetInfoResponse,
        handler: (ByteArray) -> ByteArray,
    ): HybridClientSession = object : HybridClientSession {
        override val peerGetInfo: AuthenticatorGetInfoResponse = getInfo
        override suspend fun transact(ctapCommand: ByteArray): ByteArray = handler(ctapCommand)
        override fun sendShutdown() = Unit
    }

    @Test fun appleSignInWithIphoneInlineLargeBlobAndPrfEndToEnd() = runBlocking {
        val rawPrfInput = "apple-prf-salt".toByteArray()
        val expectedHashedPrf = HybridClientExtensions.hashPrfInput(rawPrfInput)
        val prfOutput = ByteArray(32) { (it + 0x50).toByte() }
        val appleBlob = """{"com.apple.gs.passkey.sharingkey":"abc","com.apple.gs.passkey.mid":"mid-1"}""".toByteArray()
        val compressedBlob = HybridClientExtensions.rawDeflate(appleBlob)
        val credId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val userId = byteArrayOf(9, 10, 11, 12)

        val requestJson = JSONObject().apply {
            put("challenge", Base64Url.encode(byteArrayOf(1, 2, 3)))
            put("rpId", "apple.com")
            put("userVerification", "preferred")
            put("extensions", JSONObject().apply {
                put("largeBlob", JSONObject().put("read", true))
                put("prf", JSONObject().put("eval", JSONObject().put("first", Base64Url.encode(rawPrfInput))))
            })
        }.toString()

        val options = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("apple.com")
            .setRequireUserVerification(UserVerificationRequirement.PREFERRED)
            .setRequestJson(requestJson)
            .build()

        val iosGetInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_0", "FIDO_2_1"),
            extensions = listOf("largeBlob", "prf"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true, userVerification = true),
            transports = listOf("internal", "hybrid"),
        )

        var capturedRequest: AuthenticatorGetAssertionRequest? = null
        val session = fakeSession(iosGetInfo) { cmd ->
            assertEquals(Ctap2CommandCode.AuthenticatorGetAssertion.byte, cmd[0])
            val decoded = AuthenticatorGetAssertionRequest.decodeFromCbor(CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size)))
            capturedRequest = decoded

            val unsigned = CBORObject.NewMap().apply {
                set("largeBlob", CBORObject.NewMap().apply {
                    set("blob", CBORObject.FromObject(compressedBlob))
                    set("originalSize", CBORObject.FromObject(appleBlob.size))
                })
                set("prf", CBORObject.NewMap().apply {
                    set("results", CBORObject.NewMap().apply {
                        set("first", CBORObject.FromObject(prfOutput))
                    })
                })
            }
            val resp = AuthenticatorGetAssertionResponse(
                credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                authData = sampleAuthData,
                signature = sampleSig,
                user = PublicKeyCredentialUserEntity(userId, "user", null, "User"),
                numberOfCredentials = null,
                unsignedExtensionOutputs = unsigned,
            )
            byteArrayOf(0x00) + resp.encodePayload()
        }

        val result = HybridTransportHandler.executeSession(session, options, clientData, clientDataHash)
        val req = requireNotNull(capturedRequest)
        assertEquals("apple.com", req.rpId)
        assertEquals(true, req.options?.userVerification)
        assertEquals(true, req.extensions["largeBlob"]?.get("read")?.AsBoolean())
        assertArrayEquals(expectedHashedPrf, req.extensions["prf"]?.get("eval")?.get("first")?.GetByteString())

        val assertion = result.response as AuthenticatorAssertionResponse
        assertArrayEquals(credId, assertion.keyHandle)
        assertArrayEquals(appleBlob, result.clientExtensionOutputs?.largeBlobRead)
        assertArrayEquals(prfOutput, result.clientExtensionOutputs?.prf?.first)

        val json = JSONObject(
            WebAuthnJson.encode(
                id = Base64Url.encode(credId),
                rawId = credId,
                response = assertion,
                authenticatorAttachment = "cross-platform",
                extensions = result.clientExtensionOutputs,
            )
        )
        assertEquals("public-key", json.getString("type"))
        assertEquals("cross-platform", json.getString("authenticatorAttachment"))
        val extResults = json.getJSONObject("clientExtensionResults")
        val decodedBlob = Base64Url.decode(extResults.getJSONObject("largeBlob").getString("blob"))
        assertArrayEquals(appleBlob, decodedBlob)
        assertArrayEquals(
            prfOutput,
            Base64Url.decode(extResults.getJSONObject("prf").getJSONObject("results").getString("first")),
        )
    }

    @Test fun inlineLargeBlobWriteCompressesAndReturnsWrittenFlag() = runBlocking {
        val toWrite = "hello-large-blob-payload-0123456789".toByteArray()
        val requestJson = JSONObject().apply {
            put("challenge", Base64Url.encode(byteArrayOf(4, 5, 6)))
            put("rpId", "example.com")
            put("extensions", JSONObject().put("largeBlob", JSONObject().put("write", Base64Url.encode(toWrite))))
        }.toString()
        val credId = byteArrayOf(0x0A, 0x0B, 0x0C)
        val options = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(4, 5, 6))
            .setRpId("example.com")
            .setAllowList(listOf(PublicKeyCredentialDescriptor("public-key", credId, null)))
            .setRequestJson(requestJson)
            .build()

        val peerInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("largeBlob"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(userVerification = true),
        )
        var capturedWrite: ByteArray? = null
        var capturedOrigSize: Int? = null
        val session = fakeSession(peerInfo) { cmd ->
            val req = AuthenticatorGetAssertionRequest.decodeFromCbor(CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size)))
            capturedWrite = req.extensions["largeBlob"]?.get("write")?.GetByteString()
            capturedOrigSize = req.extensions["largeBlob"]?.get("originalSize")?.AsInt32Value()
            // Omit credential descriptor (key 0x01) — valid in CTAP2 when allowList.size == 1.
            val unsigned = CBORObject.NewMap().apply {
                set("largeBlob", CBORObject.NewMap().apply { set("written", CBORObject.True) })
            }
            val resp = AuthenticatorGetAssertionResponse(
                credential = null,
                authData = sampleAuthData,
                signature = sampleSig,
                user = null,
                numberOfCredentials = null,
                unsignedExtensionOutputs = unsigned,
            )
            byteArrayOf(0x00) + resp.encodePayload()
        }

        val result = HybridTransportHandler.executeSession(session, options, clientData, clientDataHash)
        assertEquals(toWrite.size, capturedOrigSize)
        assertArrayEquals(toWrite, HybridClientExtensions.rawInflate(requireNotNull(capturedWrite), toWrite.size))
        assertArrayEquals(credId, (result.response as AuthenticatorAssertionResponse).keyHandle)
        assertEquals(true, result.clientExtensionOutputs?.largeBlobWritten)
    }

    @Test fun ctap2LargeBlobKeyFallbackReadsChunkedArrayAndDecrypts() = runBlocking {
        val secretBlob = "decrypted-via-ctap2-largeBlobKey-0x0c-command".toByteArray()
        val largeBlobKey = ByteArray(32) { (it + 1).toByte() }
        val wrongKey = ByteArray(32) { (it + 99).toByte() }
        val serializedArray = buildEncryptedLargeBlobArray(
            listOf(
                wrongKey to "decoy".toByteArray(),
                largeBlobKey to secretBlob,
            )
        )

        val requestJson = JSONObject().apply {
            put("challenge", Base64Url.encode(byteArrayOf(1, 2)))
            put("rpId", "example.org")
            put("extensions", JSONObject().put("largeBlob", JSONObject().put("read", true)))
        }.toString()
        val credId = byteArrayOf(0x31, 0x32, 0x33)
        val options = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2))
            .setRpId("example.org")
            .setRequestJson(requestJson)
            .build()

        // Small maxMsgSize=128 forces multiple 64-byte authenticatorLargeBlobs (0x0C) reads.
        val peerInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("largeBlobKey"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(largeBlobs = true, userVerification = true),
            maxMsgSize = 128,
            maxSerializedLargeBlobArray = 4096,
        )

        val commandsSeen = ArrayList<Byte>()
        val offsetsSeen = ArrayList<Int>()
        val session = fakeSession(peerInfo) { cmd ->
            commandsSeen += cmd[0]
            when (cmd[0]) {
                Ctap2CommandCode.AuthenticatorGetAssertion.byte -> {
                    val req = AuthenticatorGetAssertionRequest.decodeFromCbor(CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size)))
                    assertEquals(true, req.extensions["largeBlobKey"]?.AsBoolean())
                    assertNull(req.extensions["largeBlob"])
                    val resp = AuthenticatorGetAssertionResponse(
                        credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                        authData = sampleAuthData,
                        signature = sampleSig,
                        user = null,
                        numberOfCredentials = null,
                        largeBlobKey = largeBlobKey,
                    )
                    byteArrayOf(0x00) + resp.encodePayload()
                }
                Ctap2CommandCode.AuthenticatorLargeBlobs.byte -> {
                    val map = CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size))
                    val getLen = map[1].AsInt32Value()
                    val offset = map[3].AsInt32Value()
                    offsetsSeen += offset
                    val end = minOf(serializedArray.size, offset + getLen)
                    val slice = if (offset >= serializedArray.size) ByteArray(0) else serializedArray.copyOfRange(offset, end)
                    byteArrayOf(0x00) + AuthenticatorLargeBlobsResponse(slice).encodePayload()
                }
                else -> error("Unexpected command: ${cmd[0]}")
            }
        }

        val result = HybridTransportHandler.executeSession(session, options, clientData, clientDataHash)
        assertTrue(commandsSeen.size >= 3)
        assertEquals(Ctap2CommandCode.AuthenticatorGetAssertion.byte, commandsSeen[0])
        assertEquals(Ctap2CommandCode.AuthenticatorLargeBlobs.byte, commandsSeen[1])
        assertEquals(0, offsetsSeen[0])
        assertTrue(offsetsSeen[1] > 0)
        assertArrayEquals(secretBlob, result.clientExtensionOutputs?.largeBlobRead)
    }

    @Test fun makeCredentialNegotiatesLargeBlobAndPrfAndSerializesWebAuthnJson() = runBlocking {
        val rawFirst = "create-salt-1".toByteArray()
        val prfOutFirst = ByteArray(32) { 0x61 }
        val prfOutSecond = ByteArray(32) { 0x62 }
        val requestJson = JSONObject().apply {
            put("extensions", JSONObject().apply {
                put("largeBlob", JSONObject().put("support", "required"))
                put("prf", JSONObject().put("eval", JSONObject().put("first", Base64Url.encode(rawFirst))))
            })
        }.toString()

        val options = PublicKeyCredentialCreationOptions.Builder()
            .setRp(PublicKeyCredentialRpEntity("example.com", "Example", null))
            .setUser(PublicKeyCredentialUserEntity(byteArrayOf(1, 2, 3), "alice", null, "Alice"))
            .setChallenge(byteArrayOf(9, 8, 7))
            .setParameters(listOf(PublicKeyCredentialParameters("public-key", -7)))
            .setAuthenticatorSelection(
                AuthenticatorSelectionCriteria.Builder()
                    .setResidentKeyRequirement(ResidentKeyRequirement.RESIDENT_KEY_PREFERRED)
                    .build()
            )
            .setRequestJson(requestJson)
            .build()

        val peerInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("largeBlob", "prf"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true, userVerification = true),
            transports = listOf("cable", "internal"),
        )

        val credId = byteArrayOf(0x55, 0x56, 0x57, 0x58)
        val p256X = ByteArray(32) { (it + 10).toByte() }
        val p256Y = ByteArray(32) { (it + 50).toByte() }
        val authData = buildAttestedAuthData(credId, p256CoseKey(p256X, p256Y))

        val session = fakeSession(peerInfo) { cmd ->
            assertEquals(Ctap2CommandCode.AuthenticatorMakeCredential.byte, cmd[0])
            val reqCbor = CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size))
            val extensions = reqCbor[6]
            val reqOptions = reqCbor[7]
            assertEquals("required", extensions["largeBlob"]?.get("support")?.AsString())
            assertArrayEquals(
                HybridClientExtensions.hashPrfInput(rawFirst),
                extensions["prf"]?.get("eval")?.get("first")?.GetByteString(),
            )
            assertEquals(true, reqOptions?.get("rk")?.AsBoolean())
            assertEquals(true, reqOptions?.get("uv")?.AsBoolean())

            val unsigned = CBORObject.NewMap().apply {
                set("largeBlob", CBORObject.NewMap().apply { set("supported", CBORObject.True) })
                set("prf", CBORObject.NewMap().apply {
                    set("enabled", CBORObject.True)
                    set("results", CBORObject.NewMap().apply {
                        set("first", CBORObject.FromObject(prfOutFirst))
                        set("second", CBORObject.FromObject(prfOutSecond))
                    })
                })
            }
            val resp = AuthenticatorMakeCredentialResponse(authData, "none", CBORObject.NewMap(), unsigned)
            byteArrayOf(0x00) + resp.encodePayload()
        }

        val result = HybridTransportHandler.executeSession(session, options, clientData, clientDataHash)
        val att = result.response as AuthenticatorAttestationResponse
        assertArrayEquals(credId, att.keyHandle)
        assertEquals(true, result.clientExtensionOutputs?.largeBlobSupported)
        assertEquals(true, result.clientExtensionOutputs?.prf?.isEnabled)
        assertArrayEquals(prfOutFirst, result.clientExtensionOutputs?.prf?.first)
        assertArrayEquals(prfOutSecond, result.clientExtensionOutputs?.prf?.second)

        val json = JSONObject(
            WebAuthnJson.encode(
                id = Base64Url.encode(credId),
                rawId = credId,
                response = att,
                authenticatorAttachment = "cross-platform",
                extensions = result.clientExtensionOutputs,
            )
        )
        val respJson = json.getJSONObject("response")
        assertEquals(-7L, respJson.getLong("publicKeyAlgorithm"))
        val spki = Base64Url.decode(respJson.getString("publicKey"))
        assertEquals(91, spki.size)
        assertArrayEquals(p256X, spki.copyOfRange(27, 59))
        assertArrayEquals(p256Y, spki.copyOfRange(59, 91))
        assertEquals("hybrid", respJson.getJSONArray("transports").getString(0))

        val extJson = json.getJSONObject("clientExtensionResults")
        assertTrue(extJson.getJSONObject("credProps").getBoolean("rk"))
        assertTrue(extJson.getJSONObject("largeBlob").getBoolean("supported"))
        assertTrue(extJson.getJSONObject("prf").getBoolean("enabled"))
        assertArrayEquals(prfOutFirst, Base64Url.decode(extJson.getJSONObject("prf").getJSONObject("results").getString("first")))
        assertArrayEquals(prfOutSecond, Base64Url.decode(extJson.getJSONObject("prf").getJSONObject("results").getString("second")))
    }

    @Test fun largeBlobRequiredFailsWhenPeerDoesNotSupportLargeBlobAndPreferredReportsFalse() = runBlocking {
        val noLbInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_0"),
            extensions = emptyList(),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true, userVerification = true),
        )
        val requiredParsed = HybridClientExtensions.parseRequestExtensions(
            """{"extensions":{"largeBlob":{"support":"required"}}}""",
            null,
        )
        val ex = assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.buildMakeCredentialExtensions(requiredParsed, noLbInfo)
        }
        assertEquals(ErrorCode.NOT_SUPPORTED_ERR, ex.errorCode)

        val preferredParsed = HybridClientExtensions.parseRequestExtensions(
            """{"extensions":{"largeBlob":{"support":"preferred"}}}""",
            null,
        )
        assertTrue(HybridClientExtensions.buildMakeCredentialExtensions(preferredParsed, noLbInfo).isEmpty())
        val dummyResp = AuthenticatorMakeCredentialResponse(sampleAuthData, "none", CBORObject.NewMap())
        val outputs = HybridClientExtensions.parseMakeCredentialOutputs(
            dummyResp,
            preferredParsed,
            residentKeyUsed = true,
            largeBlobMode = HybridClientExtensions.LargeBlobMode.NONE,
        )
        assertEquals(false, outputs.largeBlobSupported)
    }

    @Test fun preHashedLegacyPrfAndEvalByCredentialAreNotDoubleHashed() {
        val preHashedFirst = ByteArray(32) { 0x1A }
        val preHashedSecond = ByteArray(32) { 0x2B }
        val credId = byteArrayOf(0x41, 0x42, 0x43)
        val legacyPrf = PrfExtension(arrayOf(null, preHashedFirst, credId, preHashedFirst + preHashedSecond))
        val parsed = HybridClientExtensions.parseRequestExtensions(null, legacyPrf)

        val peerInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("prf"),
            aaguid = aaguid,
        )
        val ctapExt = HybridClientExtensions.buildGetAssertionExtensions(parsed, peerInfo)
        val prfMap = requireNotNull(ctapExt["prf"])
        assertArrayEquals(preHashedFirst, prfMap["eval"]["first"].GetByteString())
        val byCredEntry = prfMap["evalByCredential"][CBORObject.FromObject(credId)]
        assertArrayEquals(preHashedFirst, byCredEntry["first"].GetByteString())
        assertArrayEquals(preHashedSecond, byCredEntry["second"].GetByteString())
    }

    @Test fun rawInflateRejectsOversizeCorruptAndMismatchedStreams() {
        val original = "some-secret-blob".toByteArray()
        val deflated = HybridClientExtensions.rawDeflate(original)
        assertArrayEquals(original, HybridClientExtensions.rawInflate(deflated, original.size))

        // Declared size smaller than actual output (decompression bomb defense).
        assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.rawInflate(deflated, original.size - 1)
        }
        // Declared size larger than actual output.
        assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.rawInflate(deflated, original.size + 1)
        }
        // Exceeds 1 MiB cap.
        assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.rawInflate(deflated, HybridClientExtensions.MAX_LARGE_BLOB_READ_SIZE + 1)
        }
        // Trailing unread bytes.
        assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.rawInflate(deflated + byteArrayOf(0x00), original.size)
        }
        // Corrupt stream.
        assertThrows(RequestHandlingException::class.java) {
            HybridClientExtensions.rawInflate(byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte()), 10)
        }
    }

    @Test fun ctapStatusCodesMapToProperWebAuthnErrorCodes() {
        assertEquals(ErrorCode.INVALID_STATE_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x19))
        assertEquals(ErrorCode.TIMEOUT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x05))
        assertEquals(ErrorCode.TIMEOUT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x2F))
        assertEquals(ErrorCode.TIMEOUT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x3A))
        assertEquals(ErrorCode.ABORT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x2D))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x22))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x27))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x2E))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x30))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x32))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x41))
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x7F))
        assertEquals(ErrorCode.CONSTRAINT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x18))
        assertEquals(ErrorCode.CONSTRAINT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x28))
        assertEquals(ErrorCode.CONSTRAINT_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x34))
        assertEquals(ErrorCode.NOT_SUPPORTED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x26))
        assertEquals(ErrorCode.NOT_SUPPORTED_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x2B))
        assertEquals(ErrorCode.DATA_ERR, HybridTransportHandler.mapCtapStatusToErrorCode(0x12))
    }

    @Test fun evalByCredentialDepth5EncodesAndTransactsThroughExecuteSession() = runBlocking {
        val credId = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val rawFirst = "cred-salt-1".toByteArray()
        val rawSecond = "cred-salt-2".toByteArray()
        val prfOut1 = ByteArray(32) { 0x41 }
        val prfOut2 = ByteArray(32) { 0x42 }
        val requestJson = JSONObject().apply {
            put("extensions", JSONObject().apply {
                put("prf", JSONObject().apply {
                    put("evalByCredential", JSONObject().apply {
                        put(Base64Url.encode(credId), JSONObject().apply {
                            put("first", Base64Url.encode(rawFirst))
                            put("second", Base64Url.encode(rawSecond))
                        })
                    })
                })
            })
        }.toString()
        val options = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("example.com")
            .setAllowList(listOf(PublicKeyCredentialDescriptor("public-key", credId, null)))
            .setRequestJson(requestJson)
            .build()
        val peerInfo = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("prf"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(userVerification = true),
        )
        var receivedPrfFirst: ByteArray? = null
        var receivedPrfSecond: ByteArray? = null
        val session = fakeSession(peerInfo) { cmd ->
            assertEquals(Ctap2CommandCode.AuthenticatorGetAssertion.byte, cmd[0])
            val reqCbor = CBORObject.DecodeFromBytes(cmd.copyOfRange(1, cmd.size))
            val byCred = reqCbor[4]["prf"]["evalByCredential"]
            val entry = byCred[CBORObject.FromObject(credId)]
            receivedPrfFirst = entry["first"].GetByteString()
            receivedPrfSecond = entry["second"].GetByteString()
            val unsigned = CBORObject.NewMap().apply {
                set("prf", CBORObject.NewMap().apply {
                    set("results", CBORObject.NewMap().apply {
                        set("first", CBORObject.FromObject(prfOut1))
                        set("second", CBORObject.FromObject(prfOut2))
                    })
                })
            }
            val resp = AuthenticatorGetAssertionResponse(
                credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                authData = sampleAuthData,
                signature = sampleSig,
                user = null,
                numberOfCredentials = null,
                unsignedExtensionOutputs = unsigned,
            )
            byteArrayOf(0x00) + resp.encodePayload()
        }

        val result = HybridTransportHandler.executeSession(session, options, clientData, clientDataHash)
        assertArrayEquals(HybridClientExtensions.hashPrfInput(rawFirst), receivedPrfFirst)
        assertArrayEquals(HybridClientExtensions.hashPrfInput(rawSecond), receivedPrfSecond)
        assertArrayEquals(prfOut1, result.clientExtensionOutputs?.prf?.first)
        assertArrayEquals(prfOut2, result.clientExtensionOutputs?.prf?.second)
    }

    @Test fun omittedResidentKeyDefaultsFalseEvenWhenPeerSupportsRk() {
        val peerSupportsRk = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true),
        )
        assertFalse(HybridTransportHandler.resolveResidentKey(null, peerSupportsRk))
        assertFalse(HybridTransportHandler.resolveResidentKey(AuthenticatorSelectionCriteria.Builder().build(), peerSupportsRk))
        assertTrue(
            HybridTransportHandler.resolveResidentKey(
                AuthenticatorSelectionCriteria.Builder().setRequireResidentKey(true).build(),
                peerSupportsRk,
            )
        )
        assertTrue(
            HybridTransportHandler.resolveResidentKey(
                AuthenticatorSelectionCriteria.Builder()
                    .setResidentKeyRequirement(ResidentKeyRequirement.RESIDENT_KEY_PREFERRED)
                    .build(),
                peerSupportsRk,
            )
        )
        assertFalse(
            HybridTransportHandler.resolveResidentKey(
                AuthenticatorSelectionCriteria.Builder()
                    .setResidentKeyRequirement(ResidentKeyRequirement.RESIDENT_KEY_DISCOURAGED)
                    .setRequireResidentKey(true)
                    .build(),
                peerSupportsRk,
            )
        )
    }

    @Test fun optionalLargeBlobReadFailureAndTunnelClosePreserveSignedAssertionAndEchoEmptyLargeBlob() = runBlocking {
        val credId = byteArrayOf(0x71, 0x72, 0x73, 0x74)
        val readJson = JSONObject().put("extensions", JSONObject().put("largeBlob", JSONObject().put("read", true))).toString()
        val options = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("apple.com")
            .setAllowList(listOf(PublicKeyCredentialDescriptor("public-key", credId, null)))
            .setRequestJson(readJson)
            .build()

        // Case 1: Inline largeBlob returns corrupt DEFLATE stream -> assertion still succeeds, largeBlob: {}.
        val inlinePeer = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("largeBlob"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(userVerification = true),
        )
        val corruptSession = fakeSession(inlinePeer) {
            val unsigned = CBORObject.NewMap().apply {
                set("largeBlob", CBORObject.NewMap().apply {
                    set("blob", CBORObject.FromObject(byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte())))
                    set("originalSize", CBORObject.FromObject(64))
                })
            }
            byteArrayOf(0x00) + AuthenticatorGetAssertionResponse(
                credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                authData = sampleAuthData,
                signature = sampleSig,
                user = null,
                numberOfCredentials = null,
                unsignedExtensionOutputs = unsigned,
            ).encodePayload()
        }
        val corruptRes = HybridTransportHandler.executeSession(corruptSession, options, clientData, clientDataHash)
        assertNull(corruptRes.clientExtensionOutputs?.largeBlobRead)
        assertTrue(corruptRes.clientExtensionOutputs?.largeBlobReadRequested == true)
        val corruptJson = JSONObject(
            WebAuthnJson.encode(Base64Url.encode(credId), credId, corruptRes.response, "cross-platform", corruptRes.clientExtensionOutputs)
        )
        val lbObj = corruptJson.getJSONObject("clientExtensionResults").getJSONObject("largeBlob")
        assertFalse(lbObj.has("blob"))

        // Case 2: CTAP2 largeBlobKey fallback where peer closes tunnel right after assertion -> assertion preserved.
        val ctap2Peer = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_1"),
            extensions = listOf("largeBlobKey"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(largeBlobs = true, userVerification = true),
        )
        val closeAfterAssertionSession = fakeSession(ctap2Peer) { cmd ->
            if (cmd[0] == Ctap2CommandCode.AuthenticatorGetAssertion.byte) {
                byteArrayOf(0x00) + AuthenticatorGetAssertionResponse(
                    credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                    authData = sampleAuthData,
                    signature = sampleSig,
                    user = null,
                    numberOfCredentials = null,
                    largeBlobKey = ByteArray(32) { 0x22 },
                ).encodePayload()
            } else {
                throw RequestHandlingException(ErrorCode.UNKNOWN_ERR, "Tunnel closed after assertion")
            }
        }
        val closedRes = HybridTransportHandler.executeSession(closeAfterAssertionSession, options, clientData, clientDataHash)
        assertNull(closedRes.clientExtensionOutputs?.largeBlobRead)
        assertTrue(closedRes.clientExtensionOutputs?.largeBlobReadRequested == true)

        // Case 3: Inline largeBlob write answered with empty map {} -> written=false.
        val writeJson = JSONObject().put("extensions", JSONObject().put("largeBlob", JSONObject().put("write", Base64Url.encode("hi".toByteArray())))).toString()
        val writeOpts = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("apple.com")
            .setAllowList(listOf(PublicKeyCredentialDescriptor("public-key", credId, null)))
            .setRequestJson(writeJson)
            .build()
        val emptyWriteSession = fakeSession(inlinePeer) {
            val unsigned = CBORObject.NewMap().apply { set("largeBlob", CBORObject.NewMap()) }
            byteArrayOf(0x00) + AuthenticatorGetAssertionResponse(
                credential = PublicKeyCredentialDescriptor("public-key", credId, null),
                authData = sampleAuthData,
                signature = sampleSig,
                user = null,
                numberOfCredentials = null,
                unsignedExtensionOutputs = unsigned,
            ).encodePayload()
        }
        val writeRes = HybridTransportHandler.executeSession(emptyWriteSession, writeOpts, clientData, clientDataHash)
        assertEquals(false, writeRes.clientExtensionOutputs?.largeBlobWritten)
    }

    @Test fun qrCodePayloadIncludesOptionalFlowHint() {
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pub = kpg.generateKeyPair().public as ECPublicKey
        val secret = ByteArray(16) { (it + 1).toByte() }

        val gaParsed = QrCodeData.parse(QrCodeData.buildQrCborPayload(pub, secret, "ga"))
        assertNotNull(gaParsed)
        assertEquals("ga", gaParsed!!.flowIdentifier)

        val mcParsed = QrCodeData.parse(QrCodeData.buildQrCborPayload(pub, secret, "mc"))
        assertNotNull(mcParsed)
        assertEquals("mc", mcParsed!!.flowIdentifier)
    }

    @Test fun webAuthnJsonHandlesEd25519AndOmitsPublicKeyForRsa() {
        val credId = byteArrayOf(1, 2, 3, 4)
        val edPub = ByteArray(32) { (it + 3).toByte() }
        val edCose = CBORObject.NewMap().apply {
            set(1, CBORObject.FromObject(1))  // OKP
            set(3, CBORObject.FromObject(-8)) // EdDSA
            set(-1, CBORObject.FromObject(6)) // Ed25519
            set(-2, CBORObject.FromObject(edPub))
        }
        val edAtt = AuthenticatorAttestationResponse(
            credId,
            clientData,
            AnyAttestationObject(buildAttestedAuthData(credId, edCose), "none", CBORObject.NewMap()).encode(),
            arrayOf("hybrid"),
        )
        val edJson = JSONObject(WebAuthnJson.encode(Base64Url.encode(credId), credId, edAtt, "cross-platform", ClientExtensionOutputs(credPropsRk = true)))
        assertEquals(-8L, edJson.getJSONObject("response").getLong("publicKeyAlgorithm"))
        val edSpki = Base64Url.decode(edJson.getJSONObject("response").getString("publicKey"))
        assertEquals(44, edSpki.size)
        assertArrayEquals(edPub, edSpki.copyOfRange(12, 44))

        val rsaCose = CBORObject.NewMap().apply {
            set(1, CBORObject.FromObject(3))    // RSA
            set(3, CBORObject.FromObject(-257)) // RS256
            set(-1, CBORObject.FromObject(ByteArray(256) { 0x11 }))
            set(-2, CBORObject.FromObject(byteArrayOf(0x01, 0x00, 0x01)))
        }
        val rsaAtt = AuthenticatorAttestationResponse(
            credId,
            clientData,
            AnyAttestationObject(buildAttestedAuthData(credId, rsaCose), "none", CBORObject.NewMap()).encode(),
            arrayOf("usb"),
        )
        val rsaJson = JSONObject(WebAuthnJson.encode(Base64Url.encode(credId), credId, rsaAtt, "cross-platform", null))
        assertEquals(-257L, rsaJson.getJSONObject("response").getLong("publicKeyAlgorithm"))
        assertFalse(rsaJson.getJSONObject("response").has("publicKey"))
    }

    @Test
    fun getInfoCborDecodesVersionsExtensionsTransportsAndPinProtocols() {
        val original = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_0", "FIDO_2_1"),
            extensions = listOf("largeBlob", "prf", "credProtect"),
            aaguid = aaguid,
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true, userVerification = true, largeBlobs = true),
            pinUvAuthProtocols = listOf(2, 1),
            transports = listOf("internal", "hybrid"),
        )
        val decoded = AuthenticatorGetInfoResponse.decodeFromCbor(CBORObject.DecodeFromBytes(original.encodePayload()))
        assertEquals(listOf("FIDO_2_0", "FIDO_2_1"), decoded.versions)
        assertEquals(listOf("largeBlob", "prf", "credProtect"), decoded.extensions)
        assertEquals(listOf(2, 1), decoded.pinUvAuthProtocols)
        assertEquals(listOf("internal", "hybrid"), decoded.transports)

        val descriptorCbor = CBORObject.NewMap().apply {
            set("type", CBORObject.FromObject("public-key"))
            set("id", CBORObject.FromObject(byteArrayOf(1, 2, 3)))
            set("transports", CBORObject.NewArray().Add("hybrid").Add("smart-card").Add("internal"))
        }
        val descriptor = descriptorCbor.decodeAsPublicKeyCredentialDescriptor()
        assertEquals(listOf(Transport.HYBRID, Transport.INTERNAL), descriptor.transports)
    }

    private fun p256CoseKey(x: ByteArray, y: ByteArray): CBORObject = CBORObject.NewMap().apply {
        set(1, CBORObject.FromObject(2))
        set(3, CBORObject.FromObject(-7))
        set(-1, CBORObject.FromObject(1))
        set(-2, CBORObject.FromObject(x))
        set(-3, CBORObject.FromObject(y))
    }

    private fun buildAttestedAuthData(credId: ByteArray, coseKey: CBORObject): ByteArray {
        val coseBytes = coseKey.EncodeToBytes()
        val buf = ByteBuffer.allocate(32 + 1 + 4 + 16 + 2 + credId.size + coseBytes.size)
        buf.put(ByteArray(32) { 0x01 }) // rpIdHash
        buf.put(0x45.toByte()) // UP | UV | AT
        buf.putInt(1) // signCount
        buf.put(aaguid)
        buf.putShort(credId.size.toShort())
        buf.put(credId)
        buf.put(coseBytes)
        return buf.array()
    }

    private fun buildEncryptedLargeBlobArray(entries: List<Pair<ByteArray, ByteArray>>): ByteArray {
        val array = CBORObject.NewArray()
        for ((index, pair) in entries.withIndex()) {
            val (key, plaintext) = pair
            val compressed = HybridClientExtensions.rawDeflate(plaintext)
            val nonce = ByteArray(12) { (index * 16 + it).toByte() }
            val aad = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("blob".toByteArray())
                putLong(plaintext.size.toLong())
            }.array()
            val ciphertext = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                doFinal(compressed)
            }
            array.Add(CBORObject.NewMap().apply {
                set(1, CBORObject.FromObject(ciphertext))
                set(2, CBORObject.FromObject(nonce))
                set(3, CBORObject.FromObject(plaintext.size))
            })
        }
        val cborBytes = array.EncodeToBytes()
        val hash16 = MessageDigest.getInstance("SHA-256").digest(cborBytes).copyOf(16)
        return cborBytes + hash16
    }
}
