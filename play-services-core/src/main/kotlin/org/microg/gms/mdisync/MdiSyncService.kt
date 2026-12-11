/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.content.Context
import android.os.Binder
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IAccountAccessor
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.mdisync.CallerInfo
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks
import com.google.android.gms.mdisync.internal.IMdiSyncService
import com.google.android.gms.mdisync.internal.SyncRequest
import com.google.android.gms.mdisync.internal.SyncResult
import com.google.android.gms.mdisync.internal.TeleportingSyncRequest
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.mobstore.MobStoreUriResolver
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private const val TAG = "MdiSyncService"

// Only advertise the implemented profile backend (do not advertise unimplemented mdisync_gis_backend).
internal val MDI_SYNC_FEATURES: Array<Feature>
    get() = arrayOf(
        Feature("mdisync_profile_backend", 1L)
    )

/**
 * GMS MDI Sync service (`com.google.android.gms.mdisync.service.START`, service ID 215).
 *
 * Implements OneGoogle's profile sync backend (`mdisync_profile_backend@1`) — operations 1
 * (`PROFILE_FORCE_SYNC`), 2 (`PROFILE_UPDATE_PERSON_ME`), and 3 (`PROFILE_UPDATE_PHOTO_ME`) —
 * so Google apps (Gmail, Maps, Photos, Messages, Keep, Contacts, etc.) sync, edit, and render
 * Google account profile info and avatars via MobStore (`profilesync/public/profile_info.pb`).
 */
class MdiSyncService : BaseService(TAG, GmsService.MDI_SYNC) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = try {
            PackageUtils.getAndCheckCallingPackage(this, request.packageName)
                ?: throw SecurityException("Missing package name")
        } catch (e: SecurityException) {
            Log.w(TAG, "Rejecting MdiSync bind for mismatched package ${request.packageName}", e)
            callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
            return
        }
        val appContext = applicationContext ?: this
        if (!MobStoreUriResolver.isGoogleOrPlatformCaller(appContext, packageName)) {
            Log.w(TAG, "Rejecting MdiSync bind for non-Google package $packageName")
            callback.onPostInitComplete(ConnectionResult.API_UNAVAILABLE, null, null)
            return
        }
        MdiProfilePeriodicSyncWorker.schedule(appContext)
        val resolvedAccount = request.account ?: request.accountAccessor?.let { accessorBinder ->
            runCatching { IAccountAccessor.Stub.asInterface(accessorBinder)?.account }.getOrNull()
        }
        val binder = MdiSyncServiceImpl(
            context = appContext,
            packageName = packageName,
            account = resolvedAccount,
            callerUid = Binder.getCallingUid()
        )
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            binder.asBinder(),
            ConnectionInfo().apply { features = MDI_SYNC_FEATURES }
        )
    }
}

