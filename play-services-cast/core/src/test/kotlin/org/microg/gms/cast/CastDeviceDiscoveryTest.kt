/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import com.google.android.gms.cast.CastDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastDeviceDiscoveryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val network = FakeNetwork()
    private val events = ArrayList<String>()
    private val found = ArrayList<CastDevice>()
    private val callback = object : CastDeviceDiscovery.Callback {
        override fun onDiscoveryStarted() {
            events.add("started")
        }

        override fun onDiscoveryStopped() {
            events.add("stopped")
        }

        override fun onDeviceFound(serviceName: String, device: CastDevice) {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            events.add("found $serviceName")
            found.add(device)
        }

        override fun onServiceLost(serviceName: String) {
            events.add("lost $serviceName")
        }
    }
    private var discovery = CastDeviceDiscovery(context, Handler(Looper.getMainLooper()), callback)

    private val tv = castService("TV", castRecords("tv"))
    private val speaker = castService("Speaker", castRecords("speaker"))
    private val display = castService("Display", castRecords("display"))

    @After
    fun tearDown() {
        discovery.setWanted(false)
        idleMain()
        assertFalse(network.isMulticastLockHeld)
    }

    private fun start() {
        discovery.setWanted(true)
        idleMain()
        events.clear()
    }

    /** How often resolving each of the services was attempted. */
    private fun attempts(vararg services: NsdServiceInfo) = services.map { network.resolveListeners(it).size }

    private fun fail(info: NsdServiceInfo, errorCode: Int) {
        network.resolveListeners(info).last().onResolveFailed(info, errorCode)
        idleMain()
    }

    @Test
    fun `services are resolved one after the other`() {
        start()
        network.find(tv, speaker, display)
        assertEquals(listOf(1, 0, 0), attempts(tv, speaker, display))
        network.resolve(tv)
        assertEquals(listOf(1, 1, 0), attempts(tv, speaker, display))
        fail(speaker, NsdManager.FAILURE_BAD_PARAMETERS)
        assertEquals(listOf(1, 1, 1), attempts(tv, speaker, display))
        network.resolve(display)
        assertEquals(listOf("found TV", "found Display"), events)
        // They do not have to be resolved right away
        network.announce(speaker)
        assertEquals("found Speaker", events.last())
    }

    @Test
    fun `a service that can not be resolved does not block the others`() {
        start()
        network.find(tv, speaker)
        idleMainFor(CastDeviceDiscovery.RESOLVE_TIMEOUT_MS - 1)
        assertEquals(listOf(1, 0), attempts(tv, speaker))
        idleMainFor(1)
        assertEquals(listOf(1, 1), attempts(tv, speaker))
        network.resolve(speaker)
        // Then it gets another chance, with a listener of its own
        assertEquals(listOf(2, 1), attempts(tv, speaker))
        assertNotSame(network.resolveListeners(tv)[0], network.resolveListeners(tv)[1])
        network.resolve(tv)
        assertEquals(listOf("found Speaker", "found TV"), events)
        idleMainFor(CastDeviceDiscovery.RESOLVE_TIMEOUT_MS)
        assertEquals(listOf(2, 1), attempts(tv, speaker))
    }

    @Test
    fun `a late answer is better than none`() {
        start()
        network.find(tv, speaker)
        idleMainFor(CastDeviceDiscovery.RESOLVE_TIMEOUT_MS)
        network.resolve(tv)
        assertEquals(listOf("found TV"), events)
        // That does not affect what is being resolved now
        assertEquals(listOf(1, 1), attempts(tv, speaker))
        // A late failure does not either
        network.find(display)
        idleMainFor(CastDeviceDiscovery.RESOLVE_TIMEOUT_MS)
        val attempts = attempts(tv, speaker, display)
        fail(speaker, NsdManager.FAILURE_ALREADY_ACTIVE)
        idleMainFor(CastDeviceDiscovery.RESOLVE_RETRY_DELAY_MS)
        assertEquals(attempts, attempts(tv, speaker, display))
    }

    @Test
    fun `transient failures are retried`() {
        start()
        val transient = listOf(NsdManager.FAILURE_ALREADY_ACTIVE, NsdManager.FAILURE_INTERNAL_ERROR, NsdManager.FAILURE_MAX_LIMIT)
        network.find(tv)
        transient.forEachIndexed { i, errorCode ->
            fail(tv, errorCode)
            assertEquals(listOf(i + 1), attempts(tv))
            idleMainFor(CastDeviceDiscovery.RESOLVE_RETRY_DELAY_MS)
            assertEquals(listOf(i + 2), attempts(tv))
        }
        network.resolve(tv)
        assertEquals(listOf("found TV"), events)
    }

    @Test
    fun `others are not`() {
        start()
        network.find(tv)
        fail(tv, NsdManager.FAILURE_OPERATION_NOT_RUNNING)
        idleMainFor(CastDeviceDiscovery.RESOLVE_RETRY_DELAY_MS)
        assertEquals(listOf(1), attempts(tv))
    }

    @Test
    fun `it gives up for a while if there are too many failures`() {
        start()
        network.find(tv)
        repeat(10) {
            fail(tv, NsdManager.FAILURE_ALREADY_ACTIVE)
            idleMainFor(CastDeviceDiscovery.RESOLVE_RETRY_DELAY_MS)
        }
        assertEquals(listOf(CastDeviceDiscovery.MAX_RESOLVE_ATTEMPTS), attempts(tv))
        idleMainFor(CastDeviceDiscovery.REFRESH_INTERVAL_MS)
        assertEquals(listOf(CastDeviceDiscovery.MAX_RESOLVE_ATTEMPTS + 1), attempts(tv))
        network.resolve(tv)
        assertEquals(listOf("found TV"), events)
    }

    @Test
    fun `lost services are not resolved anymore`() {
        start()
        network.find(tv, speaker, display)
        // In the queue
        network.lose(speaker)
        // Right now
        network.lose(tv)
        assertEquals(listOf(1, 0, 1), attempts(tv, speaker, display))
        network.resolve(tv)
        network.resolve(display)
        // While waiting for the next attempt
        network.find(speaker)
        fail(speaker, NsdManager.FAILURE_INTERNAL_ERROR)
        network.lose(speaker)
        idleMainFor(CastDeviceDiscovery.RESOLVE_RETRY_DELAY_MS)
        assertEquals(listOf(1, 1, 1), attempts(tv, speaker, display))
        assertEquals(listOf("lost Speaker", "lost TV", "found Display", "lost Speaker"), events)
    }

    @Test
    fun `changes are noticed`() {
        start()
        network.announce(tv, speaker)
        idleMainFor(CastDeviceDiscovery.REFRESH_INTERVAL_MS)
        network.resolve(tv, castService("TV", castRecords("tv", "Bedroom"), InetAddress.getByName("192.168.1.21"), 8011))
        val device = found.last()
        assertEquals("Bedroom", device.friendlyName)
        assertEquals("192.168.1.21", device.address)
        assertEquals(8011, device.servicePort)
        network.resolve(speaker)
        assertEquals(listOf(2, 2), attempts(tv, speaker))

        discovery.setWanted(false)
        idleMain()
        idleMainFor(CastDeviceDiscovery.REFRESH_INTERVAL_MS * 2)
        assertEquals(listOf(2, 2), attempts(tv, speaker))
    }

    @Test
    fun `malformed records are survived`() {
        start()
        val broken = castService("Broken", mapOf("id" to null, "ca" to "x", "st" to "y"), host = null)
        network.find(broken, tv)
        onNsdThread { network.resolveListeners(broken).last().onServiceResolved(broken) }
        idleMain()
        onNsdThread {
            network.discovery.onServiceFound(null)
            network.discovery.onServiceFound(NsdServiceInfo())
            network.discovery.onServiceLost(null)
            network.resolveListeners(tv).last().onServiceResolved(null)
        }
        idleMain()
        assertEquals(emptyList<String>(), events)
        network.announce(speaker)
        assertEquals(listOf("found Speaker"), events)
    }

    @Test
    fun `starts again after a failure`() {
        start()
        val first = network.discovery
        first.onStartDiscoveryFailed(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        idleMain()
        assertFalse(network.isMulticastLockHeld)
        assertEquals(1, network.discoveryListeners.size)
        idleMainFor(CastDeviceDiscovery.START_RETRY_DELAY_MS)
        assertTrue(network.isMulticastLockHeld)
        assertEquals(2, network.discoveryListeners.size)
        assertEquals(listOf("stopped", "started"), events)

        // What the failed one says is not relevant anymore
        first.onServiceFound(tv)
        first.onDiscoveryStopped(CastMediaRouteProvider.SERVICE_TYPE)
        idleMain()
        assertEquals(listOf(0), attempts(tv))
        assertEquals(listOf("stopped", "started"), events)
    }

    @Test
    fun `does not start again if it is not wanted anymore`() {
        start()
        network.discovery.onStartDiscoveryFailed(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        idleMain()
        discovery.setWanted(false)
        idleMainFor(CastDeviceDiscovery.START_RETRY_DELAY_MS)
        assertEquals(1, network.discoveryListeners.size)
        assertEquals(listOf("stopped"), events)
    }

    @Test
    fun `a failure to stop counts as stopped`() {
        start()
        val first = network.discovery
        discovery.setWanted(false)
        first.onStopDiscoveryFailed(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        idleMain()
        assertFalse(network.isMulticastLockHeld)
        discovery.setWanted(true)
        idleMain()
        assertNotSame(first, network.discovery)
        assertEquals(listOf("stopped", "started"), events)
    }

    @Test
    fun `works without multicast lock`() {
        val notPermitted = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == WIFI_SERVICE) throw SecurityException("no") else super.getSystemService(name)
        }
        val notExisting = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == WIFI_SERVICE) null else super.getSystemService(name)
        }
        for (context in listOf(notPermitted, notExisting)) {
            discovery = CastDeviceDiscovery(context, Handler(Looper.getMainLooper()), callback)
            start()
            assertFalse(network.isMulticastLockHeld)
            network.announce(tv)
            assertEquals(listOf("found TV"), events)
            discovery.setWanted(false)
            idleMain()
            assertEquals(0, network.discoveryListeners.size)
        }
    }

    @Test
    fun `does nothing without NSD`() {
        val context = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == NSD_SERVICE) null else super.getSystemService(name)
        }
        discovery = CastDeviceDiscovery(context, Handler(Looper.getMainLooper()), callback)
        start()
        assertEquals(0, network.discoveryListeners.size)
    }
}
