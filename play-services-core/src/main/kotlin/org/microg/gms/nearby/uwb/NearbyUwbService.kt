/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.nearby.uwb

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.common.internal.safeparcel.SafeParcelable
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils

private const val TAG = "NearbyUwbService"

internal const val NEARBY_UWB_ACTION = "com.google.android.gms.nearby.uwb.service.START"
internal const val NEARBY_UWB_DESCRIPTOR = "com.google.android.gms.nearby.uwb.internal.INearbyUwbService"

internal const val BOOLEAN_RESULT_LISTENER_DESCRIPTOR =
    "com.google.android.gms.nearby.uwb.internal.IBooleanResultListener"
internal const val RANGING_CAPABILITIES_RESULT_LISTENER_DESCRIPTOR =
    "com.google.android.gms.nearby.uwb.internal.IRangingCapabilitiesResultListener"
internal const val RESULT_LISTENER_DESCRIPTOR =
    "com.google.android.gms.nearby.uwb.internal.IResultListener"
internal const val UWB_ADDRESS_RESULT_LISTENER_DESCRIPTOR =
    "com.google.android.gms.nearby.uwb.internal.IUwbAddressResultListener"
internal const val UWB_COMPLEX_CHANNEL_RESULT_LISTENER_DESCRIPTOR =
    "com.google.android.gms.nearby.uwb.internal.IUwbComplexChannelResultListener"

// Transaction codes from com.google.android.gms:play-services-nearby:19.5.1 (INearbyUwbService).
internal const val TX_IS_AVAILABLE = 1001
internal const val TX_GET_RANGING_CAPABILITIES = 1002
internal const val TX_GET_LOCAL_ADDRESS = 1003
internal const val TX_GET_COMPLEX_CHANNEL = 1004
internal const val TX_START_RANGING = 1005
internal const val TX_STOP_RANGING = 1006
internal const val TX_CLIENT_DISCONNECTING = 1007
internal const val TX_ADD_CONTROLEE = 1008
internal const val TX_REMOVE_CONTROLEE = 1009
internal const val TX_ADD_CONTROLEE_WITH_SESSION_PARAMS = 1012
internal const val TX_RECONFIGURE_RANGING_INTERVAL = 1013
internal const val TX_RECONFIGURE_RANGE_DATA_NTF = 1014
internal const val TX_SUBSCRIBE_TO_UWB_AVAILABILITY = 1016
internal const val TX_UNSUBSCRIBE_FROM_UWB_AVAILABILITY = 1017
internal const val TX_START_PRECISION_FINDING = 1018
internal const val TX_STOP_PRECISION_FINDING = 1019

// Callback transaction codes from com.google.android.gms:play-services-nearby:19.5.1.
internal const val CB_TX_BOOLEAN_RESULT = 1
internal const val CB_TX_RANGING_CAPABILITIES_RESULT = 1
internal const val CB_TX_RESULT = 2
internal const val CB_TX_UWB_ADDRESS_RESULT = 2
internal const val CB_TX_UWB_COMPLEX_CHANNEL_RESULT = 2

// UwbStatusCodes from com.google.android.gms:play-services-nearby:19.5.1.
internal const val UWB_STATUS_OK = 0
internal const val UWB_STATUS_SERVICE_NOT_AVAILABLE = 42000

// Features declared in com.google.android.gms.nearby.zza (play-services-nearby:19.5.1).
// Note: nearby_uwb_get_chip_ids and nearby_uwb_get_local_address_with_chip_id are requested at
// connect time by play-services-nearby's GmsClient.getApiFeatures() even though public UwbClient
// does not expose chip-query RPCs; real chip support is tracked in CYC-3948.
internal val NEARBY_UWB_FEATURES: Array<Feature>
    get() = arrayOf(
        Feature("nearby_uwb", 3L),
        Feature("nearby_uwb_add_controlee", 2L),
        Feature("nearby_uwb_remove_controlee", 2L),
        Feature("nearby_uwb_get_chip_ids", 1L),
        Feature("nearby_uwb_add_controlee_with_session_params", 1L),
        Feature("nearby_uwb_reconfigure_range_data_ntf", 1L),
        Feature("nearby_uwb_reconfigure_ranging_interval", 1L),
        Feature("nearby_uwb_get_local_address_with_chip_id", 1L),
        Feature("nearby_uwb_subscribe_to_uwb_availability", 1L),
        Feature("nearby_uwb_unsubscribe_from_uwb_availability", 1L)
    )

