/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.hybrid

import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.ErrorCode
import com.google.android.gms.fido.fido2.api.common.PrfExtension
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import org.json.JSONObject
import org.microg.gms.fido.core.Base64Url
import org.microg.gms.fido.core.ClientExtensionOutputs
import org.microg.gms.fido.core.RequestHandlingException
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorMakeCredentialResponse
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * CTAP 2.1/2.2 hybrid client extension negotiation, encoding, and response decoding for `prf`
 * and `largeBlob` (both inline `"largeBlob"` used by iOS / modern hybrid authenticators and
 * CTAP2 `"largeBlobKey"` + `authenticatorLargeBlobs` (0x0C) fallback).
 */
object HybridClientExtensions {
    const val EXT_PRF = "prf"
    const val EXT_LARGE_BLOB = "largeBlob"
    const val EXT_LARGE_BLOB_KEY = "largeBlobKey"
    /**
     * Maximum inflated largeBlob payload accepted for Binder delivery (200 KiB raw -> ~267 KB
     * Base64Url -> ~534 KB UTF-16 in Parcel, safely inside Android's 1 MiB Binder buffer).
     */
    const val MAX_LARGE_BLOB_READ_SIZE = 200 * 1024
    const val LARGE_BLOB_KEY_LENGTH = 32
    private const val TRUNCATED_HASH_BYTES = 16
    private const val LARGE_BLOB_NONCE_LENGTH = 12
    private val LARGE_BLOB_AD_PREFIX = byteArrayOf('b'.code.toByte(), 'l'.code.toByte(), 'o'.code.toByte(), 'b'.code.toByte())
    private val WEBAUTHN_PRF_DOMAIN_PREFIX = "WebAuthn PRF\u0000".toByteArray(StandardCharsets.UTF_8)

    enum class LargeBlobMode {
        NONE,
        INLINE_EXTENSION,
        CTAP2_KEY,
    }

    enum class LargeBlobSupportPreference(val wireValue: String) {
        PREFERRED("preferred"),
        REQUIRED("required"),
    }

    data class HashedPrfPair(
        val first: ByteArray,
        val second: ByteArray? = null,
    )

    data class ParsedPrfRequest(
        val eval: HashedPrfPair? = null,
        val evalByCredential: Map<ByteArray, HashedPrfPair> = emptyMap(),
    )

    data class ParsedRequestExtensions(
        val prf: ParsedPrfRequest? = null,
        val largeBlobSupport: LargeBlobSupportPreference? = null,
        val largeBlobRead: Boolean = false,
        val largeBlobWrite: ByteArray? = null,
    )

    fun hashPrfInput(rawInput: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(WEBAUTHN_PRF_DOMAIN_PREFIX)
        digest(rawInput)
    }

    fun selectLargeBlobMode(peerGetInfo: AuthenticatorGetInfoResponse?): LargeBlobMode {
        val extensions = peerGetInfo?.extensions.orEmpty()
        if (EXT_LARGE_BLOB in extensions) {
            return LargeBlobMode.INLINE_EXTENSION
        }
        if (EXT_LARGE_BLOB_KEY in extensions && peerGetInfo?.options?.largeBlobs == true) {
            return LargeBlobMode.CTAP2_KEY
        }
        return LargeBlobMode.NONE
    }

    fun parseRequestExtensions(options: RequestOptions): ParsedRequestExtensions {
        val requestJson = options.requestJson
        val legacyPrf = options.authenticationExtensions?.prfExtension
        return parseRequestExtensions(requestJson, legacyPrf)
    }

