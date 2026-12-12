/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.Bundle
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SessionLifecycleTest {
    private val client = CastClient()
    private val router = client.router

    private fun assertEvents(vararg events: String) = assertEquals(events.toList(), client.takeEvents())

    private fun assertNoSession() {
        assertNull(client.currentSession)
        assertTrue(router.isDefaultRouteSelected)
        assertEquals("NOT_CONNECTED", client.castState)
    }

    private fun selectRoute(routeId: String = ROUTE): FakeCastSession {
        router.addRoute(routeId)
        router.userSelects(routeId)
        idle()
        client.takeEvents()
        return client.session
    }

    @Test
    fun fullLifecycle() {
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
        assertNull(client.currentSession)

        router.addRoute(ROUTE)
        idle()
        assertEvents("NOT_CONNECTED")
        assertTrue(client.sessions.isEmpty())

        router.userSelects(ROUTE)
        idle()
        assertEvents("CONNECTING", "starting")
        val session = client.session
        assertSame(session, client.currentSession)
        assertTrue(session.session.isConnecting)
        assertEquals(ROUTE, session.session.routeId)
        assertEquals(listOf("onStarting($ROUTE)", "start($ROUTE)"), session.takeCalls())

        session.deviceConnects()
        assertEquals(listOf("launchApplication($APP_ID)"), session.takeCalls())
        assertEvents()

        session.applicationStarts("session-1")
        assertEvents("CONNECTED", "started session-1")
        assertTrue(session.session.isConnected)
        assertFalse(session.session.isConnecting)
        assertEquals("session-1", session.session.sessionId)

        session.castSession.onConnectionSuspended(1)
        assertEvents("CONNECTING", "suspended 1")
        assertTrue(session.session.isSuspended)
        assertFalse(session.session.isConnected)
        assertSame(session, client.currentSession)

        session.deviceConnects()
        assertEvents("CONNECTED", "resumed true")
        assertTrue(session.session.isConnected)
        // The client is still connected to the receiver application, so it must not be launched or joined again
        assertEquals(emptyList<String>(), session.takeCalls())

        router.userUnselects()
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2154")
        assertEquals(listOf("end(false)", "closeConnection(2154)"), session.takeCalls())
        assertTrue(session.session.isDisconnected)
        assertNoSession()

        router.removeRoute(ROUTE)
        idle()
        assertEvents("NO_DEVICES_AVAILABLE")
    }

    @Test
    fun secondSessionOnSameRoute() {
        client.startSession("session-1")
        router.userUnselects()
        idle()
        client.takeEvents()
        router.userSelects(ROUTE)
        idle()
        assertEvents("CONNECTING", "starting")
        client.session.connect("session-2")
        assertEvents("CONNECTED", "started session-2")
        assertEquals(2, client.sessions.size)
    }

    @Test
    fun applicationConnectionFailure() {
        val session = selectRoute()
        session.deviceConnects()
        session.takeCalls()
        session.castSession.onApplicationConnectionFailure(2004)
        idle()
        assertEvents("NOT_CONNECTED", "startFailed 2004")
        assertEquals(listOf("closeConnection(2004)"), session.takeCalls())
        assertEquals(listOf("selectDefaultRoute"), router.calls)
        assertTrue(session.session.isDisconnected)
        assertNoSession()
    }

    @Test
    fun applicationConnectionFailureOfSessionWithoutManager() {
        val session = FakeCastSession(client.module, client.options, CATEGORY, null)
        session.impl.onApplicationConnectionFailure(2004)
        session.castSession.onApplicationConnectionFailure(2004)
        session.impl.onApplicationConnectionSuccess(null, null, null, false)
        assertTrue(session.session.isDisconnected)

        session.impl.start(ROUTE, ROUTE, router.extrasOf(ROUTE), true)
        assertTrue(session.session.isConnecting)
        session.castSession.onApplicationConnectionFailure(2004)
        assertTrue(session.session.isDisconnected)
        session.impl.resume(ROUTE, ROUTE, router.extrasOf(ROUTE), 1000)
        assertTrue(session.session.isResuming)
        session.castSession.onApplicationConnectionFailure(2004)
        assertTrue(session.session.isDisconnected)
        assertEvents()
    }

    @Test
    fun applicationConnectionFailureIsReportedOnce() {
        val session = selectRoute()
        session.castSession.onApplicationConnectionFailure(2004)
        session.castSession.onApplicationConnectionFailure(2004)
        idle()
        assertEvents("NOT_CONNECTED", "startFailed 2004")
    }

    @Test
    fun routeWithoutDevice() {
        router.addRoute(ROUTE)
        idle()
        client.takeEvents()
        // There is nothing in the extras of the route that the client can connect to
        client.sessionManager.onRouteSelected(client.providers.getValue(CATEGORY), ROUTE, ROUTE, null)
        assertEvents("CONNECTING", "starting", "NOT_CONNECTED", "startFailed 2151")
        assertNoSession()
    }

    @Test
    fun connectionFailureWhileStarting() {
        val session = selectRoute()
        session.takeCalls()
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        idle()
        assertEvents("NOT_CONNECTED", "startFailed 7")
        assertEquals(listOf("closeConnection(7)"), session.takeCalls())
        assertNoSession()
    }

    @Test
    fun connectionFailureWhileConnected() {
        val session = client.startSession("session-1")
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.TIMEOUT))
        idle()
        assertEvents("NOT_CONNECTED", "ended 14")
        assertNoSession()
    }

    @Test
    fun connectionFailureWhileSuspended() {
        val session = client.startSession("session-1")
        session.castSession.onConnectionSuspended(2)
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        idle()
        assertEvents("CONNECTING", "suspended 2", "NOT_CONNECTED", "ended 7")
        assertNoSession()
    }

    @Test
    fun suspendedBeforeApplicationWasLaunched() {
        val session = selectRoute()
        session.castSession.onConnectionSuspended(1)
        session.takeCalls()
        session.connect("session-1")
        assertEquals(listOf("launchApplication($APP_ID)"), session.takeCalls())
        assertEvents("suspended 1", "CONNECTED", "started session-1")
    }

    @Test
    fun applicationStoppedWhileSuspended() {
        val session = client.startSession("session-1")
        session.castSession.onConnectionSuspended(1)
        session.deviceConnects(Bundle().apply { putBoolean("com.google.android.gms.cast.EXTRA_APP_NO_LONGER_RUNNING", true) })
        idle()
        assertEvents("CONNECTING", "suspended 1", "NOT_CONNECTED", "ended 0")
        assertNoSession()
    }

    @Test
    fun applicationStoppedByOtherSender() {
        val session = client.startSession("session-1")
        session.applicationStops(2005)
        idle()
        assertEvents("NOT_CONNECTED", "ended 2005")
        assertEquals(listOf("closeConnection(2005)"), session.takeCalls())
        assertNoSession()
    }

    @Test
    fun reasonsToUnselectRoute() {
        val endReasons = mapOf(
            MediaRouter.UNSELECT_REASON_UNKNOWN to 2157,
            MediaRouter.UNSELECT_REASON_DISCONNECTED to 2156,
            MediaRouter.UNSELECT_REASON_STOPPED to 2154,
            MediaRouter.UNSELECT_REASON_ROUTE_CHANGED to 2155,
        )
        for ((unselectReason, endReason) in endReasons) {
            val session = client.startSession("session-1")
            router.userUnselects(unselectReason)
            idle()
            assertEvents("NOT_CONNECTED", "ending", "ended $endReason")
            assertEquals(listOf("end(false)", "closeConnection($endReason)"), session.takeCalls())
        }
    }

    @Test
    fun routeLostWhileSuspended() {
        val session = client.startSession("session-1")
        session.castSession.onConnectionSuspended(2)
        client.takeEvents()
        router.removeRoute(ROUTE)
        idle()
        assertEquals(listOf("NO_DEVICES_AVAILABLE", "ending", "ended 14"), client.takeEvents().sortedBy { it != "NO_DEVICES_AVAILABLE" }.filter { it != "NOT_CONNECTED" })
    }

    @Test
    fun endCurrentSession() {
        val session = client.startSession("session-1")
        client.sessionManager.endCurrentSession(true, false)
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2161")
        assertEquals(listOf("end(false)", "closeConnection(2161)"), session.takeCalls())
        assertEquals(listOf("selectDefaultRoute"), router.calls)
        assertNoSession()
        client.sessionManager.endCurrentSession(true, true)
        assertEvents()
    }

    @Test
    fun endCurrentSessionAndStopCasting() {
        val session = client.startSession("session-1")
        client.sessionManager.endCurrentSession(true, true)
        idle()
        assertEquals(listOf("end(true)", "stopApplication(session-1)", "closeConnection(2161)"), session.takeCalls())
        assertNoSession()
    }

    @Test
    fun endCurrentSessionOfCustomSession() {
        val session = client.startSession("session-1")
        session.endsAsynchronously = true
        client.sessionManager.endCurrentSession(true, false)
        idle()
        assertEvents("NOT_CONNECTED", "ending")
        assertTrue(session.session.isDisconnecting)
        assertSame(session, client.currentSession)
        assertTrue(router.isDefaultRouteSelected)
        session.session.notifySessionEnded(0)
        assertEvents("ended 2161")
        assertNoSession()
    }

    @Test
    fun endWhileStarting() {
        val session = selectRoute()
        session.takeCalls()
        client.sessionManager.endCurrentSession(true, false)
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2161")
        session.takeCalls()
        // The client was connecting in the meantime. If a receiver application would be launched now, nobody would use it.
        session.deviceConnects()
        assertEquals(listOf("closeConnection(2161)"), session.takeCalls())
        session.applicationStarts("session-1")
        assertEquals(listOf("closeConnection(2161)"), session.takeCalls())
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        assertEvents()
        assertNoSession()
    }

    @Test
    fun endFromListener() {
        client.sessionManager.addSessionManagerListener(SessionManagerListenerBinder(Any()) {
            if (it == "starting") client.sessionManager.endCurrentSession(true, true)
        })
        val session = selectRoute()
        assertEquals(listOf("onStarting($ROUTE)", "end(true)", "closeConnection(2161)"), session.takeCalls())
        assertNoSession()
    }

    @Test
    fun endedByListener() {
        val session = client.startSession("session-1")
        client.sessionManager.addSessionManagerListener(SessionManagerListenerBinder(Any()) {
            if (it == "ending") session.session.notifySessionEnded(0)
        })
        client.sessionManager.endCurrentSession(true, false)
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2161")
        // It's too late to ask the client to end it
        assertEquals(emptyList<String>(), session.takeCalls())
        assertNoSession()
    }

    @Test
    fun switchRoute() {
        val session = client.startSession("session-1")
        router.addRoute(OTHER_ROUTE)
        idle()
        router.userSelects(OTHER_ROUTE)
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2155", "CONNECTING", "starting")
        assertEquals(listOf("end(false)", "closeConnection(2155)"), session.takeCalls())
        assertNotSame(session, client.currentSession)
        assertEquals(OTHER_ROUTE, client.session.session.routeId)
        // Ending the first session must not affect the route of the second one
        assertEquals(OTHER_ROUTE, router.selectedRouteId)
        client.session.connect("session-2")
        assertEvents("CONNECTED", "started session-2")
    }

    @Test
    fun sameRouteSelectedForSeveralMembers() {
        router.addRoute("group-groupRoute")
        router.userSelects("group-groupRoute", ROUTE)
        idle()
        val session = client.session
        assertEquals(ROUTE, session.session.routeId)
        val provider = client.providers.getValue(CATEGORY)
        client.sessionManager.onRouteSelected(provider, OTHER_ROUTE, "group-groupRoute", router.extrasOf("group-groupRoute"))
        assertEquals(1, client.sessions.size)
        // A member leaving the group doesn't end the session
        session.connect("session-1")
        client.takeEvents()
        client.sessionManager.onRouteUnselected(ROUTE, MediaRouter.UNSELECT_REASON_UNKNOWN)
        assertEvents()
        session.takeCalls()
    }

    @Test
    fun startSessionWithIntentToCast() {
        router.addRoute(ROUTE)
        idle()
        client.takeEvents()
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", ROUTE) })
        assertEvents("CONNECTING", "starting")
        val session = client.session
        assertEquals(1, session.session.sessionStartType)
        assertEquals(listOf("onStarting($ROUTE)", "start($ROUTE)"), session.takeCalls())
        assertEquals(emptyList<String>(), router.calls)

        // The route is selected when the receiver application is known to run
        session.connect("session-1")
        assertEquals(listOf("selectRouteById($ROUTE)"), router.calls)
        assertEquals("CONNECTING", client.castState)
        idle()
        assertEvents("CONNECTED", "started session-1")
        assertEquals(1, client.sessions.size)
        idleFor(60_000)
        assertEvents()
    }

    @Test
    fun startSessionWithIntentToJoin() {
        router.addRoute(ROUTE)
        idle()
        val options = Bundle().apply {
            putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", ROUTE)
            putString("CAST_INTENT_TO_CAST_SESSION_ID_KEY", "session-1")
        }
        client.sessionManager.startSession(options)
        val session = client.session
        session.takeCalls()
        session.deviceConnects()
        assertEquals(listOf("joinApplication($APP_ID, session-1)"), session.takeCalls())
        session.applicationStarts("session-1", false)
        idle()
        assertEquals("CONNECTED", client.castState)
        client.takeEvents()
        // The same session again
        client.sessionManager.startSession(options)
        assertEvents()
        assertEquals(1, client.sessions.size)
    }

    @Test
    fun startSessionOnRouteThatIsDiscoveredLater() {
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", ROUTE) })
        assertEvents("CONNECTING", "starting")
        assertEquals(listOf("onStarting(null)"), client.session.takeCalls())
        idleFor(4000)
        router.addRoute(ROUTE)
        idle()
        assertEquals(listOf("start($ROUTE)"), client.session.takeCalls())
        client.session.connect("session-1")
        idle()
        assertEvents("CONNECTED", "started session-1")
    }

    @Test
    fun startSessionOnUnknownRoute() {
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", ROUTE) })
        idleFor(4999)
        assertEvents("CONNECTING", "starting")
        idleFor(1)
        assertEvents("NO_DEVICES_AVAILABLE", "startFailed 2150")
        assertNull(client.currentSession)
    }

    @Test
    fun startSessionWithoutRoute() {
        client.sessionManager.startSession(null)
        client.sessionManager.startSession(Bundle())
        assertEvents()
    }

    @Test
    fun startSessionOnOtherRoute() {
        val session = client.startSession("session-1")
        router.addRoute(OTHER_ROUTE)
        idle()
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", OTHER_ROUTE) })
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2158", "CONNECTING", "starting")
        assertTrue(session.session.isDisconnected)
        client.session.connect("session-2")
        idle()
        assertEvents("CONNECTED", "started session-2")
        assertEquals(OTHER_ROUTE, router.selectedRouteId)
    }

    @Test
    fun startOtherSessionOnSameRoute() {
        val session = client.startSession("session-1")
        client.sessionManager.startSession(Bundle().apply {
            putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", ROUTE)
            putString("CAST_INTENT_TO_CAST_SESSION_ID_KEY", "session-2")
        })
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2158", "CONNECTING", "starting")
        assertTrue(session.session.isDisconnected)
        assertEquals(ROUTE, router.selectedRouteId)
        // The route is selected already, so there won't be a callback
        client.session.connect("session-2")
        assertEvents("CONNECTED", "started session-2")
        assertEquals(emptyList<String>(), router.calls)
    }

    @Test
    fun wrappedCurrentSession() {
        assertNotNull(client.sessionManager.wrappedCurrentSession)
        assertNull(ObjectWrapper.unwrap(client.sessionManager.wrappedCurrentSession))
        val session = client.startSession("session-1")
        assertSame(session, ObjectWrapper.unwrap(client.sessionManager.wrappedCurrentSession))
        assertSame(client.sessionManager, ObjectWrapper.unwrap(client.sessionManager.wrappedThis))
    }

    @Test
    fun remainingTime() {
        val session = client.startSession("session-1")
        session.remainingTimeMs = 1234
        assertEquals(1234, session.impl.remainingTimeMs)
    }

    @Test
    fun lateCallsOfEndedSession() {
        val session = client.startSession("session-1")
        client.sessionManager.endCurrentSession(true, false)
        idle()
        client.takeEvents()
        session.session.notifySessionStarted("session-1")
        session.session.notifySessionResumed(true)
        session.session.notifySessionSuspended(1)
        session.session.notifySessionEnded(0)
        session.session.notifyFailedToStartSession(1)
        session.session.notifyFailedToResumeSession(1)
        assertEvents()
        assertTrue(session.session.isDisconnected)
        assertNoSession()
    }

    @Test
    fun sessionOfRouteThatIsConnectedWithoutBeingSelected() {
        router.addRoute(ROUTE)
        idle()
        client.takeEvents()
        router.routeConnects(ROUTE, OTHER_ROUTE)
        idle()
        assertEvents("CONNECTING", "starting")
        val session = client.session
        assertEquals(OTHER_ROUTE, session.session.routeId)
        session.connect("session-1")
        assertEvents("CONNECTED", "started session-1")
        assertSame(session, client.currentSession)
        router.routeDisconnects(ROUTE, OTHER_ROUTE, MediaRouter.UNSELECT_REASON_STOPPED)
        idle()
        assertEvents("NOT_CONNECTED", "ending", "ended 2154")
        assertEquals(listOf("disconnectRoute($ROUTE)"), router.calls)
        assertNoSession()
    }
}