/**
 * Nearby UWB GMS service (service ID 298, `Nearby.UWB_API`).
 *
 * Phase 1 (CYC-3947) exposes a spec-accurate unavailable-hardware implementation so apps using
 * `play-services-nearby` / `androidx.core.uwb` (such as Waymo's pickup car-finder) receive
 * `isAvailable() == false` and clean `UwbStatusCodes.SERVICE_NOT_AVAILABLE` errors instead of
 * `ConnectionResult.API_DISABLED` crashes. Backing this service with Android's `UwbManager` on
 * UWB-capable hardware is tracked in CYC-3948.
 */
class NearbyUwbService : BaseService(TAG, GmsService.NEARBY_UWB) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        try {
            PackageUtils.getAndCheckCallingPackage(this, request.packageName)
        } catch (e: SecurityException) {
            Log.w(TAG, "Rejecting Nearby UWB bind for mismatched package ${request.packageName}", e)
            callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
            return
        }
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            binder,
            ConnectionInfo().apply { features = NEARBY_UWB_FEATURES }
        )
    }
}

internal class NearbyUwbBinder(private val callerUid: Int) : Binder() {
    init {
        attachInterface(null, NEARBY_UWB_DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code > IBinder.LAST_CALL_TRANSACTION) {
            return super.onTransact(code, data, reply, flags)
        }
        if (Binder.getCallingUid() != callerUid) {
            throw SecurityException("Nearby UWB binder belongs to uid $callerUid, not ${Binder.getCallingUid()}")
        }
        data.enforceInterface(NEARBY_UWB_DESCRIPTOR)

        when (code) {
            TX_IS_AVAILABLE -> {
                val listener = readPrimaryBinderField(data)
                sendBooleanResult(listener, false)
            }
            TX_GET_RANGING_CAPABILITIES -> {
                val listener = readPrimaryBinderField(data)
                sendUnavailableRangingCapabilities(listener)
            }
            TX_GET_LOCAL_ADDRESS -> {
                val listener = readPrimaryBinderField(data)
                sendEmptyUwbAddress(listener)
            }
            TX_GET_COMPLEX_CHANNEL -> {
                val listener = readPrimaryBinderField(data)
                sendEmptyUwbComplexChannel(listener)
            }
            TX_START_RANGING,
            TX_ADD_CONTROLEE,
            TX_REMOVE_CONTROLEE,
            TX_ADD_CONTROLEE_WITH_SESSION_PARAMS,
            TX_RECONFIGURE_RANGING_INTERVAL,
            TX_RECONFIGURE_RANGE_DATA_NTF -> {
                val listener = readPrimaryBinderField(data)
                sendStatusResult(listener, UWB_STATUS_SERVICE_NOT_AVAILABLE)
            }
            TX_STOP_RANGING -> {
                // Return STATUS_OK so defensive teardown paths never crash with an unhandled
                // ApiException when no session was started on non-UWB hardware.
                val listener = readPrimaryBinderField(data)
                sendStatusResult(listener, UWB_STATUS_OK)
            }
            TX_CLIENT_DISCONNECTING,
            TX_SUBSCRIBE_TO_UWB_AVAILABILITY,
            TX_UNSUBSCRIBE_FROM_UWB_AVAILABILITY,
            TX_START_PRECISION_FINDING,
            TX_STOP_PRECISION_FINDING -> {
                // No result listener; UWB remains statically unavailable until CYC-3948.
            }
            else -> {
                Log.w(TAG, "Unsupported INearbyUwbService transaction: $code")
                return false
            }
        }
        reply?.writeNoException()
        return true
    }