    internal fun parseRequestExtensions(
        requestJson: String?,
        legacyPrf: PrfExtension?,
    ): ParsedRequestExtensions {
        var prf: ParsedPrfRequest? = null
        var largeBlobSupport: LargeBlobSupportPreference? = null
        var largeBlobRead = false
        var largeBlobWrite: ByteArray? = null

        if (!requestJson.isNullOrBlank()) {
            val root = runCatching { JSONObject(requestJson) }.getOrNull()
            val ext = root?.optJSONObject("extensions") ?: root?.optJSONObject("authenticationExtensions")
            if (ext != null) {
                ext.optJSONObject("largeBlob")?.let { lb ->
                    val supportStr = if (lb.has("support") && !lb.isNull("support")) lb.optString("support") else null
                    largeBlobSupport = when (supportStr) {
                        "required" -> LargeBlobSupportPreference.REQUIRED
                        "preferred" -> LargeBlobSupportPreference.PREFERRED
                        null, "" -> null
                        else -> throw RequestHandlingException(ErrorCode.DATA_ERR, "Unsupported largeBlob support value: $supportStr")
                    }
                    largeBlobRead = lb.optBoolean("read", false)
                    if (lb.has("write") && !lb.isNull("write")) {
                        largeBlobWrite = try {
                            Base64Url.decode(lb.getString("write"))
                        } catch (e: Exception) {
                            throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid largeBlob write payload")
                        }
                    }
                    if (largeBlobRead && largeBlobWrite != null) {
                        throw RequestHandlingException(ErrorCode.DATA_ERR, "largeBlob cannot request both read and write")
                    }
                }
                val hasPrf = ext.has("prf") && !ext.isNull("prf")
                val hasPrfHashed = ext.has("prfAlreadyHashed") && !ext.isNull("prfAlreadyHashed")
                if (hasPrf && hasPrfHashed) {
                    throw RequestHandlingException(ErrorCode.DATA_ERR, "Cannot specify both prf and prfAlreadyHashed")
                }
                when {
                    hasPrf -> {
                        val prfObj = ext.optJSONObject("prf")
                            ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid prf extension object")
                        prf = parsePrfJson(prfObj, alreadyHashed = false)
                    }
                    hasPrfHashed -> {
                        val prfObj = ext.optJSONObject("prfAlreadyHashed")
                            ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid prfAlreadyHashed extension object")
                        prf = parsePrfJson(prfObj, alreadyHashed = true)
                    }
                }
            }
        }

        if (prf == null && legacyPrf != null) {
            prf = parseLegacyPrf(legacyPrf)
        }

        return ParsedRequestExtensions(
            prf = prf,
            largeBlobSupport = largeBlobSupport,
            largeBlobRead = largeBlobRead,
            largeBlobWrite = largeBlobWrite,
        )
    }

    private fun parsePrfJson(prfObj: JSONObject, alreadyHashed: Boolean): ParsedPrfRequest {
        val eval = prfObj.optJSONObject("eval")?.let { parsePrfPairJson(it, alreadyHashed) }
        val byCred = LinkedHashMap<ByteArray, HashedPrfPair>()
        prfObj.optJSONObject("evalByCredential")?.let { byCredObj ->
            val keys = byCredObj.keys()
            while (keys.hasNext()) {
                val credIdB64 = keys.next()
                val credId = try {
                    Base64Url.decode(credIdB64)
                } catch (e: Exception) {
                    throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid PRF credential ID")
                }
                val pairObj = byCredObj.optJSONObject(credIdB64)
                    ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid PRF evalByCredential entry")
                byCred[credId] = parsePrfPairJson(pairObj, alreadyHashed)
            }
        }
        return ParsedPrfRequest(eval = eval, evalByCredential = byCred)
    }

