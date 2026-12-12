/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

internal class TestService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ReconnectionServiceImplTest {
    private val application = RuntimeEnvironment.getApplication()
    private val service = Robolectric.buildService(TestService::class.java).get()

    private fun CastClient.newService() = module.newReconnectionServiceImpl(ObjectWrapper.wrap(service), sessionManager.wrappedThis, discoveryManager.wrappedThis)

    private fun CastClient.loseConnection(session: FakeCastSession) {
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        idle()
        takeEvents()
    }

    private fun turnScreenOn(on: Boolean) {
        shadowOf(application.getSystemService(PowerManager::class.java)).turnScreenOn(on)
        application.sendBroadcast(Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        idle()
    }

    @Suppress("DEPRECATION")
    private fun setWifiConnected(connected: Boolean) {
        val networkInfo = ShadowNetworkInfo.newInstance(
            if (connected) NetworkInfo.DetailedState.CONNECTED else NetworkInfo.DetailedState.DISCONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, if (connected) NetworkInfo.State.CONNECTED else NetworkInfo.State.DISCONNECTED
        )
        application.sendBroadcast(Intent(WifiManager.NETWORK_STATE_CHANGED_ACTION).putExtra(WifiManager.EXTRA_NETWORK_INFO, networkInfo))
        idle()
    }

    private fun receivers() = shadowOf(application).registeredReceivers.filter {
        it.intentFilter.hasAction(Intent.ACTION_SCREEN_ON) || it.intentFilter.hasAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
    }

    @Test
    fun resumesOnCreate() {
        val client = CastClient()
        client.loseConnection(client.startSession("session-1"))
        client.newService().onCreate()
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
        idleFor(14_999)
        assertEquals(emptyList<String>(), client.takeEvents())
        idleFor(1)
        assertEquals(listOf("NOT_CONNECTED", "resumeFailed 2152"), client.takeEvents())
    }

    @Test
    fun nothingToResumeOnCreate() {
        val client = CastClient()
        client.newService().onCreate()
        assertEquals(emptyList<String>(), client.takeEvents())
        val session = client.startSession("session-1")
        client.newService().onCreate()
        assertEquals(emptyList<String>(), client.takeEvents())
        assertSame(session, client.currentSession)
        session.castSession.onConnectionSuspended(1)
        client.takeEvents()
        client.newService().onCreate()
        assertEquals(emptyList<String>(), client.takeEvents())
    }

    @Test
    fun resumesWhenScreenIsTurnedOn() {
        val client = CastClient()
        val session = client.startSession("session-1")
        client.newService().onCreate()
        client.loseConnection(session)
        client.discoveryManager.stopDiscovery()
        turnScreenOn(false)
        assertEquals(emptyList<String>(), client.takeEvents())
        turnScreenOn(true)
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
        assertEquals(listOf<Int?>(4, 4), client.router.flags)
        turnScreenOn(true)
        assertEquals(emptyList<String>(), client.takeEvents())
    }

    @Test
    fun resumesWhenWifiIsConnected() {
        val client = CastClient()
        val session = client.startSession("session-1")
        client.newService().onCreate()
        client.loseConnection(session)
        // Connected all along
        setWifiConnected(true)
        assertEquals(emptyList<String>(), client.takeEvents())
        setWifiConnected(false)
        turnScreenOn(true)
        assertEquals(emptyList<String>(), client.takeEvents())
        setWifiConnected(true)
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
    }

    @Test
    fun doesNotResumeWhileScreenIsOff() {
        val client = CastClient()
        val session = client.startSession("session-1")
        client.newService().onCreate()
        client.loseConnection(session)
        turnScreenOn(false)
        setWifiConnected(false)
        setWifiConnected(true)
        assertEquals(emptyList<String>(), client.takeEvents())
        turnScreenOn(true)
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
    }

    @Test
    fun broadcastWithoutNetworkInfo() {
        CastClient().newService().onCreate()
        application.sendBroadcast(Intent(WifiManager.NETWORK_STATE_CHANGED_ACTION))
        idle()
    }

    @Test
    fun stopsItselfOnceMediaEnded() {
        val client = CastClient()
        val session = client.startSession("session-1")
        val reconnectionService = client.newService().apply { onCreate() }
        session.remainingTimeMs = 60_000
        assertEquals(Service.START_STICKY, reconnectionService.onStartCommand(Intent(), 0, 1))
        idleFor(60_000)
        assertFalse(shadowOf(service).isStoppedBySelf)
        session.remainingTimeMs = 10_000 // The user paused for a while
        idleFor(1000)
        assertFalse(shadowOf(service).isStoppedBySelf)
        session.remainingTimeMs = 0
        idleFor(10_999)
        assertFalse(shadowOf(service).isStoppedBySelf)
        idleFor(1)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun startedAgain() {
        val client = CastClient()
        val session = client.startSession("session-1")
        val reconnectionService = client.newService().apply { onCreate() }
        session.remainingTimeMs = 1000
        reconnectionService.onStartCommand(Intent(), 0, 1)
        session.remainingTimeMs = 60_000
        reconnectionService.onStartCommand(Intent(), 0, 2)
        session.remainingTimeMs = 0
        idleFor(60_999)
        assertFalse(shadowOf(service).isStoppedBySelf)
        idleFor(1)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun stopsItselfWithoutSession() {
        val reconnectionService = CastClient().newService().apply { onCreate() }
        assertEquals(Service.START_STICKY, reconnectionService.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun onDestroy() {
        val client = CastClient()
        val session = client.startSession("session-1")
        val reconnectionService = client.newService()
        reconnectionService.onCreate()
        assertEquals(2, receivers().size)
        session.remainingTimeMs = 1000
        reconnectionService.onStartCommand(Intent(), 0, 1)
        session.remainingTimeMs = 0
        reconnectionService.onDestroy()
        assertEquals(0, receivers().size)
        idleFor(60_000)
        assertFalse(shadowOf(service).isStoppedBySelf)
        client.loseConnection(session)
        turnScreenOn(true)
        assertEquals(emptyList<String>(), client.takeEvents())
        reconnectionService.onDestroy()
        client.newService().onDestroy()
    }

    @Test
    fun others() {
        val reconnectionService = CastClient().newService()
        assertNull(reconnectionService.onBind(Intent()))
        assertSame(reconnectionService, ObjectWrapper.unwrap(reconnectionService.wrappedThis))
    }
}
