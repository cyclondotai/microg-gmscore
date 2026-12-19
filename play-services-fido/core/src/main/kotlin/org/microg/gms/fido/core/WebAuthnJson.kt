/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core

import com.google.android.gms.fido.common.Transport
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAssertionResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAttestationResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorResponse
import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.fido.core.protocol.AttestationObject
import org.microg.gms.fido.core.protocol.AuthenticatorData

/**
 * Extension outputs collected during a WebAuthn ceremony for both SafeParcel and W3C WebAuthn JSON
 * response serialization (SafeParcel field 9 on [com.google.android.gms.fido.fido2.api.common.PublicKeyCredential]).
 */
data class ClientExtensionOutputs(
    val credPropsRk: Boolean? = null,
    val prf: AuthenticationExtensionsPrfOutputs? = null,
    val largeBlobSupported: Boolean? = null,
    val largeBlobRead: ByteArray? = null,
    val largeBlobReadRequested: Boolean = false,
    val largeBlobWritten: Boolean? = null,
    val appId: Boolean? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClientExtensionOutputs) return false
        return credPropsRk == other.credPropsRk &&
            prf == other.prf &&
            largeBlobSupported == other.largeBlobSupported &&
            largeBlobRead.contentEquals(other.largeBlobRead) &&
            largeBlobReadRequested == other.largeBlobReadRequested &&
            largeBlobWritten == other.largeBlobWritten &&
            appId == other.appId
    }

    override fun hashCode(): Int {
        var result = credPropsRk?.hashCode() ?: 0
        result = 31 * result + (prf?.hashCode() ?: 0)
        result = 31 * result + (largeBlobSupported?.hashCode() ?: 0)
        result = 31 * result + (largeBlobRead?.contentHashCode() ?: 0)
        result = 31 * result + largeBlobReadRequested.hashCode()
        result = 31 * result + (largeBlobWritten?.hashCode() ?: 0)
        result = 31 * result + (appId?.hashCode() ?: 0)
        return result
    }
}

/**
 * Pure-Kotlin RFC 4648 base64url codec (no padding on encode; accepts unpadded or padded input)
 * so JSON/extension logic works uniformly across all Android API levels and host JVM unit tests.
 */