    private fun parsePrfPairJson(pairObj: JSONObject, alreadyHashed: Boolean): HashedPrfPair {
        val firstStr = if (pairObj.has("first") && !pairObj.isNull("first")) pairObj.optString("first", null) else null
            ?: throw RequestHandlingException(ErrorCode.DATA_ERR, "Missing PRF first input")
        val rawFirst = try {
            Base64Url.decode(firstStr)
        } catch (e: Exception) {
            throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid PRF first input")
        }
        val first = if (alreadyHashed) {
            if (rawFirst.size != 32) throw RequestHandlingException(ErrorCode.DATA_ERR, "Hashed PRF first input must be 32 bytes")
            rawFirst
        } else {
            hashPrfInput(rawFirst)
        }
        val secondStr = if (pairObj.has("second") && !pairObj.isNull("second")) pairObj.optString("second", null) else null
        val second = if (secondStr != null) {
            val rawSecond = try {
                Base64Url.decode(secondStr)
            } catch (e: Exception) {
                throw RequestHandlingException(ErrorCode.DATA_ERR, "Invalid PRF second input")
            }
            if (alreadyHashed) {
                if (rawSecond.size != 32) throw RequestHandlingException(ErrorCode.DATA_ERR, "Hashed PRF second input must be 32 bytes")
                rawSecond
            } else {
                hashPrfInput(rawSecond)
            }
        } else {
            null
        }
        return HashedPrfPair(first = first, second = second)
    }

    private fun parseLegacyPrf(prfExtension: PrfExtension): ParsedPrfRequest {
        val entries = prfExtension.entries
        var eval: HashedPrfPair? = null
        val byCred = LinkedHashMap<ByteArray, HashedPrfPair>()
        var i = 0
        while (i + 1 < entries.size) {
            val credId = entries[i]
            val value = entries[i + 1]
            if (value != null && (value.size == 32 || value.size == 64)) {
                val pair = HashedPrfPair(
                    first = value.copyOfRange(0, 32),
                    second = if (value.size == 64) value.copyOfRange(32, 64) else null,
                )
                if (credId == null) {
                    eval = pair
                } else {
                    byCred[credId] = pair
                }
            }
            i += 2
        }
        return ParsedPrfRequest(eval = eval, evalByCredential = byCred)
    }

    private fun HashedPrfPair.toCbor(): CBORObject = CBORObject.NewMap().apply {
        set("first", CBORObject.FromObject(first))
        second?.let { set("second", CBORObject.FromObject(it)) }
    }

    fun buildMakeCredentialExtensions(
        parsed: ParsedRequestExtensions,
        peerGetInfo: AuthenticatorGetInfoResponse?,
    ): Map<String, CBORObject> {
        val peerExtensions = peerGetInfo?.extensions.orEmpty()
        val out = LinkedHashMap<String, CBORObject>()

        if (parsed.prf != null && EXT_PRF in peerExtensions) {
            val prfMap = CBORObject.NewMap()
            parsed.prf.eval?.let { prfMap.set("eval", it.toCbor()) }
            out[EXT_PRF] = prfMap
        }

        val lbSupport = parsed.largeBlobSupport
        if (lbSupport != null) {
            when (selectLargeBlobMode(peerGetInfo)) {
                LargeBlobMode.INLINE_EXTENSION -> {
                    out[EXT_LARGE_BLOB] = CBORObject.NewMap().apply {
                        set("support", CBORObject.FromObject(lbSupport.wireValue))
                    }
                }
                LargeBlobMode.CTAP2_KEY -> {
                    out[EXT_LARGE_BLOB_KEY] = CBORObject.True
                }
                LargeBlobMode.NONE -> {
                    if (lbSupport == LargeBlobSupportPreference.REQUIRED) {
                        throw RequestHandlingException(
                            ErrorCode.NOT_SUPPORTED_ERR,
                            "Authenticator does not support largeBlob"
                        )
                    }
                }
            }
        }

        return out
    }

