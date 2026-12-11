/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.cast.JoinOptions
import com.google.android.gms.cast.firstparty.internal.*
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastDeviceController
import com.google.android.gms.cast.internal.ICastDeviceControllerListener
import com.google.android.gms.cast.internal.ICastService
import com.google.android.gms.common.api.ApiMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The binder transactions of play-services-cast 19.0.0 to 23.0.0 and Google Play Services 26.11.36.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastBinderContractTest {
    @Test
    fun castDeviceController() = assertEquals(
        listOf(
            "1 oneway void disconnect(ApiMetadata)",
            "2 oneway void launchApplicationLegacy(String, boolean, ApiMetadata)",
            "3 oneway void joinApplicationLegacy(String, String, ApiMetadata)",
            "4 oneway void leaveApplication(ApiMetadata)",
            "5 oneway void stopApplication(String, ApiMetadata)",
            "6 oneway void requestStatus(ApiMetadata)",
            "7 oneway void setVolume(double, double, boolean, ApiMetadata)",
            "8 oneway void setMute(boolean, double, boolean, ApiMetadata)",
            "9 oneway void sendMessage(String, String, long, ApiMetadata)",
            "10 oneway void sendBinaryMessage(String, byte[], long, ApiMetadata)",
            "11 oneway void registerNamespace(String, ApiMetadata)",
            "12 oneway void unregisterNamespace(String, ApiMetadata)",
            "13 oneway void launchApplication(String, LaunchOptions, ApiMetadata)",
            "14 oneway void joinApplication(String, String, JoinOptions, ApiMetadata)",
            "15 oneway void sendMessageToTransport(String, String, long, String, ApiMetadata)",
            "16 oneway void setEqualizerSettings(EqualizerSettings, ApiMetadata)",
            "17 oneway void connect(ApiMetadata)",
            "18 oneway void registerListener(ICastDeviceControllerListener, ApiMetadata)",
            "19 oneway void unregisterListener(ApiMetadata)",
            "20 oneway void getBundle(IBundleCallback, String[], ApiMetadata)",
        ), transactionsOf(ICastDeviceController::class.java)
    )

    @Test
    fun castDeviceControllerListener() = assertEquals(
        listOf(
            "1 oneway void onDisconnected(int)",
            "2 oneway void onApplicationConnectionSuccess(ApplicationMetadata, String, String, boolean)",
            "3 oneway void onApplicationConnectionFailure(int)",
            "4 oneway void onStatusReceived(String, double, boolean)",
            "5 oneway void onTextMessageReceived(String, String)",
            "6 oneway void onBinaryMessageReceived(String, byte[])",
            "7 oneway void onApplicationDisconnectFailed(int)",
            "8 oneway void onStopApplicationFailed(int)",
            "9 oneway void onApplicationDisconnected(int)",
            "10 oneway void onSendMessageFailure(String, long, int)",
            "11 oneway void onSendMessageSuccess(String, long)",
            "12 oneway void onApplicationStatusChanged(ApplicationStatus)",
            "13 oneway void onDeviceStatusChanged(CastDeviceStatus)",
            "14 oneway void onConnectedWithResult(int)",
            "15 oneway void onConnectionSuspended(int)",
        ), transactionsOf(ICastDeviceControllerListener::class.java)
    )

    @Test
    fun castService() = assertEquals(
        listOf(
            "1 oneway void broadcastPrecacheMessageLegacy(IStatusCallback, String[], String, ApiMetadata)",
            "2 oneway void broadcastPrecacheMessage(IStatusCallback, String[], String, List, ApiMetadata)",
            "3 oneway void unused(byte[], ApiMetadata)",
            "4 oneway void getCxLessStatus(IStatusCallback, ApiMetadata)",
            "5 oneway void getFeatureFlags(IBundleCallback, String[], ApiMetadata)",
            "6 oneway void getCastStatusCodeDictionary(IBundleCallback, String[], ApiMetadata)",
            "7 oneway void getIntegerMaps(IBundleCallback, String[], ApiMetadata)",
            "8 oneway void getBundle(IBundleCallback, List, ApiMetadata)",
        ), transactionsOf(ICastService::class.java)
    )

    @Test
    fun bundleCallback() = assertEquals(listOf("1 oneway void onBundle(Bundle, ApiMetadata)"), transactionsOf(IBundleCallback::class.java))

    @Test
    fun castFirstPartyService() = assertEquals(
        listOf(
            "1 oneway void getEncryptedWifiPassword(ICastFirstPartyCallbacks, ApiMetadata)",
            "2 oneway void getCastSettings(ICastSettingsCallback, ApiMetadata)",
            "3 oneway void setBooleanSetting(String, boolean, ApiMetadata)",
            "4 oneway void getRemoteControlNotificationEnabledStatus(ICastRemoteControlNotificationEnabledStatusCallbacks, ApiMetadata)",
            "5 oneway void addDeviceConnectionStatusListener(String, ICastDeviceConnectionStatusListener, ApiMetadata)",
            "6 oneway void fetchLinkedDevices(String, ApiMetadata)",
            "7 oneway void addDeviceByAddress(String, int, ApiMetadata)",
            "8 oneway void setRelayCastingActiveAccount(String, ApiMetadata)",
            "9 oneway void setStandby(boolean, ApiMetadata)",
            "10 oneway void getRelayAccessTokens(IRelayAccessTokenMapCallback, List, ApiMetadata)",
            "11 oneway void setSettings(List, List, Bundle, ApiMetadata)",
        ), transactionsOf(ICastFirstPartyService::class.java)
    )

    @Test
    fun castFirstPartyCallbacks() {
        assertEquals(listOf("1 oneway void onEncryptedWifiPassword(Status, String, ApiMetadata)"), transactionsOf(ICastFirstPartyCallbacks::class.java))
        assertEquals(listOf("1 oneway void onCastSettings(Bundle, ApiMetadata)"), transactionsOf(ICastSettingsCallback::class.java))
        assertEquals(
            listOf("1 oneway void onEnabledStatus(boolean, ApiMetadata)", "2 oneway void onFailure(Status, ApiMetadata)"),
            transactionsOf(ICastRemoteControlNotificationEnabledStatusCallbacks::class.java)
        )
        assertEquals(listOf("2 oneway void onConnectionFailed(Status, String)"), transactionsOf(ICastDeviceConnectionStatusListener::class.java))
        assertEquals(listOf("1 oneway void onRelayAccessTokens(Status, Map, ApiMetadata)"), transactionsOf(IRelayAccessTokenMapCallback::class.java))
    }

    @Test
    fun clientWithoutApiMetadata() {
        val controller = RecordingController()
        controller.call(7) {
            it.writeDouble(0.5)
            it.writeDouble(0.25)
            it.writeInt(1)
        }
        assertEquals("setVolume 0.5 0.25 true", controller.lastCall)
        assertNull(controller.lastMetadata)
        controller.call(14) {
            it.writeString("CC1AD845")
            it.writeString("session")
            it.writeInt(1)
            JoinOptions(JoinOptions.CONNECTION_TYPE_INVISIBLE).writeToParcel(it, 0)
        }
        assertEquals("joinApplication CC1AD845 session 2", controller.lastCall)
        assertNull(controller.lastMetadata)
        controller.call(17) {}
        assertEquals("connect", controller.lastCall)
        assertNull(controller.lastMetadata)
    }

    @Test
    fun clientWithApiMetadata() {
        val controller = RecordingController()
        controller.call(7) {
            it.writeDouble(0.5)
            it.writeDouble(0.25)
            it.writeInt(0)
            it.writeTypedObject(ApiMetadata.DEFAULT, 0)
        }
        assertEquals("setVolume 0.5 0.25 false", controller.lastCall)
        assertTrue(controller.lastMetadata!!.let { it !== ApiMetadata.SKIP && it.complianceOptions == null })
    }

    @Test
    fun bundleCallbackOnlyHasMetadataIfNotSkipped() {
        fun trailingBytes(metadata: ApiMetadata): Int {
            var trailing = -1
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    data.enforceInterface(IBundleCallback.DESCRIPTOR)
                    assertEquals("value", data.readTypedObject(Bundle.CREATOR)?.getString("key"))
                    trailing = data.dataAvail()
                    return true
                }
            }
            IBundleCallback.Stub.asInterface(binder).onBundle(Bundle().apply { putString("key", "value") }, metadata)
            return trailing
        }
        // Clients that do not know about metadata throw if there is anything left to read
        assertEquals(0, trailingBytes(ApiMetadata.SKIP))
        assertTrue(trailingBytes(ApiMetadata.DEFAULT) > 0)
    }

    private class RecordingController : ICastDeviceController.Stub(), ICastDeviceController by ICastDeviceController.Default() {
        var lastCall: String? = null
        var lastMetadata: ApiMetadata? = null

        override fun asBinder(): IBinder = this

        override fun setVolume(volume: Double, originalVolume: Double, originalMute: Boolean, apiMetadata: ApiMetadata?) =
            record("setVolume $volume $originalVolume $originalMute", apiMetadata)

        override fun joinApplication(applicationId: String?, sessionId: String?, joinOptions: JoinOptions?, apiMetadata: ApiMetadata?) =
            record("joinApplication $applicationId $sessionId ${joinOptions?.connectionType}", apiMetadata)

        override fun connect(apiMetadata: ApiMetadata?) = record("connect", apiMetadata)

        private fun record(call: String, apiMetadata: ApiMetadata?) {
            lastCall = call
            lastMetadata = apiMetadata
        }

        fun call(code: Int, writeArguments: (Parcel) -> Unit) = withParcel { data ->
            data.writeInterfaceToken("com.google.android.gms.cast.internal.ICastDeviceController")
            writeArguments(data)
            check(transact(code, data, null, IBinder.FLAG_ONEWAY))
        }
    }
}
