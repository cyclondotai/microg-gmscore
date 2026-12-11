/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.app.PendingIntent
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast_mirroring.internal.ICastMirroringCallbacks
import com.google.android.gms.cast_mirroring.internal.ICastMirroringService
import com.google.android.gms.cast_mirroring.internal.ICastMirroringSessionCallbacks
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "CastMirroring"

/** Lets Google's apps start and stop mirroring. */
class CastMirroringService : BaseService(TAG, GmsService.CAST_MIRRORING) {
    private val handler = Handler(Looper.getMainLooper())

    @Suppress("DEPRECATION")
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
        if (!PackageUtils.isGooglePackage(this, packageName) && !PackageUtils.callerHasExtendedAccessPermission(this)) {
            Log.w(TAG, "Not for $packageName")
            return callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, null)
        }
        val impl = CastMirroringServiceImpl(
            request.gmsVersion,
            controller = { MirroringController.get(this) },
            findDevice = { deviceId, onResult -> MirroringDevices.find(applicationContext, deviceId, onResult) },
            onMain = { handler.post(it) },
        )
        callback.onPostInitComplete(CommonStatusCodes.SUCCESS, impl, null)
    }
}

/**
 * @param clientVersion the version of Google Play Services that the client was made for
 * @param onMain runs a function on the main thread, where the other ones are called
 */
internal class CastMirroringServiceImpl(
    private val clientVersion: Int,
    private val controller: () -> MirroringController,
    private val findDevice: (String, (CastDevice?) -> Unit) -> Unit,
    private val onMain: (() -> Unit) -> Unit,
) : ICastMirroringService.Stub() {
    private var startGeneration = 0L
    private var pendingStart = false

    override fun startMirroring(callbacks: ICastMirroringCallbacks?, sessionCallbacks: ICastMirroringSessionCallbacks?, deviceId: String?, contentIntent: PendingIntent?, metadata: ApiMetadata?) = onMain {
        val generation = ++startGeneration
        pendingStart = true
        findDevice(deviceId.orEmpty()) { device ->
            if (generation != startGeneration) return@findDevice
            pendingStart = false
            if (device == null) tell { callbacks?.onError(ERROR_NO_DEVICE, ApiMetadata.SKIP) }
            else controller().start(device, contentIntent) { mirroring ->
                val end = mirroring.end
                if (end == null) {
                    if (mirroring.isConnected) tell { callbacks?.onStarted(ApiMetadata.SKIP) }
                } else {
                    if (!mirroring.isConnected) tell { callbacks?.onError(if (end == MirroringEnd.DENIED) ERROR_DENIED else ERROR_NOT_STARTED, ApiMetadata.SKIP) }
                    tell { sessionCallbacks?.onEnded(if (end == MirroringEnd.FAILED) ERROR_ENDED else CommonStatusCodes.SUCCESS) }
                }
            }
        }
    }

    override fun stopMirroring(callbacks: ICastMirroringCallbacks?, metadata: ApiMetadata?) = onMain {
        val hadPending = pendingStart
        startGeneration++
        pendingStart = false
        if (controller().current == null && !hadPending) {
            tell { callbacks?.onError(ERROR_NOT_MIRRORING, ApiMetadata.SKIP) }
        } else {
            if (controller().current != null) controller().stop()
            tell { callbacks?.onStopped(ApiMetadata.SKIP) }
        }
    }

    override fun isMirroring(callbacks: ICastMirroringCallbacks?, metadata: ApiMetadata?) = onMain {
        val device = controller().current?.takeIf { it.isConnected }?.device
        tell {
            when {
                device == null -> callbacks?.onStopped(ApiMetadata.SKIP)
                clientVersion < FIRST_VERSION_WITH_DEVICE -> callbacks?.onStarted(ApiMetadata.SKIP)
                else -> callbacks?.onMirroring(device, ApiMetadata.SKIP)
            }
        }
    }

    private fun tell(call: () -> Unit) {
        try {
            call()
        } catch (e: RemoteException) {
            Log.d(TAG, "The client is gone", e)
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }

    companion object {
        const val ERROR_NOT_STARTED = 2203
        const val ERROR_NO_DEVICE = 2205
        const val ERROR_ENDED = 2206
        const val ERROR_NOT_MIRRORING = 2208
        const val ERROR_DENIED = 2209
        private const val FIRST_VERSION_WITH_DEVICE = 6_000_000
    }
}