    fun buildGetAssertionExtensions(
        parsed: ParsedRequestExtensions,
        peerGetInfo: AuthenticatorGetInfoResponse?,
    ): Map<String, CBORObject> {
        val peerExtensions = peerGetInfo?.extensions.orEmpty()
        val out = LinkedHashMap<String, CBORObject>()

        val prf = parsed.prf
        if (prf != null && EXT_PRF in peerExtensions && (prf.eval != null || prf.evalByCredential.isNotEmpty())) {
            val prfMap = CBORObject.NewMap()
            prf.eval?.let { prfMap.set("eval", it.toCbor()) }
            if (prf.evalByCredential.isNotEmpty()) {
                val byCredMap = CBORObject.NewMap()
                for ((credId, pair) in prf.evalByCredential) {
                    byCredMap.set(CBORObject.FromObject(credId), pair.toCbor())
                }
                prfMap.set("evalByCredential", byCredMap)
            }
            out[EXT_PRF] = prfMap
        }

        val lbMode = selectLargeBlobMode(peerGetInfo)
        when {
            parsed.largeBlobRead -> {
                when (lbMode) {
                    LargeBlobMode.INLINE_EXTENSION -> {
                        out[EXT_LARGE_BLOB] = CBORObject.NewMap().apply {
                            set("read", CBORObject.True)
                        }
                    }
                    LargeBlobMode.CTAP2_KEY -> {
                        out[EXT_LARGE_BLOB_KEY] = CBORObject.True
                    }
                    LargeBlobMode.NONE -> Unit
                }
            }
            parsed.largeBlobWrite != null -> {
                when (lbMode) {
                    LargeBlobMode.INLINE_EXTENSION -> {
                        val compressed = rawDeflate(parsed.largeBlobWrite)
                        out[EXT_LARGE_BLOB] = CBORObject.NewMap().apply {
                            set("write", CBORObject.FromObject(compressed))
                            set("originalSize", CBORObject.FromObject(parsed.largeBlobWrite.size.toLong()))
                        }
                    }
                    LargeBlobMode.CTAP2_KEY -> {
                        out[EXT_LARGE_BLOB_KEY] = CBORObject.True
                    }
                    LargeBlobMode.NONE -> Unit
                }
            }
        }

        return out
    }

    fun parseMakeCredentialOutputs(
        response: AuthenticatorMakeCredentialResponse,
        parsed: ParsedRequestExtensions,
        residentKeyUsed: Boolean,
        largeBlobMode: LargeBlobMode,
    ): ClientExtensionOutputs {
        val unsigned = response.unsignedExtensionOutputs?.takeIf { it.type == CBORType.Map }
        val prfOut = parsePrfOutputs(unsigned, includeDisabledDefault = parsed.prf != null)

        val largeBlobSupported: Boolean? = if (parsed.largeBlobSupport != null) {
            when (largeBlobMode) {
                LargeBlobMode.INLINE_EXTENSION -> {
                    val lbMap = unsigned?.get(EXT_LARGE_BLOB)?.takeIf { it.type == CBORType.Map }
                    val supported = lbMap?.get("supported")?.takeIf { it.type == CBORType.Boolean }?.AsBoolean() ?: false
                    if (!supported && parsed.largeBlobSupport == LargeBlobSupportPreference.REQUIRED) {
                        throw RequestHandlingException(ErrorCode.NOT_SUPPORTED_ERR, "Authenticator did not enable largeBlob")
                    }
                    supported
                }
                LargeBlobMode.CTAP2_KEY -> {
                    val supported = response.largeBlobKey?.size == LARGE_BLOB_KEY_LENGTH
                    if (!supported && parsed.largeBlobSupport == LargeBlobSupportPreference.REQUIRED) {
                        throw RequestHandlingException(ErrorCode.NOT_SUPPORTED_ERR, "Authenticator did not return largeBlobKey")
                    }
                    supported
                }
                LargeBlobMode.NONE -> false
            }
        } else {
            null
        }

        return ClientExtensionOutputs(
            credPropsRk = residentKeyUsed,
            prf = prfOut,
            largeBlobSupported = largeBlobSupported,
        )
    }

