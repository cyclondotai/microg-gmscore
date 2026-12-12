/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Handler
import android.os.Looper
import com.google.android.gms.cast.CastDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.CastTcpProber
import org.microg.gms.cast.protocol.DEFAULT_MEDIA_RECEIVER
import org.microg.gms.cast.protocol.FakeCastReceiver
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.fastConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Asks a receiver, as it happens in reality. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastAppAvailabilityTest {
    private val receiver = FakeCastReceiver()
    private var now = 1_000_000L
    private val cache = CastAppAvailabilityCache { now }
    private val executor = Executors.newSingleThreadExecutor()
    private val probeThreads = CopyOnWriteArrayList<Thread>()
    private var changes = 0
    private val availability = CastAppAvailability(Handler(Looper.getMainLooper()), executor, cache, { deviceId, host, port, criteria ->
        probeThreads.add(Thread.currentThread())
        CastTcpProber(fastConfig(requestTimeoutMs = 500), cache).probe(deviceId, host, port, criteria)
    }) { changes++ }
    private val device = device()

    private fun device(id: String = "device", port: Int = receiver.port, capabilities: Int = 5) =
        CastDevice(id, "TV", InetAddress.getByName(LOCALHOST), port, "05", "TV", "Chromecast", null, 0, capabilities)

    @After
    fun tearDown() {
        availability.clear()
        executor.shutdown()
        receiver.close()
    }

    private fun update(vararg criteria: String, device: CastDevice = this.device) = availability.update(listOf(device), criteria.toSet())

    private fun awaitChange(count: Int = 1) = eventually("change") {
        idleMain()
        changes >= count
    }

    private fun availabilityRequests() = receiver.received(CastNamespaces.RECEIVER, "GET_APP_AVAILABILITY").map { it.json!!.getJSONArray("appId").toString() }

    @Test
    fun `asks the receiver in background`() {
        update(DEFAULT_MEDIA_RECEIVER, "NOPE")
        assertNull(availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        assertNull(availability.isSupported(device, "NOPE"))
        awaitChange()
        assertEquals(true, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        assertEquals(false, availability.isSupported(device, "NOPE"))
        assertNull(availability.isSupported(device, "OTHER"))
        assertNotEquals(Looper.getMainLooper().thread, probeThreads.single())
        assertEquals(listOf("[\"$DEFAULT_MEDIA_RECEIVER\",\"NOPE\"]"), availabilityRequests())
    }

    @Test
    fun `answers are valid for an hour`() {
        update(DEFAULT_MEDIA_RECEIVER)
        awaitChange()
        now += TimeUnit.HOURS.toMillis(1) - 1
        update(DEFAULT_MEDIA_RECEIVER)
        idleMain()
        assertEquals(1, receiver.connections.size)

        now += 1
        receiver.availableApps.clear()
        update(DEFAULT_MEDIA_RECEIVER)
        // Until there is a new one, the old one is better than none
        assertEquals(true, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        awaitChange(2)
        assertEquals(false, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        assertEquals(2, receiver.connections.size)
    }

    @Test
    fun `answers given to others are used`() {
        CastTcpProber(fastConfig(), cache).probe(device.deviceId, LOCALHOST, receiver.port, listOf(DEFAULT_MEDIA_RECEIVER))
        update(DEFAULT_MEDIA_RECEIVER)
        assertEquals(true, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        assertEquals(0, probeThreads.size)
        // Only what is not known has to be asked for
        update(DEFAULT_MEDIA_RECEIVER, "NOPE")
        awaitChange()
        assertEquals(listOf("[\"$DEFAULT_MEDIA_RECEIVER\"]", "[\"NOPE\"]"), availabilityRequests())
    }

    @Test
    fun `asks again for what is new meanwhile`() {
        update(DEFAULT_MEDIA_RECEIVER)
        update(DEFAULT_MEDIA_RECEIVER, "NOPE")
        awaitChange(2)
        assertEquals(false, availability.isSupported(device, "NOPE"))
        assertEquals(2, probeThreads.size)
    }

    @Test
    fun `retries until there is an answer`() {
        receiver.refuse = true
        update(DEFAULT_MEDIA_RECEIVER, "NOPE")
        awaitChange()
        assertEquals(true, availability.isSupported(device, "NOPE"))
        // Does not ask more often just because there are updates
        repeat(3) { update(DEFAULT_MEDIA_RECEIVER, "NOPE") }
        idleMain()
        assertEquals(1, probeThreads.size)
        for ((i, delay) in (CastAppAvailability.RETRY_DELAYS_MS + CastAppAvailability.RETRY_DELAYS_MS.last()).withIndex()) {
            idleMainFor(delay - 1)
            assertEquals(i + 1, probeThreads.size)
            idleMainFor(1)
            awaitChange(i + 2)
            assertEquals(i + 2, probeThreads.size)
        }
        receiver.refuse = false
        idleMainFor(CastAppAvailability.RETRY_DELAYS_MS.last())
        eventually("answer") {
            idleMain()
            availability.isSupported(device, "NOPE") == false
        }
        assertEquals(true, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
    }

    @Test
    fun `retries right away if the address changed`() {
        receiver.refuse = true
        update("NOPE")
        awaitChange()
        FakeCastReceiver().use { other ->
            update("NOPE", device = device(port = other.port))
            awaitChange(2)
            assertEquals(false, availability.isSupported(device, "NOPE"))
        }
        // There is nothing left to retry
        idleMainFor(TimeUnit.HOURS.toMillis(1))
        assertEquals(2, probeThreads.size)
    }

    @Test
    fun `does not retry if nobody wants to know anymore`() {
        receiver.refuse = true
        update("NOPE")
        awaitChange()
        update()
        idleMainFor(TimeUnit.HOURS.toMillis(1))
        assertEquals(1, probeThreads.size)
        availability.update(emptyList(), setOf("NOPE"))
        idleMainFor(TimeUnit.HOURS.toMillis(1))
        assertEquals(1, probeThreads.size)
        assertNull(availability.isSupported(device, "NOPE"))
    }

    @Test
    fun `receivers that are not set up support nothing`() {
        receiver.tosAccepted = false
        update(DEFAULT_MEDIA_RECEIVER)
        awaitChange()
        assertEquals(false, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
        receiver.tosAccepted = true
        idleMainFor(CastAppAvailability.RETRY_DELAYS_MS.last())
        awaitChange(2)
        assertEquals(true, availability.isSupported(device, DEFAULT_MEDIA_RECEIVER))
    }

    @Test
    fun `namespaces depend on the app that runs`() {
        val criterion = "%urn:x-cast:test"
        update(criterion)
        awaitChange()
        assertEquals(false, availability.isSupported(device, criterion))
        receiver.startApp(DEFAULT_MEDIA_RECEIVER)
        idleMainFor(TimeUnit.MINUTES.toMillis(1))
        update(criterion)
        awaitChange(2)
        assertEquals(true, availability.isSupported(device, criterion))
        assertEquals(emptyList<String>(), availabilityRequests())
    }

    @Test
    fun `groups are not asked`() {
        val group = device(capabilities = CastDevice.CAPABILITY_MULTIZONE_GROUP or CastDevice.CAPABILITY_AUDIO_OUT)
        update("NOPE", device = group)
        idleMain()
        assertEquals(true, availability.isSupported(group, "NOPE"))
        assertEquals(0, probeThreads.size)
    }
}
