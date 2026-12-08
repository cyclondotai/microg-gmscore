/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.crypto.tink.config.TinkConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.common.PackageUtils
import org.microg.gms.profile.ProfileManager
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "AntiTamperKeyTransfer"

/**
 * Play's anti-tamper key transfer service: apps protected by Pairip VM encryption bind it from their key import
 * activity on first start after every install or update, and get the key that decrypts their VM code.
 */
class AntiTamperKeyTransferService : LifecycleService() {
    private val protocol by lazy {
        val keyStore = AndroidProtectionKeyStore(this)
        val cache = AntiTamperKeyCache(getSharedPreferences(AntiTamperKeyCache.PREFERENCES, MODE_PRIVATE), keyStore)
        val repository = AntiTamperKeyRepository(cache, keyStore) { packageName, versionCode, wrappingKey ->
            SecureDataTransferClient.getAntiTamperKeyData(this, packageName, versionCode, wrappingKey)
        }
        AntiTamperKeyTransferProtocol(
            scope = lifecycleScope,
            checkCallingPackage = { PackageUtils.getAndCheckCallingPackage(this, it) },
            rawKey = repository::rawKey,
        )
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        ProfileManager.ensureInitialized(this)
        TinkConfig.register()
        return protocol
    }
}

/**
 * `IAntiTamperKeyTransferService` as Pairip's `KeyImportActiveClient` calls it. The client makes a synchronous call,
 * never reads the reply and waits for its listener with no timeout of its own, so every accepted call ends in exactly
 * one `onCompleted` within [timeoutMs]: the key, or an empty Bundle that shows the app's own error dialog.
 */
internal class AntiTamperKeyTransferProtocol(
    private val scope: CoroutineScope,
    /** The verified calling package for the claimed one, on the binder thread; throws or returns null to refuse. */
    private val checkCallingPackage: (String?) -> String?,
    private val rawKey: suspend (packageName: String, versionCode: Int) -> ByteArray?,
    private val timeoutMs: Long = RESULT_TIMEOUT_MS,
) : Binder() {
    init {
        attachInterface(null, DESCRIPTOR)
    }

    private class KeyRequest(val packageName: String, val versionCode: Int, val wrappingKey: ByteArray?)

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(DESCRIPTOR)
            return true
        }
        if (code != GET_WRAPPED_KEY && code != GET_UNWRAPPED_KEY) return super.onTransact(code, data, reply, flags)
        // Pairip writes one more int after the listener (0 on GET_WRAPPED_KEY, 1 on GET_UNWRAPPED_KEY); whatever
        // follows the listener is left unread, so an added argument never turns into a call nobody answers.
        val claimedPackage: String?
        val versionCode: Int
        val wrappingKey: ByteArray?
        val listener: IBinder
        try {
            data.enforceInterface(DESCRIPTOR)
            claimedPackage = data.readString()
            versionCode = data.readInt()
            wrappingKey = if (code == GET_WRAPPED_KEY) data.createByteArray() else null
            listener = data.readStrongBinder() ?: return false
        } catch (e: Exception) {
            Log.w(TAG, "Malformed anti-tamper key request (${e.javaClass.simpleName})")
            return false
        }
        val packageName = try {
            claimedPackage?.let(checkCallingPackage)
        } catch (e: Exception) {
            null
        }
        if (packageName == null || packageName != claimedPackage) {
            Log.w(TAG, "Refusing anti-tamper key for $claimedPackage to uid ${Binder.getCallingUid()}")
            deliver(listener, Bundle())
            return true
        }
        dispatch(KeyRequest(packageName, versionCode, wrappingKey), listener)
        return true
    }

    private fun dispatch(request: KeyRequest, listener: IBinder) {
        val delivered = AtomicBoolean(false)
        fun deliverOnce(result: Bundle) {
            if (delivered.compareAndSet(false, true)) deliver(listener, result)
        }
        // A fetch that outlives the timeout keeps going, so the app's next start finds its key cached.
        val work = scope.async(Dispatchers.IO) { answer(request) }
        scope.launch(Dispatchers.IO) {
            val result = withTimeoutOrNull(timeoutMs) { work.await() }
            if (result == null) Log.w(TAG, "Anti-tamper key for ${request.packageName}:${request.versionCode} timed out")
            deliverOnce(result ?: Bundle())
        }.invokeOnCompletion {
            // Also answers when the service's scope is cancelled before or while the call runs.
            deliverOnce(Bundle())
        }
    }

    private suspend fun answer(request: KeyRequest): Bundle = try {
        val key = rawKey(request.packageName, request.versionCode)
        when {
            key == null -> Bundle()
            request.wrappingKey != null && request.wrappingKey.isNotEmpty() -> try {
                Bundle().apply { putByteArray(KEY_WRAPPED_KEY, SecureKeyWrapperEncoder.wrap(key, request.wrappingKey)) }
            } catch (e: Exception) {
                // Pairip takes an unwrapped key on either transaction.
                Log.w(TAG, "Could not wrap the key for ${request.packageName} (${e.javaClass.simpleName}); sending it unwrapped")
                Bundle().apply { putByteArray(KEY_UNWRAPPED_KEY, key) }
            }
            else -> Bundle().apply { putByteArray(KEY_UNWRAPPED_KEY, key) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No anti-tamper key for ${request.packageName}:${request.versionCode}", e)
        Bundle()
    }

    private fun deliver(listener: IBinder, result: Bundle) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(LISTENER_DESCRIPTOR)
            data.writeInt(1)
            result.writeToParcel(data, 0)
            listener.transact(ON_COMPLETED, data, null, IBinder.FLAG_ONEWAY)
            Log.i(TAG, "Anti-tamper key result: ${result.keySet().firstOrNull() ?: "empty"}")
        } catch (e: Exception) {
            Log.w(TAG, "Anti-tamper key listener unreachable (${e.javaClass.simpleName})")
        } finally {
            data.recycle()
        }
    }

    companion object {
        const val DESCRIPTOR = "com.android.vending.securedatatransfer.IAntiTamperKeyTransferService"
        const val LISTENER_DESCRIPTOR = "com.android.vending.securedatatransfer.IAntiTamperKeyTransferResultListener"
        const val GET_WRAPPED_KEY = IBinder.FIRST_CALL_TRANSACTION
        const val GET_UNWRAPPED_KEY = IBinder.FIRST_CALL_TRANSACTION + 1
        const val ON_COMPLETED = IBinder.FIRST_CALL_TRANSACTION
        const val KEY_WRAPPED_KEY = "WRAPPED_KEY"
        const val KEY_UNWRAPPED_KEY = "UNWRAPPED_KEY"
        const val RESULT_TIMEOUT_MS = 45_000L
    }
}
