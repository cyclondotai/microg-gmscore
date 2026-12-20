// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.location.Location
import android.location.LocationManager as SystemLocationManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.location.*
import com.google.android.gms.location.internal.ClientIdentity
import com.google.android.gms.location.internal.IGoogleLocationManagerService
import com.google.android.gms.location.internal.RemoveGeofencingRequest
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.IIntentMessenger
import org.microg.gms.location.EXTRA_INTERPOLATED
import org.microg.gms.location.interpolateCliffLocation
import org.microg.gms.location.isInterpolated
import org.microg.gms.location.withoutInternalExtras
import org.microg.gms.utils.IntentCacheManager
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPendingIntent
import org.robolectric.shadows.ShadowLooper.idleMainLooper
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Exercise the service, fused request filtering, and broadcast payload without a device or a live fix. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [CachePendingIntentShadow::class])
class GeofenceDeliveryTest : LifecycleOwner {
    private val app get() = RuntimeEnvironment.getApplication()
    override val lifecycle by lazy { LifecycleRegistry(this) }
    private lateinit var manager: LocationManager
    private lateinit var client: LocationManagerInstance
    private val action = "test.geofence"
    private val receiver by lazy {
        PendingIntent.getBroadcast(app, 12, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE).also {
            shadowOf(it).setCreatorUid(Binder.getCallingUid())
            shadowOf(it).setCreatorPackage(app.packageName)
        }
    }

