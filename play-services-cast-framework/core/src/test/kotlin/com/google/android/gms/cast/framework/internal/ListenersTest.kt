/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Cast SDK wraps a listener in a new binder each time it is added or removed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ListenersTest {
    private val client = CastClient()
    private val listener = Any()
    private val events = mutableListOf<String>()

    /** An app adds its listener in onResume() and removes it in onPause(). */
    private fun assertNoLeak(count: () -> Int, add: () -> Unit, remove: () -> Unit) {
        val before = count()
        repeat(100) {
            add()
            assertEquals(before + 1, count())
            add()
            assertEquals(before + 1, count())
            remove()
            assertEquals(before, count())
            remove()
            assertEquals(before, count())
        }
    }

    private fun countOf(owner: Any, field: String): () -> Int = {
        (owner.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(owner) as ListenerRegistry<*>).size()
    }

    @Test
    fun sessionManagerListener() = with(client.sessionManager) {
        assertNoLeak(
            countOf(this, "sessionManagerListeners"),
            { addSessionManagerListener(SessionManagerListenerBinder(listener)) },
            { removeSessionManagerListener(SessionManagerListenerBinder(listener)) }
        )
    }

    @Test
    fun castStateListener() = with(client.sessionManager) {
        assertNoLeak(
            countOf(this, "castStateListeners"),
            { addCastStateListener(CastStateListenerBinder(listener)) },
            { removeCastStateListener(CastStateListenerBinder(listener)) }
        )
    }

    @Test
    fun appVisibilityListener() = with(client.castContext) {
        assertNoLeak(
            countOf(this, "visibilityListeners"),
            { addVisibilityChangeListener(AppVisibilityListenerBinder(listener)) },
            { removeVisibilityChangeListener(AppVisibilityListenerBinder(listener)) }
        )
    }

    @Test
    fun discoveryManagerListener() = with(client.discoveryManager) {
        assertNoLeak(
            countOf(this, "listeners"),
            { addDiscoveryManagerListener(DiscoveryManagerListenerBinder(listener)) },
            { removeDiscoveryManagerListener(DiscoveryManagerListenerBinder(listener)) }
        )
    }

    @Test
    fun addedTwiceIsCalledOnce() {
        client.sessionManager.addCastStateListener(CastStateListenerBinder(listener) { events += "first" })
        client.sessionManager.addCastStateListener(CastStateListenerBinder(listener) { events += "second" })
        client.router.addRoute(ROUTE)
        idle()
        assertEquals(1, events.size)
    }

    @Test
    fun removedIsNotCalled() {
        client.sessionManager.addCastStateListener(CastStateListenerBinder(listener) { events += "state" })
        client.sessionManager.addSessionManagerListener(SessionManagerListenerBinder(listener) { events += it })
        client.sessionManager.removeCastStateListener(CastStateListenerBinder(listener))
        client.sessionManager.removeSessionManagerListener(SessionManagerListenerBinder(listener))
        client.startSession("session-1")
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun removingOneKeepsOthers() {
        val listeners = List(3) { Any() }
        listeners.forEachIndexed { i, it -> client.sessionManager.addCastStateListener(CastStateListenerBinder(it) { events += "$i" }) }
        client.sessionManager.removeCastStateListener(CastStateListenerBinder(listeners[1]))
        client.router.addRoute(ROUTE)
        idle()
        assertEquals(listOf("0", "2"), events)
    }

    @Test
    fun nullListener() {
        client.sessionManager.addSessionManagerListener(null)
        client.sessionManager.removeSessionManagerListener(null)
        client.sessionManager.addCastStateListener(null)
        client.sessionManager.removeCastStateListener(null)
        client.castContext.addVisibilityChangeListener(null)
        client.castContext.removeVisibilityChangeListener(null)
        client.discoveryManager.addDiscoveryManagerListener(null)
        client.discoveryManager.removeDiscoveryManagerListener(null)
    }

    @Test
    fun equalListeners() {
        // Functions which Kotlin converts to a listener are equal, but not the same
        val registry = ListenerRegistry<CastStateListenerBinder> { it.wrappedThis }
        registry.add(CastStateListenerBinder("listener"))
        registry.remove(CastStateListenerBinder(String("listener".toCharArray())))
        assertEquals(0, registry.size())
    }

    @Test
    fun listenerThatCanNotBeUnwrapped() {
        for (wrapped in listOf(null, ObjectWrapper.wrap(null), NotAnObjectWrapper())) {
            val registry = ListenerRegistry<CastStateListenerBinder> { wrapped }
            val binder = CastStateListenerBinder(listener)
            registry.add(binder)
            registry.add(CastStateListenerBinder(listener))
            assertEquals(2, registry.size())
            registry.remove(binder)
            assertEquals(1, registry.size())
        }
    }

    private class NotAnObjectWrapper : IObjectWrapper {
        override fun asBinder(): IBinder = object : Binder() {
            private val first = Any()
            private val second = Any()
        }
    }

    @Test
    fun changesWhileCalling() {
        val registry = ListenerRegistry<CastStateListenerBinder> { it.wrappedThis }
        val first = Any()
        val second = Any()
        registry.add(CastStateListenerBinder(first) {
            events += "first"
            registry.remove(CastStateListenerBinder(second))
            registry.add(CastStateListenerBinder(Any()) { events += "third" })
        })
        registry.add(CastStateListenerBinder(second) { events += "second" })
        registry.forEach("test") { it.onCastStateChanged(0) }
        assertEquals(listOf("first"), events)
        assertEquals(2, registry.size())
    }

    @Test
    fun failingListener() {
        val registry = ListenerRegistry<CastStateListenerBinder> { it.wrappedThis }
        registry.add(CastStateListenerBinder(Any()) { throw RemoteException() })
        registry.add(CastStateListenerBinder(Any()) { events += "second" })
        registry.forEach("test") { it.onCastStateChanged(0) }
        assertEquals(listOf("second"), events)
    }
}
