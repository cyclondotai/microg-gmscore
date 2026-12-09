/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.time

import android.os.Parcel
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.time.trustedtime.internal.IOnLatestTimeSignalCallback
import com.google.android.gms.time.trustedtime.internal.IOnRetrieveGlobalStateCallback
import com.google.android.gms.time.trustedtime.internal.ITrustedTimeService
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GmsTrustedTime"

internal val TRUSTED_TIME_FEATURES = arrayOf(Feature("trusted_time", 1))

/**
 * TrustedTime service 326 (`com.google.android.gms.time.trustedtime.service.START`): a time signal that does not
 * depend on the phone's clock setting. Google Messages stamps its MLS key packages for end-to-end encrypted RCS with
 * it. Any app may call it.
 */
class TrustedTimeService : BaseService(TAG, GmsService.TIME) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            TrustedTimeServiceImpl(TrustedTimeEngine.get(this), packageName).asBinder(),
            ConnectionInfo().apply { features = TRUSTED_TIME_FEATURES }
        )
    }
}

internal class TrustedTimeServiceImpl(
    private val engine: TrustedTimeEngine,
    private val packageName: String,
) : ITrustedTimeService.Stub() {

    override fun retrieveGlobalState(callback: IOnRetrieveGlobalStateCallback?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "retrieveGlobalState($packageName)")
        // Clients ask for the global state first, then register their receiver, then ask for the signal.
        runCatching { engine.refreshIfStale() }.onFailure { Log.w(TAG, "refreshIfStale failed", it) }
        runCatching { callback?.onRetrieveGlobalState(Status.SUCCESS, engine.globalState(), ApiMetadata.DEFAULT) }
            .onFailure { Log.w(TAG, "retrieveGlobalState: callback failed", it) }
    }

    override fun getLatestTimeSignal(callback: IOnLatestTimeSignalCallback?, apiMetadata: ApiMetadata?) {
        // Success without a signal means "none yet", as in Play services; the signal is broadcast when it arrives.
        val signal = runCatching { engine.latestSignal() }.onFailure { Log.w(TAG, "latestSignal failed", it) }.getOrNull()
        Log.d(TAG, "getLatestTimeSignal($packageName): ${if (signal == null) "none yet" else "error ${signal.estimatedError.toMillis()} ms"}")
        runCatching { callback?.onLatestTimeSignal(Status.SUCCESS, signal, ApiMetadata.DEFAULT) }
            .onFailure { Log.w(TAG, "getLatestTimeSignal: callback failed", it) }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
