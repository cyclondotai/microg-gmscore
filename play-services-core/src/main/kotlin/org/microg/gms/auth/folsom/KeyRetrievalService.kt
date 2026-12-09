/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.folsom

import android.content.Context
import android.content.Intent
import android.accounts.Account
import android.app.KeyguardManager
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.Parcel
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.app.PendingIntent
import android.os.Build
import androidx.core.app.PendingIntentCompat
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.folsom.ProductKey
import com.google.android.gms.auth.folsom.RecoveryRequest
import com.google.android.gms.auth.folsom.RecoveryResult
import com.google.android.gms.auth.folsom.SecurityDomainMember
import com.google.android.gms.auth.folsom.SharedKey
import com.google.android.gms.auth.folsom.internal.IBooleanCallback
import com.google.android.gms.auth.folsom.internal.IByteArrayCallback
import com.google.android.gms.auth.folsom.internal.IByteArrayListCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalConsentCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalService
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalSyncStatusCallback
import com.google.android.gms.auth.folsom.internal.IProductKeyCallback
import com.google.android.gms.auth.folsom.internal.IRecoveryResultCallback
import com.google.android.gms.auth.folsom.internal.ISecurityDomainMembersCallback
import com.google.android.gms.auth.folsom.internal.ISharedKeyCallback
import com.google.android.gms.auth.folsom.internal.IStringListCallback
import com.google.android.gms.common.Feature
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import org.microg.gms.credential.onResultOneWay
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.microg.gms.AbstractGmsServiceBroker
import org.microg.gms.auth.folsom.utils.LocalKeyManager
import org.microg.gms.auth.folsom.utils.FolsomDomainPolicy
import org.microg.gms.auth.folsom.ui.SecurityDomainLifecycleActivity
import org.microg.gms.auth.folsom.utils.FolsomConsentPhase
import org.microg.gms.passwords.DomainLifecycleKind
import org.microg.gms.passwords.RecoveryRestoreClient
import org.microg.gms.passwords.RecoveryRestoreFailure
import org.microg.gms.passwords.RecoverableVaultTransport
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.common.negotiatedFeatures
import org.microg.gms.utils.warnOnTransactionIssues
import java.util.UUID
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val TAG = "KeyRetrievalService"

private const val KEY_SECURITY_DOMAIN = "SECURITY_DOMAIN"
private const val KEY_SESSION_ID = "SESSION_ID"
private const val KEY_OFFER_RESET = "OFFER_RESET"
private const val KEY_UTM_SOURCE = "UTM_SOURCE"
private const val KEY_UTM_MEDIUM = "UTM_MEDIUM"
private const val KEY_UTM_CAMPAIGN = "UTM_CAMPAIGN"

/** The folsom module features (GMS 26.45.31 ChimeraManifest) of the operations implemented here. */
internal val FOLSOM_SUPPORTED_FEATURES = arrayOf(
    Feature("key_retrieval", 2L),
    Feature("get_domain_state", 1),
    Feature("reset_security_domain", 2L),
    Feature("lskf_consent", 1L),
    Feature("start_recovery", 3L),
    Feature("generate_open_vault_request", 1L),
    Feature("list_recovered_security_domains", 1L),
    Feature("recoverability_fix", 2L),
)

/** GMS answers getKeyMaterial without keys by the domain's recoverability, always with the recovery ticket. */
internal fun noKeysStatus(domainStatus: DomainStatus, resolution: PendingIntent?): Status = when (domainStatus) {
    DomainStatus.NO_KEYS -> Status(ERROR_CODE_EMPTY_DOMAIN, "Empty domain", resolution)
    DomainStatus.NOT_RECOVERABLE -> Status(ERROR_CODE_DOMAIN_NOT_RETRIEVABLE, "Domain is not retrievable", resolution)
    else -> Status(ERROR_CODE_NO_KEYS, "No shared keys available", resolution)
}

/**
 * getProductDetails returns the security domain's state as GMS stores it (proto3 SecurityDomainState): the
 * degraded marker is present even when false, and its flag is written only when set.
 */
internal fun productDetails(state: SecurityDomainState?): ByteArray {
    if (state == null) return byteArrayOf()
    val out = java.io.ByteArrayOutputStream()
    state.degraded?.let { degraded ->
        out.write(0x0a)
        if (degraded.isDegraded == true) { out.write(2); out.write(0x08); out.write(1) } else out.write(0)
    }
    state.stateEnum?.let { value ->
        out.write(0x18)
        var v = value.toLong() and 0xffffffffL
        if (value < 0) v = value.toLong()
        while (v and 0x7fL.inv() != 0L) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
        out.write(v.toInt())
    }
    return out.toByteArray()
}

