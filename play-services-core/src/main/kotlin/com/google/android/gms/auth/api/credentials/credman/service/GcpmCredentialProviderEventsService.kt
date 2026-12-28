/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.gms.auth.api.credentials.credman.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.google.android.gms.identitycredentials.CallingAppInfoParcelable
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.SignalCredentialStateRequest
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICredentialProviderService
import com.google.android.gms.identitycredentials.provider.ISignalCredentialStateCallbacks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.microg.gms.auth.credentials.provider.AndroidConditionalCreateBackend
import org.microg.gms.auth.credentials.provider.ConditionalCreateBackend
import org.microg.gms.auth.credentials.provider.ConditionalCreateOperation
import org.microg.gms.auth.credentials.provider.ConditionalCreateOutcome

private const val TAG = "GcpmCredEventsSvc"
private const val EVENTS_SERVICE_PROVIDER_KEY =
    "androidx.credentials.providerevents.service.EVENTS_SERVICE_PROVIDER_KEY"
private const val EVENTS_SERVICE_PROVIDER_VALUE =
    "androidx.credentials.providerevents.playservices.CredentialEventsProviderPlayServices"
private const val TYPE_SIGNAL_UNKNOWN =
    "android.credentials.SignalCredentialStateException.TYPE_UNKNOWN"

/**
 * microG's Credential Provider Events service for Google Password Manager / synced passkeys,
 * matching com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService.
 */
open class GcpmCredentialProviderEventsService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal open val workerDispatcher: CoroutineDispatcher get() = Dispatchers.IO

    internal open fun createBackend(): ConditionalCreateBackend? =
        if (Build.VERSION.SDK_INT >= 34) AndroidConditionalCreateBackend(this) else null

    internal open fun isAuthorizedCallerUid(callingUid: Int): Boolean =
        callingUid == Process.myUid()

    private val binder = object : ICredentialProviderService.Stub() {
        override fun onCreateCredentialRequest(
            request: CreateCredentialRequest?,
            callingAppInfo: CallingAppInfoParcelable?,
            callback: ICreateCredentialCallbacks?,
        ) {
            if (!isAuthorizedCallerUid(Binder.getCallingUid())) {
                Log.w(TAG, "Ignoring onCreateCredentialRequest from unauthorized uid=${Binder.getCallingUid()}")
                return
            }
            if (callback == null) return
            if (request == null || callingAppInfo == null) {
                runCatching {
                    callback.onFailure(
                        ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
                        "Request could not be constructed",
                    )
                }
                return
            }
            val backend = createBackend()
            if (backend == null) {
                runCatching {
                    callback.onFailure(
                        ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
                        ConditionalCreateOperation.MSG_CONDITIONS_NOT_MET,
                    )
                }
                return
            }
            serviceScope.launch(workerDispatcher) {
                val outcome = runCatching {
                    ConditionalCreateOperation(backend).execute(request)
                }.getOrElse { e ->
                    Log.w(TAG, "Unhandled failure in ConditionalCreateOperation", e)
                    ConditionalCreateOutcome.Failure(
                        ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
                        e.message ?: "Internal error.",
                    )
                }
                when (outcome) {
                    is ConditionalCreateOutcome.Success -> {
                        val pendingIntent = PendingIntent.getService(
                            applicationContext,
                            0,
                            Intent(),
                            PendingIntent.FLAG_IMMUTABLE,
                        )
                        runCatching { callback.onSuccessV2(outcome.response, pendingIntent) }
                            .onFailure { Log.w(TAG, "Failed to send onSuccessV2 callback", it) }
                    }
                    is ConditionalCreateOutcome.Failure -> {
                        runCatching { callback.onFailure(outcome.errorType, outcome.errorMessage) }
                            .onFailure { Log.w(TAG, "Failed to send onFailure callback", it) }
                    }
                }
            }
        }

        override fun onSignalCredentialStateRequest(
            request: SignalCredentialStateRequest?,
            callingAppInfo: CallingAppInfoParcelable?,
            callback: ISignalCredentialStateCallbacks?,
        ) {
            if (!isAuthorizedCallerUid(Binder.getCallingUid())) {
                Log.w(TAG, "Ignoring onSignalCredentialStateRequest from unauthorized uid=${Binder.getCallingUid()}")
                return
            }
            callback ?: return
            runCatching {
                callback.onFailure(TYPE_SIGNAL_UNKNOWN, "Signal credential state is not supported.")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.getStringExtra(EVENTS_SERVICE_PROVIDER_KEY) != EVENTS_SERVICE_PROVIDER_VALUE) {
            return null
        }
        return binder
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
