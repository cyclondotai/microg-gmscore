// Modified by Cyclon in 2026: Geofencing and failed unsupported-API callbacks.
/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.manager

import android.Manifest.permission.*
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationManager.GPS_PROVIDER
import android.location.LocationManager.NETWORK_PROVIDER
import android.os.Binder
import android.os.Build.VERSION.SDK_INT
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ICancelToken
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.*
import com.google.android.gms.location.internal.*
import com.google.android.gms.location.internal.DeviceOrientationRequestUpdateData.REMOVE_UPDATES
import com.google.android.gms.location.internal.DeviceOrientationRequestUpdateData.REQUEST_UPDATES
import kotlinx.coroutines.*
import org.microg.gms.location.hasNetworkLocationServiceBuiltIn
import org.microg.gms.location.settings.*
import org.microg.gms.utils.warnOnTransactionIssues
import java.util.concurrent.atomic.AtomicBoolean

class LocationManagerInstance(
    private val context: Context,
    private val locationManager: LocationManager,
    private val packageName: String,
    override val lifecycle: Lifecycle
) :
    AbstractLocationManagerInstance(), LifecycleOwner {

    // region Geofences

    override fun addGeofences(geofencingRequest: GeofencingRequest?, pendingIntent: PendingIntent?, callbacks: IGeofencerCallbacks?) {
        val owner = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            val status = try { locationManager.geofenceManager.add(owner, geofencingRequest, pendingIntent) }
                catch (_: Exception) { GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE }
            runCatching { callbacks?.onAddGeofenceResult(status, geofencingRequest?.geofences?.map { it.requestId }?.toTypedArray()) }
        }
    }

    override fun removeGeofences(request: RemoveGeofencingRequest?, callback: IGeofencerCallbacks?) {
        val owner = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            val status = try { locationManager.geofenceManager.remove(owner, request) }
                catch (_: Exception) { GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE }
            runCatching {
                if (request?.pendingIntent != null) callback?.onRemoveGeofencesByPendingIntentResult(status, request.pendingIntent)
                else callback?.onRemoveGeofencesByRequestIdsResult(status, request?.geofenceIds?.toTypedArray())
            }
        }
    }

    override fun removeAllGeofences(callbacks: IGeofencerCallbacks?, packageName: String?) {
        val owner = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            val status = try { locationManager.geofenceManager.removeAll(owner) }
                catch (_: Exception) { GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE }
            runCatching { callbacks?.onRemoveGeofencesByRequestIdsResult(status, emptyArray()) }
        }
    }

    // endregion

    // region Activity

    override fun getLastActivity(packageName: String?): ActivityRecognitionResult {
        Log.d(TAG, "Not yet implemented: getLastActivity by ${getClientIdentity().packageName}")
        return ActivityRecognitionResult(listOf(DetectedActivity(DetectedActivity.UNKNOWN, 0)), System.currentTimeMillis(), SystemClock.elapsedRealtime())
    }

    override fun requestActivityTransitionUpdates(request: ActivityTransitionRequest?, pendingIntent: PendingIntent?, callback: IStatusCallback?) {
        Log.d(TAG, "Not yet implemented: requestActivityTransitionUpdates by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun removeActivityTransitionUpdates(pendingIntent: PendingIntent?, callback: IStatusCallback?) {
        Log.d(TAG, "Not yet implemented: removeActivityTransitionUpdates by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun requestActivityUpdatesWithCallback(request: ActivityRecognitionRequest?, pendingIntent: PendingIntent?, callback: IStatusCallback?) {
        Log.d(TAG, "Not yet implemented: requestActivityUpdatesWithCallback by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun removeActivityUpdates(callbackIntent: PendingIntent?) {
        Log.d(TAG, "Not yet implemented: removeActivityUpdates by ${getClientIdentity().packageName}")
    }

    // endregion

    // region Sleep

    override fun removeSleepSegmentUpdates(pendingIntent: PendingIntent?, callback: IStatusCallback?) {
        Log.d(TAG, "Not yet implemented: removeSleepSegmentUpdates by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun requestSleepSegmentUpdates(pendingIntent: PendingIntent?, request: SleepSegmentRequest?, callback: IStatusCallback?) {
        Log.d(TAG, "Not yet implemented: requestSleepSegmentUpdates by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    // endregion

    // region Location

    override fun flushLocations(callback: IFusedLocationProviderCallback?) {
        Log.d(TAG, "flushLocations by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        // Locations are delivered immediately; there is no batch waiting to be flushed.
        callback?.onFusedLocationProviderResult(FusedLocationProviderResult.SUCCESS)
    }

    override fun getLocationAvailabilityWithReceiver(request: LocationAvailabilityRequest, receiver: LocationReceiver) {
        Log.d(TAG, "getLocationAvailabilityWithReceiver by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val callback = receiver.availabilityStatusCallback
        val clientIdentity = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            try {
                callback.onLocationAvailabilityStatus(Status.SUCCESS, locationManager.getLocationAvailability(clientIdentity, request))
            } catch (e: Exception) {
                try {
                    callback.onLocationAvailabilityStatus(Status(CommonStatusCodes.ERROR, e.message), LocationAvailability.UNAVAILABLE)
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    override fun getCurrentLocationWithReceiver(request: CurrentLocationRequest, receiver: LocationReceiver): ICancelToken {
        Log.d(TAG, "getCurrentLocationWithReceiver by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val returned = AtomicBoolean(false)
        val callback = receiver.statusCallback
        fun complete(status: Status, location: Location?) {
            if (returned.compareAndSet(false, true)) runCatching { callback.onLocationStatus(status, location) }
        }
        val clientIdentity = getClientIdentity()
        val binderIdentity = Binder()
        val job = lifecycleScope.launchWhenStarted {
            try {
                val scope = this
                val callbackForRequest = object : ILocationCallback.Stub() {
                    override fun onLocationResult(result: LocationResult?) {
                        complete(Status.SUCCESS, result?.lastLocation)
                        scope.cancel()
                    }

                    override fun onLocationAvailability(availability: LocationAvailability?) {
                        // Ignore
                    }

                    override fun cancel() {
                        complete(Status.SUCCESS, null)
                        scope.cancel()
                    }
                }
                // Cap unbounded CurrentLocationRequest durations at Google Play Services' ~30s internal limit
                // so a caller with default durationMillis=Long.MAX_VALUE never holds GPS or hangs indefinitely.
                val effectiveDurationMs = minOf(request.durationMillis, LocationPowerPolicy.ONE_SHOT_MAX_WINDOW_MS)
                val currentLocationRequest = LocationRequest.Builder(request.priority, 1000)
                    .setGranularity(request.granularity)
                    .setMaxUpdateAgeMillis(request.maxUpdateAgeMillis)
                    .setDurationMillis(effectiveDurationMs)
                    .setMaxUpdates(1)
                    .setPriority(request.priority)
                    .setWorkSource(request.workSource)
                    .setThrottleBehavior(request.throttleBehavior)
                    .build()
                awaitCurrentLocationDeadline(effectiveDurationMs, { complete(Status.SUCCESS, null) }) {
                    locationManager.addBinderRequest(
                        clientIdentity,
                        binderIdentity,
                        callbackForRequest,
                        currentLocationRequest,
                        isCurrentLocation = true,
                    )
                }
            } catch (e: CancellationException) {
                // Don't send result. Either this was cancelled from the CancelToken or because a location was retrieved.
                // Both cases send the result themselves.
            } catch (e: Exception) {
                try {
                    complete(Status(CommonStatusCodes.ERROR), null)
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            } finally {
                withContext(NonCancellable) { runCatching { locationManager.removeBinderRequest(binderIdentity) } }
            }
        }
        return object : ICancelToken.Stub() {
            override fun cancel() {
                complete(Status.CANCELED, null)
                job.cancel()
            }
        }
    }

    override fun getLastLocationWithReceiver(request: LastLocationRequest, receiver: LocationReceiver) {
        Log.d(TAG, "getLastLocationWithReceiver by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val callback = receiver.statusCallback
        val clientIdentity = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            try {
                callback.onLocationStatus(Status.SUCCESS, locationManager.getLastLocation(clientIdentity, request))
            } catch (e: Exception) {
                try {
                    callback.onLocationStatus(Status(CommonStatusCodes.ERROR, e.message), null)
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    override fun requestLocationSettingsDialog(settingsRequest: LocationSettingsRequest?, callback: ISettingsCallbacks?, packageName: String?) {
        Log.d(TAG, "requestLocationSettingsDialog by ${getClientIdentity().packageName} $settingsRequest")
        val clientIdentity = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            val states = context.getDetailedLocationSettingsStates()
            val requests = settingsRequest?.requests?.map {
                it.priority to (if (it.granularity == Granularity.GRANULARITY_PERMISSION_LEVEL) context.granularityFromPermission(clientIdentity) else it.granularity)
            }.orEmpty()
            val gpsRequested = requests.any { it.first == Priority.PRIORITY_HIGH_ACCURACY && it.second == Granularity.GRANULARITY_FINE }
            val networkLocationRequested = requests.any { it.first <= Priority.PRIORITY_LOW_POWER && it.second >= Granularity.GRANULARITY_COARSE }
            val bleRequested = settingsRequest?.needBle == true
            // Starting Android 10, fine location permission is required to scan for wifi networks
            val networkLocationRequiresFine = context.hasNetworkLocationServiceBuiltIn() && SDK_INT >= 29
            val statusCode = when {
                // Permission checks
                gpsRequested && states.gpsPresent && !states.fineLocationPermission -> CommonStatusCodes.RESOLUTION_REQUIRED
                networkLocationRequested && states.networkLocationPresent && !states.coarseLocationPermission -> CommonStatusCodes.RESOLUTION_REQUIRED
                networkLocationRequested && states.networkLocationPresent && networkLocationRequiresFine && !states.fineLocationPermission -> CommonStatusCodes.RESOLUTION_REQUIRED
                // Enabled checks
                gpsRequested && states.gpsPresent && !states.gpsUsable -> CommonStatusCodes.RESOLUTION_REQUIRED
                networkLocationRequested && states.networkLocationPresent && !states.networkLocationUsable -> CommonStatusCodes.RESOLUTION_REQUIRED
                bleRequested && states.blePresent && !states.bleUsable -> CommonStatusCodes.RESOLUTION_REQUIRED
                // Feature not present checks
                gpsRequested && !states.gpsPresent -> LocationSettingsStatusCodes.SETTINGS_CHANGE_UNAVAILABLE
                networkLocationRequested && !states.networkLocationPresent -> LocationSettingsStatusCodes.SETTINGS_CHANGE_UNAVAILABLE
                bleRequested && !states.blePresent -> LocationSettingsStatusCodes.SETTINGS_CHANGE_UNAVAILABLE
                else -> CommonStatusCodes.SUCCESS
            }

            val resolution = if (statusCode == CommonStatusCodes.RESOLUTION_REQUIRED) {
                val intent = Intent(ACTION_LOCATION_SETTINGS_CHECKER)
                intent.setPackage(context.packageName)
                intent.putExtra(EXTRA_ORIGINAL_PACKAGE_NAME, clientIdentity.packageName)
                intent.putExtra(EXTRA_SETTINGS_REQUEST, SafeParcelableSerializer.serializeToBytes(settingsRequest))
                PendingIntentCompat.getActivity(context, clientIdentity.packageName.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT, true)
            } else null
            val status = Status(statusCode, LocationSettingsStatusCodes.getStatusCodeString(statusCode), resolution)
            Log.d(TAG, "requestLocationSettingsDialog by ${getClientIdentity().packageName} returns $status")
            runCatching { callback?.onLocationSettingsResult(LocationSettingsResult(status, states.toApi())) }
        }
    }

    override fun isGoogleLocationAccuracyEnabled(callback: IBooleanStatusCallback?) {
        Log.d(TAG, "isGoogleLocationAccuracyEnabled by ${getClientIdentity().packageName}")
        callback?.onBooleanStatus(Status(CommonStatusCodes.ERROR, "This API is not implemented"), false)
    }

    override fun setGoogleLocationAccuracy(request: SetGoogleLocationAccuracyRequest?, callback: IStatusCallback?) {
        Log.d(TAG, "setGoogleLocationAccuracy by ${getClientIdentity().packageName}")
        callback?.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    // region Mock locations

    override fun setMockModeWithCallback(mockMode: Boolean, callback: IStatusCallback) {
        callback.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun setMockLocationWithCallback(mockLocation: Location, callback: IStatusCallback) {
        callback.onResult(Status(CommonStatusCodes.ERROR, "This API is not implemented"))
    }

    override fun injectLocationWithCallback(mockLocation: Location?, injectionType: Int, callback: IStatusCallback?) {
        val clientIdentity = getClientIdentity()
        Log.d(TAG, "injectLocationWithCallback by ${clientIdentity.packageName} (type=$injectionType)")
        checkCanInjectLocation(clientIdentity)
        val validationError = validateInjectedLocation(mockLocation, injectionType)
        if (validationError != null) {
            runCatching { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR, validationError)) }
            return
        }
        val location = mockLocation!!
        lifecycleScope.launchWhenStarted {
            try {
                locationManager.injectLocation(location)
                callback?.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                try {
                    callback?.onResult(Status(CommonStatusCodes.ERROR, e.message))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    // endregion

    // region Location updates

    override fun registerLocationUpdates(
        oldBinder: IBinder?,
        binder: IBinder,
        callback: ILocationCallback,
        request: LocationRequest,
        statusCallback: IStatusCallback
    ) {
        Log.d(TAG, "registerLocationUpdates (callback) by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val clientIdentity = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            try {
                locationManager.updateBinderRequest(clientIdentity, oldBinder, binder, callback, request)
                statusCallback.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                try {
                    statusCallback.onResult(Status(CommonStatusCodes.ERROR, e.message))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    override fun registerLocationUpdates(pendingIntent: PendingIntent, request: LocationRequest, statusCallback: IStatusCallback) {
        Log.d(TAG, "registerLocationUpdates (intent) by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val clientIdentity = getClientIdentity()
        lifecycleScope.launchWhenStarted {
            try {
                locationManager.addIntentRequest(clientIdentity, pendingIntent, request)
                statusCallback.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                try {
                    statusCallback.onResult(Status(CommonStatusCodes.ERROR, e.message))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    override fun unregisterLocationUpdates(binder: IBinder, statusCallback: IStatusCallback) {
        Log.d(TAG, "unregisterLocationUpdates (callback) by ${getClientIdentity().packageName}")
        lifecycleScope.launchWhenStarted {
            try {
                locationManager.removeBinderRequest(binder)
                statusCallback.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                try {
                    statusCallback.onResult(Status(CommonStatusCodes.ERROR, e.message))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    override fun unregisterLocationUpdates(pendingIntent: PendingIntent, statusCallback: IStatusCallback) {
        Log.d(TAG, "unregisterLocationUpdates (intent) by ${getClientIdentity().packageName}")
        lifecycleScope.launchWhenStarted {
            try {
                locationManager.removeIntentRequest(pendingIntent)
                statusCallback.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                try {
                    statusCallback.onResult(Status(CommonStatusCodes.ERROR, e.message))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    // endregion

    // endregion

    // region Device Orientation

    override fun updateDeviceOrientationRequest(request: DeviceOrientationRequestUpdateData) {
        Log.d(TAG, "updateDeviceOrientationRequest by ${getClientIdentity().packageName}")
        checkHasAnyLocationPermission()
        val clientIdentity = getClientIdentity()
        val callback = request.fusedLocationProviderCallback
        lifecycleScope.launchWhenStarted {
            try {
                when (request.opCode) {
                    REQUEST_UPDATES -> locationManager.deviceOrientationManager.add(clientIdentity, request.request, request.listener)
                    REMOVE_UPDATES -> locationManager.deviceOrientationManager.remove(clientIdentity, request.listener)
                    else -> throw UnsupportedOperationException("Op code ${request.opCode} not supported")
                }
                callback?.onFusedLocationProviderResult(FusedLocationProviderResult.SUCCESS)
            } catch (e: Exception) {
                try {
                    callback?.onFusedLocationProviderResult(FusedLocationProviderResult.create(Status(CommonStatusCodes.ERROR, e.message)))
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed", e)
                }
            }
        }
    }

    // endregion

    private fun getClientIdentity() = ClientIdentity(packageName).apply { uid = getCallingUid(); pid = getCallingPid() }

    private fun checkHasAnyLocationPermission() = checkHasAnyPermission(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)

    private fun checkCanInjectLocation(clientIdentity: ClientIdentity) {
        if (context.packageManager.checkPermission(LOCATION_HARDWARE, packageName) == PERMISSION_GRANTED) {
            return
        }
        // Match stock GMS (ClientIdentity.j + ClientIdentity.k): Google-signed callers holding location
        // permission (such as Aurora-installed Gearhead prior to OS promotion) may inject car GPS fixes.
        if (clientIdentity.isGoogle(context)) {
            checkHasAnyLocationPermission()
            return
        }
        throw SecurityException("$packageName is not allowed to inject location")
    }

    private fun checkHasAnyPermission(vararg permissions: String) {
        for (permission in permissions) {
            if (context.packageManager.checkPermission(permission, packageName) == PERMISSION_GRANTED) {
                return
            }
        }
        throw SecurityException("$packageName does not have any of $permissions")
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }

    companion object {
        internal const val INJECTION_TYPE_HARDWARE = 1
        private const val MAX_INJECTED_ACCURACY_METERS = 1_000_000f

        internal fun validateInjectedLocation(
            location: Location?,
            injectionType: Int,
            nowElapsedRealtimeNanos: Long = SystemClock.elapsedRealtimeNanos(),
        ): String? {
            if (injectionType != INJECTION_TYPE_HARDWARE) {
                return "Unsupported injectionType: $injectionType"
            }
            if (location == null) {
                return "Location must not be null"
            }
            if (location.provider == null) {
                return "Location provider must not be null"
            }
            if (!location.latitude.isFinite() || location.latitude < -90.0 || location.latitude > 90.0) {
                return "Invalid latitude"
            }
            if (!location.longitude.isFinite() || location.longitude < -180.0 || location.longitude > 180.0) {
                return "Invalid longitude"
            }
            if (location.latitude == 0.0 && location.longitude == 0.0) {
                return "Location must not be at (0, 0)"
            }
            if (!location.hasAccuracy() || !location.accuracy.isFinite() ||
                location.accuracy <= 0f || location.accuracy > MAX_INJECTED_ACCURACY_METERS
            ) {
                return "Invalid accuracy"
            }
            if (location.time < 0L) {
                return "Invalid timestamp"
            }
            if (location.hasSpeed() && (!location.speed.isFinite() || location.speed < 0f)) {
                return "Invalid speed"
            }
            if (location.elapsedRealtimeNanos > nowElapsedRealtimeNanos) {
                return "Elapsed realtime is in the future"
            }
            return null
        }
    }
}