internal object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
        // Also tolerate standard base64 '+'/'/' if an external caller ever sends them.
        this['+'.code] = 62
        this['/'.code] = 63
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0
            out.append(ALPHABET[b0 ushr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) {
                out.append(ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            }
            if (hasB2) {
                out.append(ALPHABET[b2 and 0x3F])
            }
            i += 3
        }
        return out.toString()
    }

    fun decode(input: String): ByteArray {
        val trimmed = input.trimEnd('=')
        if (trimmed.isEmpty()) return ByteArray(0)
        val rem = trimmed.length % 4
        if (rem == 1) throw IllegalArgumentException("Invalid base64url length: ${trimmed.length}")
        val outLen = (trimmed.length / 4) * 3 + when (rem) {
            2 -> 1
            3 -> 2
            else -> 0
        }
        val out = ByteArray(outLen)
        var outPos = 0
        var i = 0
        while (i < trimmed.length) {
            val c0 = decodeChar(trimmed[i])
            val c1 = decodeChar(trimmed[i + 1])
            val c2 = if (i + 2 < trimmed.length) decodeChar(trimmed[i + 2]) else -1
            val c3 = if (i + 3 < trimmed.length) decodeChar(trimmed[i + 3]) else -1
            out[outPos++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (c2 >= 0) {
                out[outPos++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
            }
            if (c3 >= 0) {
                out[outPos++] = (((c2 and 0x03) shl 6) or c3).toByte()
            }
            i += 4
        }
        return out
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        val v = if (code in 0..127) DECODE_TABLE[code] else -1
        if (v < 0) throw IllegalArgumentException("Invalid base64url character: $ch")
        return v
    }
}

/**
 * Serializes a WebAuthn [AuthenticatorResponse] plus [ClientExtensionOutputs] into the W3C
 * WebAuthn JSON representation carried in [com.google.android.gms.fido.fido2.api.common.PublicKeyCredential]
 * field 9 (`jsonString`) and consumed by Chromium's `value_conversions.cc` and Android CredMan.
 */
object WebAuthnJson {
    private val KNOWN_WEBAUTHN_TRANSPORTS = setOf("usb", "nfc", "ble", "smart-card", "hybrid", "internal")

    // SubjectPublicKeyInfo ASN.1 DER prefixes matching GMS PublicKeyCredential.e() & Chromium.
    // P-256 uncompressed point prefix (27 bytes + 32-byte X + 32-byte Y = 91 bytes).
    private val P256_SPKI_PREFIX = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(),
        0x48, 0xce.toByte(), 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
        0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03,
        0x42, 0x00, 0x04
    )
    // Ed25519 SPKI prefix (12 bytes + 32-byte key = 44 bytes).
    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65,
        0x70, 0x03, 0x21, 0x00
    )

    fun encode(
        id: String,
        rawId: ByteArray,
        response: AuthenticatorResponse,
        authenticatorAttachment: String?,
        extensions: ClientExtensionOutputs?,
    ): String {
        val root = JSONObject()
        root.put("id", id)
        if (rawId.isNotEmpty()) {
            root.put("rawId", Base64Url.encode(rawId))
        }
        root.put("type", "public-key")
        if (authenticatorAttachment != null) {
            root.put("authenticatorAttachment", authenticatorAttachment)
        }
        when (response) {
            is AuthenticatorAssertionResponse -> {
                root.put("response", encodeAssertionResponse(response))
                root.put("clientExtensionResults", encodeAssertionExtensions(extensions))
            }
            is AuthenticatorAttestationResponse -> {
                root.put("response", encodeAttestationResponse(response))
                root.put("clientExtensionResults", encodeAttestationExtensions(extensions))
            }
            else -> throw IllegalArgumentException("Unsupported response type: ${response.javaClass.simpleName}")
        }
        return root.toString()
    }

    private fun encodeAssertionResponse(response: AuthenticatorAssertionResponse): JSONObject = JSONObject().apply {
        put("clientDataJSON", Base64Url.encode(response.clientDataJSON))
        put("authenticatorData", Base64Url.encode(response.authenticatorData))
        put("signature", Base64Url.encode(response.signature))
        response.userHandle?.let { put("userHandle", Base64Url.encode(it)) }
    }

    private fun encodeAttestationResponse(response: AuthenticatorAttestationResponse): JSONObject {
        val attestationObj = AttestationObject.decode(response.attestationObject)
        val authData = AuthenticatorData.decode(attestationObj.authData)
        val coseKeyBytes = authData.attestedCredentialData?.publicKey
            ?: throw IllegalArgumentException("Attestation authData missing credential public key")
        val coseMap = CBORObject.DecodeFromBytes(coseKeyBytes)
        if (coseMap.type != CBORType.Map) {
            throw IllegalArgumentException("Credential public key is not a CBOR map")
        }
        val alg = coseMap[3]?.AsInt64Value()
            ?: throw IllegalArgumentException("COSE key missing algorithm")
        val spkiDer = encodePublicKeySpkiDer(coseMap)

        val transports = JSONArray()
        for (transport in response.transports) {
            val normalized = if (transport == Transport.HYBRID.toString()) "hybrid" else transport
            if (normalized in KNOWN_WEBAUTHN_TRANSPORTS) {
                transports.put(normalized)
            }
        }

        return JSONObject().apply {
            put("clientDataJSON", Base64Url.encode(response.clientDataJSON))
            put("attestationObject", Base64Url.encode(response.attestationObject))
            put("authenticatorData", Base64Url.encode(attestationObj.authData))
            put("publicKeyAlgorithm", alg)
            if (spkiDer != null) {
                put("publicKey", Base64Url.encode(spkiDer))
            }
            put("transports", transports)
        }
    }

    /**
     * Matches GMS `PublicKeyCredential.e()` and Chromium `AttestationObject::ParseForResponseFields`:
     * emits SubjectPublicKeyInfo DER for P-256 (ES256) and Ed25519 (EdDSA), and omits `publicKey`
     * for other key types where Chromium permits omission.
     */
    internal fun encodePublicKeySpkiDer(coseMap: CBORObject): ByteArray? {
        val kty = coseMap[1]?.takeIf { it.isIntegral }?.AsInt64Value() ?: return null
        val crv = coseMap[-1]?.takeIf { it.isIntegral }?.AsInt64Value() ?: return null
        return when {
            kty == 2L && crv == 1L -> {
                val x = coseMap[-2]?.takeIf { it.type == CBORType.ByteString }?.GetByteString() ?: return null
                val y = coseMap[-3]?.takeIf { it.type == CBORType.ByteString }?.GetByteString() ?: return null
                if (x.size != 32 || y.size != 32) return null
                P256_SPKI_PREFIX + x + y
            }
            kty == 1L && crv == 6L -> {
                val x = coseMap[-2]?.takeIf { it.type == CBORType.ByteString }?.GetByteString() ?: return null
                if (x.size != 32) return null
                ED25519_SPKI_PREFIX + x
            }
            else -> null
        }
    }

    private fun encodeAssertionExtensions(ext: ClientExtensionOutputs?): JSONObject = JSONObject().apply {
        if (ext == null) return@apply
        ext.appId?.let { put("appid", it) }
        if (ext.largeBlobRead != null || ext.largeBlobReadRequested || ext.largeBlobWritten != null) {
            val largeBlobObj = JSONObject()
            ext.largeBlobRead?.let { largeBlobObj.put("blob", Base64Url.encode(it)) }
            ext.largeBlobWritten?.let { largeBlobObj.put("written", it) }
            put("largeBlob", largeBlobObj)
        }
        ext.prf?.first?.let { first ->
            val resultsObj = JSONObject().apply {
                put("first", Base64Url.encode(first))
                ext.prf.second?.let { put("second", Base64Url.encode(it)) }
            }
            put("prf", JSONObject().put("results", resultsObj))
        }
    }

    private fun encodeAttestationExtensions(ext: ClientExtensionOutputs?): JSONObject = JSONObject().apply {
        if (ext == null) return@apply
        ext.credPropsRk?.let { rk ->
            put("credProps", JSONObject().put("rk", rk))
        }
        ext.largeBlobSupported?.let { supported ->
            put("largeBlob", JSONObject().put("supported", supported))
        }
        ext.prf?.let { prf ->
            val prfObj = JSONObject().apply {
                put("enabled", prf.isEnabled)
                prf.first?.let { first ->
                    val resultsObj = JSONObject().apply {
                        put("first", Base64Url.encode(first))
                        prf.second?.let { put("second", Base64Url.encode(it)) }
                    }
                    put("results", resultsObj)
                }
            }
            put("prf", prfObj)
        }
    }
}