/**
 * GMS GetProductDetails (atvl) answers SUCCESS in every case: a failed domain refresh yields no bytes, and so does an
 * account or caller check that fails after the read, so its details are never released.
 */
internal suspend fun productDetailsOrEmpty(read: suspend () -> ByteArray): ByteArray = try { read() } catch (e: Exception) {
    Log.w(TAG, "getProductDetails failed: ${e::class.simpleName}")
    ByteArray(0)
}

/** joinSecurityDomain failures as GMS reports them. */
internal fun joinFailureStatus(failure: Throwable): Status = Status(when {
    // Wire's GrpcException extends IOException, so classify gRPC statuses before generic network I/O errors.
    failure is com.squareup.wire.GrpcException -> if (failure.grpcStatus in setOf(com.squareup.wire.GrpcStatus.UNAVAILABLE,
        com.squareup.wire.GrpcStatus.DEADLINE_EXCEEDED)) CommonStatusCodes.NETWORK_ERROR else CommonStatusCodes.INTERNAL_ERROR
    failure is java.io.IOException -> CommonStatusCodes.NETWORK_ERROR
    failure is org.microg.gms.passwords.VaultLockedException -> ERROR_CODE_NO_KEYS
    else -> CommonStatusCodes.INTERNAL_ERROR
}, "Can't join security domain.")

class KeyRetrievalService : LifecycleService() {
    // BaseService logs the complete GetServiceRequest, which may contain an account.
    // Retain its broker contract without putting recovery request metadata in logs.
    private val broker = object : AbstractGmsServiceBroker(EnumSet.of(GmsService.FOLSOM)) {
        override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
            this@KeyRetrievalService.handleServiceRequest(callback, request, service)
        }
    }
    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return broker.asBinder()
    }

    fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
        val bundle = request.extras
        val securityDomain = bundle?.getString(KEY_SECURITY_DOMAIN)
        if (securityDomain.isNullOrEmpty() || !FolsomDomainPolicy.valid(securityDomain)) {
            Log.w(TAG, "Security domain is not set")
            callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, android.os.Bundle())
            return
        }
        val admission = try {
            val caller = packageName ?: throw SecurityException()
            val identity = FolsomAndroidAdmission.identity(this, caller) ?: throw SecurityException()
            FolsomCallerAdmission(identity, securityDomain, Process.myUid()).also {
                it.checkTransaction(Binder.getCallingUid(), FolsomAndroidAdmission.identity(this, caller))
            }
        } catch (_: Exception) {
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        val selectedAccount = try { request.account?.let {
            if (it.type != "com.google") throw SecurityException()
            FolsomAndroidAdmission.account(this, it.name)
        } } catch (_: Exception) {
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        val sessionId = bundle.getString(KEY_SESSION_ID, UUID.randomUUID().toString())
        val offerReset = bundle.getBoolean(KEY_OFFER_RESET, false)
        val utm = FolsomUtm(bundle.getString(KEY_UTM_SOURCE), bundle.getString(KEY_UTM_MEDIUM), bundle.getString(KEY_UTM_CAMPAIGN))
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            KeyRetrievalServiceImpl(this, lifecycle, securityDomain, sessionId, offerReset, packageName!!, admission, selectedAccount, utm),
            ConnectionInfo().apply { features = request.negotiatedFeatures(FOLSOM_SUPPORTED_FEATURES) }
        )
    }
}

/** The enrollment page's campaign parameters from the connection bundle. */
internal data class FolsomUtm(val source: String? = null, val medium: String? = null, val campaign: String? = null)

