/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "AntiTamperKeys"

/**
 * An app's Pairip VM key for one version: from [cache], else from Google. Like Phonesky, it first asks for the
 * protection key wrapped for [keyStore]'s wrapping key, and asks once more without one when the keystore cannot import
 * or use the wrapped key. Concurrent requests for the same app version share the single in-flight fetch (including
 * refusals and failures), while later independent requests can retry.
 */
internal class AntiTamperKeyRepository(
    private val cache: AntiTamperKeyCache,
    private val keyStore: ProtectionKeyStore,
    private val fetch: suspend (packageName: String, versionCode: Int, wrappingKey: ByteArray?) -> AntiTamperEncryptionKeyData,
) {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<AntiTamperKey?>>()

    /** The decrypted AES VM key and its import mode, or null when Google answers anything but success. */
    suspend fun rawKey(packageName: String, versionCode: Int): AntiTamperKey? {
        val key = "$packageName:$versionCode"
        while (true) {
            val existing = inFlight[key]
            if (existing != null) return existing.await()

            val owned = CompletableDeferred<AntiTamperKey?>()
            val winner = inFlight.putIfAbsent(key, owned)
            if (winner != null) return winner.await()

            return try {
                val result = resolveUncoordinated(packageName, versionCode)
                owned.complete(result)
                result
            } catch (t: Throwable) {
                owned.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(key, owned)
            }
        }
    }

    private suspend fun resolveUncoordinated(packageName: String, versionCode: Int): AntiTamperKey? {
        cache.load(packageName, versionCode)?.let { return it }
        val wrappingKey = try {
            keyStore.wrappingKeySpki()
        } catch (e: Exception) {
            Log.w(TAG, "No wrapping key (${e.javaClass.simpleName}); asking for an unwrapped protection key")
            null
        }
        if (wrappingKey != null) {
            val keyData = fetch(packageName, versionCode, wrappingKey)
            if (keyData.status != SecureDataTransferClient.STATUS_SUCCESS) return refused(packageName, versionCode, keyData)
            try {
                return cache.store(packageName, versionCode, keyData)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Wrapped protection key for $packageName:$versionCode unusable (${e.javaClass.simpleName}); asking again unwrapped")
            }
        }
        val keyData = fetch(packageName, versionCode, null)
        if (keyData.status != SecureDataTransferClient.STATUS_SUCCESS) return refused(packageName, versionCode, keyData)
        return cache.store(packageName, versionCode, keyData)
    }

    private fun refused(packageName: String, versionCode: Int, keyData: AntiTamperEncryptionKeyData): AntiTamperKey? {
        val reason = when (keyData.status) {
            SecureDataTransferClient.STATUS_NOT_TRUSTED -> "not trusted"
            SecureDataTransferClient.STATUS_ENCRYPTION_KEY_NOT_REQUIRED -> "no key required"
            SecureDataTransferClient.STATUS_NOT_LICENSED -> "not licensed"
            else -> "status ${keyData.status}"
        }
        Log.w(TAG, "Google gave no anti-tamper key for $packageName:$versionCode: $reason")
        return null
    }
}
