/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.Bundle
import android.preference.PreferenceManager
import com.google.android.gms.common.ConnectionResult
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The process of the client dies during a session, but the receiver application is still running when it is back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SessionResumeTest {
    private val preferences = PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())
    private val hasSavedSession: Boolean
        get() = preferences.contains("googlecast-savedSessionState")

    private fun routerWithRoute() = FakeMediaRouter().apply { addRoute(ROUTE) }

    @Test
    fun resume() {
        CastClient().startSession("session-1")
        val client = CastClient().killAndRestart(routerWithRoute())
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents().filter { it != "NOT_CONNECTED" })
        val session = client.session
        assertTrue(session.session.isResuming)
        assertTrue(session.session.isConnecting)
        assertEquals("session-1", session.session.sessionId)
        assertEquals(ROUTE, session.session.routeId)
        assertEquals(listOf("onResuming($ROUTE)", "resume($ROUTE)"), session.takeCalls())

        // The receiver application must not be launched again, as that would interrupt what it's doing
        session.deviceConnects()
        assertEquals(listOf("joinApplication($APP_ID, session-1)"), session.takeCalls())
        session.applicationStarts("session-1", wasLaunched = false)
        assertEquals(listOf("selectRouteById($ROUTE)"), client.router.calls)
        idle()
        assertEquals(listOf("CONNECTED", "resumed false"), client.takeEvents())
        assertTrue(session.session.isConnected)
        assertEquals("session-1", session.session.sessionId)
        assertEquals(1, client.sessions.size)
        assertEquals(ROUTE, client.router.selectedRouteId)

        idleFor(60_000)
        assertEquals(emptyList<String>(), client.takeEvents())
        assertTrue(hasSavedSession)
    }

    @Test
    fun resumeTwice() {
        var client = CastClient()
        client.startSession("session-1")
        repeat(2) {
            client = client.killAndRestart(routerWithRoute())
            client.session.connect("session-1")
            idle()
            assertEquals("resumed false", client.takeEvents().last())
        }
    }

    @Test
    fun routeIsDiscoveredInTime() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
        assertEquals(listOf("onResuming(null)"), client.session.takeCalls())
        idleFor(14_999)
        client.router.addRoute(OTHER_ROUTE)
        client.router.addRoute(ROUTE)
        idle()
        assertEquals(listOf("resume($ROUTE)"), client.session.takeCalls())
        client.session.connect("session-1")
        idle()
        assertEquals(listOf("CONNECTED", "resumed false"), client.takeEvents())
    }

    @Test
    fun routeDiscoveredWithoutCallbackResumesAndDoesNotReselect() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
        assertEquals(listOf("onResuming(null)"), client.session.takeCalls())

        client.router.addRouteSilently(ROUTE)
        idleFor(DiscoveryManagerImpl.AVAILABILITY_POLL_INTERVAL_MS)
        assertEquals(listOf("resume($ROUTE)"), client.session.takeCalls())

        // Once connected and awaiting selection, polling must not repeatedly re-select the route.
        client.session.deviceConnects()
        client.session.applicationStarts("session-1", wasLaunched = false)
        assertEquals(listOf("selectRouteById($ROUTE)"), client.router.calls)
        idleFor(DiscoveryManagerImpl.AVAILABILITY_POLL_INTERVAL_MS * 3)
        assertEquals(listOf("selectRouteById($ROUTE)"), client.router.calls)
        assertEquals("resumed false", client.takeEvents().last())
    }

    @Test
    fun routeIsNotDiscoveredInTime() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        client.takeEvents()
        idleFor(14_999)
        assertEquals(emptyList<String>(), client.takeEvents())
        idleFor(1)
        assertEquals(listOf("NO_DEVICES_AVAILABLE", "resumeFailed 2152"), client.takeEvents())
        assertNull(client.currentSession)
        // The device might be back later
        assertTrue(hasSavedSession)
        client.sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS)
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
    }

    @Test
    fun clientDoesNotConnectInTime() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart(routerWithRoute())
        val session = client.session
        session.takeCalls()
        idleFor(15_000)
        assertEquals("resumeFailed 2152", client.takeEvents().last())
        session.deviceConnects()
        assertEquals(1, session.takeCalls().count { it.startsWith("closeConnection") })
        assertEquals(emptyList<String>(), client.takeEvents())
    }

    @Test
    fun applicationNotRunningAnymore() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart(routerWithRoute())
        val session = client.session
        client.takeEvents()
        session.deviceConnects()
        session.castSession.onApplicationConnectionFailure(2005)
        idle()
        assertEquals(listOf("NOT_CONNECTED", "resumeFailed 2005"), client.takeEvents())
        assertNull(client.currentSession)
        assertFalse(hasSavedSession)
        idleFor(60_000)
        assertEquals(emptyList<String>(), client.takeEvents())
    }

    @Test
    fun connectionFailure() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart(routerWithRoute())
        client.takeEvents()
        client.session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        assertEquals(listOf("NOT_CONNECTED", "resumeFailed 7"), client.takeEvents())
        assertTrue(client.router.isDefaultRouteSelected)
    }

    @Test
    fun connectionLostDuringSession() {
        val client = CastClient()
        val session = client.startSession("session-1")
        session.castSession.onConnectionSuspended(2)
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        idle()
        client.takeEvents()
        assertTrue(hasSavedSession)
        client.sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS)
        assertEquals(listOf("CONNECTING", "resuming session-1"), client.takeEvents())
    }

    @Test
    fun notResumedIfDisabled() {
        val client = CastClient(castOptions(resumeSavedSession = false))
        client.startSession("session-1")
        val restarted = client.killAndRestart(routerWithRoute())
        assertFalse(restarted.takeEvents().any { it.startsWith("resuming") })
        assertNull(restarted.currentSession)
        assertFalse(hasSavedSession)
    }

    @Test
    fun notResumedIfEnded() {
        val client = CastClient()
        client.startSession("session-1")
        assertTrue(hasSavedSession)
        client.router.userUnselects()
        idle()
        assertFalse(hasSavedSession)
        val restarted = client.killAndRestart(routerWithRoute())
        assertFalse(restarted.takeEvents().any { it.startsWith("resuming") })
    }

    @Test
    fun notResumedIfEndedByClient() {
        val client = CastClient()
        client.startSession("session-1")
        client.sessionManager.endCurrentSession(true, true)
        assertFalse(hasSavedSession)
    }

    @Test
    fun notResumedIfThereIsASession() {
        val client = CastClient()
        val session = client.startSession("session-1")
        client.sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS)
        assertEquals(emptyList<String>(), client.takeEvents())
        assertSame(session, client.currentSession)
        assertEquals(1, client.sessions.size)
    }

    @Test
    fun notResumedWithOtherReceiverApplication() {
        CastClient().apply { startSession("session-1"); castContext.destroy() }
        val client = CastClient(castOptions("233637DE"), listOf(CATEGORY.replace(APP_ID, "233637DE")))
        assertEquals(emptyList<String>(), client.takeEvents())
        assertFalse(hasSavedSession)
    }

    @Test
    fun otherRouteSelectedWhileResuming() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        client.takeEvents()
        client.router.addRoute(OTHER_ROUTE)
        client.router.userSelects(OTHER_ROUTE)
        idle()
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2158", "CONNECTING", "starting"), client.takeEvents().filter { it != "NO_DEVICES_AVAILABLE" })
        client.session.connect("session-2")
        assertEquals(listOf("CONNECTED", "started session-2"), client.takeEvents())
        idleFor(60_000)
        assertEquals(emptyList<String>(), client.takeEvents())
        assertEquals(OTHER_ROUTE, client.router.selectedRouteId)
    }

    @Test
    fun endWhileResuming() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        client.takeEvents()
        client.sessionManager.endCurrentSession(true, false)
        assertEquals(listOf("NO_DEVICES_AVAILABLE", "ending", "ended 2161"), client.takeEvents())
        assertFalse(hasSavedSession)
        idleFor(60_000)
        assertEquals(emptyList<String>(), client.takeEvents())
    }

    @Test
    fun sameFormatAsGooglePlayServices() {
        CastClient().startSession("session-1")
        val saved = JSONObject(preferences.getString("googlecast-savedSessionState", null)!!)
        assertEquals(setOf("CATEGORY", "DISCOVERED_ROUTE_ID", "SELECTED_ROUTE_ID", "SESSION_ID"), saved.keys().asSequence().toSet())
        assertEquals(CATEGORY, saved.getString("CATEGORY"))
        assertEquals(ROUTE, saved.getString("DISCOVERED_ROUTE_ID"))
        assertEquals(ROUTE, saved.getString("SELECTED_ROUTE_ID"))
        assertEquals("session-1", saved.getString("SESSION_ID"))
    }

    @Test
    fun invalidSavedSession() {
        for (invalid in listOf("", "null", "{}", "[", """{"CATEGORY":"$CATEGORY","SESSION_ID":"1"}""")) {
            preferences.edit().putString("googlecast-savedSessionState", invalid).apply()
            val client = CastClient()
            assertEquals(emptyList<String>(), client.takeEvents())
            client.castContext.destroy()
        }
        preferences.edit().putInt("googlecast-savedSessionState", 1).apply()
        assertEquals(emptyList<String>(), CastClient().takeEvents())
    }

    @Test
    fun sessionOnOtherRouteForgetsSavedSession() {
        val client = CastClient().apply { startSession("session-1") }.killAndRestart()
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", OTHER_ROUTE) })
        assertFalse(hasSavedSession)
    }
}
