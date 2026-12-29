/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.identitycredentials

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.identitycredentials.CallingAppInfoParcelable
import com.google.android.gms.identitycredentials.CreateCredentialHandle
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICredentialProviderService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val CONDITIONAL_TAG = "IdentityCondCreate"
private const val CONDITIONAL_CREATE_TIMEOUT_MS = 5_000L
private const val BIND_FLAGS_GMS_EVENTS_SERVICE = Context.BIND_AUTO_CREATE or Context.BIND_ABOVE_CLIENT
private const val BIND_IDLE = 0
private const val BIND_IN_PROGRESS = 1
private const val BIND_BOUND = 2
private const val BIND_UNBOUND = 3

class ConditionalCreateClient(
    private val context: Context,
    private val providerLookup: (Context) -> CredentialProviderInfo? = CredentialProviderDiscovery::getPrimaryProvider,
    private val bindServiceFn: (Context, Intent, ServiceConnection, Int) -> Boolean = { ctx, intent, conn, flags ->
        ctx.bindService(intent, conn, flags)
    },
    private val unbindServiceFn: (Context, ServiceConnection) -> Unit = { ctx, conn ->
        ctx.unbindService(conn)
    },
    private val timeoutMs: Long = CONDITIONAL_CREATE_TIMEOUT_MS,
    private val elapsedRealtimeFn: () -> Long = SystemClock::elapsedRealtime,
) {
    fun execute(
        clientPackageName: String,
        request: CreateCredentialRequest,
        callback: IIdentityCredentialCallbacks,
        coroutineScope: CoroutineScope,
    ) {
        val provider = providerLookup(context)
        if (provider == null) {
            Log.d(CONDITIONAL_TAG, "No primary credential provider found for conditional create")
            deliverFailure(callback, "No primary provider found")
            return
        }

        if (request.type != CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL) {
            Log.w(CONDITIONAL_TAG, "Unsupported conditional create credential type: ${request.type}")
            deliverFailure(callback, "Unsupported credential type or version")
            return
        }

        val eventsServiceComponent = provider.eventsServiceComponent
        if (eventsServiceComponent == null || !provider.supportsEventsFor(listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL))) {
            Log.w(CONDITIONAL_TAG, "Primary provider ${provider.serviceComponent} is not valid for conditional public key create")
            deliverFailure(callback, "Provider is not valid")
            return
        }

        val deadlineElapsedMs = elapsedRealtimeFn() + timeoutMs
        val isInternalProvider = eventsServiceComponent.packageName == context.packageName
        val settled = AtomicBoolean(false)
        val bindState = AtomicInteger(BIND_IDLE)
        val cancelHookRef = AtomicReference<IBinder?>(null)
        val failedOrCancelled = AtomicBoolean(false)
        val timeoutJobRef = AtomicReference<Job?>(null)

        fun fireCancelHook() {
            val hook = cancelHookRef.getAndSet(null) ?: return
            val data = Parcel.obtain()
            try {
                hook.transact(CredentialProviderDiscovery.TX_CANCEL_REQUEST, data, null, IBinder.FLAG_ONEWAY)
            } catch (e: Exception) {
                Log.d(CONDITIONAL_TAG, "Failed to signal per-request cancellation", e)
            } finally {
                data.recycle()
            }
        }

        val requestLifecycleBinder = if (isInternalProvider) {
            object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == CredentialProviderDiscovery.TX_REGISTER_CANCEL_HOOK) {
                        val hook = data.readStrongBinder()
                        reply?.writeNoException()
                        if (hook != null) {
                            cancelHookRef.set(hook)
                            if (failedOrCancelled.get()) {
                                fireCancelHook()
                            }
                        }
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
        } else {
            null
        }

        val enrichedCandidateQuery = Bundle(request.candidateQueryData).apply {
            putBundle(
                CredentialProviderDiscovery.EXTRA_CALLING_APP_INFO,
                buildCallingAppInfoBundle(context, clientPackageName, request.origin),
            )
            if (isInternalProvider) {
                putLong(
                    CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS,
                    deadlineElapsedMs,
                )
                requestLifecycleBinder?.let {
                    putBinder(CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_REQUEST_LIFECYCLE, it)
                }
            }
        }
        val enrichedRequest = CreateCredentialRequest(
            request.type,
            request.credentialData,
            enrichedCandidateQuery,
            request.origin,
            request.requestJson,
            request.resultReceiver,
        )

        val bindIntent = Intent()
            .setComponent(eventsServiceComponent)
            .setAction(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
            .putExtra(
                CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
            )

        lateinit var connection: ServiceConnection
        val callerBinder = callback.asBinder()
        val callerDeathRecipient = AtomicReference<IBinder.DeathRecipient?>(null)

        fun releaseBinding() {
            if (bindState.compareAndSet(BIND_IDLE, BIND_UNBOUND)) return
            if (bindState.compareAndSet(BIND_BOUND, BIND_UNBOUND)) {
                runCatching { unbindServiceFn(context, connection) }
                    .onFailure { Log.d(CONDITIONAL_TAG, "Unbind failed for $eventsServiceComponent", it) }
            }
        }

        fun settle(status: Status, handle: CreateCredentialHandle?): Boolean {
            if (!settled.compareAndSet(false, true)) return false
            timeoutJobRef.getAndSet(null)?.cancel()
            callerDeathRecipient.getAndSet(null)?.let { recipient ->
                runCatching { callerBinder.unlinkToDeath(recipient, 0) }
            }
            if (!status.isSuccess) {
                failedOrCancelled.set(true)
                fireCancelHook()
            } else {
                cancelHookRef.set(null)
            }
            val deliveredToCaller = runCatching {
                callback.onCreateCredential(status, handle, ApiMetadata.SKIP)
                true
            }.onFailure {
                Log.w(CONDITIONAL_TAG, "Failed to deliver conditional create callback", it)
            }.getOrDefault(false)
            releaseBinding()
            return deliveredToCaller
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (settled.get()) return
                val remote = service?.let { ICredentialProviderService.Stub.asInterface(it) }
                if (remote == null) {
                    Log.w(CONDITIONAL_TAG, "Failed to get ICredentialProviderService binder for $eventsServiceComponent")
                    settle(internalError("Failed to handle request: $request"), null)
                    return
                }

                val certificates = getPackageCertificates(context, clientPackageName)
                if (certificates.isEmpty()) {
                    Log.w(CONDITIONAL_TAG, "Failed to get signing certificates for calling package: $clientPackageName")
                    settle(internalError("Failed to handle request: $request"), null)
                    return
                }

                val callingAppInfo = CallingAppInfoParcelable(clientPackageName, certificates, request.origin)
                val remoteCallback = object : ICreateCredentialCallbacks.Stub() {
                    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                        if (code == FIRST_CALL_TRANSACTION) {
                            data.enforceInterface(DESCRIPTOR)
                            reply?.writeNoException()
                            onSuccess()
                            return true
                        }
                        return super.onTransact(code, data, reply, flags)
                    }

                    override fun onSuccess() {
                        settle(internalError("onSuccess is not supported for v1"), null)
                    }

                    override fun onFailure(errorType: String?, errorMessage: String?) {
                        settle(internalError(errorMessage), null)
                    }

                    override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: PendingIntent?) {
                        if (response == null || pendingIntent == null) {
                            settle(internalError("CreateCredentialResponse is null"), null)
                        } else {
                            val delivered = settle(Status.SUCCESS, CreateCredentialHandle(null, response))
                            if (isInternalProvider && !delivered) {
                                throw IllegalStateException("Conditional create response not delivered to caller")
                            }
                        }
                    }
                }

                val identity = Binder.clearCallingIdentity()
                try {
                    remote.onCreateCredentialRequest(enrichedRequest, callingAppInfo, remoteCallback)
                } catch (e: Exception) {
                    Log.w(CONDITIONAL_TAG, "Remote onCreateCredentialRequest threw", e)
                    settle(internalError(e.message ?: "Failed to handle request"), null)
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!settled.get()) {
                    Log.w(CONDITIONAL_TAG, "Provider events service disconnected while request pending: $name")
                    settle(internalError("Provider service disconnected"), null)
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                if (!settled.get()) {
                    Log.w(CONDITIONAL_TAG, "Provider events service binding died while request pending: $name")
                    settle(internalError("Provider service disconnected"), null)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                if (!settled.get()) {
                    Log.w(CONDITIONAL_TAG, "Provider events service returned null binding: $name")
                    settle(internalError("Failed to bind to remote service"), null)
                }
            }
        }

        val deathRecipient = IBinder.DeathRecipient {
            Log.w(CONDITIONAL_TAG, "Caller binder died while conditional create pending for $eventsServiceComponent")
            settle(internalError("Caller process disconnected"), null)
        }
        try {
            callerDeathRecipient.set(deathRecipient)
            callerBinder.linkToDeath(deathRecipient, 0)
        } catch (e: Exception) {
            callerDeathRecipient.set(null)
            Log.w(CONDITIONAL_TAG, "Caller binder death registration failed before binding $eventsServiceComponent", e)
            settle(internalError("Caller process disconnected"), null)
            return
        }
        if (!bindState.compareAndSet(BIND_IDLE, BIND_IN_PROGRESS)) return
        if (settled.get()) {
            bindState.set(BIND_UNBOUND)
            return
        }

        Log.d(CONDITIONAL_TAG, "Binding to conditional create events service: $eventsServiceComponent")
        var bindThrew = false
        val bound = try {
            bindServiceFn(context, bindIntent, connection, BIND_FLAGS_GMS_EVENTS_SERVICE)
        } catch (e: SecurityException) {
            bindThrew = true
            Log.w(CONDITIONAL_TAG, "SecurityException binding to $eventsServiceComponent", e)
            false
        } catch (e: Exception) {
            bindThrew = true
            Log.w(CONDITIONAL_TAG, "Exception binding to $eventsServiceComponent", e)
            false
        }

        if (bindThrew) {
            bindState.set(BIND_UNBOUND)
            settle(internalError("Failed to bind to remote service"), null)
            return
        }

        // Per Android Context.bindService contract, both `true` and `false` return values
        // register the ServiceConnection and require a matching unbindService() call.
        if (!bindState.compareAndSet(BIND_IN_PROGRESS, BIND_BOUND)) {
            releaseBinding()
            return
        }

        if (!bound) {
            settle(internalError("Failed to bind to remote service"), null)
            releaseBinding()
            return
        }

        if (settled.get()) {
            releaseBinding()
            return
        }

        if (!settled.get()) {
            val job = coroutineScope.launch {
                delay(timeoutMs)
                if (!settled.get()) {
                    Log.w(CONDITIONAL_TAG, "Conditional create timed out waiting for $eventsServiceComponent")
                    settle(internalError("Timed out waiting for provider response"), null)
                }
            }
            timeoutJobRef.set(job)
            job.invokeOnCompletion {
                if (!settled.get()) {
                    Log.w(CONDITIONAL_TAG, "Conditional create scope cancelled while waiting for $eventsServiceComponent")
                    settle(internalError("Caller scope cancelled"), null)
                }
            }
            if (settled.get()) {
                timeoutJobRef.getAndSet(null)?.cancel()
            }
        }
    }

    private fun deliverFailure(callback: IIdentityCredentialCallbacks, message: String?) {
        runCatching { callback.onCreateCredential(internalError(message), null, ApiMetadata.SKIP) }
            .onFailure { Log.w(CONDITIONAL_TAG, "Failed to deliver conditional create error callback", it) }
    }

    companion object {
        internal fun internalError(message: String?): Status =
            Status(CommonStatusCodes.INTERNAL_ERROR, message)

        fun buildCallingAppInfoBundle(
            context: Context,
            callingPackage: String,
            origin: String?,
        ): Bundle = Bundle().apply {
            putString(CredentialProviderDiscovery.EXTRA_CREDENTIAL_REQUEST_ORIGIN, origin)
            putString(CredentialProviderDiscovery.EXTRA_CREDENTIAL_REQUEST_PACKAGE_NAME, callingPackage)
            if (Build.VERSION.SDK_INT >= 28) {
                val signingInfo: SigningInfo? = runCatching {
                    context.packageManager.getPackageInfo(callingPackage, PackageManager.GET_SIGNING_CERTIFICATES)?.signingInfo
                }.getOrNull()
                if (signingInfo != null) {
                    putParcelable(CredentialProviderDiscovery.EXTRA_CREDENTIAL_REQUEST_SIGNING_INFO, signingInfo)
                }
            }
        }

        internal fun getPackageCertificates(context: Context, packageName: String): List<ByteArray> = runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= 28) {
                val signingInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)?.signingInfo
                    ?: return@runCatching emptyList()
                val signatures = if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
                signatures?.map { it.toByteArray() } ?: emptyList()
            } else {
                @Suppress("DEPRECATION")
                val signatures = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)?.signatures
                signatures?.map { it.toByteArray() } ?: emptyList()
            }
        }.getOrDefault(emptyList())
    }
}
