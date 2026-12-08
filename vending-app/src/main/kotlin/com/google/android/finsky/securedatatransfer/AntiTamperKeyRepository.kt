/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "AntiTamperKeys"

/**
 * An app's Pairip VM key for one version: from [cache], else from Google. Like Phonesky, it first asks for the
 * protection key wrapped for [keyStore]'s wrapping key, and asks once more without one when the keystore cannot import
 * or use the wrapped key. Requests for the same app version wait for the one in flight and then share its cached key.
 */
internal class AntiTamperKeyRepository(
    private val cache: AntiTamperKeyCache,
    private val keyStore: ProtectionKeyStore,
    private val fetch: suspend (packageName: String, versionCode: Int, wrappingKey: ByteArray?) -> AntiTamperEncryptionKeyData,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** The raw AES VM key, or null when Google answers anything but success. Network and auth failures throw. */
    suspend fun rawKey(packageName: String, versionCode: Int): ByteArray? =
        locks.computeIfAbsent("$packageName:$versionCode") { Mutex() }.withLock {
            cache.load(packageName, versionCode)?.let { return@withLock it }
            val wrappingKey = try {
                keyStore.wrappingKeySpki()
            } catch (e: Exception) {
                Log.w(TAG, "No wrapping key (${e.javaClass.simpleName}); asking for an unwrapped protection key")
                null
            }
            if (wrappingKey != null) {
                val keyData = fetch(packageName, versionCode, wrappingKey)
                if (keyData.status != SecureDataTransferClient.STATUS_SUCCESS) return@withLock refused(packageName, versionCode, keyData)
                try {
                    return@withLock cache.store(packageName, versionCode, keyData)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Wrapped protection key for $packageName:$versionCode unusable (${e.javaClass.simpleName}); asking again unwrapped")
                }
            }
            val keyData = fetch(packageName, versionCode, null)
            if (keyData.status != SecureDataTransferClient.STATUS_SUCCESS) return@withLock refused(packageName, versionCode, keyData)
            cache.store(packageName, versionCode, keyData)
        }

    private fun refused(packageName: String, versionCode: Int, keyData: AntiTamperEncryptionKeyData): ByteArray? {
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
