/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DiscoveryManagerImplTest {
    private val otherCategory = CATEGORY.replace(APP_ID, "233637DE")
    private val availabilities = mutableListOf<Boolean>()

    private fun selector(vararg categories: String) = MediaRouteSelector.Builder().apply { categories.forEach { addControlCategory(it) } }.build()

    private fun CastClient.listen() = discoveryManager.addDiscoveryManagerListener(DiscoveryManagerListenerBinder(this@DiscoveryManagerImplTest) { availabilities += it })

    @Test
    fun singleCategory() {
        val client = CastClient()
        assertEquals(listOf(selector(CATEGORY), selector(CATEGORY)), client.router.registeredSelectors)
        assertEquals(selector(CATEGORY), MediaRouteSelector.fromBundle(client.castContext.mergedSelectorAsBundle))
        assertEquals(listOf<Int?>(MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY), client.router.flags)
    }

    @Test
    fun severalCategories() {
        val client = CastClient(categories = listOf(CATEGORY, otherCategory))
        assertEquals(listOf(selector(CATEGORY), selector(otherCategory), selector(CATEGORY, otherCategory)), client.router.registeredSelectors)
        assertEquals(selector(CATEGORY, otherCategory), MediaRouteSelector.fromBundle(client.castContext.mergedSelectorAsBundle))
        assertEquals(List(3) { MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY }, client.router.flags)

        client.router.addRoute(ROUTE, otherCategory)
        client.router.userSelects(ROUTE)
        idle()
        assertTrue(client.providers.getValue(CATEGORY).sessions.isEmpty())
        assertEquals(1, client.providers.getValue(otherCategory).sessions.size)
    }

    @Test
    fun routeForSeveralCategories() {
        val client = CastClient(categories = listOf(CATEGORY, otherCategory))
        client.router.addRoute(ROUTE, setOf(CATEGORY, otherCategory))
        client.router.userSelects(ROUTE)
        idle()
        assertEquals(1, client.sessions.size)
    }

    @Test
    fun noCategories() {
        val client = CastClient(categories = emptyList())
        assertTrue(client.discoveryManager.mergedSelector.isEmpty)
        client.discoveryManager.stopDiscovery()
        client.discoveryManager.startDiscovery()
        client.router.addRoute(ROUTE)
        idle()
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
        assertEquals(listOf<Int?>(null), client.router.flags)
    }

    @Test
    fun startAndStopDiscovery() {
        val client = CastClient()
        client.discoveryManager.stopDiscovery()
        // Still added, or the client would not notice what happens to the selected route
        assertEquals(listOf<Int?>(0, 0), client.router.flags)
        client.discoveryManager.stopDiscovery()
        assertEquals(listOf<Int?>(0, 0), client.router.flags)
        client.discoveryManager.startDiscovery()
        assertEquals(listOf<Int?>(4, 4), client.router.flags)
        client.discoveryManager.startDiscovery()
        assertEquals(listOf<Int?>(4, 4), client.router.flags)
    }

    @Test
    fun availability() {
        val client = CastClient()
        client.listen()
        client.router.addRoute(ROUTE)
        idle()
        assertEquals(listOf(true), availabilities)
        assertEquals("NOT_CONNECTED", client.castState)
        client.router.addRoute(OTHER_ROUTE)
        client.router.changeRoute(ROUTE)
        client.router.removeRoute(ROUTE)
        idle()
        assertEquals(listOf(true), availabilities)
        client.router.removeRoute(OTHER_ROUTE)
        idle()
        assertEquals(listOf(true, false), availabilities)
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
    }

    @Test
    fun routeOfOtherApplication() {
        val client = CastClient()
        client.listen()
        client.router.addRoute(ROUTE, otherCategory)
        client.router.userSelects(ROUTE)
        idle()
        assertEquals(emptyList<Boolean>(), availabilities)
        assertTrue(client.sessions.isEmpty())
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
    }

    @Test
    fun routeDiscoveredBefore() {
        // MediaRouter only tells about routes that are added after the callback
        val router = FakeMediaRouter().apply { addRoute(ROUTE) }
        idle()
        val client = CastClient(router = router)
        assertEquals("NOT_CONNECTED", client.castState)
    }

    @Test
    fun routeMatchingAfterUnforwardedChangeIsPolled() {
        val client = CastClient()
        client.listen()
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
        client.router.addRouteSilently(ROUTE)
        idleFor(DiscoveryManagerImpl.AVAILABILITY_POLL_INTERVAL_MS)
        assertEquals(listOf(true), availabilities)
        assertEquals("NOT_CONNECTED", client.castState)

        client.discoveryManager.stopDiscovery()
        client.router.removeRoute(ROUTE)
        idle()
        assertEquals(listOf(true, false), availabilities)
        client.router.addRouteSilently(ROUTE)
        idleFor(DiscoveryManagerImpl.AVAILABILITY_POLL_INTERVAL_MS * 3)
        // Polling stopped after stopDiscovery()
        assertEquals(listOf(true, false), availabilities)
    }

    @Test
    fun wrappedThis() {
        val client = CastClient()
        assertSame(client.discoveryManager, ObjectWrapper.unwrap(client.discoveryManager.wrappedThis))
    }
}
