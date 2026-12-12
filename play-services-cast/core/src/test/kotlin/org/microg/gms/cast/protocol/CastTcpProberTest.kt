/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import com.google.android.gms.cast.CastStatusCodes
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastTcpProberTest {
    private val hour = 60 * 60 * 1000L
    private var now = 1_000_000L
    private val cache = CastAppAvailabilityCache { now }
    private val receiver = FakeCastReceiver()
    private val prober = CastTcpProber(fastConfig(), cache)

    @After
    fun tearDown() = receiver.close()

    /** Not to be used by tests that get an answer. */
    private val impatientProber = CastTcpProber(fastConfig(requestTimeoutMs = 200), cache)

    private fun probe(vararg criteria: String, deviceId: String = "device") = prober.probe(deviceId, LOCALHOST, receiver.port, criteria.toList())

    private fun availabilityRequests() = receiver.received(CastNamespaces.RECEIVER, "GET_APP_AVAILABILITY").map { it.json!!.getJSONArray("appId").toString() }

    @Test
    fun `asks for everything`() {
        receiver.startApp("BACKDROP")
        val result = probe(DEFAULT_MEDIA_RECEIVER, "NOPE")
        assertTrue(result.isSuccess)

        val eureka = result.eurekaInfo!!
        assertEquals(12, eureka.version)
        assertEquals("Living Room", eureka.name)
        assertEquals("c1a57000000000000000000000000001", eureka.deviceId)
        assertTrue(eureka.isMultizoneSupported)
        assertTrue(eureka.isMultiplexSupported)
        assertEquals(true, eureka.isTosAccepted)
        val info = eureka.toCastEurekaInfo()
        assertEquals(12, info.version)
        assertEquals("Google Inc.", info.manufacturer)
        assertEquals("sabrina", info.productName)
        assertEquals("user", info.buildType)
        assertEquals("3.72", info.castBuildVersion)
        assertEquals("99", info.systemBuildNumber)

        assertEquals(mapOf(DEFAULT_MEDIA_RECEIVER to true, "NOPE" to false), result.appAvailability)
        assertEquals("BACKDROP", result.receiverStatus?.application?.appId)
        assertEquals(4101, result.deviceInfo?.capabilities)
        assertEquals("Chromecast", result.deviceInfo?.deviceModel)
        assertEquals("/setup/icon.png", result.deviceInfo?.deviceIconUrl)

        // Over a connection of its own, that is closed again
        assertEquals(1, receiver.connections.size)
        eventually { receiver.openConnections.isEmpty() }
        val connect = receiver.received(CastNamespaces.CONNECTION, "CONNECT").single()
        assertTrue(connect.message.sourceId.startsWith("gms_cast_prober-"))
        assertEquals("gms_cast_prober", connect.json!!.getString("package"))
        val params = receiver.received(CastNamespaces.SETUP, "eureka_info").single().json!!.getJSONObject("data").getJSONArray("params")
        assertEquals("version", params.getString(0))
    }

    @Test
    fun `remembers available apps for an hour`() {
        probe(DEFAULT_MEDIA_RECEIVER, "NOPE")
        now += hour - 1
        assertEquals(mapOf(DEFAULT_MEDIA_RECEIVER to true, "NOPE" to false), probe(DEFAULT_MEDIA_RECEIVER, "NOPE").appAvailability)
        assertEquals(1, availabilityRequests().size)

        // Only asks for what is not known yet
        receiver.availableApps.add("NEW")
        assertEquals(mapOf(DEFAULT_MEDIA_RECEIVER to true, "NEW" to true), probe(DEFAULT_MEDIA_RECEIVER, "NEW").appAvailability)
        assertEquals("[\"NEW\"]", availabilityRequests().last())

        receiver.availableApps.clear()
        now += 1
        assertEquals(mapOf(DEFAULT_MEDIA_RECEIVER to false, "NEW" to true), probe(DEFAULT_MEDIA_RECEIVER, "NEW").appAvailability)
        assertEquals("[\"$DEFAULT_MEDIA_RECEIVER\"]", availabilityRequests().last())
        assertEquals(3, availabilityRequests().size)

        // For each device
        assertEquals(mapOf("NEW" to false), probe("NEW", deviceId = "other").appAvailability)
        assertEquals(4, availabilityRequests().size)
    }

    @Test
    fun `cache can be emptied`() {
        assertNull(cache.get("a", "app"))
        cache.putAll("a", mapOf("app" to true, "app2" to false))
        cache.putAll("b", mapOf("app" to false))
        assertEquals(true, cache.get("a", "app"))
        assertEquals(false, cache.get("a", "app2"))
        assertEquals(mapOf("app" to true), cache.getAll("a", listOf("app", "app3")))
        cache.remove("a")
        assertNull(cache.get("a", "app"))
        assertEquals(false, cache.get("b", "app"))
        now += hour
        assertNull(cache.get("b", "app"))
        cache.putAll("b", mapOf("app" to true))
        assertEquals(true, cache.get("b", "app"))
        cache.clear()
        assertNull(cache.get("b", "app"))
    }

    @Test
    fun `fulfilled criteria`() {
        receiver.startApp("APP")
        val criteria = arrayOf(DEFAULT_MEDIA_RECEIVER, "NOPE", "%urn:x-cast:test", "%urn:x-cast:other")
        val result = probe(*criteria)
        assertEquals(setOf(DEFAULT_MEDIA_RECEIVER, "%urn:x-cast:test"), result.matchedCriteria(criteria.toList()))
        assertEquals("[\"$DEFAULT_MEDIA_RECEIVER\",\"NOPE\"]", availabilityRequests().single())

        receiver.tosAccepted = false
        assertEquals("Not set up", emptySet<String>(), probe(*criteria).matchedCriteria(criteria.toList()))
    }

    @Test
    fun `old receiver`() {
        receiver.eurekaVersion = 4
        val result = probe(DEFAULT_MEDIA_RECEIVER)
        assertTrue(result.isSuccess)
        assertEquals(0, receiver.received(CastNamespaces.RECEIVER_DISCOVERY, "GET_DEVICE_INFO").size)
        assertNull(result.deviceInfo)

        val flat = JSONObject("{\"type\":\"eureka_info\",\"data\":{\"version\":4,\"name\":\"Old\",\"ssdp_udn\":\"a-b-c\",\"cast_build_revision\":\"1.2\"}}")
        val info = CastTcpProber.parseEurekaInfo(flat)!!
        assertEquals("abc", info.deviceId)
        assertEquals("1.2", info.castBuildRevision)
        assertFalse(info.isMultizoneSupported)
        assertNull(info.isTosAccepted)
        assertNull(CastTcpProber.parseEurekaInfo(JSONObject("{\"type\":\"eureka_info\",\"response_code\":400}")))
    }

    @Test
    fun `receiver that can not be reached`() {
        // Also when this is known at once, before anyone waits for it
        val results = (1..50).map { prober.probe("device", LOCALHOST, unusedPort(), listOf(DEFAULT_MEDIA_RECEIVER)) }
        assertEquals(setOf(CastSocketStatus.IO_ERROR), results.map { it.statusCode }.toSet())
        val result = results.first()
        assertFalse(result.isSuccess)
        assertEquals(emptySet<String>(), result.matchedCriteria(listOf(DEFAULT_MEDIA_RECEIVER)))
    }

    @Test
    fun `receiver that does not respond`() {
        receiver.answerRequests = false
        val result = impatientProber.probe("device", LOCALHOST, receiver.port, listOf(DEFAULT_MEDIA_RECEIVER))
        assertEquals(CastStatusCodes.TIMEOUT, result.statusCode)
        assertNull(result.eurekaInfo)
        assertEquals(emptyMap<String, Boolean>(), result.appAvailability)
        assertNull("Not remembered as unavailable", cache.get("device", DEFAULT_MEDIA_RECEIVER))
        eventually { receiver.openConnections.isEmpty() }
    }

    @Test
    fun `probing does not get in the way of a session`() {
        val pool = CastConnectionPool(fastConfig())
        val client = pool.newClient(CastDeviceKey("device", LOCALHOST, receiver.port), "org.example", object : CastDeviceClient.Listener {})
        client.connect()
        eventually { client.isConnected }
        assertTrue(probe(DEFAULT_MEDIA_RECEIVER).isSuccess)
        eventually { receiver.connections.size == 2 && receiver.openConnections.size == 1 }
        assertTrue(client.isConnected)
        client.disconnect()
        eventually { receiver.openConnections.isEmpty() }
        assertNotNull(receiver)
    }
}
