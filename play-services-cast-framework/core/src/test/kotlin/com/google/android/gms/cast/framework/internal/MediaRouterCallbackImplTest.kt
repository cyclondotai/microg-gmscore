/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.Bundle
import android.os.IBinder
import androidx.mediarouter.media.MediaRouter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.framework.withParcel
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MediaRouterCallbackImplTest {
    private val client = CastClient()
    private val provider = client.providers.getValue(CATEGORY)
    private val callback = MediaRouterCallbackImpl(client.sessionManager, provider)
    private val extras = client.router.extrasOf(ROUTE)

    init {
        client.router.addRoute(ROUTE)
        idle()
        client.takeEvents()
    }

    /** Calls a transaction like a client does. */
    private fun transact(code: Int, vararg args: Any) = withParcel { data ->
        withParcel { reply ->
            data.writeInterfaceToken("com.google.android.gms.cast.framework.internal.IMediaRouterCallback")
            for (arg in args) when (arg) {
                is String -> data.writeString(arg)
                is Int -> data.writeInt(arg)
                is Bundle -> {
                    data.writeInt(1)
                    arg.writeToParcel(data, 0)
                }
            }
            data.setDataPosition(0)
            assertTrue(callback.asBinder().transact(code, data, reply, 0))
            reply.setDataPosition(0)
            reply.readException()
            if (reply.dataAvail() > 0) reply.readInt() else 0
        }
    }

    private val version = IBinder.FIRST_CALL_TRANSACTION + 6

    @Test
    fun supportedVersion() {
        // The Cast SDK uses transactions 8, 9 and 10 only from these versions on
        assertTrue(transact(version) >= 220400000)
        assertTrue(transact(version) >= 251600000)
        assertEquals(261136000, transact(version))
    }

    @Test
    fun routeSelected() {
        transact(4, ROUTE, extras)
        assertEquals(listOf("CONNECTING", "starting"), client.takeEvents())
        assertEquals(ROUTE, client.session.session.routeId)
        assertEquals(ROUTE, client.session.impl.selectedRouteId)
        assertEquals(listOf("onStarting($ROUTE)", "start($ROUTE)"), client.session.takeCalls())
        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun routeSelectedWithRequestedRoute() {
        transact(8, ROUTE, "group-groupRoute", extras)
        assertEquals(listOf("CONNECTING", "starting"), client.takeEvents())
        assertEquals(ROUTE, client.session.session.routeId)
        assertEquals("group-groupRoute", client.session.impl.selectedRouteId)
        assertEquals(listOf("onStarting($ROUTE)", "start($ROUTE)"), client.session.takeCalls())
    }

    @Test
    fun routeUnselected() {
        transact(8, ROUTE, ROUTE, extras)
        client.session.connect("session-1")
        client.takeEvents()
        transact(6, ROUTE, extras, MediaRouter.UNSELECT_REASON_STOPPED)
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2154"), client.takeEvents())
        assertNull(client.currentSession)
    }

    @Test
    fun routeUnselectedLegacy() {
        transact(4, ROUTE, extras)
        client.session.connect("session-1")
        client.takeEvents()
        transact(5, ROUTE, extras)
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2157"), client.takeEvents())
    }

    @Test
    fun otherRouteUnselected() {
        transact(8, ROUTE, "group-groupRoute", extras)
        client.session.connect("session-1")
        client.takeEvents()
        transact(6, OTHER_ROUTE, extras, MediaRouter.UNSELECT_REASON_STOPPED)
        assertEquals(emptyList<String>(), client.takeEvents())
        transact(6, "group-groupRoute", extras, MediaRouter.UNSELECT_REASON_STOPPED)
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2154"), client.takeEvents())
    }

    @Test
    fun routeConnectedAndDisconnected() {
        transact(9, ROUTE, "group-groupRoute", extras)
        assertEquals(listOf("CONNECTING", "starting"), client.takeEvents())
        assertEquals(ROUTE, client.session.session.routeId)
        assertEquals("group-groupRoute", client.session.impl.selectedRouteId)
        client.session.connect("session-1")
        assertEquals(listOf("CONNECTED", "started session-1"), client.takeEvents())
        transact(10, ROUTE, ROUTE, extras, MediaRouter.UNSELECT_REASON_STOPPED)
        assertEquals(emptyList<String>(), client.takeEvents())
        transact(10, ROUTE, "group-groupRoute", extras, MediaRouter.UNSELECT_REASON_DISCONNECTED)
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2156"), client.takeEvents())
        assertNull(client.currentSession)
    }

    @Test
    fun routeConnectedTwice() {
        transact(9, ROUTE, ROUTE, extras)
        transact(9, ROUTE, ROUTE, extras)
        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun routeSelectedAndConnected() {
        transact(8, ROUTE, ROUTE, extras)
        transact(9, ROUTE, ROUTE, extras)
        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun routeAdded() = assertStartsSessionOnAvailableRoute(1)

    @Test
    fun routeChanged() = assertStartsSessionOnAvailableRoute(2)

    private fun assertStartsSessionOnAvailableRoute(code: Int) {
        client.sessionManager.startSession(Bundle().apply { putString("CAST_INTENT_TO_CAST_ROUTE_ID_KEY", OTHER_ROUTE) })
        val session = client.session
        session.takeCalls()
        transact(code, ROUTE, extras)
        assertEquals(emptyList<String>(), session.takeCalls())
        transact(code, OTHER_ROUTE, client.router.extrasOf(OTHER_ROUTE))
        assertEquals(listOf("start($OTHER_ROUTE)"), session.takeCalls())
        transact(code, OTHER_ROUTE, client.router.extrasOf(OTHER_ROUTE))
        assertEquals(emptyList<String>(), session.takeCalls())
    }

    @Test
    fun groupChanged() {
        transact(8, ROUTE, "group-groupRoute", extras)
        client.session.connect("session-1")
        client.session.takeCalls()
        transact(2, "group-groupRoute", client.router.extrasOf("changed"))
        // Not for the 12451000 of the Cast SDK, whose ISessionProxy doesn't have this method in all versions
        assertEquals(emptyList<String>(), client.session.takeCalls())
    }

    @Test
    fun routeRemoved() {
        transact(4, ROUTE, extras)
        client.session.connect("session-1")
        client.takeEvents()
        transact(3, ROUTE, extras)
        assertEquals(emptyList<String>(), client.takeEvents())
        assertSame(client.session, client.currentSession)
    }
}
