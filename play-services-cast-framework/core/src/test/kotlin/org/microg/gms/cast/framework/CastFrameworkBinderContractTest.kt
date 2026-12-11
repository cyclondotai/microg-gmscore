/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.framework

import android.os.Bundle
import android.os.IBinder
import com.google.android.gms.cast.framework.*
import com.google.android.gms.cast.framework.internal.ICastDynamiteModule
import com.google.android.gms.cast.framework.internal.IMediaRouter
import com.google.android.gms.cast.framework.internal.IMediaRouterCallback
import com.google.android.gms.cast.framework.media.IImagePicker
import com.google.android.gms.cast.framework.media.IMediaNotificationService
import com.google.android.gms.cast.framework.media.INotificationActionsProvider
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTask
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTaskProgressPublisher
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.dynamite.descriptors.com.google.android.gms.cast.framework.dynamite.ModuleDescriptor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The binder transactions of play-services-cast-framework 19.0.0 to 23.0.0 and Google Play Services 26.11.36.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastFrameworkBinderContractTest {
    @Test
    fun moduleDescriptor() {
        // This is how the dynamite loader finds the version
        val descriptor = Class.forName("com.google.android.gms.dynamite.descriptors.com.google.android.gms.cast.framework.dynamite.ModuleDescriptor")
        assertEquals(261136000, descriptor.getDeclaredField("MODULE_VERSION").getInt(null))
        assertEquals("com.google.android.gms.cast.framework.dynamite", ModuleDescriptor.MODULE_ID)
    }

    @Test
    fun castDynamiteModule() = assertEquals(
        listOf(
            "1 ICastContext newCastContextImpl(IObjectWrapper, CastOptions, IMediaRouter, Map)",
            "2 ISession newSessionImpl(String, String, ISessionProxy)",
            "3 ICastSession newCastSessionImpl(CastOptions, IObjectWrapper, ICastConnectionController)",
            "4 IMediaNotificationService newMediaNotificationServiceImpl(IObjectWrapper, IObjectWrapper, IObjectWrapper, CastMediaOptions)",
            "5 IReconnectionService newReconnectionServiceImpl(IObjectWrapper, IObjectWrapper, IObjectWrapper)",
            "6 IFetchBitmapTask newFetchBitmapTaskImpl(IObjectWrapper, IFetchBitmapTaskProgressPublisher, int, int, boolean, long, int, int, int)",
            "7 IFetchBitmapTask newFetchBitmapTaskImplV2(IObjectWrapper, IObjectWrapper, IFetchBitmapTaskProgressPublisher, int, int, boolean, long, int, int, int)",
            "8 int getVersion()",
        ), transactionsOf(ICastDynamiteModule::class.java)
    )

    @Test
    fun castContext() = assertEquals(
        listOf(
            "1 Bundle getMergedSelectorAsBundle()",
            "2 boolean isApplicationVisible()",
            "3 void addVisibilityChangeListener(IAppVisibilityListener)",
            "4 void removeVisibilityChangeListener(IAppVisibilityListener)",
            "5 ISessionManager getSessionManagerImpl()",
            "6 IDiscoveryManager getDiscoveryManagerImpl()",
            "7 void destroy()",
            "8 void onActivityResumed(IObjectWrapper)",
            "9 void onActivityPaused(IObjectWrapper)",
            "10 IObjectWrapper getWrappedThis()",
            "11 void setReceiverApplicationId(String, Map)",
            "12 boolean hasActivityInRecents()",
            "13 int getSupportedVersion()",
            "14 void setCustomMediaRouteDialogFactorySetUp(boolean)",
        ), transactionsOf(ICastContext::class.java)
    )

    @Test
    fun sessionManager() = assertEquals(
        listOf(
            "1 IObjectWrapper getWrappedCurrentSession()",
            "2 void addSessionManagerListener(ISessionManagerListener)",
            "3 void removeSessionManagerListener(ISessionManagerListener)",
            "4 void addCastStateListener(ICastStateListener)",
            "5 void removeCastStateListener(ICastStateListener)",
            "6 void endCurrentSession(boolean, boolean)",
            "7 IObjectWrapper getWrappedThis()",
            "8 int getCastState()",
            "9 void startSession(Bundle)",
        ), transactionsOf(ISessionManager::class.java)
    )

    @Test
    fun sessionManagerListener() = assertEquals(
        listOf(
            "1 IObjectWrapper getWrappedThis()",
            "2 void onSessionStarting(IObjectWrapper)",
            "3 void onSessionStarted(IObjectWrapper, String)",
            "4 void onSessionStartFailed(IObjectWrapper, int)",
            "5 void onSessionEnding(IObjectWrapper)",
            "6 void onSessionEnded(IObjectWrapper, int)",
            "7 void onSessionResuming(IObjectWrapper, String)",
            "8 void onSessionResumed(IObjectWrapper, boolean)",
            "9 void onSessionResumeFailed(IObjectWrapper, int)",
            "10 void onSessionSuspended(IObjectWrapper, int)",
            "11 int getSupportedVersion()",
        ), transactionsOf(ISessionManagerListener::class.java)
    )

    @Test
    fun castStateListener() = assertEquals(
        listOf("1 IObjectWrapper getWrappedThis()", "2 void onCastStateChanged(int)", "3 int getSupportedVersion()"),
        transactionsOf(ICastStateListener::class.java)
    )

    @Test
    fun appVisibilityListener() = assertEquals(
        listOf("1 IObjectWrapper getThisObject()", "2 void onAppEnteredForeground()", "3 void onAppEnteredBackground()", "4 int getSupportedVersion()"),
        transactionsOf(IAppVisibilityListener::class.java)
    )

    @Test
    fun session() = assertEquals(
        listOf(
            "1 IObjectWrapper getWrappedObject()",
            "2 String getCategory()",
            "3 String getSessionId()",
            "4 String getRouteId()",
            "5 boolean isConnected()",
            "6 boolean isConnecting()",
            "7 boolean isDisconnecting()",
            "8 boolean isDisconnected()",
            "9 boolean isResuming()",
            "10 boolean isSuspended()",
            "11 void notifySessionStarted(String)",
            "12 void notifyFailedToStartSession(int)",
            "13 void notifySessionEnded(int)",
            "14 void notifySessionResumed(boolean)",
            "15 void notifyFailedToResumeSession(int)",
            "16 void notifySessionSuspended(int)",
            "17 int getSupportedVersion()",
            "18 int getSessionStartType()",
        ), transactionsOf(ISession::class.java)
    )

    @Test
    fun sessionProxy() = assertEquals(
        listOf(
            "1 IObjectWrapper getWrappedSession()",
            "2 void start(Bundle)",
            "3 void resume(Bundle)",
            "4 void end(boolean)",
            "5 long getSessionRemainingTimeMs()",
            "6 int getSupportedVersion()",
            "7 void onStarting(Bundle)",
            "8 void onResuming(Bundle)",
            "9 void onRouteInfoUpdated(Bundle)",
        ), transactionsOf(ISessionProxy::class.java)
    )

    @Test
    fun sessionProvider() = assertEquals(
        listOf("1 IObjectWrapper getSession(String)", "2 boolean isSessionRecoverable()", "3 String getCategory()", "4 int getSupportedVersion()"),
        transactionsOf(ISessionProvider::class.java)
    )

    @Test
    fun castSession() = assertEquals(
        listOf(
            "1 void onConnected(Bundle)",
            "2 void onConnectionSuspended(int)",
            "3 void onConnectionFailed(ConnectionResult)",
            "4 void onApplicationConnectionSuccess(ApplicationMetadata, String, String, boolean)",
            "5 void onApplicationConnectionFailure(int)",
            "6 void disconnectFromDevice(boolean, int)",
            "7 void setStopReceiverApplicationWhenEndingSession(boolean)",
        ), transactionsOf(ICastSession::class.java)
    )

    @Test
    fun castConnectionController() = assertEquals(
        listOf(
            "1 void joinApplication(String, String)",
            "2 void launchApplication(String, LaunchOptions)",
            "3 void stopApplication(String)",
            "4 void closeConnection(int)",
            "5 int getSupportedVersion()",
        ), transactionsOf(ICastConnectionController::class.java)
    )

    @Test
    fun discoveryManager() {
        assertEquals(
            listOf(
                "1 void startDiscovery()",
                "2 void stopDiscovery()",
                "3 void addDiscoveryManagerListener(IDiscoveryManagerListener)",
                "4 void removeDiscoveryManagerListener(IDiscoveryManagerListener)",
                "5 IObjectWrapper getWrappedThis()",
            ), transactionsOf(IDiscoveryManager::class.java)
        )
        assertEquals(
            listOf("1 IObjectWrapper getWrappedThis()", "2 void onDeviceAvailabilityChanged(boolean)"),
            transactionsOf(IDiscoveryManagerListener::class.java)
        )
    }

    @Test
    fun mediaRouter() = assertEquals(
        listOf(
            "1 void registerMediaRouterCallbackImpl(Bundle, IMediaRouterCallback)",
            "2 void addCallback(Bundle, int)",
            "3 void removeCallback(Bundle)",
            "4 boolean isRouteAvailable(Bundle, int)",
            "5 void selectRouteById(String)",
            "6 void selectDefaultRoute()",
            "7 boolean isDefaultRouteSelected()",
            "8 Bundle getRouteInfoExtrasById(String)",
            "9 String getSelectedRouteId()",
            "10 int getSupportedVersion()",
            "11 void clearCallbacks()",
            "12 boolean isBluetoothRouteSelected()",
            "13 void unselect(int)",
            "14 void disconnectRoute(String)",
        ), transactionsOf(IMediaRouter::class.java)
    )

    @Test
    fun mediaRouterCallback() = assertEquals(
        listOf(
            "1 void onRouteAdded(String, Bundle)",
            "2 void onRouteChanged(String, Bundle)",
            "3 void onRouteRemoved(String, Bundle)",
            "4 void onRouteSelected(String, Bundle)",
            "5 void onRouteUnselectedLegacy(String, Bundle)",
            "6 void onRouteUnselected(String, Bundle, int)",
            "7 int getSupportedVersion()",
            "8 void onRouteSelectedWithRequestedRoute(String, String, Bundle)",
            "9 void onRouteConnected(String, String, Bundle)",
            "10 void onRouteDisconnected(String, String, Bundle, int)",
        ), transactionsOf(IMediaRouterCallback::class.java)
    )

    @Test
    fun services() {
        assertEquals(
            listOf("1 void onCreate()", "2 int onStartCommand(Intent, int, int)", "3 IBinder onBind(Intent)", "4 void onDestroy()", "5 IObjectWrapper getWrappedThis()"),
            transactionsOf(IReconnectionService::class.java)
        )
        assertEquals(
            listOf("1 void onCreate()", "2 int onStartCommand(Intent, int, int)", "3 IBinder onBind(Intent)", "4 void onDestroy()"),
            transactionsOf(IMediaNotificationService::class.java)
        )
    }

    @Test
    fun media() {
        assertEquals(
            listOf("1 int getSupportedVersion()", "2 IObjectWrapper getWrappedThis()", "3 List getNotificationActions()", "4 int[] getCompactViewActionIndices()"),
            transactionsOf(INotificationActionsProvider::class.java)
        )
        assertEquals(
            listOf("1 WebImage onPickImageLegacy(MediaMetadata, int)", "2 IObjectWrapper getWrappedClientObject()", "3 int getSupportedVersion()", "4 WebImage onPickImage(MediaMetadata, ImageHints)"),
            transactionsOf(IImagePicker::class.java)
        )
        assertEquals(listOf("1 Bitmap doFetch(Uri)"), transactionsOf(IFetchBitmapTask::class.java))
        assertEquals(listOf("1 void publishProgress(long, long)", "2 int getSupportedVersion()"), transactionsOf(IFetchBitmapTaskProgressPublisher::class.java))
    }

    @Test
    fun connectionResultFromSdk() {
        var received: ConnectionResult? = null
        val session = object : ICastSession.Stub(), ICastSession by ICastSession.Default() {
            override fun asBinder(): IBinder = this

            override fun onConnectionFailed(connectionResult: ConnectionResult?) {
                received = connectionResult
            }
        }
        withParcel { data ->
            data.writeInterfaceToken("com.google.android.gms.cast.framework.ICastSession")
            data.writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(data)
            SafeParcelWriter.write(data, 1, 1)
            SafeParcelWriter.write(data, 2, ConnectionResult.NETWORK_ERROR)
            SafeParcelWriter.write(data, 4, "message", false)
            SafeParcelWriter.finishObjectHeader(data, start)
            withParcel { reply -> check(session.transact(3, data, reply, 0)) }
        }
        assertEquals(ConnectionResult.NETWORK_ERROR, received?.errorCode)
        assertEquals("message", received?.errorMessage)
    }

    @Test
    fun routeConnectedFromSdk() {
        var received: String? = null
        val callback = object : IMediaRouterCallback.Stub(), IMediaRouterCallback by IMediaRouterCallback.Default() {
            override fun asBinder(): IBinder = this

            override fun onRouteDisconnected(requestedRouteId: String?, routeId: String?, extras: Bundle?, reason: Int) {
                received = "$requestedRouteId $routeId ${extras?.getString("key")} $reason"
            }
        }
        withParcel { data ->
            data.writeInterfaceToken("com.google.android.gms.cast.framework.internal.IMediaRouterCallback")
            data.writeString("requested")
            data.writeString("route")
            data.writeTypedObject(Bundle().apply { putString("key", "value") }, 0)
            data.writeInt(2)
            withParcel { reply -> check(callback.transact(10, data, reply, 0)) }
        }
        assertEquals("requested route value 2", received)
    }
}
