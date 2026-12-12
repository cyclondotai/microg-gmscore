/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.os.RemoteException
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastContextImplTest {
    private val application = RuntimeEnvironment.getApplication()
    private val otherCategory = CATEGORY.replace(APP_ID, "233637DE")
    private val visibilityEvents = mutableListOf<String>()

    private fun CastClient.listen() = castContext.addVisibilityChangeListener(AppVisibilityListenerBinder(this@CastContextImplTest) { visibilityEvents += it })

    private fun setProcessInForeground(inForeground: Boolean) {
        val processes = ActivityManager.RunningAppProcessInfo(application.packageName, 1234, null).apply {
            importance = if (inForeground) ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND else ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        }
        shadowOf(application.getSystemService(ActivityManager::class.java)).setProcesses(listOf(processes))
    }

    @Test
    fun visibility() {
        setProcessInForeground(false)
        val client = CastClient()
        client.listen()
        assertFalse(client.castContext.isApplicationVisible)
        assertFalse(client.castContext.hasActivityInRecents())
        assertEquals(listOf<Int?>(0, 0), client.router.flags)

        val activity = Robolectric.buildActivity(Activity::class.java).create()
        assertFalse(client.castContext.isApplicationVisible)
        activity.start()
        assertTrue(client.castContext.isApplicationVisible)
        assertTrue(client.castContext.hasActivityInRecents())
        assertEquals(listOf("foreground"), visibilityEvents)
        assertEquals(listOf<Int?>(4, 4), client.router.flags)

        // Another activity is started before the first one is stopped
        val otherActivity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        activity.stop()
        assertEquals(listOf("foreground"), visibilityEvents)

        otherActivity.pause().stop()
        assertFalse(client.castContext.isApplicationVisible)
        assertEquals(listOf("foreground", "background"), visibilityEvents)
        assertEquals(listOf<Int?>(0, 0), client.router.flags)

        otherActivity.restart().start()
        assertEquals(listOf("foreground", "background", "foreground"), visibilityEvents)
    }

    @Test
    fun visibilityIfActivityWasStartedBefore() {
        Robolectric.buildActivity(Activity::class.java).setup()
        setProcessInForeground(true)
        val client = CastClient()
        assertTrue(client.castContext.isApplicationVisible)
        assertEquals(listOf<Int?>(4, 4), client.router.flags)
    }

    @Test
    fun removedVisibilityListener() {
        setProcessInForeground(false)
        val client = CastClient()
        client.listen()
        client.castContext.removeVisibilityChangeListener(AppVisibilityListenerBinder(this))
        Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(emptyList<String>(), visibilityEvents)
    }

    @Test
    fun sessionIsKeptInBackground() {
        setProcessInForeground(false)
        val client = CastClient()
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val session = client.startSession("session-1")
        activity.pause().stop()
        assertTrue(session.session.isConnected)
        client.router.userUnselects()
        idle()
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2154"), client.takeEvents())
    }

    @Test
    fun sessionIsResumedInForeground() {
        val client = CastClient()
        client.startSession("session-1")
        setProcessInForeground(false)
        val restarted = client.killAndRestart()
        assertEquals(emptyList<String>(), restarted.takeEvents())
        Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(listOf("CONNECTING", "resuming session-1"), restarted.takeEvents())
    }

    @Test
    fun createdOnBackgroundThread() {
        val router = FakeMediaRouter().apply { addRoute(ROUTE) }
        idle()
        val module = CastDynamiteModuleImpl()
        val binders = mapOf(CATEGORY to FakeSessionProvider(module, castOptions(), CATEGORY).asBinder())
        var result: Result<CastContextImpl>? = null
        // The router throws if it's used on this thread
        Thread { result = runCatching { module.newCastContextImpl(ObjectWrapper.wrap(application), castOptions(), router, binders) as CastContextImpl } }.apply { start() }.join()
        val castContext = result!!.getOrThrow()
        assertEquals(CastState.NO_DEVICES_AVAILABLE, castContext.sessionManagerImpl.castState)
        idle()
        assertEquals(CastState.NOT_CONNECTED, castContext.sessionManagerImpl.castState)
        assertEquals(listOf<Int?>(4, 4), router.flags)
    }

    @Test
    fun contextWithoutApplication() {
        val context = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context? = null
        }
        val castContext = CastDynamiteModuleImpl().newCastContextImpl(ObjectWrapper.wrap(context), castOptions(), FakeMediaRouter(), emptyMap<Any, Any>())
        assertFalse(castContext.isApplicationVisible)
        castContext.destroy()
    }

    @Test
    fun missingArguments() {
        val module = CastDynamiteModuleImpl()
        val context = ObjectWrapper.wrap(application)
        assertThrows(RemoteException::class.java) { module.newCastContextImpl(null, castOptions(), FakeMediaRouter(), null) }
        assertThrows(RemoteException::class.java) { module.newCastContextImpl(ObjectWrapper.wrap("context"), castOptions(), FakeMediaRouter(), null) }
        assertThrows(RemoteException::class.java) { module.newCastContextImpl(context, null, FakeMediaRouter(), null) }
        assertThrows(RemoteException::class.java) { module.newCastContextImpl(context, castOptions(), null, null) }
        assertNotNull(module.newCastContextImpl(context, castOptions(), FakeMediaRouter(), null))
    }

    @Test
    fun setReceiverApplicationId() {
        val client = CastClient()
        val session = client.startSession("session-1")
        val otherProvider = FakeSessionProvider(client.module, client.options, otherCategory)
        client.castContext.setReceiverApplicationId("233637DE", mapOf(otherCategory to otherProvider.asBinder()))
        idle()
        assertEquals(listOf("end(true)", "stopApplication(session-1)", "closeConnection(2160)"), session.takeCalls())
        assertEquals(listOf("NOT_CONNECTED", "ending", "ended 2160", "NO_DEVICES_AVAILABLE"), client.takeEvents())
        assertTrue(client.router.isDefaultRouteSelected)
        assertEquals(listOf(otherCategory), client.castContext.mergedSelector.controlCategories)
        assertSame(otherProvider, client.castContext.defaultSessionProvider)
        assertEquals(listOf<Int?>(4, 4), client.router.flags)

        client.router.addRoute(OTHER_ROUTE, otherCategory)
        client.router.userSelects(OTHER_ROUTE)
        idle()
        assertEquals(listOf("NOT_CONNECTED", "CONNECTING", "starting"), client.takeEvents())
        assertEquals(1, otherProvider.sessions.size)
    }

    @Test
    fun setSameReceiverApplicationId() {
        val client = CastClient()
        val session = client.startSession("session-1")
        val provider = FakeSessionProvider(client.module, client.options, CATEGORY)
        client.castContext.setReceiverApplicationId(APP_ID, mapOf(CATEGORY to provider.asBinder()))
        idle()
        assertEquals(emptyList<String>(), client.takeEvents())
        assertSame(session, client.currentSession)
        assertSame(provider, client.castContext.defaultSessionProvider)
    }

    @Test
    fun setReceiverApplicationIdToRouteKnownBefore() {
        val client = CastClient()
        client.router.addRoute(ROUTE, otherCategory)
        idle()
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
        client.castContext.setReceiverApplicationId("233637DE", mapOf(otherCategory to FakeSessionProvider(client.module, client.options, otherCategory).asBinder()))
        assertEquals("NOT_CONNECTED", client.castState)
        client.castContext.setReceiverApplicationId(null, null)
        assertEquals("NO_DEVICES_AVAILABLE", client.castState)
        assertNull(client.castContext.defaultSessionProvider)
    }

    @Test
    fun defaultSessionProviderWithNamespaces() {
        val category = "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845/urn:x-cast:com.example//ALLOW_IPV6"
        val client = CastClient(castOptions(namespaces = listOf("urn:x-cast:com.example")), listOf(CATEGORY, category))
        assertEquals(category, client.castContext.defaultSessionProvider!!.category)
    }

    @Test
    fun destroy() {
        setProcessInForeground(false)
        val client = CastClient()
        client.listen()
        client.castContext.destroy()
        assertTrue(client.router.registeredSelectors.isEmpty())
        Robolectric.buildActivity(Activity::class.java).setup()
        idle()
        assertEquals(emptyList<String>(), visibilityEvents)
        assertTrue(client.router.registeredSelectors.isEmpty())
        client.castContext.destroy()
    }

    @Test
    fun destroyRightAfterCreation() {
        val castContext = CastDynamiteModuleImpl().newCastContextImpl(ObjectWrapper.wrap(application), castOptions(), FakeMediaRouter(), null)
        castContext.destroy()
        idle()
        assertFalse(castContext.isApplicationVisible)
    }

    @Test
    fun others() {
        val castContext = CastClient().castContext
        castContext.onActivityResumed(null)
        castContext.onActivityPaused(null)
        castContext.setCustomMediaRouteDialogFactorySetUp(true)
        assertEquals(261136000, castContext.supportedVersion)
        assertSame(castContext, ObjectWrapper.unwrap(castContext.wrappedThis))
        assertSame(castContext.sessionManagerImpl, castContext.sessionManagerImpl)
        assertSame(castContext.discoveryManagerImpl, castContext.discoveryManagerImpl)
    }
}
