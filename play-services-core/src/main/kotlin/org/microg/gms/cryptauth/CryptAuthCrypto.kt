/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cryptauth

import cryptauthv2.AuthzenFeatureMetadata
import cryptauthv2.FeatureMetadata
import okio.ByteString.Companion.toByteString
import org.microg.gms.common.Constants
import securemessage.EcP256PublicKey
import securemessage.GenericPublicKey
import securemessage.PublicKeyType
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.InvalidKeySpecException
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives and wire constants for CryptAuth v2 enrollment, matching Google Play services
 * `26.45.31 (264531035)` (`ahbg`, `ahcd`, `jrmo`, `jrmr`, `jrny`, `jrnz`, `ashn`, `atfq`).
 */
internal object CryptAuthCrypto {
    const val KEY_NAME_PUBLIC_KEY = "PublicKey"
    const val KEY_NAME_AUTHZEN = "authzen"
    const val PUBLIC_KEY_DEFAULT_HANDLE = "device_key"

    val ENROLLMENT_SALT: ByteArray = "CryptAuth Enrollment".toByteArray(Charsets.UTF_8)
    val KEY_PROOF_SALT_BYTES: ByteArray = KEY_PROOF_SALT.toByteArray(Charsets.UTF_8)

    private const val SYMMETRIC_HANDLE_LENGTH = 32
    private const val AUTHZEN_GMS_VERSION = 2

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    /**
     * The `FeatureMetadata(AUTHZEN)` proto entry attached to `ClientAppMetadata.feature_metadata`
     * (field 23) during CryptAuth v2 SyncKeys. Matches GMS `26.45.31` `ashn.java:125-144` and stock GMS
     * `cryptauthkeys.db` `feature_1` byte-for-byte:
     * `0801121e1a1c0a16636f6d2e676f6f676c652e616e64726f69642e676d7312020802`.
     */
    fun authZenFeatureMetadata(): FeatureMetadata {
        val payload = AuthzenFeatureMetadata(
            packages = mapOf(
                Constants.GMS_PACKAGE_NAME to AuthzenFeatureMetadata.PackageInfo(version = AUTHZEN_GMS_VERSION)
            )
        )
        return FeatureMetadata(
            feature_type = FeatureMetadata.Feature.AUTHZEN,
            metadata = payload.encodeByteString(),
        )
    }

    /** Generates a fresh ephemeral NIST P-256 key pair for ECDH key derivation (`jrnz.d`). */
    fun generateP256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /**
     * Encodes an EC P-256 public key as a serialized SecureMessage `GenericPublicKey` with minimal big-endian
     * two's-complement coordinates (`jrmr.d` / `jrnz.c`, used for `client_ephemeral_dh` and `PublicKey`).
     */
    fun encodeEcPublicKey(publicKey: PublicKey, fixed33Bytes: Boolean = false): ByteArray {
        val ecKey = publicKey as? ECPublicKey ?: throw IllegalArgumentException("Expected ECPublicKey")
        val xBytes = if (fixed33Bytes) ecKey.w.affineX.toTwosComplement() else ecKey.w.affineX.toByteArray()
        val yBytes = if (fixed33Bytes) ecKey.w.affineY.toTwosComplement() else ecKey.w.affineY.toByteArray()
        return GenericPublicKey(
            type = PublicKeyType.EC_P256,
            ec_p256_public_key = EcP256PublicKey(
                x = xBytes.toByteString(),
                y = yBytes.toByteString(),
            ),
        ).encode()
    }

