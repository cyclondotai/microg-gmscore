/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.content.Context
import android.os.AsyncTask
import android.os.Looper
import android.os.RemoteException
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@Suppress("DEPRECATION")
class CastDynamiteModuleImplTest {
    private val context = ObjectWrapper.wrap<Context>(RuntimeEnvironment.getApplication())
    private val service = ObjectWrapper.wrap(Robolectric.buildService(TestService::class.java).get())

    private class Task : AsyncTask<Void, Void, Void>() {
        override fun doInBackground(vararg params: Void): Void? = null
    }

    /** How the Cast SDK gets the module. */
    private fun module(): ICastDynamiteModule {
        val module = Class.forName("com.google.android.gms.cast.framework.internal.CastDynamiteModuleImpl").newInstance()
        return ICastDynamiteModule.Stub.asInterface(module as ICastDynamiteModule.Stub)
    }

    @Test
    fun version() = assertEquals(261136000, module().version)

    @Test
    fun createsEverything() {
        val module = module()
        val castContext = module.newCastContextImpl(context, castOptions(), FakeMediaRouter(), emptyMap<Any, Any>())
        val session = FakeCastSession(CastDynamiteModuleImpl(), castOptions(), CATEGORY, null)
        assertTrue(castContext is CastContextImpl)
        assertTrue(session.session is SessionImpl)
        assertTrue(session.castSession is CastSessionImpl)
        assertTrue(module.newMediaNotificationServiceImpl(service, castContext.wrappedThis, null, null) is MediaNotificationServiceImpl)
        assertTrue(module.newReconnectionServiceImpl(service, castContext.sessionManagerImpl.wrappedThis, castContext.discoveryManagerImpl.wrappedThis) is ReconnectionServiceImpl)
        assertTrue(module.newFetchBitmapTaskImpl(ObjectWrapper.wrap(Task()), null, 0, 0, false, 0, 0, 0, 0) is FetchBitmapTaskImpl)
        assertTrue(module.newFetchBitmapTaskImplV2(context, ObjectWrapper.wrap(Task()), null, 0, 0, false, 0, 0, 0, 0) is FetchBitmapTaskImpl)
    }

    /** Clients are prepared for a RemoteException, anything else crashes them. */
    @Test
    fun missingArguments() {
        val module = module()
        for (wrapper in listOf(null, ObjectWrapper.wrap(null), ObjectWrapper.wrap("something else"))) {
            assertThrows(RemoteException::class.java) { module.newMediaNotificationServiceImpl(wrapper, null, null, null) }
            assertThrows(RemoteException::class.java) { module.newReconnectionServiceImpl(wrapper, null, null) }
            assertThrows(RemoteException::class.java) { module.newReconnectionServiceImpl(service, wrapper, wrapper) }
            assertThrows(RemoteException::class.java) { module.newFetchBitmapTaskImpl(wrapper, null, 0, 0, false, 0, 0, 0, 0) }
            assertThrows(RemoteException::class.java) { module.newFetchBitmapTaskImplV2(context, wrapper, null, 0, 0, false, 0, 0, 0, 0) }
        }
    }

    @Test
    fun newSession() {
        val session = FakeCastSession(CastDynamiteModuleImpl(), castOptions(), CATEGORY, "session-1").session
        assertEquals(CATEGORY, session.category)
        assertEquals("session-1", session.sessionId)
        assertNull(session.routeId)
        assertEquals(261136000, session.supportedVersion)
        assertEquals(0, session.sessionStartType)
        assertTrue(session.isDisconnected)
        assertFalse(session.isConnected || session.isConnecting || session.isDisconnecting || session.isResuming || session.isSuspended)
        assertSame(session, ObjectWrapper.unwrap(session.wrappedObject))
        assertTrue(Looper.getMainLooper().isCurrentThread)
    }
}
