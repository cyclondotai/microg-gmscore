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
import java.util.concurrent.Executor
import java.util.concurrent.Executors

private const val TAG = "MdiSyncService"

// Matches stock GMS 26.11.36 MdiSync features (dcgb.java).
internal val MDI_SYNC_FEATURES: Array<Feature>
    get() = arrayOf(
        Feature("mdisync_gis_backend", 1L),
        Feature("mdisync_profile_backend", 1L)
    )

/**
 * GMS MDI Sync service (`com.google.android.gms.mdisync.service.START`, service ID 215).
 *
 * Implements OneGoogle's profile sync backend (`mdisync_profile_backend@1`) so Google apps
 * (Gmail, Maps, Photos, Messages, Keep, etc.) sync and render Google account profile info
 * and avatars via MobStore (`profilesync/public/profile_info.pb`).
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
    private val syncHandler: (Context, Account, Long) -> ByteArray = { ctx, acct, ts ->
        MdiProfileSyncManager.syncAccount(ctx, acct, nowMillis = ts).encode()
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
            deliver(callbacks, Status(MDI_STATUS_MALFORMED_REQUEST, "Given request is malformed!"), null, replyMeta)
            return
        }
        val op = request.operation
        if (op != SyncRequest.OPERATION_PROFILE_FORCE_SYNC) {
            deliver(
                callbacks,
                Status(MDI_STATUS_UNSUPPORTED_OPERATION, "Unknown or unsupported sync operation requested!"),
                null,
                replyMeta
            )
            return
        }
        val targetAccount = account
        if (targetAccount == null) {
            deliver(
                callbacks,
                Status(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!"),
                null,
                replyMeta
            )
            return
        }
        val syncTimeMillis = if (request.syncTimeMillis > 0L) request.syncTimeMillis else System.currentTimeMillis()
        executor.execute {
            try {
                val responseBytes = syncHandler(context, targetAccount, syncTimeMillis)
                deliver(callbacks, Status.SUCCESS, SyncResult(responseBytes), replyMeta)
            } catch (e: MdiSyncException) {
                deliver(callbacks, Status(e.statusCode, e.message), null, replyMeta)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                deliver(callbacks, Status(CommonStatusCodes.INTERRUPTED, "Sync was interrupted!"), null, replyMeta)
            } catch (e: IOException) {
                deliver(callbacks, Status(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!"), null, replyMeta)
            } catch (e: Exception) {
                Log.w(TAG, "MdiSync op=$op failed for $packageName", e)
                deliver(callbacks, Status(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!"), null, replyMeta)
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

    private fun deliver(
        callbacks: IMdiSyncCallbacks,
        status: Status,
        result: SyncResult?,
        apiMetadata: ApiMetadata
    ) {
        try {
            callbacks.onSyncComplete(status, result, apiMetadata)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client died during MdiSync callback for $packageName", e)
        }
    }

    companion object {
        private val defaultExecutor: Executor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "microg-mdisync-worker").apply { isDaemon = true }
        }
    }
}
