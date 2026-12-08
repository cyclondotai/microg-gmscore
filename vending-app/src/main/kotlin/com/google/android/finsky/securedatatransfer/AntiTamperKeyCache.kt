/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.security.keystore.WrappedKeyEntry
import android.util.Log
import androidx.core.content.edit
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import javax.crypto.spec.SecretKeySpec

private const val TAG = "AntiTamperKeyCache"

/** Where protection keys live: AndroidKeyStore on a phone, memory in tests. */
internal interface ProtectionKeyStore {
    /** The SPKI of the RSA `PURPOSE_WRAP_KEY` key Google wraps protection keys for, or null without a hardware keystore. */
    fun wrappingKeySpki(): ByteArray?

    /** Imports a KeyMint `SecureKeyWrapper` wrapped for [wrappingKeySpki]'s key. */
    fun importWrapped(alias: String, secureKeyWrapper: ByteArray)

    /** Imports a raw AES key, for GCM decryption only. */
    fun importUnwrapped(alias: String, rawKey: ByteArray)

    fun key(alias: String): Key?

    fun delete(alias: String)
}

internal class AndroidProtectionKeyStore(private val context: Context) : ProtectionKeyStore {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) } }

    /** Synchronized so concurrent first requests for different apps do not each generate a wrapping key. */
    @Synchronized
    override fun wrappingKeySpki(): ByteArray? {
        // Keymaster 4.0 (feature version 40) is the first to import wrapped keys.
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_HARDWARE_KEYSTORE, 40)) return null
        if (!keyStore.containsAlias(WRAPPING_KEY_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEY_STORE).apply {
                initialize(
                    KeyGenParameterSpec.Builder(WRAPPING_KEY_ALIAS, KeyProperties.PURPOSE_WRAP_KEY)
                        .setKeySize(2048)
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                        .setBlockModes(KeyProperties.BLOCK_MODE_ECB)
                        .build()
                )
            }.generateKeyPair()
        }
        return keyStore.getCertificate(WRAPPING_KEY_ALIAS)?.publicKey?.encoded
    }

    override fun importWrapped(alias: String, secureKeyWrapper: ByteArray) {
        val wrappingSpec = KeyGenParameterSpec.Builder(WRAPPING_KEY_ALIAS, KeyProperties.PURPOSE_WRAP_KEY)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        keyStore.setEntry(alias, WrappedKeyEntry(secureKeyWrapper, WRAPPING_KEY_ALIAS, "RSA/ECB/OAEPPadding", wrappingSpec), null)
    }

    override fun importUnwrapped(alias: String, rawKey: ByteArray) {
        keyStore.setEntry(
            alias,
            KeyStore.SecretKeyEntry(SecretKeySpec(rawKey, KeyProperties.KEY_ALGORITHM_AES)),
            KeyProtection.Builder(KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
    }

    override fun key(alias: String): Key? = keyStore.getKey(alias, null)

    override fun delete(alias: String) {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    companion object {
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val WRAPPING_KEY_ALIAS = "secure_data_transfer_wrapping_key"
    }
}

/** A decrypted Pairip VM key and whether its protection key was imported wrapped (KeyMint) or unwrapped. */
internal data class AntiTamperKey(val bytes: ByteArray, val wrapped: Boolean)

/**
 * Anti-tamper keys Google handed out, per package and version code, kept the way Phonesky keeps them: the protection
 * key sits in [keyStore] under `anti_tamper_protection_key_<package>_<versionCode>` and only the payload it encrypts is
 * stored here, so the VM key itself is never written in the clear. Only successful answers are cached.
 */
internal class AntiTamperKeyCache(private val prefs: SharedPreferences, private val keyStore: ProtectionKeyStore) {

    /** The cached VM key and its import mode, or null; an entry whose protection key is gone or no longer decrypts is dropped. */
    fun load(packageName: String, versionCode: Int): AntiTamperKey? {
        val stored = prefs.getString(entryKey(packageName, versionCode), null) ?: return null
        return try {
            val mode = stored.substringBefore(':', "")
            val payload = Base64.getDecoder().decode(stored.substringAfter(':'))
            val protectionKey = keyStore.key(alias(packageName, versionCode)) ?: error("Protection key missing")
            AntiTamperKey(
                bytes = SecureDataTransferClient.decryptKeyPayload(payload, protectionKey),
                wrapped = mode == MODE_WRAPPED,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Dropping cached anti-tamper key for $packageName:$versionCode (${e.javaClass.simpleName})")
            evict(packageName, versionCode)
            null
        }
    }

    /**
     * Imports the protection key of a successful answer, decrypts the VM key with it and caches the payload. Throws when
     * a wrapped protection key cannot be imported or used, so the caller can ask again without a wrapping key.
     */
    fun store(packageName: String, versionCode: Int, keyData: AntiTamperEncryptionKeyData): AntiTamperKey {
        require(keyData.status == SecureDataTransferClient.STATUS_SUCCESS) { "Not a key: status ${keyData.status}" }
        val payload = keyData.encrypted_key_payload?.toByteArray() ?: error("No encrypted key payload")
        val alias = alias(packageName, versionCode)
        val wrapped = keyData.wrapped_protection_key
        val unwrapped = keyData.unwrapped_protection_key
        val mode: String
        val key = when {
            wrapped != null -> {
                mode = MODE_WRAPPED
                try {
                    keyStore.importWrapped(alias, wrapped.toByteArray())
                    SecureDataTransferClient.decryptKeyPayload(payload, keyStore.key(alias) ?: error("Wrapped key not imported"))
                } catch (e: Exception) {
                    runCatching { keyStore.delete(alias) }
                    throw e
                }
            }
            unwrapped != null -> {
                mode = MODE_UNWRAPPED
                val rawProtectionKey = unwrapped.toByteArray()
                try {
                    keyStore.importUnwrapped(alias, rawProtectionKey)
                    SecureDataTransferClient.decryptKeyPayload(payload, keyStore.key(alias) ?: error("Key not imported"))
                } catch (e: Exception) {
                    // The answer is still good: hand it out, but keep nothing that would need the key in the clear.
                    Log.w(TAG, "Could not keep the protection key for $packageName:$versionCode (${e.javaClass.simpleName})")
                    runCatching { keyStore.delete(alias) }
                    return AntiTamperKey(
                        bytes = SecureDataTransferClient.decryptKeyPayload(payload, SecretKeySpec(rawProtectionKey, "AES")),
                        wrapped = false,
                    )
                }
            }
            else -> error("No protection key")
        }
        val stale = prefs.all.keys.filter { it.startsWith("$packageName:") && it != entryKey(packageName, versionCode) }
        prefs.edit {
            stale.forEach { remove(it) }
            putString(entryKey(packageName, versionCode), "$mode:${Base64.getEncoder().encodeToString(payload)}")
        }
        for (entry in stale) {
            entry.substringAfter(':').toIntOrNull()?.let { runCatching { keyStore.delete(alias(packageName, it)) } }
        }
        return AntiTamperKey(bytes = key, wrapped = mode == MODE_WRAPPED)
    }

    fun evict(packageName: String, versionCode: Int) {
        prefs.edit { remove(entryKey(packageName, versionCode)) }
        runCatching { keyStore.delete(alias(packageName, versionCode)) }
    }

    companion object {
        const val PREFERENCES = "anti_tamper_keys"
        private const val MODE_WRAPPED = "wrapped"
        private const val MODE_UNWRAPPED = "unwrapped"

        fun alias(packageName: String, versionCode: Int) = "anti_tamper_protection_key_${packageName}_$versionCode"
        private fun entryKey(packageName: String, versionCode: Int) = "$packageName:$versionCode"
    }
}