    fun parseGetAssertionOutputs(
        response: AuthenticatorGetAssertionResponse,
        parsed: ParsedRequestExtensions,
        ctap2LargeBlobRead: ByteArray? = null,
    ): ClientExtensionOutputs {
        val unsigned = response.unsignedExtensionOutputs?.takeIf { it.type == CBORType.Map }
        val prfOut = parsePrfOutputs(unsigned, includeDisabledDefault = false)

        var largeBlobRead: ByteArray? = ctap2LargeBlobRead
        var largeBlobWritten: Boolean? = null

        val lbMap = unsigned?.get(EXT_LARGE_BLOB)?.takeIf { it.type == CBORType.Map }
        if (lbMap != null) {
            val writtenObj = lbMap["written"]
            val blobObj = lbMap["blob"]
            val originalSizeObj = lbMap["originalSize"]
            when {
                writtenObj != null && writtenObj.type == CBORType.Boolean && blobObj == null && originalSizeObj == null -> {
                    largeBlobWritten = writtenObj.AsBoolean()
                }
                writtenObj == null && blobObj != null && blobObj.type == CBORType.ByteString &&
                    originalSizeObj != null && originalSizeObj.isIntegral -> {
                    val originalSize = originalSizeObj.AsInt64Value()
                    if (originalSize in 0L..MAX_LARGE_BLOB_READ_SIZE.toLong()) {
                        // Optional largeBlob reads must not discard an already-signed assertion
                        // if decompression fails or exceeds the Binder-safe budget (WebAuthn §10.5).
                        largeBlobRead = runCatching {
                            rawInflate(blobObj.GetByteString(), originalSize.toInt(), MAX_LARGE_BLOB_READ_SIZE)
                        }.getOrNull()
                    }
                }
            }
        }
        if (parsed.largeBlobWrite != null && largeBlobWritten == null) {
            largeBlobWritten = false
        }

        return ClientExtensionOutputs(
            prf = prfOut,
            largeBlobRead = largeBlobRead,
            largeBlobReadRequested = parsed.largeBlobRead,
            largeBlobWritten = largeBlobWritten,
        )
    }

    private fun parsePrfOutputs(
        unsignedOutputs: CBORObject?,
        includeDisabledDefault: Boolean,
    ): AuthenticationExtensionsPrfOutputs? {
        val prfMap = unsignedOutputs?.get(EXT_PRF)?.takeIf { it.type == CBORType.Map }
        if (prfMap == null) {
            return if (includeDisabledDefault) AuthenticationExtensionsPrfOutputs(false, null, null) else null
        }
        val enabled = prfMap["enabled"]?.takeIf { it.type == CBORType.Boolean }?.AsBoolean() ?: false
        val resultsMap = prfMap["results"]?.takeIf { it.type == CBORType.Map }
        var first: ByteArray? = null
        var second: ByteArray? = null
        if (resultsMap != null) {
            val firstBytes = resultsMap["first"]?.takeIf { it.type == CBORType.ByteString }?.GetByteString()
            if (firstBytes != null && firstBytes.size == 32) {
                first = firstBytes
                val secondBytes = resultsMap["second"]?.takeIf { it.type == CBORType.ByteString }?.GetByteString()
                if (secondBytes != null && secondBytes.size == 32) {
                    second = secondBytes
                }
            }
        }
        if (!includeDisabledDefault && !enabled && first == null) {
            return null
        }
        return AuthenticationExtensionsPrfOutputs(enabled, first, second)
    }