    /**
     * Decodes a serialized SecureMessage `GenericPublicKey(EC_P256)` (`jrmr.b` / `jrnz.f`), validating
     * coordinate bounds and verifying that the point lies on NIST P-256.
     */
    fun decodeEcPublicKey(bytes: ByteArray): ECPublicKey {
        val proto = try {
            GenericPublicKey.ADAPTER.decode(bytes)
        } catch (e: Exception) {
            throw InvalidKeySpecException("Unable to parse GenericPublicKey", e)
        }
        if (proto.type != PublicKeyType.EC_P256) {
            throw InvalidKeySpecException("Unsupported GenericPublicKey type: ${proto.type}")
        }
        val ecProto = proto.ec_p256_public_key
            ?: throw InvalidKeySpecException("Missing ec_p256_public_key")
        val xBytes = ecProto.x.toByteArray()
        val yBytes = ecProto.y.toByteArray()
        validateCoordinateBytes(xBytes)
        validateCoordinateBytes(yBytes)
        val x = BigInteger(xBytes)
        val y = BigInteger(yBytes)
        val params = p256Params
        val p = (params.curve.field as ECFieldFp).p
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) {
            throw InvalidKeySpecException("EC point coordinate outside field")
        }
        val lhs = y.multiply(y).mod(p)
        val rhs = x.multiply(x).mod(p).add(params.curve.a).multiply(x).mod(p).add(params.curve.b).mod(p)
        if (lhs != rhs) {
            throw InvalidKeySpecException("EC point is not on NIST P-256")
        }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
    }

    private fun validateCoordinateBytes(bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > 33 || (bytes.size == 33 && bytes[0].toInt() != 0)) {
            throw InvalidKeySpecException("Invalid P-256 coordinate length: ${bytes.size}")
        }
    }

    /**
     * Computes the ECDH shared secret hashed with SHA-256 (`jrmo.a`: `SHA-256(ECDH(priv, peerPub))`).
     * Both client and server feed this 32-byte digest as the HKDF IKM for symmetric key derivation.
     */
    fun deriveEcdhSharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        return MessageDigest.getInstance("SHA-256").digest(agreement.generateSecret())
    }

    /**
     * RFC 5869 HKDF-SHA256 (`jrny.k`).
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "Unsupported HKDF output length: $length" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val blocks = (length + 31) / 32
        val out = ByteArray(blocks * 32)
        var prev = ByteArray(0)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        for (i in 1..blocks) {
            mac.reset()
            if (prev.isNotEmpty()) mac.update(prev)
            mac.update(info)
            mac.update(i.toByte())
            prev = mac.doFinal()
            System.arraycopy(prev, 0, out, (i - 1) * 32, 32)
        }
        return out.copyOf(length)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * Derives a symmetric CryptAuth master key from the ECDH shared secret (`ahbg.e` + `ahcd.b`):
     * `HKDF-SHA256(ikm = sharedSecret, salt = "CryptAuth Enrollment", info = keyName, len = keyLength)`.
     */
    fun deriveSymmetricKey(sharedSecret: ByteArray, keyName: String, keyLength: Int): ByteArray =
        hkdfSha256(sharedSecret, ENROLLMENT_SALT, keyName.toByteArray(Charsets.UTF_8), keyLength)

    /**
     * Computes the CryptAuth v2 symmetric key proof (`ahcd.a`):
     * `HMAC-SHA256(key = HKDF-SHA256(ikm = masterKey, salt = "CryptAuth Key Proof", info = keyName, len = keyLength), data = randomSessionId)`.
     */
    fun computeSymmetricKeyProof(
        masterKey: ByteArray,
        keyName: String,
        keyLength: Int,
        randomSessionId: ByteArray,
    ): ByteArray {
        val proofKey = hkdfSha256(masterKey, KEY_PROOF_SALT_BYTES, keyName.toByteArray(Charsets.UTF_8), keyLength)
        return hmacSha256(proofKey, randomSessionId)
    }

    /**
     * Generates a 32-byte symmetric key handle (`ahbg.c`). For `"authzen"`, clears the MSB of byte 0
     * (`handle[0] &= 0x7F`), matching GMS `26.45.31` `ahbg.java:188-192` and stock GMS `cryptauthkeys.db`.
     */
    fun generateSymmetricKeyHandle(keyName: String, random: SecureRandom = SecureRandom()): ByteArray {
        val handle = ByteArray(SYMMETRIC_HANDLE_LENGTH).also { random.nextBytes(it) }
        if (keyName == KEY_NAME_AUTHZEN) {
            handle[0] = (handle[0].toInt() and 0x7F).toByte()
        }
        return handle
    }

    /** Matches `atfq.java:215`: `Hashing.sha256().hashBytes(instanceId.getBytes()).toString()`. */
    fun droidGuardHashInstanceId(instanceId: String): String =
        MessageDigest.getInstance("SHA-256").digest(instanceId.toByteArray(Charsets.UTF_8)).toLowerHex()

    /** Matches `atfq.java:216`: `Hashing.sha256().hashLong(androidId).toString()` (Guava little-endian 8 bytes). */
    fun droidGuardHashDeviceId(androidId: Long): String {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(androidId).array()
        return MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()
    }

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toLowerHex()

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
