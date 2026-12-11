/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.media.MediaRoute2Info
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNsdManager
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
    private val network = FakeNetwork()
    private val prober = FakeProber()
    private lateinit var provider: CastMediaRouteProvider

    @Before
    fun setUp() {
        provider = CastMediaRouteProvider(context, prober, { it.run() }, CastAppAvailabilityCache(), { throw AssertionError() })
    }

    @After
    fun tearDown() = provider.destroy()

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
        // Each service's last event: kept services end found, the others lost.
        val kept = services.indices.filter { it % 3 == 0 }.map { "device-$it" }.toSet()

        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val start = CountDownLatch(1)
        val threads = (0 until THREADS).map { t ->
            Thread({
                try {
                    start.await()
                    val mine = services.indices.filter { it % THREADS == t }
                    repeat(ROUNDS) {
                        for (i in mine) discovery.onServiceFound(services[i])
                        // Spread the callbacks over a few hundred milliseconds of main-thread publishing.
                        Thread.sleep(1)
                        for (i in mine) discovery.onServiceLost(services[i])
                    }
                    for (i in mine) if (i % 3 == 0) discovery.onServiceFound(services[i])
                } catch (t: Throwable) {
                    errors += t
                }
            }, "NsdManager-$t")
        }
        // Services are resolved one after the other, so each one has to be answered for the next one to be resolved.
        val resolver = Executors.newSingleThreadExecutor { Thread(it, "NsdManager-resolve") }
        val answered = IntArray(SERVICES)
        fun answer() = services.forEachIndexed { i, info ->
            val listeners = shadowNsd.getResolveListeners(info).orEmpty()
            for (listener in listeners.drop(answered[i])) resolver.execute {
                try {
                    listener.onServiceResolved(info)
                } catch (t: Throwable) {
                    errors += t
                }
            }
            answered[i] = listeners.size
        }
        threads.forEach { it.start() }
        start.countDown()

        // Meanwhile the main thread keeps publishing routes and answering route controller requests.
        var mainLoops = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (errors.isEmpty() && System.nanoTime() < deadline && (threads.any { it.isAlive } || routeIds() != kept)) {
            try {
                idleMain()
                answer()
                provider.onCreateRouteController("device-${mainLoops % SERVICES}")
                provider.descriptor?.routes?.forEach { it.controlFilters }
            } catch (t: Throwable) {
                errors += t
            }
            mainLoops++
        }
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        resolver.shutdown()
        resolver.awaitTermination(30, TimeUnit.SECONDS)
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

        // A passive request keeps it running as well.
        provider.onDiscoveryRequestChanged(MediaRouteDiscoveryRequest(selector(APP_A), false))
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

    @Test
    fun passiveRequestsDiscover() {
        provider.onDiscoveryRequestChanged(castRequest(APP_A, isActiveScan = false))
        idleMain()
        assertEquals(1, discoveryListeners().size)

        network.announce(service("Living-Room-TV", castRecords(TV_ID)))
        assertTrue(route(TV_ID).matches(APP_A))
    }

    @Test
    fun everythingThatCastCanDoIsDiscovered() {
        val categories = listOf(
            CastMediaControlIntent.CATEGORY_CAST, CastMediaControlIntent.categoryForCast(APP_B),
            CastMediaControlIntent.categoryForRemotePlayback(), CastMediaControlIntent.categoryForRemotePlayback(APP_B),
            MediaControlIntent.CATEGORY_REMOTE_PLAYBACK, MediaRoute2Info.FEATURE_REMOTE_PLAYBACK,
            MediaRoute2Info.FEATURE_REMOTE_VIDEO_PLAYBACK, MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK
        )
        for (category in categories) {
            provider.onDiscoveryRequestChanged(requestFor(category))
            idleMain()
            assertEquals(category, 1, discoveryListeners().size)
            provider.onDiscoveryRequestChanged(null)
            idleMain()
        }
        for (category in listOf(MediaControlIntent.CATEGORY_LIVE_AUDIO, MediaControlIntent.CATEGORY_LIVE_VIDEO, "com.example.CATEGORY_CAST/$APP_A")) {
            provider.onDiscoveryRequestChanged(requestFor(category))
            idleMain()
            assertEquals(category, 0, discoveryListeners().size)
        }
    }

    @Test
    fun multicastLockIsHeldWhileDiscovering() {
        assertFalse(network.isMulticastLockHeld)
        startDiscovery(APP_A)
        assertTrue(network.isMulticastLockHeld)
        provider.onDiscoveryRequestChanged(null)
        idleMain()
        assertFalse(network.isMulticastLockHeld)

        startDiscovery(APP_A)
        provider.destroy()
        idleMain()
        assertFalse(network.isMulticastLockHeld)
        assertEquals(0, discoveryListeners().size)
    }

    @Test
    fun capabilitiesDecideOnTheKindOfRoute() {
        startDiscovery(APP_A)
        val tv = MediaRouter.RouteInfo.DEVICE_TYPE_TV to 20
        val speaker = MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER to 50
        val group = CastMediaRouteProvider.DEVICE_TYPE_GROUP to 50
        val expected = linkedMapOf<String?, Pair<Int, Int>>(
            "5" to tv, "1" to tv, "4101" to tv, "463365" to tv, " 5 " to tv,
            "4" to speaker, "2052" to speaker, "199172" to speaker,
            "36" to group, "32" to group, "4133" to group,
            "2" to (CastMediaRouteProvider.DEVICE_TYPE_UNKNOWN to 20),
            // Missing or malformed
            null to tv, "" to tv, "video" to tv, "-4" to tv, "99999999999" to tv
        )
        expected.entries.forEachIndexed { i, (capabilities, _) ->
            network.announce(service("Cast-$i", castRecords("device-$i") + ("ca" to capabilities)))
        }
        network.announce(service("Cast-none", castRecords("device-none")))

        expected.entries.forEachIndexed { i, (capabilities, kind) ->
            val route = route("device-$i")
            assertEquals("ca=$capabilities", kind, route.deviceType to route.volumeMax)
            assertEquals(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE, route.playbackType)
        }
        assertEquals(tv, route("device-none").let { it.deviceType to it.volumeMax })
    }

    @Test
    fun routesTellWhatTheyCanPlay() {
        startDiscovery(APP_A)
        network.announce(
            service("TV", castRecords(TV_ID) + ("ca" to "5")),
            service("Speaker", castRecords(SPEAKER_ID) + ("ca" to "4")),
            service("Group", castRecords(GROUP_ID) + ("ca" to "36"))
        )
        val common = setOf(
            CastMediaControlIntent.CATEGORY_CAST, CastMediaControlIntent.categoryForCast(APP_A), CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK,
            MediaControlIntent.CATEGORY_REMOTE_PLAYBACK, MediaRoute2Info.FEATURE_REMOTE_PLAYBACK
        )
        val video = MediaRoute2Info.FEATURE_REMOTE_VIDEO_PLAYBACK
        val audio = MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK
        assertEquals(common + video + audio, route(TV_ID).categories)
        assertEquals(common + audio, route(SPEAKER_ID).categories)
        assertEquals(common + audio + "android.media.route.feature.REMOTE_GROUP_PLAYBACK", route(GROUP_ID).categories)
        for (id in listOf(TV_ID, SPEAKER_ID, GROUP_ID)) {
            assertEquals(setOf(id), route(id).deduplicationIds)
            assertTrue(route(id).isEnabled)
        }
    }

    @Test
    fun idleRoutes() {
        startDiscovery(APP_A)
        network.announce(service("TV", castRecords(TV_ID)))
        val route = route(TV_ID)
        assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED, route.connectionState)
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED, route.volumeHandling)
        assertEquals(0, route.volume)
        assertEquals("Chromecast Ultra", route.description)
    }

    @Test
    fun ipv4IsPreferred() {
        val both = service("TV", castRecords(TV_ID)).apply { hostAddresses = listOf(CAST_HOST_IPV6, HOST) }
        assertEquals(HOST.hostAddress, CastMediaRouteProvider.parseCastDevice(both)!!.address)
        val ipv6 = service("TV", castRecords(TV_ID)).apply { hostAddresses = listOf(CAST_HOST_IPV6) }
        assertEquals(CAST_HOST_IPV6.hostAddress, CastMediaRouteProvider.parseCastDevice(ipv6)!!.address)
        val none = service("TV", castRecords(TV_ID)).apply { hostAddresses = emptyList() }
        assertNull(CastMediaRouteProvider.parseCastDevice(none))

        // Announced twice, once with each
        startDiscovery(APP_A)
        network.announce(service("TV", castRecords(TV_ID)), service("TV (2)", castRecords(TV_ID), host = CAST_HOST_IPV6))
        assertEquals(HOST.hostAddress, device(TV_ID).address)
        // And if it has nothing else anymore
        network.lose(service("TV", castRecords(TV_ID)))
        assertEquals(setOf(TV_ID), routeIds())
        network.announce(service("TV (2)", castRecords(TV_ID), host = CAST_HOST_IPV6))
        assertEquals(CAST_HOST_IPV6.hostAddress, device(TV_ID).address)
        network.lose(service("TV (2)", castRecords(TV_ID)))
        assertEquals(emptySet<String>(), routeIds())
    }

    @Test
    fun routesFollowTheDevice() {
        startDiscovery(APP_A)
        val before = service("TV", castRecords(TV_ID) + ("ca" to "5"))
        network.announce(before)
        val host = InetAddress.getByName("192.168.1.99")
        val after = service("TV", castRecords(TV_ID, friendlyName = "Bedroom", model = "Nest Audio") + ("ca" to "4"), host, port = 32123)
        network.announce(after)

        assertEquals(setOf(TV_ID), routeIds())
        assertEquals("Bedroom", route(TV_ID).name)
        assertEquals("Nest Audio", route(TV_ID).description)
        assertEquals(MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER, route(TV_ID).deviceType)
        assertEquals("192.168.1.99", device(TV_ID).address)
        assertEquals(32123, device(TV_ID).servicePort)

        // The same service may turn out to be another device
        network.announce(service("TV", castRecords(SPEAKER_ID)))
        assertEquals(setOf(SPEAKER_ID), routeIds())
    }

    @Test
    fun nothingIsPublishedIfNothingChanged() {
        startDiscovery(APP_A)
        val tv = service("TV", castRecords(TV_ID))
        network.announce(tv)
        val descriptor = provider.descriptor
        network.announce(tv)
        provider.onDiscoveryRequestChanged(castRequest(APP_A, isActiveScan = false))
        idleMain()
        assertSame(descriptor, provider.descriptor)
    }

    @Test
    fun devicesHaveSomeTimeToBeFoundAgain() {
        startDiscovery(APP_A)
        val tv = service("TV", castRecords(TV_ID))
        network.announce(tv, service("Speaker", castRecords(SPEAKER_ID)))
        provider.onDiscoveryRequestChanged(null)
        idleMain()
        // Without discovery there is no way to tell whether it still exists
        idleMainFor(CastMediaRouteProvider.PRUNE_DELAY_MS * 2)
        assertEquals(setOf(TV_ID, SPEAKER_ID), routeIds())

        startDiscovery(APP_A)
        idleMainFor(CastMediaRouteProvider.PRUNE_DELAY_MS - 1_000)
        assertEquals(setOf(TV_ID, SPEAKER_ID), routeIds())
        network.announce(tv)
        idleMainFor(1_000)
        assertEquals(setOf(TV_ID), routeIds())
    }

    @Test
    fun receiversThatCannotRunTheAppAreHidden() {
        prober.unavailable[LEGACY_ID] = setOf(APP_A)
        startDiscovery(APP_A)
        network.announce(
            service("TV", castRecords(TV_ID, "Living Room TV") + ("ca" to "5")),
            service("Speaker", castRecords(SPEAKER_ID, "Kitchen Speaker") + ("ca" to "4"), port = 8010),
            service("Legacy", castRecords(LEGACY_ID, "Legacy Display") + ("ca" to "5"))
        )
        assertEquals(listOf("Living Room TV", "Kitchen Speaker"), provider.descriptor!!.routes.filter { it.matches(APP_A) }.map { it.name })
        // Nor can it play anything else, but it still is a receiver
        assertEquals(setOf(CastMediaControlIntent.CATEGORY_CAST), route(LEGACY_ID).categories)
        assertFalse(MediaRouteSelector.Builder().addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK).build().matchesControlFilters(route(LEGACY_ID).controlFilters))
        assertEquals(listOf(8009, 8010, 8009), prober.probes.map { it.port })

        // It may be able to run another one
        provider.onDiscoveryRequestChanged(request(APP_B))
        idleMain()
        assertTrue(route(LEGACY_ID).matches(APP_B))
        assertEquals(setOf(APP_B), prober.probes.last().criteria)
    }

    @Test
    fun receiversThatCannotPlayAreHiddenFromThoseWhoWantToPlay() {
        prober.unavailable[LEGACY_ID] = setOf(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        val category = MediaControlIntent.CATEGORY_REMOTE_PLAYBACK
        provider.onDiscoveryRequestChanged(requestFor(category))
        idleMain()
        network.announce(service("TV", castRecords(TV_ID)), service("Legacy", castRecords(LEGACY_ID)))
        assertEquals(1, prober.probes.count { it.deviceId == LEGACY_ID })
        assertTrue(category in route(TV_ID).categories)
        assertFalse(category in route(LEGACY_ID).categories)
    }

    @Test
    fun receiversAreHiddenUntilTheyAnswered() {
        val tasks = ArrayList<Runnable>()
        provider.destroy()
        provider = CastMediaRouteProvider(context, prober, { tasks.add(it) }, CastAppAvailabilityCache(), { throw AssertionError() })
        startDiscovery(APP_A)
        network.announce(service("TV", castRecords(TV_ID)))
        assertFalse(route(TV_ID).matches(APP_A))
        tasks.single().run()
        idleMain()
        assertTrue(route(TV_ID).matches(APP_A))
    }

    @Test
    fun receiversThatDoNotAnswerAreOfferedAndAskedAgain() {
        prober.unreachable.add(TV_ID)
        prober.unavailable[TV_ID] = setOf(APP_A)
        startDiscovery(APP_A)
        network.announce(service("TV", castRecords(TV_ID)))
        assertTrue(route(TV_ID).matches(APP_A))
        prober.unreachable.clear()
        idleMainFor(CastAppAvailability.RETRY_DELAYS_MS.first())
        assertEquals(2, prober.probes.size)
        assertFalse(route(TV_ID).matches(APP_A))
    }

    @Test
    fun speakerGroupsAreNotAskedWhatTheyCanRun() {
        prober.unavailable[GROUP_ID] = setOf(APP_A)
        startDiscovery(APP_A)
        network.announce(service("Home", castRecords(GROUP_ID, "Home Group", model = "Google Cast Group") + ("ca" to "36"), port = 32123))
        assertEquals(0, prober.probes.size)
        assertTrue(route(GROUP_ID).matches(APP_A))
        assertEquals(32123, device(GROUP_ID).servicePort)
        assertEquals("Google Cast Group", route(GROUP_ID).description)

        provider.onDiscoveryRequestChanged(request(APP_B))
        idleMain()
        assertTrue(route(GROUP_ID).matches(APP_B))
        assertEquals(0, prober.probes.size)
    }

    @Test
    fun availabilityIsOnlyAskedForOnce() {
        startDiscovery(APP_A)
        val tv = service("TV", castRecords(TV_ID))
        network.announce(tv)
        network.announce(tv)
        repeat(3) { provider.onDiscoveryRequestChanged(castRequest(APP_A, isActiveScan = it % 2 == 0)) }
        idleMain()
        provider.onDiscoveryRequestChanged(null)
        idleMain()
        startDiscovery(APP_A)
        network.announce(tv)
        assertEquals(1, prober.probes.size)
    }

    @Test
    fun nothingHappensAfterItIsDestroyed() {
        val discovery = startDiscovery(APP_A)
        val tv = service("TV", castRecords(TV_ID))
        val resolve = resolveListener(discovery, tv)
        provider.destroy()
        resolve.onServiceResolved(tv)
        provider.onDiscoveryRequestChanged(request(APP_B))
        idleMain()
        idleMainFor(CastMediaRouteProvider.PRUNE_DELAY_MS * 4)
        assertEquals(emptySet<String>(), routeIds())
        assertEquals(0, discoveryListeners().size)
        assertEquals(0, prober.probes.size)
        // More than once is fine
        provider.destroy()
    }

    private fun requestFor(category: String) =
        MediaRouteDiscoveryRequest(MediaRouteSelector.Builder().addControlCategory(category).build(), false)

    private fun device(id: String): CastDevice = CastDevice.getFromBundle(route(id).extras)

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
        // Resolving is queued on the main thread.
        idleMain()
        return shadowNsd.getResolveListeners(info)!!.last()
    }

    private fun routeIds(): Set<String> = provider.descriptor?.routes.orEmpty().map { it.id }.toSet()

    private fun route(id: String): MediaRouteDescriptor = provider.descriptor!!.routes.single { it.id == id }

    private fun categoryFilters(route: MediaRouteDescriptor, category: String): Int =
        route.controlFilters.count { it.hasCategory(category) }

    private fun selector(vararg appIds: String): MediaRouteSelector = castSelector(*appIds)

    private fun request(vararg appIds: String) = castRequest(*appIds)

    private fun service(name: String, records: Map<String, String?>, host: InetAddress? = HOST, port: Int = 8009) =
        castService(name, records, host, port)

    private companion object {
        const val TYPE = CAST_SERVICE_TYPE
        const val TV_ID = "0123456789abcdef0123456789abcdef"
        const val SPEAKER_ID = "fedcba9876543210fedcba9876543210"
        const val GROUP_ID = "00112233445566778899aabbccddeeff"
        const val LEGACY_ID = "ffeeddccbbaa99887766554433221100"
        const val APP_A = "CC1AD845"
        const val APP_B = "233637DE"
        const val SERVICES = 48
        const val THREADS = 4
        const val ROUNDS = 200
        val HOST: InetAddress = CAST_HOST
    }
}
