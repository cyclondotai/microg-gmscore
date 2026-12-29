/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.gms.auth.api.credentials.credman.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.identitycredentials.CallingAppInfoParcelable
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.SignalCredentialStateRequest
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICredentialProviderService
import com.google.android.gms.identitycredentials.provider.ISignalCredentialStateCallbacks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.microg.gms.auth.credentials.provider.AndroidConditionalCreateBackend
import org.microg.gms.auth.credentials.provider.ConditionalCreateBackend
import org.microg.gms.auth.credentials.provider.ConditionalCreateErrors
import org.microg.gms.auth.credentials.provider.ConditionalCreateOperation
import org.microg.gms.auth.credentials.provider.ConditionalCreateOutcome
import org.microg.gms.identitycredentials.CredentialProviderDiscovery
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "GcpmCredEventsSvc"
private const val EVENTS_SERVICE_PROVIDER_KEY =
    "androidx.credentials.providerevents.service.EVENTS_SERVICE_PROVIDER_KEY"
private const val EVENTS_SERVICE_PROVIDER_VALUE =
    "androidx.credentials.providerevents.playservices.CredentialEventsProviderPlayServices"
private const val TYPE_SIGNAL_UNKNOWN =
    "android.credentials.SignalCredentialStateException.TYPE_UNKNOWN"
private const val DEFAULT_CONDITIONAL_CREATE_TIMEOUT_MS = 5_000L

/**
 * microG's Credential Provider Events service for Google Password Manager / synced passkeys,
 * matching com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService.
 */
