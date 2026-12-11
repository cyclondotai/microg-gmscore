/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.os.Bundle
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.LaunchOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastExecutors
import org.microg.gms.cast.protocol.CastFraming
import org.microg.gms.cast.protocol.CastMessage
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.CastSocketStatus
import org.microg.gms.cast.protocol.DEFAULT_MEDIA_RECEIVER
import org.microg.gms.cast.protocol.FakeCastReceiver
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.fastConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Receivers that misbehave, apps that come and go, and networks that are in bad shape. Whatever happens, nothing must crash or
 * hang, and nothing may be left once it is over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastChaosTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val namespace = "urn:x-cast:test"
    private val receiver = FakeCastReceiver()
    private val crashes = CopyOnWriteArrayList<Throwable>()
    private val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
    private val controllers = CopyOnWriteArrayList<CastDeviceControllerImpl>()
    private var pool = CastConnectionPool(fastConfig())

    @Before
    fun setUp() {
        // This would end the process of Google Play Services
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(defaultHandler)
        controllers.forEach { it.dispose() }
        eventually("pool to be empty") { pool.connectionCount == 0 }
        eventually("sockets to be closed") { receiver.openConnections.isEmpty() }
        receiver.close()
        eventually("threads to end, there are ${transportThreads()}") { transportThreads().isEmpty() }
        assertEquals(emptyList<Throwable>(), crashes)
        assertEquals(emptyList<CastSession>(), CastSessionRegistry.getSessions())
    }

    /** Those that read from a connection. Those that write to it end on their own when they are idle. */
    private fun transportThreads() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("CastV2-") }.map { it.name }

    private inner class App(val packageName: String = "org.example", target: FakeCastReceiver = receiver) {
        val listener = RecordingListener()
        val binder = MortalBinder()
        val controller = CastDeviceControllerImpl(packageName, Bundle().apply {
            CastDevice("device", "TV", InetAddress.getByName(LOCALHOST), target.port, "05", "TV", "Chromecast", null, 0, 5).putInBundle(this)
        }, binder, pool).also { controllers.add(it) }

        fun connect() = apply {
            val count = listener.events.size
            controller.registerListener(listener, null)
            controller.connect(null)
            assertTrue(eventually("connection in ${listener.events}") { listener.events.drop(count).contains("connected 0") })
        }

        fun launch() = apply {
            val count = listener.metadata.size
            controller.registerNamespace(namespace, null)
            controller.launchApplication(DEFAULT_MEDIA_RECEIVER, LaunchOptions(), null)
            assertTrue(eventually("launch in ${listener.events}") { listener.metadata.size > count })
        }

        /** Whether the connection works in both directions. */
        fun assertAlive() {
            val text = "{\"alive\":${NEXT.incrementAndGet()}}"
            eventually("messages to be sent") {
                controller.sendMessage(namespace, text, 1, null)
                Thread.sleep(20)
                receiver.received.any { it.message.payloadUtf8 == text }
            }
            val received = receiver.received.last { it.message.payloadUtf8 == text }
            received.connection.send(CastMessage(received.message.destinationId, received.message.sourceId, namespace, "re: $text"))
            listener.await("text $namespace re: $text")
        }
    }

    // Receivers

    private fun message(namespace: String, payload: String, source: String = "receiver-0", destination: String = "*") =
        CastFraming.frame(CastMessage(source, destination, namespace, payload).encode())

    private fun header(length: Long) = ByteArray(4) { (length shr (8 * (3 - it))).toByte() }

    /** What must not matter at all. */
    private val invalidMessages: Map<String, ByteArray> by lazy {
        val nested = "[".repeat(60_000)
        val random = Random(4571)
        LinkedHashMap<String, ByteArray>().apply {
            put("zero-length frame", header(0))
            put("malformed protobuf", CastFraming.frame(byteArrayOf(0x0a, 0x7f, 0x01)))
            put("endless varint", CastFraming.frame(ByteArray(20) { 0xff.toByte() }))
            put("field of negative length", CastFraming.frame(byteArrayOf(0x12, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1)))
            put("groups", CastFraming.frame(ByteArray(60_000) { 0x0b }))
            put("invalid UTF-8", CastFraming.frame(CastMessage("receiver-0", "*", namespace, "@").encode().also { it[it.size - 1] = 0xff.toByte() }))
            repeat(200) { put("noise $it", CastFraming.frame(ByteArray(random.nextInt(300)).also { data -> random.nextBytes(data) })) }
            for (ns in listOf(CastNamespaces.RECEIVER, CastNamespaces.HEARTBEAT, CastNamespaces.CONNECTION, CastNamespaces.MULTIZONE, CastNamespaces.SETUP, CastNamespaces.MEDIA, namespace, "", "nonsense")) {
                val payloads = listOf("", "{", "null", "[]", "{}", "\u0000", nested, "{\"type\":$nested", "{\"requestId\":2}", "{\"requestId\":\"x\",\"type\":\"RECEIVER_STATUS\"}", "{\"type\":{},\"status\":7}", "{\"type\":\"CLOSE\"}")
                payloads.forEachIndexed { i, payload -> put("$i on $ns", message(ns, payload, source = "nobody")) }
            }
            val status = JSONObject().put("type", "RECEIVER_STATUS").put("requestId", 0)
            val invalidStatuses = listOf<Any>(
                JSONObject(), JSONObject().put("applications", 7), JSONObject().put("applications", JSONArray().put(1).put(JSONObject())),
                JSONObject().put("volume", "loud"), JSONObject().put("volume", JSONObject().put("level", "NaN").put("muted", "yes")),
                JSONObject().put("volume", JSONObject().put("level", 1e300).put("stepInterval", -1)), JSONObject().put("userEq", JSONObject().put("low_shelf", 3))
            )
            // As it is not said that the app ended, this has to be without those that have the status of apps
            put("status without status", message(CastNamespaces.RECEIVER, status.toString()))
            invalidStatuses.forEachIndexed { i, it ->
                val app = receiver.app ?: return@forEachIndexed
                val value = JSONObject(it.toString())
                if (!value.has("applications")) value.put("applications", JSONArray().put(app))
                else if (value.opt("applications") is JSONArray) value.getJSONArray("applications").put(app)
                else return@forEachIndexed
                put("status $i", message(CastNamespaces.RECEIVER, JSONObject(status.toString()).put("status", value).toString()))
            }
        }
    }

    @Test
    fun `invalid messages do not end the session`() {
        val app = App().connect().launch()
        val connection = receiver.awaitConnection()
        for ((what, data) in invalidMessages) {
            connection.sendRaw(data)
            assertTrue(what, connection.isOpen)
        }
        app.assertAlive()
        assertTrue(connection.isOpen)
        assertEquals(1, receiver.connections.size)
        assertFalse(app.listener.events.toString(), app.listener.events.any { it.startsWith("suspended") || it.startsWith("disconnected") || it.startsWith("app disconnected") })
    }

    @Test
    fun `invalid frames end the connection but not the session`() {
        val app = App().connect().launch()
        val frames = mapOf(
            "negative length" to header(0x80000000L),
            "length of -1" to header(0xffffffffL),
            "10 MiB" to header(10L * 1024 * 1024),
            "one byte too much" to header(CastFraming.MAX_MESSAGE_LENGTH + 1L),
            "128 KiB that are really sent" to header(128 * 1024L) + ByteArray(128 * 1024)
        )
        frames.entries.forEachIndexed { i, (what, frame) ->
            val connection = receiver.awaitConnection()
            connection.sendRaw(frame)
            eventually("$what to end the connection") { !connection.isOpen }
            app.listener.await("suspended ${CastSocketStatus.IO_ERROR}", i + 1)
            app.listener.await("connected 0", i + 2)
            app.assertAlive()
        }
    }

    @Test
    fun `connections that end amid a frame are reestablished`() {
        pool = CastConnectionPool(fastConfig(reconnectDelaysMs = List(50) { 20L }))
        val app = App().connect().launch()
        val frames = listOf(ByteArray(0), header(1).copyOf(1), header(1000).copyOf(3), header(1000), header(1000) + ByteArray(999), header(65536) + ByteArray(10))
        frames.forEachIndexed { i, frame ->
            val connection = receiver.awaitConnection()
            connection.sendRaw(frame)
            connection.close()
            app.listener.await("connected 0", i + 2)
            app.assertAlive()
        }
        assertEquals(frames.size, app.listener.events.count { it == "suspended ${CastSocketStatus.CHANNEL_CLOSED}" })
    }

    @Test
    fun `receiver that falls silent`() {
        pool = CastConnectionPool(fastConfig(heartbeatIntervalMs = 50, heartbeatTimeoutMs = 300))
        val app = App().connect().launch()
        // Amid a frame, so that the connection is not even idle
        receiver.awaitConnection().sendRaw(header(1000) + ByteArray(10))
        receiver.answerPings = false
        app.listener.await("suspended ${CastSocketStatus.HEARTBEAT_TIMEOUT}")
        receiver.answerPings = true
        app.listener.await("connected 0", 2)
        app.assertAlive()
    }

    @Test
    fun `receiver that drops everyone right away is given up`() {
        val app = App().connect().launch()
        receiver.refuse = true
        receiver.dropConnections()
        eventually("end in ${app.listener.events}") { app.listener.events.any { it.startsWith("disconnected") } }
        assertEquals(0, pool.connectionCount)
        receiver.refuse = false
        app.connect().launch().assertAlive()
    }

    @Test
    fun `receiver that is restarted over and over`() {
        pool = CastConnectionPool(fastConfig(reconnectDelaysMs = List(50) { 20L }))
        val app = App().connect().launch()
        repeat(10) {
            receiver.stop()
            Thread.sleep(it * 10L)
            receiver.restart()
            app.listener.await("connected 0", it + 2)
        }
        app.assertAlive()
    }

    @Test
    fun `flood of messages`() {
        val app = App().connect().launch()
        val connection = receiver.awaitConnection()
        val transportId = receiver.app!!.getString("transportId")
        repeat(5_000) {
            connection.send(CastMessage(transportId, "*", namespace, "$it"))
            if (it % 10 == 0) receiver.broadcastStatus()
            if (it % 10 == 0) connection.send("receiver-0", "sender-0", CastNamespaces.HEARTBEAT, JSONObject().put("type", "PING"))
        }
        app.listener.await("text $namespace 4999")
        assertEquals((0 until 5_000).map { "text $namespace $it" }, app.listener.events.filter { it.startsWith("text") })
        app.assertAlive()
    }

    // Apps

    @Test
    fun `apps share a connection until the last one is gone`() {
        val first = App("org.example.first").connect().launch()
        val second = App("org.example.second").connect().launch()
        val third = App("org.example.third").connect().launch()
        assertEquals(1, pool.connectionCount)
        val connection = receiver.awaitConnection()

        first.binder.die()
        eventually { CastSessionRegistry.getSession("device")!!.packageNames.size == 2 }
        second.assertAlive()
        third.assertAlive()
        second.controller.disconnect(null)
        eventually { CastSessionRegistry.getSession("device")!!.packageNames.size == 1 }
        third.assertAlive()
        assertTrue(connection.isOpen)
        assertEquals(1, receiver.connections.size)
        assertEquals(listOf("connected 0"), third.listener.events.filter { it.startsWith("connected") })
        assertFalse(third.listener.events.any { it.startsWith("suspended") })

        third.binder.die()
        eventually { !connection.isOpen }
        eventually { pool.connectionCount == 0 }
        assertEquals("App keeps running", DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
    }

    @Test
    fun `apps that come and go rapidly`() {
        repeat(20) {
            val app = App().connect()
            if (it % 2 == 0) app.launch()
            when (it % 4) {
                0 -> app.controller.disconnect(null)
                1 -> app.binder.die()
                2 -> app.listener.binder.die()
                3 -> app.controller.dispose()
            }
        }
        // Not even waiting to be connected
        val app = App()
        repeat(20) {
            app.controller.registerListener(app.listener, null)
            app.controller.connect(null)
            if (it % 2 == 0) app.controller.launchApplication(DEFAULT_MEDIA_RECEIVER, LaunchOptions(), null)
            if (it % 3 == 0) Thread.sleep(10)
            app.controller.disconnect(null)
        }
        eventually { pool.connectionCount == 0 }
        app.connect().launch().assertAlive()
    }

    @Test
    fun `apps that do everything at once`() {
        val apps = (1..4).map { App("org.example.$it") }
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val failures = CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 8).map { i ->
            thread {
                val random = Random(i.toLong())
                val app = apps[i % apps.size]
                val controller = app.controller
                try {
                    while (System.nanoTime() < end) {
                        when (random.nextInt(14)) {
                            0 -> controller.registerListener(app.listener, null)
                            1, 2 -> controller.connect(null)
                            3 -> controller.disconnect(null)
                            4 -> controller.launchApplication(DEFAULT_MEDIA_RECEIVER, LaunchOptions(), null)
                            5 -> controller.joinApplication(DEFAULT_MEDIA_RECEIVER, null, null, null)
                            6 -> controller.stopApplication(null, null)
                            7 -> controller.leaveApplication(null)
                            8 -> controller.setVolume(random.nextDouble(), 0.0, false, null)
                            9 -> controller.setMute(random.nextBoolean(), 0.0, false, null)
                            10 -> controller.sendMessage(namespace, "{}", 1, null)
                            11 -> controller.requestStatus(null)
                            12 -> controller.unregisterListener(null)
                            13 -> if (i == 0) receiver.dropConnections() else CastSessionRegistry.adjustVolume("device", 0.1)
                        }
                        if (random.nextInt(5) == 0) Thread.sleep(random.nextInt(10).toLong())
                    }
                } catch (e: Throwable) {
                    failures.add(e)
                }
            }
        }
        threads.forEach { it.join() }
        assertEquals(emptyList<Throwable>(), failures)
        apps.drop(1).forEach { it.binder.die() }
        val app = apps.first()
        app.controller.disconnect(null)
        eventually { pool.connectionCount == 0 }
        app.connect().launch().assertAlive()
    }

    @Test
    fun `control thread survives what can not happen`() {
        CastExecutors.onControl { throw IllegalStateException("Test") }
        CastExecutors.onControl { throw StackOverflowError("Test") }
        val done = CountDownLatch(1)
        CastExecutors.onControl { CastExecutors.runOnControl { done.countDown() } }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        App().connect().launch().assertAlive()
    }

    // Routes

    private fun provider(prober: FakeProber = FakeProber()) =
        CastMediaRouteProvider(context, prober, { it.run() }, CastAppAvailabilityCache(), { pool }).also {
            it.onDiscoveryRequestChanged(castRequest(DEFAULT_MEDIA_RECEIVER))
            idleMain()
        }

    @Test
    fun `route that is selected and unselected rapidly`() {
        val network = FakeNetwork()
        val provider = provider()
        network.announce(castService("TV", castRecords("device"), InetAddress.getByName(LOCALHOST), receiver.port))
        fun route() = provider.descriptor!!.routes.single()
        repeat(20) {
            val controller = provider.onCreateRouteController("device")!!
            controller.onSelect()
            controller.onUpdateVolume(1)
            idleMain()
            if (it % 4 == 0) eventually { idleMain(); route().connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED }
            if (it % 5 == 0) receiver.dropConnections()
            controller.onSetVolume(it)
            if (it % 2 == 0) controller.onUnselect(MediaRouter.UNSELECT_REASON_STOPPED)
            controller.onRelease()
        }
        eventually { idleMain(); pool.connectionCount == 0 && route().connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED }
        idleMainFor(CastMediaRouteProvider.PENDING_VOLUME_TIMEOUT_MS)
        assertEquals(0, route().volume)
        assertEquals(MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED, route().volumeHandling)
        provider.destroy()
        idleMain()
        assertFalse(network.isMulticastLockHeld)
    }

    @Test
    fun `storm of announcements`() {
        val network = FakeNetwork()
        val provider = provider()
        val random = Random(20)
        val discovery = network.discovery
        fun service(i: Int, port: Int = 8009) = castService("Device $i", castRecords("id-$i", "Device $i"), port = port)
        val services = (0 until 20).map { service(it) }
        val present = HashSet<Int>()
        val answered = HashSet<NsdManager.ResolveListener>()

        /** Answers everything that was not answered yet. */
        fun answer(answer: (NsdManager.ResolveListener, Int) -> Unit) {
            for ((i, service) in services.withIndex()) for (listener in network.resolveListeners(service)) if (answered.add(listener)) answer(listener, i)
        }

        repeat(400) { step ->
            val i = random.nextInt(services.size)
            onNsdThread {
                if (random.nextInt(3) > 0) {
                    discovery.onServiceFound(services[i])
                    present.add(i)
                } else {
                    discovery.onServiceLost(services[i])
                    present.remove(i)
                }
            }
            if (step % 3 == 0) idleMain()
            when (random.nextInt(6)) {
                // Busy with someone else
                0 -> answer { listener, device -> listener.onResolveFailed(services[device], NsdManager.FAILURE_ALREADY_ACTIVE) }
                1 -> answer { listener, device -> listener.onServiceResolved(services[device]) }
                2 -> answer { listener, device -> listener.onServiceResolved(service(device, port = 9000 + step)) }
                // Stalls, sometimes for so long that it is not worth waiting for
                3 -> idleMainFor(random.nextInt(3_000).toLong())
                4 -> if (step % 20 == 0) idleMainFor(CastDeviceDiscovery.RESOLVE_TIMEOUT_MS)
            }
            if (step % 100 == 50) {
                provider.onDiscoveryRequestChanged(null)
                provider.onDiscoveryRequestChanged(castRequest(DEFAULT_MEDIA_RECEIVER))
            }
        }
        // Once the storm is over, everything that is still there is found
        val deadline = CastDeviceDiscovery.RESOLVE_TIMEOUT_MS * services.size + CastDeviceDiscovery.REFRESH_INTERVAL_MS
        var waited = 0L
        val current = network.discovery
        if (current !== discovery) present.forEach { current.onServiceFound(services[it]) }
        while (waited < deadline) {
            answer { listener, device -> listener.onServiceResolved(services[device]) }
            idleMainFor(1_000)
            waited += 1_000
        }
        assertEquals(present.map { "id-$it" }.sorted(), provider.descriptor!!.routes.map { it.id }.sorted())
        assertTrue(network.isMulticastLockHeld)
        present.forEach { network.discovery.onServiceLost(services[it]) }
        idleMain()
        assertEquals(emptyList<String>(), provider.descriptor!!.routes.map { it.id })

        provider.destroy()
        idleMain()
        network.discoveryListeners.forEach { it.onDiscoveryStopped(CastMediaRouteProvider.SERVICE_TYPE) }
        idleMainFor(deadline)
        assertFalse(network.isMulticastLockHeld)
        assertEquals(emptyList<NsdManager.DiscoveryListener>(), network.discoveryListeners)
    }

    private companion object {
        val NEXT = java.util.concurrent.atomic.AtomicInteger()
    }
}
