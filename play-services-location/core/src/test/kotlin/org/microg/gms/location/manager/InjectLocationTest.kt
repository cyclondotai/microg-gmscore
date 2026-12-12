/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.manager

import android.Manifest
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.location.Location
import android.location.LocationManager.GPS_PROVIDER
import android.os.Binder
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.ILocationCallback
import com.google.android.gms.location.LastLocationRequest
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.location.internal.IGoogleLocationManagerService
import com.google.android.gms.location.internal.ILocationStatusCallback
import com.google.android.gms.location.internal.LocationReceiver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class InjectLocationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val gearheadPackage = "com.google.android.projection.gearhead"
    private val navPackage = "com.waze"

    private lateinit var owner: TestLifecycleOwner
    private lateinit var locationManager: LocationManager

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private fun installPackageWithPermissions(
        pkg: String,
        vararg perms: String,
        signature: Signature? = null,
    ) {
        val info = PackageInfo().apply {
            packageName = pkg
            requestedPermissions = perms
            requestedPermissionsFlags = IntArray(perms.size) { PackageInfo.REQUESTED_PERMISSION_GRANTED }
            if (signature != null) {
                @Suppress("DEPRECATION")
                signatures = arrayOf(signature)
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        owner = TestLifecycleOwner()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        locationManager = LocationManager(context, owner.lifecycle)

        installPackageWithPermissions(
            gearheadPackage,
            Manifest.permission.LOCATION_HARDWARE,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        installPackageWithPermissions(
            navPackage,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        installPackageWithPermissions(
            "com.example.unprivileged",
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

    @After
    fun tearDown() {
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        context.deleteDatabase("geoapps.db")
    }

    @Test
    fun pinsWireTransactionCodesAndFeatureToMatchStockGmsAndGearhead() {
        val stubClass = IGoogleLocationManagerService.Stub::class.java
        val txInject = stubClass.getDeclaredField("TRANSACTION_injectLocation").apply { isAccessible = true }.getInt(null)
        val txInjectWithCallback =
            stubClass.getDeclaredField("TRANSACTION_injectLocationWithCallback").apply { isAccessible = true }.getInt(null)
        assertEquals(26, txInject)
        assertEquals(86, txInjectWithCallback)
        assertTrue(
            "Expected inject_location_with_callback feature to be advertised",
            FEATURES.any { it.name == "inject_location_with_callback" && it.version >= 1L },
        )
    }

    @Test
    fun allowsSignedCallerWithLocationPermissionEvenWithoutLocationHardware() {
        val trustedCert = Signature(ByteArray(32) { it.toByte() })
        installPackageWithPermissions("android", signature = trustedCert)
        installPackageWithPermissions(
            "com.google.android.projection.gearhead.unpromoted",
            Manifest.permission.ACCESS_FINE_LOCATION,
            signature = trustedCert,
        )
        installPackageWithPermissions(
            "com.google.android.projection.gearhead.noloc",
            signature = trustedCert,
        )

        val unpromoted = LocationManagerInstance(
            context,
            locationManager,
            "com.google.android.projection.gearhead.unpromoted",
            owner.lifecycle,
        )
        var status: Status? = null
        unpromoted.injectLocationWithCallback(
            Location("Car-GPS").apply {
                latitude = 37.422
                longitude = -122.084
                accuracy = 5f
            },
            1,
            object : IStatusCallback.Stub() {
                override fun onResult(s: Status?) {
                    status = s
                }
            },
        )
        ShadowLooper.idleMainLooper()
        assertEquals(CommonStatusCodes.SUCCESS, status?.statusCode)

        val noLocation = LocationManagerInstance(
            context,
            locationManager,
            "com.google.android.projection.gearhead.noloc",
            owner.lifecycle,
        )
        try {
            noLocation.injectLocationWithCallback(
                Location("Car-GPS").apply {
                    latitude = 37.422
                    longitude = -122.084
                    accuracy = 5f
                },
                1,
                object : IStatusCallback.Stub() {
                    override fun onResult(s: Status?) = Unit
                },
            )
            fail("Expected SecurityException when caller lacks both LOCATION_HARDWARE and location permissions")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun rejectsUnprivilegedNonGoogleCallerWithoutLocationHardware() {
        val instance = LocationManagerInstance(context, locationManager, "com.example.unprivileged", owner.lifecycle)
        val loc = Location("Car-GPS").apply {
            latitude = 37.422
            longitude = -122.084
            accuracy = 5f
        }
        try {
            instance.injectLocationWithCallback(loc, 1, object : IStatusCallback.Stub() {
                override fun onResult(status: Status?) = Unit
            })
            fail("Expected SecurityException for non-Google caller lacking LOCATION_HARDWARE")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun rejectsNullNullIslandBadAccuracyFutureTimestampAndUnsupportedInjectionType() {
        val instance = LocationManagerInstance(context, locationManager, gearheadPackage, owner.lifecycle)

        fun callAndExpectDeveloperError(loc: Location?, type: Int = 1) {
            var captured: Status? = null
            instance.injectLocationWithCallback(loc, type, object : IStatusCallback.Stub() {
                override fun onResult(status: Status?) {
                    captured = status
                }
            })
            assertNotNull("Expected status callback for loc=$loc type=$type", captured)
            assertEquals("Expected DEVELOPER_ERROR for loc=$loc type=$type", CommonStatusCodes.DEVELOPER_ERROR, captured!!.statusCode)
        }

        // Null location
        callAndExpectDeveloperError(null, 1)
        // Unsupported injectionType (stock only accepts 1)
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 37.422; longitude = -122.084; accuracy = 5f
        }, 0)
        // Null Island (0, 0) — reachable when a head unit sends CarSensorEvent without lat/lon bits
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 0.0; longitude = 0.0; accuracy = 5.67f
        })
        // Out-of-range coordinates
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 95.0; longitude = -122.0; accuracy = 5f
        })
        // Missing accuracy
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 37.422; longitude = -122.084
        })
        // Negative speed
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 37.422; longitude = -122.084; accuracy = 5f; speed = -1f
        })
        // Future elapsedRealtimeNanos
        callAndExpectDeveloperError(Location("Car-GPS").apply {
            latitude = 37.422; longitude = -122.084; accuracy = 5f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(60)
        })

        // None of the rejected fixes should have polluted LastLocationCapsule.
        val navClient = LocationManagerInstance(context, locationManager, navPackage, owner.lifecycle)
        var lastLocation: Location? = null
        navClient.getLastLocationWithReceiver(
            LastLocationRequest.Builder()
                .setMaxUpdateAgeMillis(TimeUnit.MINUTES.toMillis(5))
                .setGranularity(Granularity.GRANULARITY_FINE)
                .build(),
            LocationReceiver(object : ILocationStatusCallback.Stub() {
                override fun onLocationStatus(status: Status, location: Location?) {
                    if (status.isSuccess) lastLocation = location
                }
            }),
        )
        ShadowLooper.idleMainLooper()
        assertNull(lastLocation)
    }

    @Test
    fun injectLocationWithCallbackUpdatesLastLocationAndDeliversToFlpClients() {
        val gearhead = LocationManagerInstance(context, locationManager, gearheadPackage, owner.lifecycle)
        val navClient = LocationManagerInstance(context, locationManager, navPackage, owner.lifecycle)

        val delivered = mutableListOf<Location>()
        val clientBinder = Binder()
        val clientCallback = object : ILocationCallback.Stub() {
            override fun onLocationResult(result: LocationResult?) {
                result?.lastLocation?.let { delivered.add(it) }
            }

            override fun onLocationAvailability(availability: LocationAvailability?) = Unit
            override fun cancel() = Unit
        }
        var registerStatus: Status? = null
        navClient.registerLocationUpdates(
            oldBinder = null,
            binder = clientBinder,
            callback = clientCallback,
            request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
                .setGranularity(Granularity.GRANULARITY_FINE)
                .build(),
            statusCallback = object : IStatusCallback.Stub() {
                override fun onResult(status: Status?) {
                    registerStatus = status
                }
            },
        )
        ShadowLooper.idleMainLooper()
        assertEquals(CommonStatusCodes.SUCCESS, registerStatus?.statusCode)

        val injected = Location("Car-GPS").apply {
            latitude = 37.7749
            longitude = -122.4194
            accuracy = 5.67f
            speed = 22.0f
            bearing = 180.0f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        var injectStatus: Status? = null
        gearhead.injectLocationWithCallback(injected, 1, object : IStatusCallback.Stub() {
            override fun onResult(status: Status?) {
                injectStatus = status
            }
        })
        ShadowLooper.idleMainLooper()
        assertEquals(CommonStatusCodes.SUCCESS, injectStatus?.statusCode)

        assertTrue("Expected FLP client to receive injected car GPS fix", delivered.isNotEmpty())
        assertEquals(37.7749, delivered.last().latitude, 1e-5)
        assertEquals(-122.4194, delivered.last().longitude, 1e-5)

        var lastLocation: Location? = null
        navClient.getLastLocationWithReceiver(
            LastLocationRequest.Builder()
                .setMaxUpdateAgeMillis(TimeUnit.MINUTES.toMillis(5))
                .setGranularity(Granularity.GRANULARITY_FINE)
                .build(),
            LocationReceiver(object : ILocationStatusCallback.Stub() {
                override fun onLocationStatus(status: Status, location: Location?) {
                    if (status.isSuccess) lastLocation = location
                }
            }),
        )
        ShadowLooper.idleMainLooper()
        assertNotNull(lastLocation)
        assertEquals(37.7749, lastLocation!!.latitude, 1e-5)
        assertEquals(-122.4194, lastLocation!!.longitude, 1e-5)
    }

    @Test
    fun legacyInjectLocationFillsMissingProviderAndTimestamps() {
        val gearhead = LocationManagerInstance(context, locationManager, gearheadPackage, owner.lifecycle)
        val navClient = LocationManagerInstance(context, locationManager, navPackage, owner.lifecycle)

        val bareLocation = Location("").apply {
            latitude = 37.3349
            longitude = -122.0090
            accuracy = 4.0f
            time = 0L
            elapsedRealtimeNanos = 0L
        }
        gearhead.injectLocation(bareLocation, 1)
        ShadowLooper.idleMainLooper()

        var lastLocation: Location? = null
        navClient.getLastLocationWithReceiver(
            LastLocationRequest.Builder()
                .setMaxUpdateAgeMillis(TimeUnit.MINUTES.toMillis(5))
                .setGranularity(Granularity.GRANULARITY_FINE)
                .build(),
            LocationReceiver(object : ILocationStatusCallback.Stub() {
                override fun onLocationStatus(status: Status, location: Location?) {
                    if (status.isSuccess) lastLocation = location
                }
            }),
        )
        ShadowLooper.idleMainLooper()
        assertNotNull(lastLocation)
        assertEquals("fused", lastLocation!!.provider)
        assertEquals(37.3349, lastLocation!!.latitude, 1e-5)
        assertEquals(-122.0090, lastLocation!!.longitude, 1e-5)
        assertTrue(lastLocation!!.time > 0L)
        assertTrue(lastLocation!!.elapsedRealtimeNanos > 0L)
    }
}
