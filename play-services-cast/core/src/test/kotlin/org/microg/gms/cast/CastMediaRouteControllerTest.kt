/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.net.nsd.NsdServiceInfo
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceKey
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.DEFAULT_MEDIA_RECEIVER
import org.microg.gms.cast.protocol.FakeCastReceiver
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.fastConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress

/** Uses the routes of a receiver, as the system does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastMediaRouteControllerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val network = FakeNetwork()
    private val receiver = FakeCastReceiver()
    private val pool = CastConnectionPool(fastConfig())
    private val clients = ArrayList<CastDeviceClient>()
    private lateinit var provider: CastMediaRouteProvider

    @Before
    fun setUp() {
        provider = CastMediaRouteProvider(context, FakeProber(), { it.run() }, CastAppAvailabilityCache(), { pool })
        provider.onDiscoveryRequestChanged(castRequest(DEFAULT_MEDIA_RECEIVER))
        idleMain()
    }

    @After
    fun tearDown() {
        provider.destroy()
        clients.forEach { it.disconnect() }
        eventually("pool to be empty") { pool.connectionCount == 0 }
        receiver.close()
        idleMain()
    }

    private fun announce(capabilities: Int = 5): NsdServiceInfo {
        val records = castRecords(ID) + ("ca" to "$capabilities")
        return castService("TV", records, InetAddress.getByName(LOCALHOST), receiver.port).also { network.announce(it) }
    }

    private fun controller(): MediaRouteProvider.RouteController = provider.onCreateRouteController(ID)!!

    /** Some app that uses the Cast SDK. */
    private fun appClient() = pool.newClient(CastDeviceKey(ID, LOCALHOST, receiver.port), "org.example", object : CastDeviceClient.Listener {}).also { clients.add(it) }

    private fun route(): MediaRouteDescriptor? = provider.descriptor?.routes?.singleOrNull()

    private fun awaitRoute(what: String, condition: (MediaRouteDescriptor) -> Boolean): MediaRouteDescriptor = eventually("route to be $what") {
        idleMain()
        route()?.takeIf(condition)
    }

    /** Also waits for the volume. */
    private fun awaitConnected() = awaitRoute("connected") {
        it.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED && CastSessionRegistry.getSession(ID)!!.volume >= 0 && it.volume > 0
    }

    private fun awaitDisconnected() = awaitRoute("disconnected") { it.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED }

    private fun volumes() = receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").map { it.json!!.getJSONObject("volume") }

    private fun stops() = receiver.received(CastNamespaces.RECEIVER, "STOP").size

    private fun connectedController(): MediaRouteProvider.RouteController = controller().also {
        it.onSelect()
        awaitConnected()
    }

    // Selection

    @Test
    fun `selecting connects`() {
        announce()
        val controller = controller()
        assertEquals(0, pool.connectionCount)
        controller.onSelect()
        val route = awaitConnected()
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE, route.volumeHandling)
        assertEquals(10, route.volume)
        assertEquals(20, route.volumeMax)
        assertEquals("Chromecast Ultra", route.description)
        assertEquals(listOf("gms_cast_mrp"), CastSessionRegistry.getSession(ID)!!.packageNames)

        controller.onUnselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)
        val idle = awaitDisconnected()
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED, idle.volumeHandling)
        assertEquals(0, idle.volume)
        controller.onRelease()
        idleMain()
        assertEquals(0, pool.connectionCount)

        // And again
        connectedController()
    }

    @Test
    fun `a route that is selected is published even if nothing changed`() {
        announce()
        appClient().connect()
        val before = awaitConnected()
        val descriptor = provider.descriptor
        // MediaRouter2 does not tell that there is a session otherwise
        controller().onSelect()
        assertNotSame(descriptor, provider.descriptor)
        assertNotSame(before, route())
        assertEquals(before.connectionState, route()!!.connectionState)
    }

    @Test
    fun `connecting is visible`() {
        announce()
        receiver.answerRequests = false
        controller().onSelect()
        // Right away, and the volume can be changed already. This is what others see when they learn that the route was selected.
        assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING, route()!!.connectionState)
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE, route()!!.volumeHandling)
        // There is no status
        val route = awaitRoute("connected") { it.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED }
        assertEquals(0, route.volume)
    }

    @Test
    fun `release disconnects`() {
        announce()
        val controller = connectedController()
        controller.onRelease()
        awaitDisconnected()
        controller.onRelease()
        controller.onUnselect()
        idleMain()
        assertEquals(0, pool.connectionCount)
    }

    @Test
    fun `provider takes all connections with it`() {
        announce()
        connectedController()
        provider.destroy()
        eventually { pool.connectionCount == 0 }
    }

    @Test
    fun `can be used again after connecting failed`() {
        announce()
        receiver.refuse = true
        val controller = controller()
        controller.onSelect()
        eventually { receiver.refused.get() > 0 }
        eventually("connection to be given up") {
            idleMain()
            pool.connectionCount == 0
        }
        awaitDisconnected()
        receiver.refuse = false
        controller.onSelect()
        awaitConnected()
    }

    @Test
    fun `apps share the connection`() {
        announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        app.launchApp(DEFAULT_MEDIA_RECEIVER) {}
        eventually { CastSessionRegistry.getSession(ID)?.hasJoinedApp }
        val controller = connectedController()
        eventually { CastSessionRegistry.getSession(ID)!!.packageNames.size == 2 }
        assertEquals(1, receiver.connections.size)

        controller.onUnselect(MediaRouter.UNSELECT_REASON_ROUTE_CHANGED)
        controller.onRelease()
        eventually { CastSessionRegistry.getSession(ID)!!.packageNames.size == 1 }
        idleMain()
        assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED, route()!!.connectionState)
        assertNotNull(receiver.app)
        assertEquals(0, stops())
    }

    @Test
    fun `unselecting with stopped does not stop an active app`() {
        announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        app.launchApp(DEFAULT_MEDIA_RECEIVER) {}
        eventually { CastSessionRegistry.getSession(ID)?.hasJoinedApp }
        val controller = connectedController()
        controller.onUnselect(MediaRouter.UNSELECT_REASON_STOPPED)
        controller.onRelease()
        eventually { CastSessionRegistry.getSession(ID)!!.packageNames.size == 1 }
        assertNotNull(receiver.app)
        assertEquals(0, stops())
    }

    @Test
    fun `stopping does not stop the app of someone else`() {
        receiver.startApp(DEFAULT_MEDIA_RECEIVER)
        announce()
        val controller = connectedController()
        assertFalse(CastSessionRegistry.getSession(ID)!!.hasJoinedApp)
        controller.onUnselect(MediaRouter.UNSELECT_REASON_STOPPED)
        controller.onRelease()
        awaitDisconnected()
        assertNotNull(receiver.app)
        assertEquals(0, stops())
    }

    // State

    @Test
    fun `routes show what is going on`() {
        announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        app.launchApp(DEFAULT_MEDIA_RECEIVER) {}
        assertEquals(10, awaitRoute("in use") { it.description == "Ready" }.volume)

        receiver.level = 0.8
        receiver.app!!.put("statusText", "Now Casting: Big Buck Bunny")
        receiver.broadcastStatus()
        assertEquals("Now Casting: Big Buck Bunny", awaitRoute("louder") { it.volume == 16 }.description)
        receiver.muted = true
        receiver.broadcastStatus()
        awaitRoute("muted") { it.volume == 0 }

        app.stopApp(null) {}
        awaitRoute("idle") { it.description == "Chromecast Ultra" }
        app.disconnect()
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED, awaitDisconnected().volumeHandling)
    }

    @Test
    fun `routes in use stay even if they are not announced anymore`() {
        val info = announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        network.lose(info)
        assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED, route()!!.connectionState)
        assertNotNull(provider.onCreateRouteController(ID))
        // It is back
        network.announce(info)
        assertEquals(MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED, route()!!.connectionState)
        network.lose(info)

        app.disconnect()
        eventually("route to be gone") {
            idleMain()
            provider.descriptor!!.routes.isEmpty()
        }
        assertNull(provider.onCreateRouteController(ID))
    }

    @Test
    fun `routes that are announced stay when they are not in use anymore`() {
        announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        app.disconnect()
        awaitDisconnected()
    }

    // Volume

    @Test
    fun `volume is set`() {
        announce()
        val controller = connectedController()
        controller.onSetVolume(15)
        // Without any delay
        assertEquals(15, route()!!.volume)
        eventually { receiver.level == 0.75 }
        idleMainFor(CastMediaRouteProvider.PENDING_VOLUME_TIMEOUT_MS)
        awaitRoute("at the new volume") { it.volume == 15 }

        controller.onSetVolume(100)
        assertEquals(20, route()!!.volume)
        eventually { receiver.level == 1.0 }
        controller.onSetVolume(-1)
        assertEquals(0, route()!!.volume)
        eventually { receiver.level == 0.0 }
    }

    @Test
    fun `volume of speakers and groups has more steps`() {
        for (capabilities in listOf(4, 36)) {
            receiver.level = 0.5
            announce(capabilities)
            val controller = connectedController()
            assertEquals(50, route()!!.volumeMax)
            assertEquals(25, route()!!.volume)
            controller.onUpdateVolume(1)
            assertEquals(26, route()!!.volume)
            eventually { receiver.level in 0.5199..0.5201 }
            controller.onRelease()
            awaitDisconnected()
        }
    }

    @Test
    fun `volume keys feel instant`() {
        announce()
        val controller = connectedController()
        receiver.volumeDelayMs = 200
        for (i in 1..5) {
            controller.onUpdateVolume(1)
            assertEquals(10 + i, route()!!.volume)
        }
        eventually { receiver.level in 0.7499..0.7501 }
        awaitRoute("at the new volume") { it.volume == 15 }
        // Meanwhile it did not flood the receiver
        assertTrue(volumes().toString(), volumes().size < 5)

        controller.onUpdateVolume(-100)
        assertEquals(0, route()!!.volume)
        eventually { receiver.level == 0.0 }
        controller.onUpdateVolume(0)
        assertEquals(0, route()!!.volume)
    }

    @Test
    fun `volume keys unmute`() {
        receiver.muted = true
        announce()
        val controller = controller()
        controller.onSelect()
        awaitRoute("connected") { it.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED && (CastSessionRegistry.getSession(ID)?.volume ?: -1.0) >= 0 }
        assertEquals(0, route()!!.volume)
        // Not by making it even quieter
        controller.onUpdateVolume(-1)
        eventually { receiver.level in 0.4499..0.4501 }
        // What is shown next is based on this
        eventually { CastSessionRegistry.getSession(ID)!!.volume in 0.4499..0.4501 }
        assertTrue(receiver.muted)
        controller.onUpdateVolume(1)
        eventually { !receiver.muted }
        eventually { receiver.level in 0.4999..0.5001 }
        awaitRoute("at the new volume") { it.volume == 10 }
    }

    @Test
    fun `volume of sessions of apps is changed`() {
        announce()
        val app = appClient()
        app.connect()
        awaitConnected()
        // Nobody selected this
        val controller = controller()
        controller.onSetVolume(4)
        assertEquals(4, route()!!.volume)
        eventually { receiver.level == 0.2 }
        assertEquals(listOf("org.example"), CastSessionRegistry.getSession(ID)!!.packageNames)
    }

    @Test
    fun `volume is set once connected`() {
        announce()
        val controller = controller()
        controller.onSetVolume(5)
        assertEquals(5, route()!!.volume)
        eventually {
            idleMain()
            receiver.level == 0.25
        }
        controller.onRelease()
        awaitDisconnected()

        // While connecting
        val other = controller()
        other.onSelect()
        other.onUpdateVolume(2)
        other.onUpdateVolume(1)
        eventually {
            idleMain()
            receiver.level in 0.3999..0.4001
        }
    }

    @Test
    fun `volume that is not accepted does not stay`() {
        announce()
        val controller = connectedController()
        receiver.answerRequests = false
        controller.onSetVolume(20)
        assertEquals(20, route()!!.volume)
        eventually("change to fail") {
            idleMainFor(CastMediaRouteProvider.PENDING_VOLUME_TIMEOUT_MS)
            route()!!.volume == 10
        }
    }

    private companion object {
        const val ID = "controller-device"
    }
}
