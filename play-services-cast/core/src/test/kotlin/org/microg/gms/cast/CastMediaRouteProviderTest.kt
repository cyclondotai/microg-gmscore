/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNsdManager
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * CYCLON-ANDROID-SQ: NsdManager callbacks mutated the provider's HashMaps on NsdManager's thread
 * while publishRoutes() iterated them on the main thread (ConcurrentModificationException), and a
 * non-numeric "st" record threw NumberFormatException out of the resolve callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastMediaRouteProviderTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val shadowNsd: ShadowNsdManager get() = Shadow.extract(nsdManager)
    private lateinit var provider: CastMediaRouteProvider

    @Before
    fun setUp() {
        provider = CastMediaRouteProvider(context)
    }

    @Test
    fun nsdCallbacksOnlyChangeRoutesOnTheMainThread() {
        val discovery = startDiscovery()
        val tv = service("Living-Room-TV", castRecords(TV_ID))
        val resolve = resolveListener(discovery, tv)

        onNsdThread { resolve.onServiceResolved(tv) }
        // Nothing changes until the main thread runs: the NSD thread touched no provider state.
        assertNull(provider.onCreateRouteController(TV_ID))
        assertEquals(emptySet<String>(), routeIds())

        idleMain()
        assertNotNull(provider.onCreateRouteController(TV_ID))
        assertEquals(setOf(TV_ID), routeIds())

        onNsdThread { discovery.onServiceLost(tv) }
        assertNotNull(provider.onCreateRouteController(TV_ID))
        assertEquals(setOf(TV_ID), routeIds())

        idleMain()
        assertNull(provider.onCreateRouteController(TV_ID))
        assertEquals(emptySet<String>(), routeIds())
    }

    @Test
    fun concurrentDiscoveryAndLossNeverBreaksPublishing() {
        val discovery = startDiscovery(APP_A)
        val services = (0 until SERVICES).map { i -> service("Cast-$i", castRecords("device-$i", "TV $i")) }
        val resolvers = services.map { resolveListener(discovery, it) }
        // Each service's last event: kept services end resolved, the others lost.
        val kept = services.indices.filter { it % 3 == 0 }.map { "device-$it" }.toSet()

        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val start = CountDownLatch(1)
        val threads = (0 until THREADS).map { t ->
            Thread({
                try {
                    start.await()
                    val mine = services.indices.filter { it % THREADS == t }
                    repeat(ROUNDS) {
                        for (i in mine) {
                            val r = synchronized(shadowNsd) { resolveListener(discovery, services[i]) }
                            r.onServiceResolved(services[i])
                        }
                        for (i in mine) discovery.onServiceLost(services[i])
                        // Spread the callbacks over a few hundred milliseconds of main-thread publishing.
                        Thread.sleep(1)
                    }
                    for (i in mine) if (i % 3 == 0) {
                        val r = synchronized(shadowNsd) { resolveListener(discovery, services[i]) }
                        r.onServiceResolved(services[i])
                    }
                } catch (t: Throwable) {
                    errors += t
                }
            }, "NsdManager-$t")
        }
        threads.forEach { it.start() }
        start.countDown()

        // Meanwhile the main thread keeps publishing routes and answering route controller requests.
        var mainLoops = 0
        while (threads.any { it.isAlive }) {
            try {
                idleMain()
                provider.onCreateRouteController("device-${mainLoops % SERVICES}")
                provider.descriptor?.routes?.forEach { it.controlFilters }
            } catch (t: Throwable) {
                errors += t
                break
            }
            mainLoops++
        }
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        idleMain()

        if (errors.isNotEmpty()) throw AssertionError("${errors.size} errors: $errors", errors.first())
        assertEquals(kept, routeIds())
        for (id in kept) assertNotNull(provider.onCreateRouteController(id))
        assertNull(provider.onCreateRouteController("device-1"))
    }

    @Test
    fun malformedStatusRecordDoesNotCrashAndKeepsTheDevice() {
        val discovery = startDiscovery()
        val tv = service("Living-Room-TV", castRecords(TV_ID, status = "busy"))
        val resolve = resolveListener(discovery, tv)

        onNsdThread { resolve.onServiceResolved(tv) }
        idleMain()

        assertEquals(setOf(TV_ID), routeIds())
        assertEquals("Living Room TV", route(TV_ID).name)
    }

    @Test
    fun statusParsing() {
        assertEquals(0, CastMediaRouteProvider.parseStatus("0"))
        assertEquals(1, CastMediaRouteProvider.parseStatus("1"))
        assertEquals(1, CastMediaRouteProvider.parseStatus(" 1 "))
        assertEquals(0, CastMediaRouteProvider.parseStatus("busy"))
        assertEquals(0, CastMediaRouteProvider.parseStatus(""))
        assertEquals(0, CastMediaRouteProvider.parseStatus(null))
        assertEquals(0, CastMediaRouteProvider.parseStatus("99999999999"))
    }

    @Test
    fun recordsWithoutIdOrAddressAreSkippedWithoutCrashing() {
        val discovery = startDiscovery()
        val noId = service("No-Id", castRecords(TV_ID) - "id")
        val emptyId = service("Empty-Id", castRecords(TV_ID) + ("id" to ""))
        val nullId = service("Null-Id", castRecords(TV_ID) + ("id" to null))
        val noHost = service("No-Host", castRecords(TV_ID), host = null)
        val noRecords = NsdServiceInfo().apply {
            serviceName = "No-Records"
            serviceType = TYPE
            host = HOST
        }

        for (info in listOf(noId, emptyId, nullId, noHost, noRecords)) {
            val resolve = resolveListener(discovery, info)
            onNsdThread { resolve.onServiceResolved(info) }
        }
        idleMain()

        assertEquals(emptySet<String>(), routeIds())
    }

    @Test
    fun missingOptionalRecordsFallBackToDefaults() {
        val discovery = startDiscovery()
        val minimal = service("Bedroom-Speaker", mapOf("id" to SPEAKER_ID))
        val valueless = service("Kitchen-Display", mapOf("id" to "kitchen", "fn" to null, "md" to null, "ic" to null, "ve" to null, "st" to null))

        for (info in listOf(minimal, valueless)) {
            val resolve = resolveListener(discovery, info)
            onNsdThread { resolve.onServiceResolved(info) }
        }
        idleMain()

        assertEquals(setOf(SPEAKER_ID, "kitchen"), routeIds())
        // Without an "fn" record the route is named after the DNS-SD service.
        assertEquals("Bedroom-Speaker", route(SPEAKER_ID).name)
        assertEquals("", route(SPEAKER_ID).description)
        assertEquals("Kitchen-Display", route("kitchen").name)
        assertNotNull(provider.onCreateRouteController(SPEAKER_ID))
    }

    @Test
    fun parsedDeviceKeepsTheRecordValues() {
        val device = CastMediaRouteProvider.parseCastDevice(service("Living-Room-TV", castRecords(TV_ID), port = 8010))!!

        assertEquals(TV_ID, device.deviceId)
        assertEquals("Living Room TV", device.friendlyName)
        assertEquals("Chromecast Ultra", device.modelName)
        assertEquals("1.2.3", device.deviceVersion)
        assertEquals(HOST.hostAddress, device.address)
        assertEquals(8010, device.servicePort)
    }

    @Test
    fun repeatedDiscoveryRequestsDoNotDuplicateCastCategories() {
        repeat(5) { provider.onDiscoveryRequestChanged(request(APP_A)) }
        idleMain()
        val discovery = shadowNsd.getDiscoveryListeners(CastMediaRouteProvider.SERVICE_TYPE)!!.single()
        val tv = service("Living-Room-TV", castRecords(TV_ID))
        resolveListener(discovery, tv).onServiceResolved(tv)
        idleMain()
        repeat(5) { provider.onDiscoveryRequestChanged(request(APP_A)) }
        idleMain()

        assertEquals(1, categoryFilters(route(TV_ID), CastMediaControlIntent.categoryForCast(APP_A)))
    }

    @Test
    fun castCategoriesFollowTheCurrentRequest() {
        val discovery = startDiscovery(APP_A)
        val tv = service("Living-Room-TV", castRecords(TV_ID))
        resolveListener(discovery, tv).onServiceResolved(tv)
        idleMain()
        assertEquals(1, categoryFilters(route(TV_ID), CastMediaControlIntent.categoryForCast(APP_A)))

        // A new request replaces the categories and republishes the routes without waiting for a device event.
        provider.onDiscoveryRequestChanged(request(APP_B))
        idleMain()

        assertEquals(0, categoryFilters(route(TV_ID), CastMediaControlIntent.categoryForCast(APP_A)))
        assertEquals(1, categoryFilters(route(TV_ID), CastMediaControlIntent.categoryForCast(APP_B)))
    }

    @Test
    fun discoveryFollowsTheRequest() {
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        assertEquals(1, discoveryListeners().size)

        // Repeated requests keep a single discovery running.
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        assertEquals(1, discoveryListeners().size)

        // A passive request stops the active scan.
        provider.onDiscoveryRequestChanged(MediaRouteDiscoveryRequest(selector(APP_A), false))
        idleMain()
        assertEquals(0, discoveryListeners().size)

        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        assertEquals(1, discoveryListeners().size)

        provider.onDiscoveryRequestChanged(null)
        idleMain()
        assertEquals(0, discoveryListeners().size)
    }

    @Test
    fun requestWithdrawnWhileDiscoveryStartsStopsItOnceStarted() {
        provider.onDiscoveryRequestChanged(request(APP_A))
        // NsdManager has reported onDiscoveryStarted, but the main thread has not handled it yet.
        provider.onDiscoveryRequestChanged(null)
        idleMain()

        assertEquals(0, discoveryListeners().size)
    }

    @Test
    fun requestReturningWhileDiscoveryStopsRestartsIt() {
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        provider.onDiscoveryRequestChanged(null)
        assertEquals(0, discoveryListeners().size)
        // NsdManager has reported onDiscoveryStopped, but the main thread has not handled it yet.
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()

        assertEquals(1, discoveryListeners().size)
    }

    @Test
    fun stopDiscoveryFailureTreatsListenerAsStoppedAndAllowsRestart() {
        val discovery = startDiscovery(APP_A)
        provider.onDiscoveryRequestChanged(null)
        // Simulate NsdManager removing the listener and calling onStopDiscoveryFailed instead of onDiscoveryStopped.
        discovery.onStopDiscoveryFailed(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        idleMain()
        assertEquals(0, discoveryListeners().size)

        // Reopening the Cast chooser must start a fresh scan rather than staying stuck in DISCOVERING.
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        assertEquals(1, discoveryListeners().size)
    }

    @Test
    fun startDiscoveryFailureLeavesStateRecoverable() {
        val discovery = startDiscovery(APP_A)
        provider.onDiscoveryRequestChanged(null)
        idleMain()
        assertEquals(0, discoveryListeners().size)

        // Deliver onStartDiscoveryFailed and verify a subsequent discovery request starts cleanly.
        discovery.onStartDiscoveryFailed(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        idleMain()
        provider.onDiscoveryRequestChanged(request(APP_A))
        idleMain()
        assertEquals(1, discoveryListeners().size)
    }

    @Test
    fun lateResolveAfterServiceLostDoesNotResurrectOfflineRoute() {
        val discovery = startDiscovery(APP_A)
        val tv = service("Living-Room-TV", castRecords(TV_ID))
        val resolve = resolveListener(discovery, tv)
        discovery.onServiceLost(tv)
        idleMain()

        // The resolve completes after onServiceLost: must be ignored so offline device is not published.
        resolve.onServiceResolved(tv)
        idleMain()
        assertEquals("offline device must not be resurrected", emptySet<String>(), routeIds())
    }

    @Test
    fun staleResolveFromPreviousDiscoverySessionIsIgnored() {
        val discovery = startDiscovery(APP_A)
        val tv = service("Living-Room-TV", castRecords(TV_ID))
        val oldResolve = resolveListener(discovery, tv)

        // Stop discovery and start a fresh session before the old resolve returns.
        provider.onDiscoveryRequestChanged(null)
        idleMain()
        startDiscovery(APP_A)

        oldResolve.onServiceResolved(tv)
        idleMain()
        assertEquals("stale resolve from previous session must be ignored", emptySet<String>(), routeIds())
    }

    private fun startDiscovery(vararg appIds: String): NsdManager.DiscoveryListener {
        provider.onDiscoveryRequestChanged(request(*appIds))
        idleMain()
        return discoveryListeners().single()
    }

    private fun discoveryListeners(): List<NsdManager.DiscoveryListener> =
        shadowNsd.getDiscoveryListeners(CastMediaRouteProvider.SERVICE_TYPE).orEmpty()

    /** Reports [info] as found (as NsdManager would) and returns the listener the provider asked to resolve it with. */
    private fun resolveListener(discovery: NsdManager.DiscoveryListener, info: NsdServiceInfo): NsdManager.ResolveListener {
        discovery.onServiceFound(info)
        return shadowNsd.getResolveListeners(info)!!.last()
    }

    private fun routeIds(): Set<String> = provider.descriptor?.routes.orEmpty().map { it.id }.toSet()

    private fun route(id: String): MediaRouteDescriptor = provider.descriptor!!.routes.single { it.id == id }

    private fun categoryFilters(route: MediaRouteDescriptor, category: String): Int =
        route.controlFilters.count { it.hasCategory(category) }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    /** Runs [block] on another thread, as NsdManager runs its callbacks, and rethrows what it threw. */
    private fun onNsdThread(block: () -> Unit) {
        var error: Throwable? = null
        val thread = Thread({
            try {
                block()
            } catch (t: Throwable) {
                error = t
            }
        }, "NsdManager")
        thread.start()
        thread.join(TimeUnit.SECONDS.toMillis(10))
        error?.let { throw AssertionError("NSD callback threw", it) }
    }

    private fun selector(vararg appIds: String): MediaRouteSelector = MediaRouteSelector.Builder().apply {
        addControlCategory(CastMediaControlIntent.CATEGORY_CAST)
        for (appId in appIds) addControlCategory(CastMediaControlIntent.categoryForCast(appId))
    }.build()

    private fun request(vararg appIds: String) = MediaRouteDiscoveryRequest(selector(*appIds), true)

    private fun castRecords(id: String, friendlyName: String = "Living Room TV", status: String? = "0") = mapOf(
        "id" to id,
        "ve" to "1.2.3",
        "md" to "Chromecast Ultra",
        "ic" to "/setup/icon.png",
        "fn" to friendlyName,
        "st" to status,
    )

    private fun service(name: String, records: Map<String, String?>, host: InetAddress? = HOST, port: Int = 8009) =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = TYPE
            if (host != null) this.host = host
            this.port = port
            for ((key, value) in records) setAttribute(key, value)
        }

    private companion object {
        const val TYPE = "_googlecast._tcp"
        const val TV_ID = "0123456789abcdef0123456789abcdef"
        const val SPEAKER_ID = "fedcba9876543210fedcba9876543210"
        const val APP_A = "CC1AD845"
        const val APP_B = "233637DE"
        const val SERVICES = 48
        const val THREADS = 4
        const val ROUNDS = 200
        val HOST: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
    }
}