    /**
     * Reads the single SafeParcelable parameter and extracts its field 1 IBinder (all callback-bearing
     * `INearbyUwbService` request SafeParcelables place their primary result listener at field 1).
     *
     * Header and field lengths are strictly bounds-checked before any `setDataPosition` or
     * `readStrongBinder` call so a crafted parcel cannot spin a binder thread or abort libbinder.
     */
    private fun readPrimaryBinderField(data: Parcel): IBinder? {
        if (data.dataAvail() < 8) return null
        return try {
            if (data.readInt() == 0) return null
            val objHeader = data.readInt()
            if ((objHeader and 0xFFFF) != SafeParcelable.SAFE_PARCEL_OBJECT_MAGIC) {
                Log.w(TAG, "Invalid SafeParcelable magic in Nearby UWB request: 0x${Integer.toHexString(objHeader)}")
                return null
            }
            val objRawSize = (objHeader ushr 16) and 0xFFFF
            val objSize = if (objRawSize != 0xFFFF) {
                objRawSize
            } else {
                if (data.dataAvail() < 4) return null
                data.readInt()
            }
            val objStart = data.dataPosition()
            if (objSize < 0 || objSize > data.dataSize() - objStart) {
                Log.w(TAG, "Invalid SafeParcelable object size in Nearby UWB request: $objSize")
                return null
            }
            val end = objStart + objSize
            var binder: IBinder? = null
            while (data.dataPosition() < end) {
                if (end - data.dataPosition() < 4) {
                    Log.w(TAG, "Truncated SafeParcelable field header in Nearby UWB request")
                    return null
                }
                val header = data.readInt()
                val fieldId = header and 0xFFFF
                val rawSize = (header ushr 16) and 0xFFFF
                val size = if (rawSize != 0xFFFF) {
                    rawSize
                } else {
                    if (end - data.dataPosition() < 4) {
                        Log.w(TAG, "Truncated SafeParcelable extended field size in Nearby UWB request")
                        return null
                    }
                    data.readInt()
                }
                val fieldStart = data.dataPosition()
                if (size < 0 || size > end - fieldStart) {
                    Log.w(TAG, "Invalid SafeParcelable field size in Nearby UWB request: $size")
                    return null
                }
                val fieldEnd = fieldStart + size
                if (fieldId == 1) {
                    binder = if (size == 0) null else data.readStrongBinder()
                    break
                }
                data.setDataPosition(fieldEnd)
            }
            data.setDataPosition(end)
            binder
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to parse Nearby UWB request SafeParcelable", e)
            null
        }
    }

    private fun sendBooleanResult(listener: IBinder?, available: Boolean) {
        sendCallback(listener, BOOLEAN_RESULT_LISTENER_DESCRIPTOR, CB_TX_BOOLEAN_RESULT) {
            writeInt(if (available) 1 else 0)
        }
    }

    private fun sendStatusResult(listener: IBinder?, statusCode: Int) {
        sendCallback(listener, RESULT_LISTENER_DESCRIPTOR, CB_TX_RESULT) {
            writeInt(statusCode)
        }
    }

    private fun sendUnavailableRangingCapabilities(listener: IBinder?) {
        sendCallback(
            listener,
            RANGING_CAPABILITIES_RESULT_LISTENER_DESCRIPTOR,
            CB_TX_RANGING_CAPABILITIES_RESULT
        ) {
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, false)
            SafeParcelWriter.write(this, 2, false)
            SafeParcelWriter.write(this, 3, false)
            SafeParcelWriter.write(this, 4, 0)
            SafeParcelWriter.write(this, 5, 0)
            SafeParcelWriter.write(this, 6, IntArray(0), false)
            SafeParcelWriter.write(this, 7, IntArray(0), false)
            SafeParcelWriter.write(this, 8, 0f)
            SafeParcelWriter.write(this, 9, IntArray(0), false)
            SafeParcelWriter.write(this, 10, IntArray(0), false)
            SafeParcelWriter.write(this, 11, IntArray(0), false)
            SafeParcelWriter.write(this, 12, false)
            SafeParcelWriter.write(this, 13, false)
            SafeParcelWriter.finishObjectHeader(this, start)
        }
    }

    // IUwbAddressResultListener has no status code and dereferences the parcelable directly;
    // return an empty address so callers that skip isAvailable() do not NPE or hang.
    private fun sendEmptyUwbAddress(listener: IBinder?) {
        sendCallback(listener, UWB_ADDRESS_RESULT_LISTENER_DESCRIPTOR, CB_TX_UWB_ADDRESS_RESULT) {
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, ByteArray(0), false)
            SafeParcelWriter.write(this, 2, 0)
            SafeParcelWriter.finishObjectHeader(this, start)
        }
    }

    // IUwbComplexChannelResultListener has no status code and dereferences the parcelable directly;
    // return a zeroed channel so callers that skip isAvailable() do not NPE or hang.
    private fun sendEmptyUwbComplexChannel(listener: IBinder?) {
        sendCallback(
            listener,
            UWB_COMPLEX_CHANNEL_RESULT_LISTENER_DESCRIPTOR,
            CB_TX_UWB_COMPLEX_CHANNEL_RESULT
        ) {
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, 0)
            SafeParcelWriter.write(this, 2, 0)
            SafeParcelWriter.write(this, 3, 0)
            SafeParcelWriter.finishObjectHeader(this, start)
        }
    }

    private fun sendCallback(
        listener: IBinder?,
        descriptor: String,
        transactionCode: Int,
        writePayload: Parcel.() -> Unit
    ) {
        if (listener == null) return
        val out = Parcel.obtain()
        try {
            out.writeInterfaceToken(descriptor)
            out.writePayload()
            listener.transact(transactionCode, out, null, IBinder.FLAG_ONEWAY)
        } catch (_: RemoteException) {
            // Client process died before receiving the oneway callback.
        } finally {
            out.recycle()
        }
    }
}
