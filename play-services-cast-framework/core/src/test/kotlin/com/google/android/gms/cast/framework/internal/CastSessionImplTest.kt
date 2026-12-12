/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.RemoteException
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.ICastConnectionController
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastSessionImplTest {
    private fun startSession(options: CastOptions = castOptions()) = CastClient(options).startSession("session-1")

    private fun selectRoute(client: CastClient): FakeCastSession {
        client.router.addRoute(ROUTE)
        client.router.userSelects(ROUTE)
        idle()
        client.takeEvents()
        return client.session.apply { takeCalls() }
    }

    @Test
    fun connectionFailedPropagatesErrorCode() {
        for (error in listOf(ConnectionResult.NETWORK_ERROR, ConnectionResult.INTERNAL_ERROR, ConnectionResult.TIMEOUT, ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED, 2000)) {
            val client = CastClient()
            val session = selectRoute(client)
            session.castSession.onConnectionFailed(ConnectionResult(error))
            assertEquals(listOf("closeConnection($error)"), session.takeCalls())
            assertEquals(listOf("NOT_CONNECTED", "startFailed $error"), client.takeEvents())
            client.castContext.destroy()
        }
    }

    @Test
    fun connectionFailedWithoutResult() {
        val client = CastClient()
        selectRoute(client).castSession.onConnectionFailed(null)
        assertEquals(listOf("NOT_CONNECTED", "startFailed 13"), client.takeEvents())
    }

    @Test
    fun connectionFailedWhileEnding() {
        val client = CastClient()
        val session = client.startSession("session-1")
        session.endsAsynchronously = true
        client.sessionManager.endCurrentSession(true, false)
        client.takeEvents()
        session.castSession.onConnectionFailed(ConnectionResult(ConnectionResult.NETWORK_ERROR))
        // The app ended the session, so that's why it's over
        assertEquals(listOf("ended 2161"), client.takeEvents())
    }

    @Test
    fun disconnect() {
        val session = startSession()
        session.castSession.disconnectFromDevice(false, 0)
        assertEquals(listOf("closeConnection(0)"), session.takeCalls())
    }

    @Test
    fun disconnectAndStop() {
        val session = startSession()
        session.castSession.disconnectFromDevice(true, 0)
        assertEquals(listOf("stopApplication(session-1)", "closeConnection(0)"), session.takeCalls())
        // Stopped already
        session.castSession.disconnectFromDevice(true, 0)
        assertEquals(listOf("closeConnection(0)"), session.takeCalls())
    }

    @Test
    fun disconnectAndStopAccordingToOptions() {
        val session = startSession(castOptions(stopWhenEnding = true))
        session.castSession.disconnectFromDevice(false, 0)
        assertEquals(listOf("stopApplication(session-1)", "closeConnection(0)"), session.takeCalls())
    }

    @Test
    fun setStopReceiverApplicationWhenEndingSession() {
        val options = castOptions(stopWhenEnding = false)
        val client = CastClient(options)
        val session = client.startSession("session-1")
        session.castSession.setStopReceiverApplicationWhenEndingSession(true)
        client.router.userUnselects()
        idle()
        assertEquals(listOf("end(false)", "stopApplication(session-1)", "closeConnection(2154)"), session.takeCalls())

        val otherSession = client.startSession("session-2")
        otherSession.castSession.setStopReceiverApplicationWhenEndingSession(false)
        client.router.userUnselects()
        idle()
        assertEquals(listOf("end(false)", "closeConnection(2154)"), otherSession.takeCalls())
        assertFalse(options.stopReceiverApplicationWhenEndingSession)
    }

    @Test
    fun applicationThatIsNotConnectedIsNotStopped() {
        val client = CastClient(castOptions(stopWhenEnding = true))
        val session = selectRoute(client)
        session.deviceConnects()
        session.takeCalls()
        client.sessionManager.endCurrentSession(true, true)
        assertEquals(listOf("end(true)", "closeConnection(2161)"), session.takeCalls())
    }

    @Test
    fun launchOptions() {
        val launchOptions = LaunchOptions()
        for (options in listOf(castOptions(launchOptions = launchOptions), castOptions(launchOptions = null))) {
            var launched: LaunchOptions? = null
            val client = CastClient(options)
            val session = selectRoute(client)
            val controller = object : ICastConnectionController.Stub() {
                override fun joinApplication(applicationId: String?, sessionId: String?) = fail()
                override fun launchApplication(applicationId: String?, options: LaunchOptions?) {
                    launched = options
                }

                override fun stopApplication(sessionId: String?) = fail()
                override fun closeConnection(reason: Int) = fail()
                override fun getSupportedVersion(): Int = 12451000
            }
            client.module.newCastSessionImpl(options, session.session.wrappedObject, controller).onConnected(null)
            assertEquals(LaunchOptions(), launched)
            client.castContext.destroy()
        }
    }

    @Test
    fun sessionOfSomethingElse() {
        val module = CastDynamiteModuleImpl()
        for (session in listOf(null, ObjectWrapper.wrap(null), ObjectWrapper.wrap("session"))) {
            assertThrows(RemoteException::class.java) { module.newCastSessionImpl(castOptions(), session, null) }
        }
    }
}
