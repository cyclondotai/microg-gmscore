/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastSessionRegistryTest {
    private val deviceId = "registry-device"
    private val receiver = FakeCastReceiver()
    private val pool = CastConnectionPool(fastConfig())
    private val events = CopyOnWriteArrayList<String>()
    private val client = pool.newClient(CastDeviceKey(deviceId, LOCALHOST, receiver.port), "org.example", object : CastDeviceClient.Listener {
        override fun onDisconnected(reason: Int) {
            events.add("disconnected $reason")
        }

        override fun onAppDisconnected(reason: Int) {
            events.add("app disconnected $reason")
        }
    })
    private val listener = object : CastSessionRegistry.Listener {
        val sessions = CopyOnWriteArrayList<CastSession>()
        val ended = CopyOnWriteArrayList<String>()
        val threads = CopyOnWriteArrayList<Thread>()

        override fun onSessionChanged(session: CastSession) {
            sessions.add(session)
            threads.add(Thread.currentThread())
        }

        override fun onSessionEnded(deviceId: String) {
            ended.add(deviceId)
            threads.add(Thread.currentThread())
        }
    }

    @After
    fun tearDown() {
        CastSessionRegistry.removeListener(listener)
        client.disconnect()
        receiver.close()
        eventually { pool.connectionCount == 0 }
    }

    private fun session() = CastSessionRegistry.getSession(deviceId)

    private fun connect() {
        client.connect()
        eventually { session()?.takeIf { it.isConnected && it.volume >= 0 } }
    }

    private fun launch() {
        client.launchApp(DEFAULT_MEDIA_RECEIVER) { }
        eventually { session()?.hasJoinedApp }
        eventually { session()?.appId != null }
    }

    @Test
    fun `session from begin to end`() {
        CastSessionRegistry.addListener(listener)
        assertNull(session())
        connect()
        launch()
        val session = session()!!
        assertEquals(deviceId, session.deviceId)
        assertEquals(LOCALHOST, session.host)
        assertEquals(receiver.port, session.port)
        assertEquals(CastSession.State.CONNECTED, session.state)
        assertEquals(0.5, session.volume, 0.0)
        assertFalse(session.isMuted)
        assertEquals(0.05, session.volumeStepInterval, 0.0)
        assertFalse(session.isVolumeFixed)
        assertEquals(DEFAULT_MEDIA_RECEIVER, session.appId)
        assertEquals("App $DEFAULT_MEDIA_RECEIVER", session.appName)
        assertEquals("Ready", session.statusText)
        assertEquals(receiver.app!!.getString("sessionId"), session.appSessionId)
        assertEquals(listOf("org.example"), session.packageNames)
        assertTrue(session in CastSessionRegistry.getSessions())

        receiver.dropConnections()
        eventually { listener.sessions.any { it.state == CastSession.State.SUSPENDED } }
        eventually { session()?.isConnected }

        client.disconnect()
        eventually { session() == null }
        eventually { listener.ended.toList() == listOf(deviceId) }
        val states = listener.sessions.map { it.state }
        val changes = states.filterIndexed { index, state -> index == 0 || states[index - 1] != state }
        assertEquals(
            listOf(CastSession.State.CONNECTING, CastSession.State.CONNECTED, CastSession.State.SUSPENDED, CastSession.State.CONNECTED), changes
        )
    }

    @Test
    fun `session of receiver that can not be reached`() {
        CastSessionRegistry.addListener(listener)
        receiver.stop()
        client.connect()
        eventually { listener.ended.contains(deviceId) }
        assertNull(session())
        assertEquals(listOf(CastSession.State.CONNECTING), listener.sessions.map { it.state })
    }

    @Test
    fun `changes volume without another connection`() {
        connect()
        assertTrue(CastSessionRegistry.setVolume(deviceId, 0.3))
        eventually { receiver.level == 0.3 }
        eventually { session()?.volume == 0.3 }
        assertTrue(CastSessionRegistry.setMute(deviceId, true))
        eventually { session()?.isMuted }
        assertEquals(1, receiver.connections.size)
    }

    @Test
    fun `volume keys add up and are combined`() {
        receiver.volumeDelayMs = 300
        connect()
        repeat(12) { assertTrue(CastSessionRegistry.adjustVolume(deviceId, 0.025)) }
        eventually { receiver.level > 0.799 }
        eventually { session()!!.volume > 0.799 }
        assertEquals(0.8, receiver.level, 0.001)
        assertEquals(2, receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").size)
        repeat(50) { CastSessionRegistry.adjustVolume(deviceId, 0.05) }
        eventually { receiver.level == 1.0 }
    }

    @Test
    fun `stops app`() {
        connect()
        launch()
        assertTrue(CastSessionRegistry.stopApp(deviceId))
        eventually { receiver.app == null }
        eventually { session()?.appId == null }
        assertTrue(session()!!.isConnected)
    }

    @Test
    fun `stopping app is noticed by everyone`() {
        val joined = CopyOnWriteArrayList<String>()
        connect()
        launch()
        val other = pool.newClient(CastDeviceKey(deviceId, LOCALHOST, receiver.port), "com.example.other", object : CastDeviceClient.Listener {
            override fun onAppDisconnected(reason: Int) {
                joined.add("app disconnected $reason")
            }
        })
        other.connect()
        other.joinApp(DEFAULT_MEDIA_RECEIVER, null) { joined.add("joined") }
        eventually { joined.contains("joined") }
        assertEquals(listOf("org.example", "com.example.other"), session()!!.packageNames)
        CastSessionRegistry.stopApp(deviceId)
        eventually { joined.contains("app disconnected ${CastDeviceClient.APP_ENDED}") }
        eventually("first client to notice in $events") { events.contains("app disconnected ${CastDeviceClient.APP_ENDED}") }
        other.disconnect()
    }

    @Test
    fun `disconnects without stopping the app`() {
        connect()
        launch()
        assertTrue(CastSessionRegistry.disconnect(deviceId))
        eventually { events.toList() == listOf("disconnected 0") }
        eventually { receiver.openConnections.isEmpty() }
        assertNull(session())
        assertEquals(DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
        // Can be connected again
        connect()
    }

    @Test
    fun `device without session`() {
        assertFalse(CastSessionRegistry.setVolume("other", 0.5))
        assertFalse(CastSessionRegistry.adjustVolume("other", 0.5))
        assertFalse(CastSessionRegistry.setMute("other", true))
        assertFalse(CastSessionRegistry.stopApp("other"))
        assertFalse(CastSessionRegistry.disconnect("other"))
        assertNull(CastSessionRegistry.getSession("other"))
    }

    @Test
    fun `listener is called where it wants to`() {
        CastSessionRegistry.addListener(listener, Handler(Looper.getMainLooper()))
        connect()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(listener.sessions.isNotEmpty())
        listener.threads.forEach { assertSame(Looper.getMainLooper().thread, it) }
        CastSessionRegistry.removeListener(listener)
        val count = listener.sessions.size
        CastSessionRegistry.setVolume(deviceId, 0.1)
        eventually { session()?.volume == 0.1 }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(count, listener.sessions.size)
    }
}
