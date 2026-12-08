/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

private const val TAG = "ConstellationKey"

private const val PREFS_NAME = "constellation_device_key"
private const val KEY_PRIVATE = "private_key"
private const val KEY_PUBLIC = "public_key"
private const val KEY_PUBLIC_KEY_ACKED = "is_public_key_acked"

/** A signature and the time it covers. */
internal class ClientSignature(val signature: ByteArray, val timeMillis: Long) {
    val seconds: Long get() = Math.floorDiv(timeMillis, 1000L)
    val nanos: Int get() = (Math.floorMod(timeMillis, 1000L) * 1_000_000L).toInt()
}

/**
 * Constellation's device key: a P-256 key pair whose public half Play services sends to the verification backend
 * (ClientInfo.public_key in Sync) and whose signatures prove later requests come from the same instance. The backend
 * accepts signatures (ClientAuth, and the GetVerifiedPhoneNumbers read) only after it acknowledged the public half in
 * a Sync or Proceed answer ([isPublicKeyAcked]).
 */
internal class ConstellationDeviceKey(private val prefs: SharedPreferences, private val now: () -> Long = System::currentTimeMillis) {

    @Volatile
    private var current: KeyPair? = null

    val keyPair: KeyPair
        get() = current ?: synchronized(this) { current ?: (load() ?: generate()).also { current = it } }

    /** Whether the verification backend acknowledged the current public key. */
    val isPublicKeyAcked: Boolean get() = prefs.getBoolean(KEY_PUBLIC_KEY_ACKED, false)

    /** Records the ack for the current key; a key that is generated later starts unacknowledged again. */
    fun markPublicKeyAcked() = synchronized(this) {
        keyPair
        prefs.edit().putBoolean(KEY_PUBLIC_KEY_ACKED, true).apply()
    }

    /** Clears the ack flag so the next Sync registers the public key without ClientAuth (e.g. after an IID reset). */
    fun clearAck() = synchronized(this) {
        prefs.edit().putBoolean(KEY_PUBLIC_KEY_ACKED, false).apply()
    }

    /**
     * Replaces the key pair, as Play services does when Sync is rejected as unauthenticated without a clock-skew
     * detail: the next Sync registers the new public half.
     */
    fun reset() = synchronized(this) {
        Log.i(TAG, "Making a new device key")
        current = generate()
    }

    /** The X.509 encoding of the public key. */
    val publicKey: ByteArray get() = keyPair.public.encoded

    /** SHA256withECDSA over `<token>:<seconds>:<nanos>` of now. */
    fun sign(token: String, timeMillis: Long = now()): ClientSignature {
        val seconds = Math.floorDiv(timeMillis, 1000L)
        val nanos = (Math.floorMod(timeMillis, 1000L) * 1_000_000L).toInt()
        val bytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(signedPayload(token, seconds, nanos).toByteArray(Charsets.UTF_8))
            sign()
        }
        return ClientSignature(bytes, timeMillis)
    }

    private fun load(): KeyPair? {
        val privateKey = prefs.getString(KEY_PRIVATE, null) ?: return null
        val publicKey = prefs.getString(KEY_PUBLIC, null) ?: return null
        return runCatching {
            val factory = KeyFactory.getInstance("EC")
            KeyPair(
                factory.generatePublic(X509EncodedKeySpec(Base64.decode(publicKey, Base64.NO_WRAP))),
                factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privateKey, Base64.NO_WRAP))),
            )
        }.onFailure { Log.w(TAG, "Stored device key is unreadable, making a new one", it) }.getOrNull()
    }

    private fun generate(): KeyPair {
        val generated = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        prefs.edit()
            .putString(KEY_PRIVATE, Base64.encodeToString(generated.private.encoded, Base64.NO_WRAP))
            .putString(KEY_PUBLIC, Base64.encodeToString(generated.public.encoded, Base64.NO_WRAP))
            // A new key is unknown to the backend until a Sync answer acknowledges it.
            .putBoolean(KEY_PUBLIC_KEY_ACKED, false)
            .commit()
        return generated
    }

    companion object {
        fun signedPayload(token: String, seconds: Long, nanos: Int): String = "$token:$seconds:$nanos"

        fun get(context: Context): ConstellationDeviceKey = instance ?: synchronized(this) {
            instance ?: ConstellationDeviceKey(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ).also { instance = it }
        }

        @Volatile
        private var instance: ConstellationDeviceKey? = null
    }
}