internal class KeyRetrievalServiceImpl(
    private val context: Context,
    override val lifecycle: Lifecycle,
    private val domainId: String,
    private val sessionId: String,
    offerReset: Boolean,
    private val callerPackage: String,
    private val admission: FolsomCallerAdmission,
    private val selectedAccount: FolsomAccountFence?,
    private val utm: FolsomUtm = FolsomUtm(),
) : IKeyRetrievalService.Stub(), LifecycleOwner {
    /** GMS offers a reset in key retrieval for every domain but hw_protected unless the caller asks for it. */
    private val offerReset = offerReset || domainId != "hw_protected"
    private fun checkCurrent(fence: FolsomAccountFence? = selectedAccount) {
        admission.checkCurrent(FolsomAndroidAdmission.identity(context, callerPackage))
        fence?.check()
    }
    private fun accountFence(name: String): FolsomAccountFence {
        admission.checkTransaction(Binder.getCallingUid(), FolsomAndroidAdmission.identity(context, callerPackage))
        if (selectedAccount != null && name != selectedAccount.name) throw SecurityException("Recovery account differs from connection")
        return (selectedAccount ?: FolsomAndroidAdmission.account(context, name)).also { checkCurrent(it) }
    }

    override fun setConsent(callback: IKeyRetrievalConsentCallback?, accountName: String?, force: Boolean, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, cancellation ->
            val client = FolsomConsentClient(context, Account(fence.name, "com.google"), fence.userId, authorize)
            cancellation.set(client::cancel)
            client.set(domainId, force)
            val current = client.status()
            if (current.phase == FolsomConsentPhase.COMMITTED) Status.SUCCESS else consentResolution(fence, current)
        }) { status, result ->
            callback.onResult(if (status.isSuccess) result ?: Status.INTERNAL_ERROR else status, false)
        }
    }

    override fun getConsent(callback: IKeyRetrievalConsentCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, cancellation ->
            val client = FolsomConsentClient(context, Account(fence.name, "com.google"), fence.userId, authorize)
            cancellation.set(client::cancel); client.get(domainId)
        }) { status, actual -> callback.onResult(status, actual ?: false) }
    }

    override fun getSyncStatus(callback: IKeyRetrievalSyncStatusCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, _ ->
            FolsomSyncStatus(context, fence.name, fence.userId, domainId, authorize).read()
        }) { status, actual -> callback.onResult(status, actual ?: 0) }
    }

    private fun consentResolution(fence: FolsomAccountFence, current: FolsomConsentOwnerStatus): Status {
        checkCurrent(fence)
        val identity = FolsomAndroidAdmission.identity(context, callerPackage) ?: throw SecurityException()
        return FolsomDirect.consentResolution(context, fence, current, identity) { checkCurrent(fence) }
    }

    override fun markLocalKeysAsStale(callback: IKeyRetrievalCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) {
            callback?.onResult(Status.INTERNAL_ERROR)
            return
        }
        val fence = accountFence(accountName)
        lifecycleScope.launchWhenStarted {
            try {
                checkCurrent(fence)
                val localKeyManager = LocalKeyManager.getInstance(context)
                localKeyManager.markKeysStale(accountName, domainId, expectedUserId = fence.userId)
                checkCurrent(fence)
                callback?.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                Log.e(TAG, "markLocalKeysAsStale failed")
                callback?.onResult(Status(CommonStatusCodes.INTERNAL_ERROR))
            }
        }
    }

    override fun getKeyMaterial(callback: ISharedKeyCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) {
            Log.w(TAG, "getKeyMaterial: accountName is null or empty")
            callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR), emptyArray<SharedKey>())
            return
        }
        val fence = accountFence(accountName)
        fun errorResult(domainStatus: DomainStatus) {
            checkCurrent(fence)
            val errorStatus = noKeysStatus(domainStatus, context.recoveryPendingIntent(accountName, domainId, 1, sessionId, offerReset))
            checkCurrent(fence)
            callback?.onResult(errorStatus, emptyArray<SharedKey>())
        }
        lifecycleScope.launchWhenStarted {
            try {
                checkCurrent(fence)
                val localKeyManager = LocalKeyManager.getInstance(context)
                val domainStatus = localKeyManager.getDomainStatus(accountName, domainId)

                val localKeys = localKeyManager.getLocalKeysOrSync(context, accountName, domainId, sessionId, expectedUserId = fence.userId)
                checkCurrent(fence)
                if (localKeys.isEmpty()) {
                    Log.w(TAG, "getKeyMaterial: no keys available")
                    return@launchWhenStarted errorResult(domainStatus)
                }

                val validKeys = localKeys.filter { it.keyVersion != 0 }
                if (validKeys.isEmpty() && localKeys.any { it.keyVersion == 0 }) {
                    Log.w(TAG, "getKeyMaterial: only invalid keys (version=0) available")
                    return@launchWhenStarted errorResult(domainStatus)
                }

                val sharedKeys = validKeys.mapNotNull { key ->
                    val keyMaterial = key.keyMaterial?.toByteArray()
                    if (keyMaterial != null && keyMaterial.isNotEmpty()) {
                        SharedKey(key.keyVersion ?: 0, keyMaterial)
                    } else {
                        null
                    }
                }.toTypedArray()

                if (sharedKeys.isEmpty()) {
                    Log.w(TAG, "getKeyMaterial: no valid key material")
                    return@launchWhenStarted errorResult(domainStatus)
                }

                try {
                    checkCurrent(fence)
                    callback?.onResult(Status.SUCCESS, sharedKeys)
                } finally { if (!admission.sameUid) sharedKeys.forEach { it.keyMaterial?.fill(0) } }
            } catch (e: Exception) {
                Log.e(TAG, "getKeyMaterial failed")
                callback?.onResult(Status(CommonStatusCodes.INTERNAL_ERROR), emptyArray<SharedKey>())
            }
        }
    }

    override fun setKeyMaterial(callback: IKeyRetrievalCallback?, accountName: String?, keys: Array<out SharedKey?>?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty() || keys == null) { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR)); return }
        val fence = accountFence(accountName)
        val delivered = keys.filterNotNull().map { SharedKey(it.key, it.keyMaterial?.copyOf()) }
        lifecycleScope.launch(Dispatchers.IO) {
            val status = try {
                checkCurrent(fence)
                FolsomDirect.saveSharedKeys(context, fence, domainId, delivered)
                checkCurrent(fence)
                Status.SUCCESS
            } catch (e: Exception) {
                Log.w(TAG, "setKeyMaterial failed: ${e::class.simpleName}")
                Status(CommonStatusCodes.INTERNAL_ERROR)
            } finally { delivered.forEach { it.keyMaterial?.fill(0) } }
            try { callback?.onResult(status) } catch (_: Exception) { }
        }
    }

    override fun getRecoveredSecurityDomains(callback: IStringListCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, _ ->
            authorize()
            LocalKeyManager.getInstance(context).recoveredDomainIds(fence.name, fence.userId, domainId).toTypedArray()
                .also { authorize() }
        }) { status, domains -> callback.onResult(status, domains ?: emptyArray()) }
    }

    override fun startRecoveryOperation(callback: IRecoveryResultCallback?, request: RecoveryRequest?, metadata: ApiMetadata?) {
        if (callback == null) return
        sdkRecovery(callback.asBinder(), request, false) { status, result, _ -> callback.onResult(status, result) }
    }

    override fun listVaultsOperation(callback: IByteArrayListCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, cancel ->
            if (Build.VERSION.SDK_INT < 28) throw IllegalStateException("Vault service unavailable")
            val transport = RecoverableVaultTransport(context, Account(fence.name, "com.google"), fence.userId, authorize)
            cancel.set(transport::cancel); authorize()
            // anqu passes hgtt.a(6) ==4. Return actual serialized backups, never decrypted app keys.
            transport.list(sessionId, 4).also { authorize() }
        }) { status, vaults ->
            try { callback.onResult(status, if (admission.sameUid) vaults?.map { it.copyOf() } ?: emptyList() else vaults ?: emptyList()) }
            finally { vaults?.forEach { it.fill(0) } }
        }
    }

    override fun generateOpenVaultRequestOperation(callback: IByteArrayCallback?, request: RecoveryRequest?, metadata: ApiMetadata?) {
        if (callback == null) return
        sdkRecovery(callback.asBinder(), request, true) { status, _, bytes -> callback.onResult(status, bytes, ApiMetadata.DEFAULT) }
    }

    /** Read-only SDK operations retain the same package/signer/Gaia boundary across asynchronous I/O. */
    private fun <T> delegatedRead(accountName: String?, callbackBinder: IBinder,
        action: (FolsomAccountFence, () -> Unit, AtomicReference<(() -> Unit)?>) -> T, respond: (Status, T?) -> Unit) {
        if (accountName.isNullOrBlank()) { respond(Status(CommonStatusCodes.DEVELOPER_ERROR), null); return }
        val fence = try { accountFence(accountName) } catch (_: Exception) { respond(Status.INTERNAL_ERROR, null); return }
        val stopped = AtomicBoolean(false); val completed = AtomicBoolean(false)
        val cancellation = AtomicReference<(() -> Unit)?>(null); val job = AtomicReference<Job?>(null)
        val deadline = SystemClock.elapsedRealtime() + 120_000L; val handler = Handler(Looper.getMainLooper())
        fun cancel() { stopped.set(true); cancellation.getAndSet(null)?.invoke(); job.get()?.cancel() }
        fun deliver(status: Status, value: T? = null) {
            checkCurrent(fence)
            if (completed.compareAndSet(false, true)) respond(status, value)
        }
        val death = IBinder.DeathRecipient { cancel() }
        try { callbackBinder.linkToDeath(death, 0) } catch (_: Exception) { return }
        val timeout = Runnable { try { deliver(Status(CommonStatusCodes.TIMEOUT)) } catch (_: Exception) { }
            finally { cancel() } }
        handler.postDelayed(timeout, 120_000L)
        val running = lifecycleScope.launch(Dispatchers.IO) {
            val operation = currentCoroutineContext()[Job] ?: return@launch
            fun authorize() {
                operation.ensureActive()
                if (stopped.get() || SystemClock.elapsedRealtime() >= deadline) throw SecurityException("Recovery call expired")
                checkCurrent(fence)
            }
            try { authorize(); val value = action(fence, ::authorize, cancellation); authorize(); deliver(Status.SUCCESS, value) }
            catch (failure: Exception) { if (!stopped.get()) try {
                val status = if (failure is FolsomConsentRecoveryRequired) context.buildKeyRetrievalStatus(fence.name, failure.domain, 1, sessionId, offerReset) {
                    Status(38500, "No shared keys available", it)
                } else Status.INTERNAL_ERROR
                deliver(status)
            } catch (_: Exception) { } }
        }
        job.set(running); if (stopped.get()) running.cancel()
        running.invokeOnCompletion {
            stopped.set(true); cancellation.getAndSet(null)?.invoke(); handler.removeCallbacks(timeout)
            try { callbackBinder.unlinkToDeath(death, 0) } catch (_: Exception) { }
        }
    }

    /** The source SDK call delegates its admitted caller's owner authority and completes once. */
    private fun sdkRecovery(callbackBinder: IBinder, request: RecoveryRequest?, generate: Boolean,
        respond: (Status, RecoveryResult, ByteArray) -> Unit) {
        val input = try {
            if (domainId !in setOf("chromesync", "hw_protected")) throw IllegalArgumentException()
            FolsomRecoveryInput(request)
        } catch (_: Exception) {
            respond(Status(CommonStatusCodes.DEVELOPER_ERROR), RecoveryResult(13, 0), byteArrayOf()); return
        }
        val fence = try { accountFence(input.accountName) } catch (_: Exception) {
            input.close(); respond(Status.INTERNAL_ERROR, RecoveryResult(), byteArrayOf()); return
        }
        if (Build.VERSION.SDK_INT < 28) {
            input.close(); checkCurrent(fence)
            respond(if (generate) Status.INTERNAL_ERROR else Status.SUCCESS, RecoveryResult(16, 0), byteArrayOf()); return
        }
        val stopped = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val client = AtomicReference<RecoveryRestoreClient?>(null)
        val job = AtomicReference<Job?>(null)
        val deadline = SystemClock.elapsedRealtime() + 120_000L
        val handler = Handler(Looper.getMainLooper())
        fun cancel() {
            stopped.set(true); input.close(); client.get()?.cancel(); job.get()?.cancel()
        }
        fun deliver(status: Status, result: RecoveryResult = RecoveryResult(), bytes: ByteArray = byteArrayOf()) {
            // Mark delivery before invoking Binder: a callback transport failure never causes another completion.
            checkCurrent(fence)
            if (completed.compareAndSet(false, true)) respond(status, result, if (admission.sameUid) bytes.copyOf() else bytes)
        }
        val death = IBinder.DeathRecipient { cancel() }
        try { callbackBinder.linkToDeath(death, 0) } catch (_: Exception) { input.close(); return }
        val timeout = Runnable {
            try { deliver(Status(CommonStatusCodes.TIMEOUT)) } catch (_: Exception) { /* No result to a revoked caller. */ }
            finally { cancel() }
        }
        handler.postDelayed(timeout, 120_000L)
        val running = lifecycleScope.launch(Dispatchers.IO) {
            val operation = currentCoroutineContext()[Job] ?: return@launch
            fun authorize() {
                operation.ensureActive()
                if (stopped.get() || SystemClock.elapsedRealtime() >= deadline) throw SecurityException("Recovery call expired")
                checkCurrent(fence)
                val lock = context.getSystemService(KeyguardManager::class.java)
                if (!lock.isDeviceSecure || lock.isDeviceLocked || lock.isKeyguardLocked) throw SecurityException("Recovery device locked")
            }
            var generated: ByteArray? = null
            try {
                authorize()
                val native = RecoveryRestoreClient(context, Account(fence.name, "com.google"), fence.userId, domainId,
                    authorize = ::authorize, sdkMode = true)
                client.set(native); authorize()
                if (generate) {
                    // anqi/source4 creates a validation claim and closes the OS session. No OpenVault or import.
                    generated = native.generateSdkHashed(input.scopeDigest, input.ownedHash(), input.challenge)
                    authorize()
                    val local = LocalKeyManager.getInstance(context)
                    if (local.hasPendingDomainReset(fence.name, "chromesync") || local.hasPendingDomainReset(fence.name, "hw_protected"))
                        throw SecurityException("Recovery reset pending")
                    authorize(); deliver(Status.SUCCESS, bytes = generated ?: throw IllegalStateException())
                } else {
                    // anrb/source3 returns success only after every recovered supported domain was really imported.
                    val outcome = native.restoreSdkHashed(input.scopeDigest, input.ownedHash(), input.challenge)
                    val result = outcome.sdkResultCode ?: throw IllegalStateException("Recovery not confirmed")
                    if (result == 1 && !outcome.complete) throw IllegalStateException("Recovery not confirmed")
                    authorize()
                    val local = LocalKeyManager.getInstance(context)
                    if (local.hasPendingDomainReset(fence.name, "chromesync") || local.hasPendingDomainReset(fence.name, "hw_protected"))
                        throw SecurityException("Recovery reset pending")
                    authorize(); deliver(Status.SUCCESS, RecoveryResult(result, outcome.retryAfter))
                }
            } catch (failure: Exception) {
                if (!stopped.get()) try {
                    if (!generate && failure is RecoveryRestoreFailure && failure.sdkResult == 9) deliver(Status.SUCCESS, RecoveryResult(9, 0))
                    else deliver(Status.INTERNAL_ERROR)
                } catch (_: Exception) { /* A revoked/dead caller receives no result. */ }
            } finally { generated?.fill(0); client.getAndSet(null)?.cancel() }
        }
        job.set(running)
        if (stopped.get()) running.cancel()
        running.invokeOnCompletion {
            stopped.set(true); input.close(); client.getAndSet(null)?.cancel()
            handler.removeCallbacks(timeout)
            try { callbackBinder.unlinkToDeath(death, 0) } catch (_: Exception) { /* Already dead. */ }
        }
    }

    override fun joinSecurityDomain(callback: IStatusCallback?, accountName: String?, bytes: ByteArray?, type: Int, metadata: ApiMetadata?) {
        if (accountName.isNullOrBlank() || bytes == null || type !in 0..6 || domainId !in setOf("chromesync", "hw_protected")) {
            callback?.onResultOneWay(Status(CommonStatusCodes.DEVELOPER_ERROR)); return
        }
        val fence = accountFence(accountName)
        // FolsomDirect answers a screen-lock (type 3) hw_protected member without joining, for the page's bridge too.
        val publicKey = bytes.copyOf()
        lifecycleScope.launch(Dispatchers.IO) {
            val status = try {
                checkCurrent(fence)
                FolsomDirect.joinSecurityDomain(context, fence, domainId, publicKey, type)
                checkCurrent(fence)
                Status.SUCCESS
            } catch (e: Exception) {
                Log.w(TAG, "joinSecurityDomain failed: ${e::class.simpleName}")
                joinFailureStatus(e)
            }
            try { callback?.onResultOneWay(status) } catch (_: Exception) { }
        }
    }

    override fun resetSecurityDomain(callback: IStatusCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrBlank() || domainId !in setOf("chromesync", "hw_protected")) {
            callback?.onResultOneWay(Status(CommonStatusCodes.DEVELOPER_ERROR)); return
        }
        val fence = accountFence(accountName)
        try { callback?.onResultOneWay(lifecycleResolution(fence, DomainLifecycleKind.RESET)) }
        catch (_: Exception) { callback?.onResultOneWay(Status.INTERNAL_ERROR) }
    }

    private fun lifecycleResolution(fence: FolsomAccountFence, operation: DomainLifecycleKind,
        publicKey: ByteArray? = null, joinOptions: Int = 0): Status {
        checkCurrent(fence)
        val identity = FolsomAndroidAdmission.identity(context, callerPackage) ?: throw SecurityException()
        val intent = Intent(context, SecurityDomainLifecycleActivity::class.java).apply {
            data = android.net.Uri.Builder().scheme("microg-folsom").authority("lifecycle")
                .appendPath(UUID.randomUUID().toString()).build()
            putExtra("account", fence.name); putExtra("google_user_id", fence.userId)
            putExtra("security_domain", domainId); putExtra("lifecycle_action", operation.name)
            putExtra("external_public", publicKey?.copyOf()); putExtra("join_options", joinOptions)
            putExtra("lifecycle_caller", callerPackage); putExtra("lifecycle_uid", identity.uid)
            putExtra("lifecycle_signer", identity.certificate)
            putExtra("lifecycle_expires", SystemClock.elapsedRealtime() + 120_000)
            putExtra("lifecycle_boot", Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -2))
        }
        val resolution = PendingIntentCompat.getActivity(context, 0, intent, PendingIntent.FLAG_ONE_SHOT, false)
            ?: throw SecurityException("Recovery approval unavailable")
        checkCurrent(fence)
        return Status(CommonStatusCodes.SIGN_IN_REQUIRED, "Confirm this recovery operation on this phone", resolution)
    }

    override fun listSecurityDomainMembers(callback: ISecurityDomainMembersCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) {
            Log.w(TAG, "listSecurityDomainMembers: accountName is null or empty")
            callback?.onResult(Status.INTERNAL_ERROR, emptyArray<SecurityDomainMember>(), metadata ?: ApiMetadata.DEFAULT)
            return
        }
        val fence = accountFence(accountName)
        lifecycleScope.launchWhenStarted {
            try {
                checkCurrent(fence)
                val response = runCatching {
                    loadSecurityDomainMembers(context, accountName, sessionId, domainId)
                }.onFailure {
                    Log.w(TAG, "listSecurityDomainMembers: load error")
                }.getOrNull()

                checkCurrent(fence)
                if (response == null) {
                    // Transport failure is not authenticated evidence that recovery keys disappeared.
                    callback?.onResult(Status.INTERNAL_ERROR, emptyArray<SecurityDomainMember>(), ApiMetadata.DEFAULT)
                    return@launchWhenStarted
                }

                val memberList = response.members.map { member ->
                    SecurityDomainMember(
                        member.memberType ?: 0, member.memberMetadata?.encode() ?: byteArrayOf()
                    )
                }.toTypedArray()

                checkCurrent(fence)
                callback?.onResult(Status.SUCCESS, memberList, ApiMetadata.DEFAULT)
            } catch (e: Exception) {
                Log.e(TAG, "listSecurityDomainMembers failed")
                callback?.onResult(Status.INTERNAL_ERROR, emptyArray<SecurityDomainMember>(), ApiMetadata.DEFAULT)
            }
        }
    }

    override fun getDomainState(callback: IByteArrayCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) {
            Log.w(TAG, "getDomainState: accountName is null or empty")
            callback?.onResult(Status.INTERNAL_ERROR, byteArrayOf(), ApiMetadata.DEFAULT)
            return
        }
        val fence = accountFence(accountName)
        lifecycleScope.launchWhenStarted {
            try {
                checkCurrent(fence)
                val localKeyManager = LocalKeyManager.getInstance(context)
                try {
                    localKeyManager.updateLastFetchTimestamp(accountName, domainId, 0L)
                } catch (e: Exception) {
                    Log.w(TAG, "getDomainState: failed to reset timestamp, continuing")
                }
                var serverState: GetSecurityDomainResponse? = null
                var membersResponse: ListSecurityDomainMembersResponse? = null
                try {
                    serverState = getSecurityDomain(context, accountName, sessionId, domainId)
                    membersResponse = loadSecurityDomainMembers(context, accountName, sessionId, domainId)
                } catch (e: Exception) {
                    Log.e(TAG, "getDomainState: failed to sync domain state")
                }
                checkCurrent(fence)
                val computedState = localKeyManager.computeDomainStatus(accountName, domainId, serverState, membersResponse).also {
                    localKeyManager.setDomainStatus(accountName, domainId, it)
                    localKeyManager.updateLastFetchTimestamp(accountName, domainId, System.currentTimeMillis())
                }
                val responseBytes = serializeDomainStateResponse(computedState.code)
                checkCurrent(fence)
                callback?.onResult(Status.SUCCESS, responseBytes, ApiMetadata.DEFAULT)
            } catch (e: Exception) {
                Log.e(TAG, "getDomainState failed")
                val errorResponse = serializeDomainStateResponse(DomainStatus.UNKNOWN_ERROR.code)
                callback?.onResult(Status.INTERNAL_ERROR, errorResponse, ApiMetadata.DEFAULT)
            }
        }
    }

    override fun startUxFlow(callback: IKeyRetrievalCallback?, accountName: String?, type: Int, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) {
            callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR))
            return
        }
        val fence = accountFence(accountName)
        // Pinned anrc / GenericChimeraActivity.k: operation5 is the LSKF consent UX.
        if (type == 5) {
            if (callback == null) return
            delegatedRead(accountName, callback.asBinder(), { current, authorize, cancellation ->
                val client = FolsomConsentClient(context, Account(current.name, "com.google"), current.userId, authorize)
                cancellation.set(client::cancel)
                val resolution = consentResolution(current, client.prepare(domainId, true)).resolution ?: throw SecurityException()
                Status(CommonStatusCodes.SUCCESS, "UX flow PendingIntent retrieved.", resolution)
            }) { status, result -> callback.onResult(if (status.isSuccess) result ?: Status.INTERNAL_ERROR else status) }
            return
        }
        when (type) {
            2 -> lifecycleScope.launch(Dispatchers.IO) {
                // The fix page needs to know whether this phone still holds the domain's keys.
                val localKeyAvailable = try {
                    val keys = LocalKeyManager.getInstance(context)
                        .getLocalKeysOrSync(context, fence.name, domainId, sessionId, expectedUserId = fence.userId)
                    keys.isNotEmpty() && !(keys.size == 1 && (keys[0].keyVersion ?: 0) == 0)
                } catch (_: Exception) { false }
                val status = try {
                    checkCurrent(fence)
                    uxFlowStatus(context.recoveryPendingIntent(fence.name, domainId, 2, sessionId, localKeyAvailable = localKeyAvailable))
                } catch (_: Exception) { Status.INTERNAL_ERROR }
                try { callback?.onResult(status) } catch (_: Exception) { }
            }
            4 -> {
                val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val inline = Build.VERSION.SDK_INT >= 23 && keyguard?.isDeviceSecure == true
                val status = uxFlowStatus(context.recoveryPendingIntent(fence.name, domainId, 4, sessionId,
                    inlineLskfConsentPossible = inline, utmSource = utm.source, utmMedium = utm.medium, utmCampaign = utm.campaign))
                checkCurrent(fence)
                callback?.onResult(status)
            }
            else -> callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR, "Did not recognize operation type."))
        }
    }

    private fun uxFlowStatus(resolution: PendingIntent): Status =
        Status(CommonStatusCodes.SUCCESS, "UX flow PendingIntent retrieved.", resolution)

    override fun promptForLskfConsent(callback: IKeyRetrievalCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (callback == null) return
        delegatedRead(accountName, callback.asBinder(), { fence, authorize, _ ->
            // anqw checks stored coupled consent and locally readable positive-epoch keys first.
            FolsomDirect.promptForLskfConsent(context, fence, domainId, FolsomAndroidAdmission.identity(context, callerPackage), authorize)
        }) { status, result -> callback.onResult(if (status.isSuccess) result ?: Status.INTERNAL_ERROR else status) }
    }

    override fun canSilentlyAddGaiaPassword(callback: IBooleanCallback?, accountName: String?, metadata: ApiMetadata?) {
        callback?.onResult(Status.INTERNAL_ERROR, false)
    }

    override fun addGaiaPasswordMember(callback: IStatusCallback?, accountName: String?, metadata: ApiMetadata?) {
        callback?.onResultOneWay(Status.INTERNAL_ERROR)
    }

    override fun getProductDetails(callback: IByteArrayCallback?, accountName: String?, metadata: ApiMetadata?) {
        if (accountName.isNullOrEmpty()) { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR), byteArrayOf(), ApiMetadata.DEFAULT); return }
        val fence = accountFence(accountName)
        lifecycleScope.launch(Dispatchers.IO) {
            val details = productDetailsOrEmpty {
                checkCurrent(fence)
                productDetails(getSecurityDomain(context, fence.name, sessionId, domainId).state).also { checkCurrent(fence) }
            }
            try { callback?.onResult(Status.SUCCESS, details, ApiMetadata.DEFAULT) } catch (_: Exception) { }
        }
    }

    override fun getProductKeysOperation(callback: IProductKeyCallback?, accountName: String?, accountName2: String?, metadata: ApiMetadata?) {
        callback?.onResult(Status.INTERNAL_ERROR, emptyArray<ProductKey>(), metadata)
    }

    override fun createPrfMemberOperation(callback: IStatusCallback?, accountName: String?, bytes: ByteArray?, bytes2: ByteArray?, metadata: ApiMetadata?) {
        callback?.onResultOneWay(Status.INTERNAL_ERROR)
    }

    override fun addRecoveryContactToDependentKeychainOperation(callback: IStatusCallback?, accountName: String?, accountName2: String?, metadata: ApiMetadata?) {
        callback?.onResultOneWay(Status.INTERNAL_ERROR)
    }

    override fun createRetrievalPacketOperation(callback: IStatusCallback?, accountName: String?, accountName2: String?, bytes: ByteArray?, metadata: ApiMetadata?) {
        callback?.onResultOneWay(Status.INTERNAL_ERROR)
    }

    override fun setClaimantKeyOperation(callback: IStatusCallback?, accountName: String?, bytes: ByteArray?, bytes2: ByteArray?, metadata: ApiMetadata?) {
        callback?.onResultOneWay(Status.INTERNAL_ERROR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        admission.checkTransaction(Binder.getCallingUid(), FolsomAndroidAdmission.identity(context, callerPackage))
        selectedAccount?.check()
        return warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
    }
}