internal class MdiSyncServiceImpl(
    private val context: Context,
    private val packageName: String,
    private val account: Account?,
    private val callerUid: Int,
    private val executor: Executor = defaultExecutor,
    private val syncHandler: ((Context, Account, Long) -> ByteArray)? = null,
    private val syncFutureHandler: (Context, Account, Long, Executor) -> CompletableFuture<ByteArray> = { ctx, acct, minFreshnessMillis, exec ->
        MdiProfileSyncManager.syncAccountFuture(
            context = ctx,
            account = acct,
            executor = exec,
            minFreshnessMillis = minFreshnessMillis
        ).thenApply { it.encode() }
    },
    private val updatePersonHandler: (Context, Account, ByteArray) -> ByteArray = { ctx, acct, data ->
        MdiProfileSyncManager.updatePersonMe(ctx, acct, data)
    },
    private val updatePhotoHandler: (Context, Account, ByteArray) -> ByteArray = { ctx, acct, data ->
        MdiProfileSyncManager.updatePhotoMe(ctx, acct, data)
    }
) : IMdiSyncService.Stub() {

    private fun checkCallerUid() {
        val actualUid = Binder.getCallingUid()
        if (actualUid != callerUid) {
            throw SecurityException("MdiSync binder belongs to uid $callerUid, not $actualUid")
        }
    }

    private fun replyMetadata(requestMetadata: ApiMetadata?): ApiMetadata =
        if (requestMetadata === ApiMetadata.SKIP) ApiMetadata.SKIP else ApiMetadata.DEFAULT

    override fun sync(
        callbacks: IMdiSyncCallbacks?,
        request: SyncRequest?,
        callerInfo: CallerInfo?,
        apiMetadata: ApiMetadata?
    ) {
        checkCallerUid()
        if (callbacks == null) return
        val replyMeta = replyMetadata(apiMetadata)
        if (request == null) {
            deliver(callbacks, Status(MDI_STATUS_MALFORMED_REQUEST, "Given request is malformed!"), null, ApiMetadata.SKIP)
            return
        }
        val op = request.operation
        if (op != SyncRequest.OPERATION_PROFILE_FORCE_SYNC &&
            op != SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME &&
            op != SyncRequest.OPERATION_PROFILE_UPDATE_PHOTO_ME
        ) {
            deliver(
                callbacks,
                Status(MDI_STATUS_UNSUPPORTED_OPERATION, "Unknown or unsupported sync operation requested!"),
                null,
                ApiMetadata.SKIP
            )
            return
        }
        val targetAccount = account
        if (targetAccount == null) {
            deliver(
                callbacks,
                Status(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!"),
                null,
                ApiMetadata.SKIP
            )
            return
        }

        if (op == SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME ||
            op == SyncRequest.OPERATION_PROFILE_UPDATE_PHOTO_ME
        ) {
            val payload = request.data
            if (payload == null) {
                deliver(
                    callbacks,
                    Status(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!"),
                    null,
                    ApiMetadata.SKIP
                )
                return
            }
            executor.execute {
                try {
                    val responseBytes = if (op == SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME) {
                        updatePersonHandler(context, targetAccount, payload)
                    } else {
                        updatePhotoHandler(context, targetAccount, payload)
                    }
                    deliver(callbacks, Status.SUCCESS, SyncResult(responseBytes), replyMeta)
                } catch (t: Throwable) {
                    deliverFailure(callbacks, op, t)
                }
            }
            return
        }

        val minFreshnessMillis = request.syncTimeMillis.coerceAtLeast(0L)
        val customSync = syncHandler
        if (customSync != null) {
            executor.execute {
                try {
                    val responseBytes = customSync(context, targetAccount, minFreshnessMillis)
                    deliver(callbacks, Status.SUCCESS, SyncResult(responseBytes), replyMeta)
                } catch (t: Throwable) {
                    deliverFailure(callbacks, op, t)
                }
            }
            return
        }
        val future = try {
            syncFutureHandler(context, targetAccount, minFreshnessMillis, executor)
        } catch (t: Throwable) {
            deliverFailure(callbacks, op, t)
            return
        }
        future.whenComplete { responseBytes, throwable ->
            if (throwable == null && responseBytes != null) {
                deliver(callbacks, Status.SUCCESS, SyncResult(responseBytes), replyMeta)
            } else {
                deliverFailure(callbacks, op, unwrapFailure(throwable))
            }
        }
    }

    override fun syncWithTeleport(
        callbacks: IMdiSyncCallbacks?,
        request: TeleportingSyncRequest?,
        callerInfo: CallerInfo?,
        apiMetadata: ApiMetadata?
    ) {
        sync(callbacks, request?.syncRequest, callerInfo, apiMetadata)
    }

    private fun unwrapFailure(t: Throwable?): Throwable {
        var cur = t ?: IllegalStateException("Null sync result")
        while ((cur is CompletionException || cur is ExecutionException) && cur.cause != null) {
            cur = cur.cause!!
        }
        return cur
    }

    private fun deliverFailure(
        callbacks: IMdiSyncCallbacks,
        op: Int,
        t: Throwable
    ) {
        when (t) {
            is MdiSyncException -> deliver(callbacks, Status(t.statusCode, t.message), null, ApiMetadata.SKIP)
            is InterruptedException -> {
                Thread.currentThread().interrupt()
                deliver(callbacks, Status(CommonStatusCodes.INTERRUPTED, "Sync was interrupted!"), null, ApiMetadata.SKIP)
            }
            is IOException -> deliver(callbacks, Status(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!"), null, ApiMetadata.SKIP)
            is OutOfMemoryError -> {
                Log.w(TAG, "MdiSync op=$op hit OOM for $packageName", t)
                deliver(callbacks, Status(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!"), null, ApiMetadata.SKIP)
            }
            else -> {
                Log.w(TAG, "MdiSync op=$op failed for $packageName", t)
                deliver(callbacks, Status(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!"), null, ApiMetadata.SKIP)
            }
        }
    }

    private fun deliver(
        callbacks: IMdiSyncCallbacks,
        status: Status,
        result: SyncResult?,
        apiMetadata: ApiMetadata
    ) {
        Log.d(TAG, "onSyncComplete for $packageName status=${status.statusCode} bytes=${result?.data?.size ?: 0}")
        try {
            callbacks.onSyncComplete(status, result, apiMetadata)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client died during MdiSync callback for $packageName", e)
        }
    }

    companion object {
        private val defaultExecutor: Executor = ThreadPoolExecutor(
            4,
            4,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue()
        ) { r ->
            Thread(r, "microg-mdisync-worker").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
        }
    }
}