    @Before fun start() {
        val permissions = arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION, Manifest.permission.WAKE_LOCK)
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        info.requestedPermissions = permissions
        info.requestedPermissionsFlags = IntArray(permissions.size) { PackageInfo.REQUESTED_PERMISSION_GRANTED }
        shadowOf(app.packageManager).installPackage(info)
        shadowOf(app).grantPermissions(*permissions)
        lifecycle.currentState = Lifecycle.State.STARTED
        createService()
    }

    private fun createService() {
        manager = LocationManager(app, lifecycle)
        client = LocationManagerInstance(app, manager, app.packageName, lifecycle)
        manager.geofenceManager.start()
        idleMainLooper()
        deliverCacheIntents()
    }

    private fun deliverCacheIntents() {
        // Robolectric records the cache service intent without starting the Android service.
        while (true) {
            val intent = shadowOf(app).nextStartedService ?: break
            if (IntentCacheManager.isCache(intent)) manager.handleCacheIntent(intent)
        }
        idleMainLooper()
    }

    @After fun stop() {
        manager.geofenceManager.stop()
        lifecycle.currentState = Lifecycle.State.DESTROYED
        app.deleteDatabase("geoapps.db")
    }

    private fun success(call: (IStatusCallback) -> Unit) {
        val codes = mutableListOf<Int>()
        call(object : IStatusCallback.Stub() {
            override fun onResult(status: Status) { codes.add(status.statusCode) }
        })
        idleMainLooper()
        assertEquals(listOf(0), codes)
    }

    private fun fix(latitude: Double, seconds: Long = 6, uncertainty: Float = 5f) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
        manager.injectLocation(Location("gps").apply {
            this.latitude = latitude
            longitude = 10.0
            accuracy = uncertainty
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            time = System.currentTimeMillis()
        })
        idleMainLooper()
    }

    private fun events() = shadowOf(app).broadcastIntents.filter { it.action == action }.map { GeofencingEvent.fromIntent(it)!! }

    @Test fun boundCoreEndpointChecksTheCallingUidAndPlatformSignatureBeforeReplying() {
        val pm = shadowOf(app.packageManager)
        val core = CoreGeofences.PACKAGE
        val (_, destination) = installSecondClient(core)
        @Suppress("DEPRECATION")
        fun sign(name: String, value: String) {
            val info = runCatching { app.packageManager.getPackageInfo(name, PackageManager.GET_PERMISSIONS) }
                .getOrElse { PackageInfo().apply { packageName = name } }
            info.signatures = arrayOf(Signature(value))
            pm.installPackage(info)
        }
        sign("android", "aabb")
        sign(core, "ccdd")
        val service = Robolectric.buildService(GoogleLocationManagerService::class.java).create()
        try {
            val endpoint = Messenger(requireNotNull(service.get().onBind(Intent(CoreGeofences.ACTION))))
            val cache = IIntentMessenger.Stub.asInterface(service.get().onBind(Intent(GoogleLocationManagerService.ACTION_BIND_INTERNAL)))
            val replies = mutableListOf<Int>()
            val payloads = mutableListOf<android.os.Bundle>()
            val callback = Messenger(Handler(Looper.getMainLooper()) {
                replies.add(it.what)
                payloads.add(android.os.Bundle(it.data))
                true
            })
            fun send(method: String, vararg packages: String) {
                pm.setPackagesForUid(Binder.getCallingUid(), *packages)
                endpoint.send(Message.obtain().apply {
                    replyTo = callback
                    data = android.os.Bundle().apply {
                        putString("method", method)
                        putString("id", "g-123456789abc")
                        putParcelable("destination", destination)
                        putDouble("lat", 45.0)
                        putDouble("lon", 10.0)
                        putFloat("radiusM", 100f)
                    }
                })
                idleMainLooper()
                // Forward cache starts to this service instance as LocationManagerService does on-device.
                while (true) {
                    val intent = shadowOf(app).nextStartedService ?: break
                    if (IntentCacheManager.isCache(intent)) cache.sendIntent(intent)
                }
                idleMainLooper()
            }
            send("add", core)
            sign(core, "aabb")
            send("add", "other.package")
            send("add", core, "other.package")
            assertTrue(replies.isEmpty())
            send("has", core)
            assertEquals(listOf(13), replies)
            send("add", core)
            send("has", core)
            send("stats", core)
            send("remove", core)
            send("has", core)
            send("stats", core)
            assertEquals(listOf(13, 0, 0, 0, 0, 13, 13), replies)
            // The stats reply carries its fields as data; before any fix only the counters are known.
            assertEquals(setOf("ambiguousCount", "pendingConfirm"), payloads[3].keySet())
            assertEquals(0, payloads[3].getInt("ambiguousCount", -1))
            assertFalse(payloads[3].getBoolean("pendingConfirm", true))
            assertTrue(payloads[6].isEmpty)
        } finally {
            service.destroy()
        }
    }

    @Test fun coreRouteSharesOneDestinationAndRemovesOnlyTheSelectedId() {
        val (_, destination) = installSecondClient(CoreGeofences.PACKAGE)
        val owner = ClientIdentity(CoreGeofences.PACKAGE).apply { uid = Binder.getCallingUid() }
        fun request(method: String, id: String, expected: Int = 0) {
            val args = android.os.Bundle().apply {
                putString("id", id)
                putString("method", method)
                putParcelable("destination", destination)
                putDouble("lat", 45.0)
                putDouble("lon", 10.0)
                putFloat("radiusM", 100f)
            }
            var result: Int? = null
            lifecycleScope.launch { result = CoreGeofences.request(manager.geofenceManager, owner, args) }
            idleMainLooper()
            assertEquals(expected, result)
        }
        val ids = (1..6).map { "g-00000000000$it" }
        ids.forEach { request("add", it) }
        request("has", ids.first())
        fix(45.01)
        assertEquals(2, events().single().geofenceTransition)
        val broadcast = shadowOf(app).broadcastIntents.single { it.action == action }
        assertEquals(ids.toSet(), broadcast.getStringArrayListExtra("ai.cyclon.core.geofence.ids")?.toSet())
        assertEquals(2, broadcast.getIntExtra("com.google.android.location.intent.extra.transition", 0))
        assertEquals(ids.toSet(), events().single().triggeringGeofences!!.map { it.requestId }.toSet())
        request("remove", ids.first())
        request("has", ids.first(), 13)
        fix(45.0)
        assertEquals(1, events().last().geofenceTransition)
        assertEquals(ids.drop(1).toSet(), events().last().triggeringGeofences!!.map { it.requestId }.toSet())
    }

    @Test fun coreStatsFollowAnIndoorEntryAndTheEnterKeepsItsTriggeringLocation() {
        val (_, destination) = installSecondClient(CoreGeofences.PACKAGE)
        val owner = ClientIdentity(CoreGeofences.PACKAGE).apply { uid = Binder.getCallingUid() }
        fun respond(method: String, id: String = "g-0000000000aa", who: ClientIdentity = owner): Message {
            val args = android.os.Bundle().apply {
                putString("id", id)
                putString("method", method)
                putParcelable("destination", destination)
                putDouble("lat", 45.0)
                putDouble("lon", 10.0)
                putFloat("radiusM", 150f)
            }
            var result: Message? = null
            lifecycleScope.launch { result = CoreGeofences.respond(manager.geofenceManager, who, args) }
            idleMainLooper()
            return requireNotNull(result)
        }
        assertEquals(CommonStatusCodes.SUCCESS, respond("add").what)
        val fresh = respond("stats")
        assertEquals(CommonStatusCodes.SUCCESS, fresh.what)
        assertEquals(setOf("ambiguousCount", "pendingConfirm"), fresh.data.keySet())
        // A watch this owner does not hold, another uid, or an unknown method.
        assertEquals(CommonStatusCodes.ERROR, respond("stats", id = "g-0000000000bb").what)
        assertTrue(respond("stats", id = "g-0000000000bb").data.isEmpty)
        assertEquals(CommonStatusCodes.ERROR, respond("stats", who = ClientIdentity(CoreGeofences.PACKAGE).apply { uid = owner.uid + 1 }).what)
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, respond("describe").what)

        // Indoors: Wi-Fi with 200m accuracy, 40m from the center of the 150m watch. Not enough on its own.
        fix(45.00036, uncertainty = 200f)
        assertTrue(events().isEmpty())
        val pending = respond("stats").data
        assertEquals(1, pending.getInt("ambiguousCount"))
        assertTrue(pending.getBoolean("pendingConfirm"))
        assertEquals(200f, pending.getFloat("lastAccuracyM"), 0f)
        assertEquals(40f, pending.getFloat("lastDistanceM"), 1f)
        assertTrue(pending.getLong("lastFixAt") in System.currentTimeMillis() - 1_000L..System.currentTimeMillis())
        assertFalse(pending.containsKey("inside"))

        // The next such fix 20s later confirms the entry, reported with the confirming fix.
        fix(45.00036, seconds = 20, uncertainty = 200f)
        val event = events().single()
        assertEquals(Geofence.GEOFENCE_TRANSITION_ENTER, event.geofenceTransition)
        assertEquals(45.00036, requireNotNull(event.triggeringLocation).latitude, 1e-9)
        assertEquals(200f, requireNotNull(event.triggeringLocation).accuracy, 0f)
        val broadcast = shadowOf(app).broadcastIntents.single { it.action == action }
        assertEquals(listOf("g-0000000000aa"), broadcast.getStringArrayListExtra(CoreGeofences.IDS))
        val inside = respond("stats").data
        assertTrue(inside.getBoolean("inside"))
        assertFalse(inside.getBoolean("pendingConfirm"))
        assertEquals(2, inside.getInt("ambiguousCount"))
    }

    private fun networkFix(latitude: Double, uncertainty: Float, seconds: Long): Location {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
        return Location("network").apply {
            this.latitude = latitude
            longitude = 10.0
            accuracy = uncertainty
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            time = System.currentTimeMillis()
        }
    }

    private fun sendNetwork(location: Location) {
        manager.updateNetworkLocation(location)
        idleMainLooper()
    }

    /**
     * Indoors at home (150m): one Wi-Fi fix 40m from the center with 220m accuracy, then a cell fix 45s later.
     * Returns what the network provider sends in between: their blend, 22.5s after the Wi-Fi fix.
     */
    private fun wifiToCellBlend(cellLatitude: Double, cellUncertainty: Float): Location {
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("home").setCircularRegion(45.0, 10.0, 150f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        val wifi = networkFix(45.00036, 220f, seconds = 6)
        sendNetwork(wifi)
        assertTrue(events().isEmpty())
        val cell = networkFix(cellLatitude, cellUncertainty, seconds = 45)
        return requireNotNull(interpolateCliffLocation(wifi, cell, 30_000L, 60_000L)).also { assertTrue(it.isInterpolated) }
    }

    @Test fun aWifiToCellBlendFromTheProviderNeverConfirmsAnIndoorEntry() {
        // Halfway to a cell fix 120m out: 80m from the center with 200m accuracy, like a second indoor fix.
        val blend = wifiToCellBlend(45.00108, 180f)
        assertEquals(45.00072, blend.latitude, 1e-9)
        assertEquals(200f, blend.accuracy, 0f)
        sendNetwork(blend)
        assertTrue(events().isEmpty())
        // The measured run is kept: the next real Wi-Fi fix confirms it.
        sendNetwork(networkFix(45.00036, 220f, seconds = 10))
        val event = events().single()
        assertEquals(Geofence.GEOFENCE_TRANSITION_ENTER, event.geofenceTransition)
        assertEquals(45.00036, requireNotNull(event.triggeringLocation).latitude, 1e-9)
    }

    @Test fun theSameBlendWithoutTheMarkWouldHaveEntered() {
        val blend = wifiToCellBlend(45.00108, 180f).withoutInternalExtras()
        assertFalse(blend.isInterpolated)
        sendNetwork(blend)
        assertEquals(listOf(Geofence.GEOFENCE_TRANSITION_ENTER), events().map { it.geofenceTransition })
    }

    @Test fun aConfidentBlendCannotCreateAnEnter() {
        sendNetwork(wifiToCellBlend(45.0, 10f))
        assertTrue(events().isEmpty())
        fix(45.0)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertFalse(requireNotNull(events().single().triggeringLocation).isInterpolated)
    }

    private fun registerShop(radius: Float = 100f, dwell: Boolean = false) {
        val fence = Geofence.Builder().setRequestId("shop").setCircularRegion(45.0, 10.0, radius)
            .setTransitionTypes(if (dwell) 7 else 3).setLoiteringDelay(15_000)
            .setExpirationDuration(Geofence.NEVER_EXPIRE).build()
        success { client.addGeofencesWithCallback(GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(fence).build(), receiver, it) }
    }

    private fun shopWifi(seconds: Long) = networkFix(45.00036, 120f, seconds).also { sendNetwork(it) }
    private fun gpsRequests() = shadowOf(app.getSystemService(SystemLocationManager::class.java)).getLocationRequests("gps")

    @Test fun ambiguousNetworkAndWarmingGpsDoNotConsumeTheConfirmation() {
        registerShop()
        shopWifi(6)
        assertEquals(1, gpsRequests().size)
        shopWifi(5)
        assertEquals(1, gpsRequests().size)
        // The first GPS result breaks the entry run but must not erase the evidence it contradicts.
        fix(45.001125, seconds = 1, uncertainty = 35f)
        assertEquals(1, gpsRequests().size)
        fix(45.00135, seconds = 2, uncertainty = 8f)
        assertTrue(gpsRequests().isEmpty())
        shopWifi(31)
        shopWifi(20)
        assertTrue(events().isEmpty())
        shopWifi(70)
        assertEquals(1, gpsRequests().size)
        // GPS fails indoors. The recheck expires, and another Wi-Fi fix can confirm.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(gpsRequests().isEmpty())
        shopWifi(9)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
    }

    @Test fun preciseBoundaryReadingStopsAnOutstandingProbe() {
        registerShop()
        shopWifi(6)
        assertEquals(1, gpsRequests().size)
        fix(45.00090, seconds = 2, uncertainty = 4f)
        assertTrue(events().isEmpty())
        assertTrue(gpsRequests().isEmpty())
    }

    @Test fun blendedExitCannotHideTheGpsContradiction() {
        registerShop()
        shopWifi(6)
        val wifi = shopWifi(20)
        val cell = networkFix(45.01440, 600f, 45)
        sendNetwork(requireNotNull(interpolateCliffLocation(wifi, cell, 30_000L, 60_000L)))
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        fix(45.00135, seconds = 5, uncertainty = 8f)
        shopWifi(31)
        shopWifi(20)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
    }

    @Test fun aBlendCenteredOnTheFenceCannotAwardDwell() {
        registerShop(dwell = true)
        shopWifi(6)
        val wifi = shopWifi(20)
        val cell = networkFix(44.99964, 100f, 45)
        sendNetwork(requireNotNull(interpolateCliffLocation(wifi, cell, 30_000L, 60_000L)))
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        fix(45.0)
        assertEquals(listOf(1, 4), events().map { it.geofenceTransition })
    }

    @Test fun gpsMeasuredJustBeforeTheStayProbeWasChargedStillGuardsTheExit() {
        registerShop()
        fix(45.0)
        // The scan took two seconds to reach the sampler.
        val wifi = networkFix(45.00036, 120f, 3_598)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        sendNetwork(wifi)
        assertEquals(1, gpsRequests().size)
        // GPS arrives 200 ms later with a measurement 300 ms old.
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        manager.injectLocation(Location("gps").apply {
            latitude = 45.00135
            longitude = 10.0
            accuracy = 8f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - 300_000_000L
            time = System.currentTimeMillis() - 300L
        })
        idleMainLooper()
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
        assertTrue(gpsRequests().isEmpty())
        shopWifi(31)
        shopWifi(20)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
        shopWifi(70)
        assertEquals(1, gpsRequests().size)
    }

    @Test fun aProbeThatFindsTheExitCannotLeaveTheNextArrivalUnchecked() {
        registerShop()
        fix(45.0)
        shopWifi(3_600)
        assertEquals(1, gpsRequests().size)
        fix(45.00135, seconds = 3, uncertainty = 8f)
        shopWifi(31)
        shopWifi(20)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
        shopWifi(70)
        assertEquals(1, gpsRequests().size)
        fix(45.00135, seconds = 3, uncertainty = 8f)
        shopWifi(180)
        shopWifi(20)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
    }

    @Test fun restartingAfterGpsSettlesAnIndoorStayAllowsAnOrdinaryReturn() {
        registerShop()
        shopWifi(6)
        shopWifi(20)
        fix(45.0, seconds = 10, uncertainty = 8f)
        manager.geofenceManager.stop()
        createService()
        fix(45.00135, seconds = 30, uncertainty = 8f)
        shopWifi(31)
        shopWifi(20)
        assertEquals(listOf(1, 2, 1), events().map { it.geofenceTransition })
    }

    @Test fun repeatedCellFallbackCannotLockOutIndoorWifi() {
        registerShop(radius = 150f)
        fix(45.003)
        sendNetwork(networkFix(45.00036, 200f, 31))
        repeat(15) {
            sendNetwork(networkFix(45.0108, 800f, 65))
            sendNetwork(networkFix(45.00036, 200f, 31))
            sendNetwork(networkFix(45.00036, 200f, 31))
        }
        assertEquals(listOf(1), events().map { it.geofenceTransition })
    }

    @Test fun aDriftingBlendCannotShortenTheSettledProbeCooldown() {
        registerShop(radius = 150f)
        fix(45.0)
        sendNetwork(networkFix(45.00036, 200f, 31))
        assertEquals(1, gpsRequests().size)
        val wifi = networkFix(45.00036, 200f, 590)
        sendNetwork(wifi)
        assertTrue(gpsRequests().isEmpty())
        val cell = networkFix(45.00324, 600f, 55)
        sendNetwork(requireNotNull(interpolateCliffLocation(wifi, cell, 30_000L, 60_000L)))
        assertTrue(gpsRequests().isEmpty())
    }

    @Test fun firstFineDeliveryStripsProviderMetadata() = firstDelivery(Granularity.GRANULARITY_FINE)
    @Test fun firstCoarseDeliveryAlsoCoarsensCoordinates() = firstDelivery(Granularity.GRANULARITY_COARSE)

    private fun firstDelivery(granularity: Int) {
        sendNetwork(networkFix(45.0, 30f, seconds = 6).apply {
            extras = android.os.Bundle().apply {
                putBoolean(EXTRA_INTERPOLATED, true)
                putDouble("precision", 0.987)
                putString("fallback", "lacf")
            }
        })
        val seen = mutableListOf<Location>()
        val callback = object : ILocationCallback.Stub() {
            override fun onLocationResult(result: LocationResult) { seen.add(result.lastLocation!!) }
            override fun onLocationAvailability(availability: LocationAvailability?) = Unit
            override fun cancel() = Unit
        }
        success { client.registerLocationUpdates(null, Binder(), callback,
            LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L)
                .setGranularity(granularity).build(), it) }
        val first = seen.first()

        // Nor does a pending intent request's first location.
        success { client.registerLocationUpdates(receiver, LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L)
            .setGranularity(granularity).build(), it) }
        val delivered = LocationResult.extractResult(shadowOf(app).broadcastIntents.last { it.action == action })!!.lastLocation!!
        for (location in listOf(first, delivered)) {
            assertTrue(location.extras?.isEmpty != false)
            if (granularity == Granularity.GRANULARITY_COARSE) assertTrue(location.accuracy >= 2_000f)
            else assertEquals(45.0, location.latitude, 1e-9)
        }
    }

    @Test fun aRestartNeverRevivesAnIndoorFixThatGpsContradicted() {
        // 100m fence, the phone 150m north of its center. A biased access point puts it 40m from the center.
        fun register() = success { client.addGeofencesWithCallback(GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("shop").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build(), receiver, it) }
        register()
        fix(45.00135, uncertainty = 8f)
        fix(45.00036, seconds = 20, uncertainty = 120f)
        // Registering it again writes the cache while that Wi-Fi fix is pending...
        CachePendingIntentShadow.writes = 0
        register()
        assertEquals(1, CachePendingIntentShadow.writes)
        // ...and GPS then contradicts it, which is not worth a write of its own.
        fix(45.00135, seconds = 5, uncertainty = 8f)
        manager.geofenceManager.stop()
        createService()
        // After the restart the next biased fix, 15s after the contradicted one, starts over: no ENTER.
        fix(45.00036, seconds = 10, uncertainty = 120f)
        assertTrue(events().isEmpty())
    }

    @Test fun aBalancedProbeWhoseFixIsAmbiguousStillGetsItsGpsProbe() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        val fence = Geofence.Builder().setRequestId("stop").setCircularRegion(45.0, 10.0, 100f)
            .setTransitionTypes(7).setLoiteringDelay(15_000).setNotificationResponsiveness(60_000)
            .setExpirationDuration(Geofence.NEVER_EXPIRE).build()
        success { client.addGeofencesWithCallback(GeofencingRequest.Builder().setInitialTrigger(1).addGeofence(fence).build(), receiver, it) }
        fix(45.0)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        // The loitering deadline starts a balanced probe: no GPS yet.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertTrue(system.getLocationRequests("gps").isEmpty())
        // The next fix sits on the boundary. Whether the balanced probe or the sampler takes it first (a GPS probe
        // preempts a balanced one still waiting; a balanced one that comes back ambiguous follows up with GPS),
        // GPS is asked once, briefly.
        fix(45.00090, seconds = 1, uncertainty = 30f)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertTrue(system.getLocationRequests("gps").single().durationMillis in 1..10_000L)
        // GPS answers from the center: DWELL, and GPS is off again.
        fix(45.0, seconds = 1)
        assertEquals(listOf(1, 4), events().map { it.geofenceTransition })
        assertTrue(system.getLocationRequests("gps").isEmpty())
    }

    @Test fun modernCallbacksRouteGroupedEventsWithoutRepeatingArrivalOnRefresh() {
        val stub = IGoogleLocationManagerService.Stub::class.java
        for ((name, code) in mapOf("addGeofencesWithCallback" to 97, "removeGeofencesWithCallback" to 98)) {
            assertEquals(code, stub.getDeclaredField("TRANSACTION_$name").apply { isAccessible = true }.getInt(null))
        }
        assertTrue(FEATURES.any { it.name == "geofences_with_callback" && it.version >= 1 })
        val request = GeofencingRequest.Builder().setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(listOf("a", "b").map { id ->
                Geofence.Builder().setRequestId(id).setCircularRegion(45.0, 10.0, 100f)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                    .setNotificationResponsiveness(60_000).setExpirationDuration(Geofence.NEVER_EXPIRE).build()
            }).build()
        fun register() = success { client.addGeofencesWithCallback(request, receiver, it) }
        register()
        fix(45.01)
        fix(45.0)
        assertEquals(setOf("a", "b"), events().single().triggeringGeofences!!.map { it.requestId }.toSet())
        register()
        fix(45.0)
        success { client.removeGeofencesWithCallback(RemoveGeofencingRequest.byGeofenceIds(listOf("a")), it) }
        fix(45.01)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
        assertEquals("b", events().last().triggeringGeofences!!.single().requestId)
        success { client.removeGeofencesWithCallback(RemoveGeofencingRequest.byPendingIntent(receiver), it) }
        fix(45.0)
        assertEquals(2, events().size)
    }

    @Test fun allHundredFencesSurviveSameBootServiceRecovery() {
        val request = GeofencingRequest.Builder().setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences((1..100).map { id ->
                Geofence.Builder().setRequestId("place$id").setCircularRegion(45.0, 10.0, 100f)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE).build()
            }).build()
        CachePendingIntentShadow.writes = 0
        success { client.addGeofencesWithCallback(request, receiver, it) }
        assertEquals(1, CachePendingIntentShadow.writes)
        fix(45.0)
        assertEquals(100, events().single().triggeringGeofences!!.size)
        assertEquals(2, CachePendingIntentShadow.writes)
        manager.geofenceManager.stop()
        createService()
        fix(45.0)
        fix(45.01)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
        assertEquals((1..100).map { "place$it" }.toSet(), events().last().triggeringGeofences!!.map { it.requestId }.toSet())
    }

    private val second = "org.example.second"
    private fun installSecondClient(second: String = this.second): Pair<LocationManagerInstance, PendingIntent> {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = second
            applicationInfo = ApplicationInfo(app.applicationInfo).apply { packageName = second }
            requestedPermissions = info.requestedPermissions
            requestedPermissionsFlags = info.requestedPermissionsFlags
        })
        val otherClient = LocationManagerInstance(app, manager, second, lifecycle)
        val otherReceiver = PendingIntent.getBroadcast(app, 13, Intent(action).setPackage(second), PendingIntent.FLAG_MUTABLE)
        shadowOf(otherReceiver).setCreatorPackage(second)
        shadowOf(otherReceiver).setCreatorUid(Binder.getCallingUid())
        return otherClient to otherReceiver
    }

    @Test fun recoveryAndRemovalKeepSameNamedPlacesSeparateAcrossOwners() {
        val (otherClient, otherReceiver) = installSecondClient()
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("home").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        success { otherClient.addGeofencesWithCallback(request, otherReceiver, it) }
        fix(45.0)
        assertEquals(listOf(1, 1), events().map { it.geofenceTransition })
        manager.geofenceManager.stop()
        createService()
        success { client.removeGeofencesWithCallback(RemoveGeofencingRequest.byGeofenceIds(listOf("home")), it) }
        fix(45.01)
        assertEquals(listOf(1, 1, 2), events().map { it.geofenceTransition })
        assertEquals(second, shadowOf(app).broadcastIntents.last { it.action == action }.`package`)
    }

    @Test fun pendingIntentRecoveryKeepsTheDeliveryBaseline() {
        success { client.registerLocationUpdates(receiver,
            LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L)
                .setMinUpdateIntervalMillis(5_000L).setMinUpdateDistanceMeters(20f)
                .setGranularity(Granularity.GRANULARITY_FINE).build(), it) }
        deliverCacheIntents()
        fix(45.0)
        val cache = PendingIntent.getService(app, LocationRequestManager.CACHE_TYPE,
            Intent(app, LocationManagerService::class.java).setAction("org.microg.gms.ACTION_INTENT_CACHE_MANAGER"),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE)
        requireNotNull(cache).send()
        manager.geofenceManager.stop()
        createService()
        fix(45.01, 1)
        fix(45.00001, 5)
        fix(45.02, 1)
        val delivered = shadowOf(app).broadcastIntents.filter { it.action == action }
            .map { LocationResult.extractResult(it)!!.lastLocation!!.latitude }
        assertEquals(listOf(45.0, 45.02), delivered)
    }

    @Test fun balancedMonitorUsesPassiveGpsAndWaitsForFreshDwellEvidence() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        val fence = Geofence.Builder().setRequestId("stop").setCircularRegion(45.0, 10.0, 100f)
            .setTransitionTypes(7).setLoiteringDelay(15_000).setNotificationResponsiveness(60_000)
            .setExpirationDuration(Geofence.NEVER_EXPIRE).build()
        val request = GeofencingRequest.Builder().setInitialTrigger(5).addGeofence(fence).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        assertTrue(system.getLocationRequests("gps").isEmpty())
        assertEquals(1, system.getLocationRequests("passive").size)
        fun passiveFix() {
            system.simulateLocation(Location("gps").apply {
                latitude = 45.0
                longitude = 10.0
                accuracy = 5f
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                time = System.currentTimeMillis()
            })
            idleMainLooper()
        }
        passiveFix()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        passiveFix()
        assertEquals(listOf(1, 4), events().map { it.geofenceTransition })
        assertTrue(system.getLocationRequests("gps").isEmpty())
        success { client.removeGeofencesWithCallback(RemoveGeofencingRequest.byPendingIntent(receiver), it) }
        assertTrue(system.getLocationRequests("passive").isEmpty())
    }

    private fun startDriveThrough() {
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("store").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        fix(45.00342, uncertainty = 20f)
        fix(45.00162, seconds = 10, uncertainty = 20f) // Still 180 m from center, approaching at 20 m/s.
    }

    @Test fun approachKeepsGpsThroughEarlyOutsideResultUntilMeasuredEntry() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        startDriveThrough()
        assertTrue(events().isEmpty())
        assertTrue(system.getLocationRequests("gps").single().durationMillis in 1..10_000L)
        assertTrue(system.getLocationRequests("network").single().intervalMillis in 7_900L..8_100L)
        fix(45.00144, seconds = 1)
        assertTrue(events().isEmpty())
        assertEquals(1, system.getLocationRequests("gps").size)
        fix(45.00054, seconds = 5)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertTrue(system.getLocationRequests("gps").isEmpty())
        assertEquals(10_000L, system.getLocationRequests("network").single().intervalMillis)
        fix(44.99838, seconds = 10)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
    }

    @Test fun approachWaitsForGpsThroughAmbiguousReadingsAfterTheTarget() {
        registerShop()
        fix(45.00450, uncertainty = 8f)
        fix(45.00225, seconds = 10, uncertainty = 8f)
        assertEquals(1, gpsRequests().size)
        // The projected entry is at six seconds and the target is one second later.
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        shopWifi(7)
        assertTrue(events().isEmpty())
        assertEquals(1, gpsRequests().size)
        fix(45.001125, seconds = 1, uncertainty = 35f)
        assertTrue(events().isEmpty())
        assertEquals(1, gpsRequests().size)
        fix(45.00036, seconds = 1, uncertainty = 8f)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertEquals(8f, requireNotNull(events().single().triggeringLocation).accuracy, 0f)
        assertTrue(gpsRequests().isEmpty())
    }

    @Test fun removingFenceDuringApproachStopsBothRequests() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        startDriveThrough()
        assertEquals(1, system.getLocationRequests("gps").size)
        success { client.removeGeofencesWithCallback(RemoveGeofencingRequest.byPendingIntent(receiver), it) }
        assertTrue(system.getLocationRequests("gps").isEmpty())
        assertTrue(system.getLocationRequests("network").isEmpty())
        fix(45.0)
        assertTrue(events().isEmpty())
    }

    @Test fun ambiguousBoundaryRequestsOneShortProbeThenReturnsToBalanced() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("door").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        fix(45.01)
        fix(45.00090, uncertainty = 30f) // About 100 m from the center.
        assertTrue(events().isEmpty())
        val probe = system.getLocationRequests("gps").single()
        assertTrue(probe.durationMillis in 1..10_000L)
        // A fresh confirmation should be usable even inside the regular sampler's minimum interval.
        fix(45.00072, seconds = 1, uncertainty = 30f) // About 80 m from the center.
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertTrue(system.getLocationRequests("gps").isEmpty())
        fix(45.00090, uncertainty = 30f)
        assertTrue(system.getLocationRequests("gps").isEmpty())
        fix(45.01)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
    }

    @Test fun disablingLocationSuspendsSamplingUntilAFreshFixAfterRecovery() {
        val system = shadowOf(app.getSystemService(SystemLocationManager::class.java))
        fun setEnabled(enabled: Boolean) {
            system.setLocationEnabled(enabled)
            app.sendBroadcast(Intent(SystemLocationManager.MODE_CHANGED_ACTION))
            idleMainLooper()
        }
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("gate").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { client.addGeofencesWithCallback(request, receiver, it) }
        fix(45.0)
        setEnabled(false)
        assertTrue(system.getLocationRequests("passive").isEmpty())
        fix(45.01)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        setEnabled(true)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        fix(45.01)
        assertEquals(listOf(1, 2), events().map { it.geofenceTransition })
    }

    @Test fun revokedPermissionRemovesRegistrationEvenAfterRegrant() {
        val (otherClient, otherReceiver) = installSecondClient()
        val request = GeofencingRequest.Builder().setInitialTrigger(1)
            .addGeofence(Geofence.Builder().setRequestId("gate").setCircularRegion(45.0, 10.0, 100f)
                .setTransitionTypes(3).setExpirationDuration(Geofence.NEVER_EXPIRE).build()).build()
        success { otherClient.addGeofencesWithCallback(request, otherReceiver, it) }
        fix(45.0)
        fun refreshPermissions(granted: Boolean) {
            val permission = Manifest.permission.ACCESS_BACKGROUND_LOCATION
            // The service reads the registering package's grants, separate from the process grants.
            val info = app.packageManager.getPackageInfo(second, PackageManager.GET_PERMISSIONS)
            val index = requireNotNull(info.requestedPermissions).indexOf(permission)
            requireNotNull(info.requestedPermissionsFlags)[index] = if (granted) PackageInfo.REQUESTED_PERMISSION_GRANTED else 0
            shadowOf(app.packageManager).installPackage(info)
            assertEquals(granted, app.packageManager.checkPermission(permission, second) == PackageManager.PERMISSION_GRANTED)
            app.sendBroadcast(Intent(SystemLocationManager.MODE_CHANGED_ACTION))
            idleMainLooper()
        }
        refreshPermissions(false)
        refreshPermissions(true)
        fix(45.01)
        assertEquals(listOf(1), events().map { it.geofenceTransition })
        assertTrue(shadowOf(app.getSystemService(SystemLocationManager::class.java)).getLocationRequests("passive").isEmpty())
    }

    @Test fun oneShotCannotConfirmItselfWithTheSameCachedFix() {
        fix(45.0)
        val owner = ClientIdentity(app.packageName).apply { uid = Binder.getCallingUid() }
        val results = mutableListOf<Double?>()
        fun probe() = lifecycleScope.launch { results.add(manager.confirmGeofenceLocation(owner, 10_000)?.latitude) }
        probe()
        idleMainLooper()
        assertTrue(results.isEmpty())
        fix(45.01, 1)
        assertEquals(listOf(45.01), results)
        probe()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        fix(45.0)
        assertEquals(listOf(45.01, null), results)
    }

    @Test fun intervalAndMovementAreRelativeToLastDeliveredFix() {
        val seen = mutableListOf<Double>()
        val callback = object : ILocationCallback.Stub() {
            override fun onLocationResult(result: LocationResult) { seen.add(result.lastLocation!!.latitude) }
            override fun onLocationAvailability(availability: LocationAvailability?) = Unit
            override fun cancel() = Unit
        }
        success { client.registerLocationUpdates(null, Binder(), callback,
            LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000L)
                .setMinUpdateIntervalMillis(5_000L).setMinUpdateDistanceMeters(20f)
                .setGranularity(Granularity.GRANULARITY_FINE).build(), it) }
        fix(45.0)
        fix(45.01, 1)
        fix(45.00001, 5)
        fix(45.02, 1)
        assertEquals(listOf(45.0, 45.02), seen)
    }
}

// Robolectric 4.16 returns early for FLAG_NO_CREATE even when FLAG_UPDATE_CURRENT
// is also set. Model Android's update of an existing service token in two steps.
@Implements(PendingIntent::class)
class CachePendingIntentShadow : ShadowPendingIntent() {
    companion object {
        var writes = 0

        @JvmStatic
        @Implementation(methodName = "getService")
        fun service(context: Context, code: Int, intent: Intent, flags: Int): PendingIntent? {
            val existing = getService(context, code, intent, flags)
            if (existing == null || flags and PendingIntent.FLAG_NO_CREATE == 0 ||
                flags and PendingIntent.FLAG_UPDATE_CURRENT == 0) return existing
            if (code == GeofenceManager.CACHE_TYPE) writes++
            return getService(context, code, intent, flags and PendingIntent.FLAG_NO_CREATE.inv())
        }
    }
}