    /** Raw DEFLATE (RFC 1951, no zlib header) matching Chromium `Gzipper::Deflate` and CTAP 2.1. */
    fun rawDeflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, input.size))
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n) else break
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /**
     * Bounded raw DEFLATE inflate (RFC 1951, no zlib header). Rejects streams that expand beyond
     * [expectedSize] or [maxSize], contain trailing unread bytes, require a dictionary, or fail
     * to match [expectedSize] exactly.
     */
    fun rawInflate(
        compressed: ByteArray,
        expectedSize: Int,
        maxSize: Int = MAX_LARGE_BLOB_READ_SIZE,
    ): ByteArray {
        if (expectedSize !in 0..maxSize) {
            throw RequestHandlingException(ErrorCode.DATA_ERR, "largeBlob size out of bounds: $expectedSize")
        }
        if (compressed.isEmpty()) {
            throw RequestHandlingException(ErrorCode.DATA_ERR, "Empty compressed largeBlob stream")
        }
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            // One extra byte detects any expansion beyond expectedSize without unbounded allocation.
            val buffer = ByteArray(expectedSize + 1)
            var count = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer, count, buffer.size - count)
                count += n
                if (count > expectedSize) {
                    throw RequestHandlingException(ErrorCode.DATA_ERR, "largeBlob expanded beyond declared size")
                }
                if (n == 0 && !inflater.finished()) {
                    throw RequestHandlingException(ErrorCode.DATA_ERR, "Truncated or invalid largeBlob DEFLATE stream")
                }
            }
            if (count != expectedSize || inflater.remaining != 0 || inflater.needsDictionary()) {
                throw RequestHandlingException(ErrorCode.DATA_ERR, "largeBlob size mismatch or trailing data")
            }
            buffer.copyOf(count)
        } catch (e: DataFormatException) {
            throw RequestHandlingException(ErrorCode.DATA_ERR, "Corrupt largeBlob DEFLATE stream")
        } finally {
            inflater.end()
        }
    }

    /**
     * Verifies CTAP 2.1 serialized large-blob array integrity (trailing 16-byte truncated SHA-256)
     * and decrypts + inflates the entry matching [largeBlobKey] via AES-256-GCM with AAD
     * `"blob" || uint64_le(origSize)`.
     */
    fun decryptLargeBlobArray(serializedArray: ByteArray, largeBlobKey: ByteArray): ByteArray? {
        if (largeBlobKey.size != LARGE_BLOB_KEY_LENGTH) return null
        if (serializedArray.size <= TRUNCATED_HASH_BYTES) return null
        val cborLen = serializedArray.size - TRUNCATED_HASH_BYTES
        val expectedHash = MessageDigest.getInstance("SHA-256").run {
            update(serializedArray, 0, cborLen)
            digest()
        }
        val actualTrail = serializedArray.copyOfRange(cborLen, serializedArray.size)
        if (!MessageDigest.isEqual(expectedHash.copyOf(TRUNCATED_HASH_BYTES), actualTrail)) {
            return null
        }

        val arrayCbor = runCatching {
            CBORObject.DecodeFromBytes(serializedArray.copyOf(cborLen))
        }.getOrNull() ?: return null
        if (arrayCbor.type != CBORType.Array) return null

        val keySpec = SecretKeySpec(largeBlobKey, "AES")
        for (i in 0 until arrayCbor.size()) {
            val entry = arrayCbor[i]
            if (entry.type != CBORType.Map) continue
            val ciphertext = entry[1]?.takeIf { it.type == CBORType.ByteString }?.GetByteString() ?: continue
            val nonce = entry[2]?.takeIf { it.type == CBORType.ByteString }?.GetByteString() ?: continue
            val origSizeObj = entry[3]?.takeIf { it.isIntegral } ?: continue
            if (nonce.size != LARGE_BLOB_NONCE_LENGTH) continue
            val origSize = origSizeObj.AsInt64Value()
            if (origSize !in 0L..MAX_LARGE_BLOB_READ_SIZE.toLong()) continue

            val aad = ByteBuffer.allocate(LARGE_BLOB_AD_PREFIX.size + 8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(LARGE_BLOB_AD_PREFIX)
                putLong(origSize)
            }.array()

            val compressed = runCatching {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
                    updateAAD(aad)
                    doFinal(ciphertext)
                }
            }.getOrNull() ?: continue

            return runCatching { rawInflate(compressed, origSize.toInt(), MAX_LARGE_BLOB_READ_SIZE) }.getOrNull()
        }
        return null
    }
}
