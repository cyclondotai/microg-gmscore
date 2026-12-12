/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import androidx.mediarouter.media.MediaRouteProviderService
import androidx.mediarouter.media.MediaRouter
import com.android.media.remotedisplay.RemoteDisplay
import com.android.media.remotedisplay.RemoteDisplayProvider
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.media.CastMediaRouteProviderService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastConnectionPool
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNsdManager
import java.io.IOException
import java.net.InetAddress
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap

/**
 * From the cast settings to the receiver: what they list is found by the route provider for Cast on the network, and is mirrored to over the
 * connection that everyone who casts shares. Only the screen and the stream over UDP are missing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MirroringEndToEndTest {
    private val context = RuntimeEnvironment.getApplication()
    private val tv = FakeReceiver("tv", CastDevice.CAPABILITY_VIDEO_OUT or CastDevice.CAPABILITY_AUDIO_OUT, setOf(MEDIA_APP_ID, MIRRORING_APP_ID, AUDIO_MIRRORING_APP_ID))
    private val speaker = FakeReceiver("speaker", CastDevice.CAPABILITY_AUDIO_OUT, setOf(MEDIA_APP_ID, AUDIO_MIRRORING_APP_ID))
    private val other = FakeReceiver("other", CastDevice.CAPABILITY_VIDEO_OUT, setOf(MEDIA_APP_ID))
    private val receivers = listOf(tv, speaker, other)
    private val pool = CastConnectionPool.getInstance(context)

    private val scope = MainScope()
    private val controller = MirroringController(::mirror)
    private val provider by lazy { CastRemoteDisplayProvider(context, controller) }
    private val routeService = Robolectric.buildService(CastMediaRouteProviderService::class.java)

    private val nsd: ShadowNsdManager = Shadow.extract(context.getSystemService(Context.NSD_SERVICE) as NsdManager)
    private val announced = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val events = mutableListOf<String>()

    @Before
    fun setUp() {
        CastAppAvailabilityCache.instance.clear()
        // The router finds the service because it is in the manifest of play-services-cast-core.
        val bind = Intent(MediaRouteProviderService.SERVICE_INTERFACE).setComponent(ComponentName(context, CastMediaRouteProviderService::class.java))
        shadowOf(context).setComponentNameAndServiceForBindServiceForIntent(bind, bind.component, routeService.create().get().onBind(bind))
    }

    @After
    fun tearDown() {
        controller.stop()
        provider.close()
        await("end of connections") { pool.connectionCount == 0 && receivers.all { it.connectionCount == 0 } }
        scope.cancel()
        routeService.destroy()
        MediaRouter.resetGlobalRouter()
        receivers.forEach { it.close() }
    }

    /** What [CastMirroringForegroundService] does once the user agreed. */
    private fun mirror(mirroring: Mirroring) {
        val media = object : MirroringMedia {
            override fun start(transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onError: (Exception) -> Unit): Int {
                events += "sends " + offer.streams.filter { answer.receiverSsrc(it) == it.ssrc + 1 }.joinToString { it.codecName }
                return 5
            }

            override fun close() = Unit
        }
        val transport = object : MirroringTransport {
            override val estimatedBandwidth = 0
            override fun createSink(stream: MirroringStream, receiverSsrc: Int, offer: MirroringOffer) = FakeSink()
            override fun close() = Unit
        }
        val session = MirroringSession(mirroring.device, media, PooledCastV2Channel.Factory(context)) { ip, port ->
            events += "to $ip:$port"
            transport
        }
        val job = scope.launch {
            try {
                session.run { displayId -> withContext(Dispatchers.Main) { controller.connected(mirroring, displayId) } }
            } catch (e: IOException) {
                events += "failed"
                controller.end(mirroring, MirroringEnd.FAILED)
            } finally {
                controller.end(mirroring, MirroringEnd.STOPPED)
            }
        }
        controller.observe { if (it == mirroring && it.end != null) job.cancel() }
    }

    /** Finds every receiver once for everyone who looks for them. */
    private fun answerNsd() {
        for (receiver in receivers) {
            val service = NsdServiceInfo().apply {
                serviceName = receiver.id
                serviceType = "_googlecast._tcp"
                host = InetAddress.getByName("127.0.0.1")
                port = receiver.port
                mapOf("id" to receiver.id, "fn" to "Name of ${receiver.id}", "md" to "Model of ${receiver.id}", "ca" to "${receiver.capabilities}").forEach(::setAttribute)
            }
            for (listener in nsd.getDiscoveryListeners("_googlecast._tcp.").orEmpty().toList()) if (announced.add(listener to receiver)) listener.onServiceFound(service)
            for (listener in nsd.getResolveListeners(service).orEmpty().toList()) if (announced.add(listener)) listener.onServiceResolved(service)
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        repeat(1000) {
            answerNsd()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timeout waiting for $what: ${shown()} $events ${receivers.map { it.received }}")
    }

    private fun shown() = provider.displays.associate { it.id to it.status }

    private fun discover(mode: Int = RemoteDisplayProvider.DISCOVERY_MODE_ACTIVE) {
        provider.setDiscoveryModeForTest(mode)
        await("devices") { shown().keys == setOf("tv", "speaker") }
    }

    private fun connect(id: String) {
        discover()
        provider.onConnect(provider.findRemoteDisplay(id))
        assertEquals(RemoteDisplay.STATUS_CONNECTING, shown()[id])
        await("connection") { shown()[id] == RemoteDisplay.STATUS_CONNECTED }
        assertEquals(5, provider.findRemoteDisplay(id).presentationDisplayId)
    }

    @Test
    fun listsReceiversThatCanMirror() {
        // As the quick settings tile does
        discover(RemoteDisplayProvider.DISCOVERY_MODE_PASSIVE)
        await("answer of every receiver") { receivers.all { it.askedFor.isNotEmpty() } }
        for (receiver in receivers) assertEquals(setOf(MIRRORING_APP_ID, AUDIO_MIRRORING_APP_ID), receiver.askedFor)
        await("end of every question") { receivers.all { it.connectionCount == 0 } }
        assertEquals(mapOf("tv" to RemoteDisplay.STATUS_AVAILABLE, "speaker" to RemoteDisplay.STATUS_AVAILABLE), shown())
        assertEquals("Name of tv", provider.findRemoteDisplay("tv").name)
        assertEquals("Model of tv", provider.findRemoteDisplay("tv").description)
        provider.setDiscoveryModeForTest(RemoteDisplayProvider.DISCOVERY_MODE_NONE)
        assertEquals(emptyMap<String, Int>(), shown())
    }

    /** As `CastMirroringService` does. */
    @Test
    fun findsReceiver() {
        val found = mutableListOf<CastDevice?>()
        MirroringDevices.find(context, "tv") { found += it }
        await("device") { found.isNotEmpty() }
        val device = found.single()!!
        assertEquals("tv", device.deviceId)
        assertEquals("127.0.0.1", device.address)
        assertEquals(tv.port, device.servicePort)
        assertTrue(device.canMirrorVideo())
        assertEquals("Name of tv", device.friendlyName)
    }

    @Test
    fun mirrorsToTv() {
        connect("tv")
        assertEquals(listOf("to 127.0.0.1:2344", "sends aac, h264"), events)
        assertEquals(MIRRORING_APP_ID, tv.received("LAUNCH").single().json.getString("appId"))
        assertEquals(1, pool.connectionCount)

        provider.onDisconnect(provider.findRemoteDisplay("tv"))
        assertEquals(RemoteDisplay.STATUS_AVAILABLE, shown()["tv"])
        await("end") { tv.app == null && pool.connectionCount == 0 && tv.connectionCount == 0 }
        assertEquals(1, tv.received("STOP").size)
        assertEquals(setOf("tv", "speaker"), shown().keys)
    }

    @Test
    fun mirrorsSoundToSpeaker() {
        connect("speaker")
        assertEquals(listOf("to 127.0.0.1:2344", "sends aac"), events)
        assertEquals(AUDIO_MIRRORING_APP_ID, speaker.received("LAUNCH").single().json.getString("appId"))
        assertEquals(0, tv.received("LAUNCH").size)
    }

    @Test
    fun switchesBetweenReceivers() {
        connect("tv")
        connect("speaker")
        await("end") { tv.app == null }
        assertEquals(mapOf("tv" to RemoteDisplay.STATUS_AVAILABLE, "speaker" to RemoteDisplay.STATUS_CONNECTED), shown())
    }

    @Test
    fun noticesWhenReceiverEndsIt() {
        connect("tv")
        tv.endApp()
        await("end") { shown()["tv"] == RemoteDisplay.STATUS_AVAILABLE }
        assertNull(controller.current)
        assertEquals(listOf("to 127.0.0.1:2344", "sends aac, h264"), events)
    }

    @Test
    fun noticesWhenItDoesNotStart() {
        discover()
        // Between being asked and being connected to
        tv.close()
        provider.onConnect(provider.findRemoteDisplay("tv"))
        await("end") { controller.current == null }
        assertEquals(listOf("failed"), events)
        assertEquals(RemoteDisplay.STATUS_AVAILABLE, shown()["tv"])
    }
}