open class GcpmCredentialProviderEventsService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRequests = ConcurrentHashMap<Job, AtomicBoolean>()

    internal open val workerDispatcher: CoroutineDispatcher get() = Dispatchers.IO

    internal open fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()

    internal open fun currentTimeMillis(): Long = System.currentTimeMillis()

    internal open fun createBackend(): ConditionalCreateBackend? =
        if (Build.VERSION.SDK_INT >= 34) AndroidConditionalCreateBackend(this) else null

    internal open fun isAuthorizedCallerUid(callingUid: Int): Boolean =
        callingUid == Process.myUid()

    internal open fun onRequestCompleted() = Unit

    private fun cancelActiveRequests() {
        val snapshot = activeRequests.entries.toList()
        for ((job, cancelled) in snapshot) {
            cancelled.set(true)
            job.cancel()
        }
    }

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
                        ConditionalCreateErrors.MSG_REQUEST_NOT_CONSTRUCTED,
                    )
                }
                return
            }
            val backend = createBackend()
            if (backend == null) {
                val failure = ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_NO_ACCOUNT)
                runCatching {
                    callback.onFailure(failure.errorType, failure.errorMessage)
                }
                return
            }
            val nowElapsed = elapsedRealtimeMs()
            val requestedDeadline = request.candidateQueryData.getLong(
                CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS,
                -1L,
            )
            val deadlineElapsedMs = if (requestedDeadline > 0L) {
                requestedDeadline
            } else {
                nowElapsed + DEFAULT_CONDITIONAL_CREATE_TIMEOUT_MS
            }
            val cancelled = AtomicBoolean(false)
            val jobRef = AtomicReference<Job?>(null)
            fun cancelThisRequest() {
                cancelled.set(true)
                jobRef.get()?.cancel()
            }
            val deathRecipient = IBinder.DeathRecipient { cancelThisRequest() }
            val callbackBinder = callback.asBinder()
            val linkedDeath = runCatching {
                callbackBinder.linkToDeath(deathRecipient, 0)
                true
            }.getOrDefault(false)

            // Register a per-request cancel hook with ConditionalCreateClient so caller death or timeout
            // cancels this exact request even when other clients keep this service bound (preventing onUnbind).
            val lifecycleBinder = request.candidateQueryData.getBinder(
                CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_REQUEST_LIFECYCLE,
            )
            if (lifecycleBinder != null) {
                val cancelHook = object : Binder() {
                    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                        if (code == CredentialProviderDiscovery.TX_CANCEL_REQUEST) {
                            cancelThisRequest()
                            return true
                        }
                        return super.onTransact(code, data, reply, flags)
                    }
                }
                val regData = Parcel.obtain()
                val regReply = Parcel.obtain()
                val registered = try {
                    regData.writeStrongBinder(cancelHook)
                    regData.setDataPosition(0)
                    lifecycleBinder.transact(CredentialProviderDiscovery.TX_REGISTER_CANCEL_HOOK, regData, regReply, 0)
                    regReply.setDataPosition(0)
                    regReply.readException()
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to register per-request cancel hook; aborting request", e)
                    false
                } finally {
                    regData.recycle()
                    regReply.recycle()
                }
                if (!registered) {
                    if (linkedDeath) runCatching { callbackBinder.unlinkToDeath(deathRecipient, 0) }
                    onRequestCompleted()
                    return
                }
            }

            fun checkActive() {
                val activeJob = jobRef.get()
                if (cancelled.get() || elapsedRealtimeMs() >= deadlineElapsedMs || (activeJob != null && !activeJob.isActive)) {
                    throw CancellationException("Conditional create timed out or cancelled")
                }
            }

            fun remainingMillis(): Long = deadlineElapsedMs - elapsedRealtimeMs()

            val job = serviceScope.launch(workerDispatcher, start = CoroutineStart.LAZY) {
                try {
                    val outcome = try {
                        ConditionalCreateOperation(backend, clockMillis = ::currentTimeMillis)
                            .execute(request, ::checkActive, ::remainingMillis)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Unhandled failure in ConditionalCreateOperation", e)
                        ConditionalCreateErrors.failure(
                            ConditionalCreateErrors.CODE_INTERNAL,
                            e.message ?: "Internal error.",
                        )
                    }
                    when (outcome) {
                        is ConditionalCreateOutcome.Success -> {
                            checkActive()
                            val pendingIntent = PendingIntent.getService(
                                applicationContext,
                                0,
                                Intent(),
                                PendingIntent.FLAG_IMMUTABLE,
                            )
                            val delivered = runCatching {
                                callback.onSuccessV2(outcome.response, pendingIntent)
                                true
                            }.onFailure {
                                Log.w(TAG, "Failed to deliver onSuccessV2 callback to caller", it)
                            }.getOrDefault(false)
                            if (delivered) {
                                // onSuccessV2 synchronously confirms downstream delivery to Chrome before
                                // ConditionalCreateClient unbinds, so do not let post-delivery onUnbind suppress
                                // a legitimately delivered passkey's history update and notification.
                                outcome.onDelivered()
                            }
                        }
                        is ConditionalCreateOutcome.Failure -> {
                            if (!cancelled.get() && elapsedRealtimeMs() < deadlineElapsedMs) {
                                runCatching { callback.onFailure(outcome.errorType, outcome.errorMessage) }
                                    .onFailure { Log.w(TAG, "Failed to send onFailure callback", it) }
                            }
                        }
                    }
                } catch (_: CancellationException) {
                    Log.d(TAG, "Conditional create cancelled or timed out before delivery")
                } finally {
                    jobRef.get()?.let { activeRequests.remove(it) }
                    if (linkedDeath) {
                        runCatching { callbackBinder.unlinkToDeath(deathRecipient, 0) }
                    }
                    onRequestCompleted()
                }
            }
            jobRef.set(job)
            activeRequests[job] = cancelled
            if (cancelled.get()) {
                activeRequests.remove(job)
                if (linkedDeath) {
                    runCatching { callbackBinder.unlinkToDeath(deathRecipient, 0) }
                }
                job.cancel()
                onRequestCompleted()
            } else {
                job.start()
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

    override fun onUnbind(intent: Intent?): Boolean {
        cancelActiveRequests()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cancelActiveRequests()
        serviceScope.cancel()
        super.onDestroy()
    }
}
