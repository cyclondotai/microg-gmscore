/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.RequestItem
import com.google.android.gms.cast.firstparty.internal.ICastDeviceConnectionStatusListener
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyCallbacks
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyService
import com.google.android.gms.cast.firstparty.internal.ICastRemoteControlNotificationEnabledStatusCallbacks
import com.google.android.gms.cast.firstparty.internal.ICastSettingsCallback
import com.google.android.gms.cast.firstparty.internal.IRelayAccessTokenMapCallback
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastDeviceController
import com.google.android.gms.cast.internal.ICastService
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastSocketStatus
import org.microg.gms.cast.protocol.FakeCastReceiver
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.unusedPort
import org.microg.gms.common.GmsService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastServicesTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private class Callbacks : IGmsCallbacks.Stub() {
        val death = MortalBinder()
        var statusCode: Int? = null
        var binder: IBinder? = null
        var info: ConnectionInfo? = null

        override fun asBinder(): IBinder = death

        override fun onPostInitComplete(statusCode: Int, binder: IBinder?, params: Bundle?) {
            this.statusCode = statusCode
            this.binder = binder
        }

        override fun onAccountValidationComplete(statusCode: Int, params: Bundle?) = throw AssertionError()

        override fun onPostInitCompleteWithConnectionInfo(statusCode: Int, binder: IBinder?, info: ConnectionInfo?) {
            onPostInitComplete(statusCode, binder, null)
            this.info = info
        }
    }

    private fun request(service: GmsService, extras: Bundle = Bundle()) = GetServiceRequest(service.SERVICE_ID).apply {
        packageName = "org.example"
        this.extras = extras
    }

    private fun deviceExtras(port: Int) = Bundle().apply {
        CastDevice("service-device", "TV", InetAddress.getByName(LOCALHOST), port, "05", "TV", "Chromecast", null, 0, 5).putInBundle(this)
    }

    // CastDeviceControllerService

    @Test
    fun `controller service provides controllers`() {
        val service = Robolectric.buildService(CastDeviceControllerService::class.java).create().get()
        val first = Callbacks()
        service.handleServiceRequest(first, request(GmsService.CAST, deviceExtras(unusedPort())), GmsService.CAST)
        assertEquals(CommonStatusCodes.SUCCESS, first.statusCode)
        assertTrue(first.binder is ICastDeviceController)
        val features = first.info!!.features.associate { it.name to it.version }
        assertEquals(1L, features["cxless_client_minimal"])
        assertEquals(1L, features["cxless_caf_control"])
        assertEquals(1L, features["module_flag_control"])

        val second = Callbacks()
        service.handleServiceRequest(second, request(GmsService.CAST, deviceExtras(unusedPort())), GmsService.CAST)
        assertNotSame(first.binder, second.binder)
    }

    @Test
    fun `binding succeeds in any case`() {
        val service = Robolectric.buildService(CastDeviceControllerService::class.java).create().get()
        // Even though the device can not be reached or is missing, which is reported when connecting
        for (extras in listOf(deviceExtras(unusedPort()), Bundle())) {
            val callbacks = Callbacks()
            service.handleServiceRequest(callbacks, request(GmsService.CAST, extras), GmsService.CAST)
            assertEquals(CommonStatusCodes.SUCCESS, callbacks.statusCode)
            val listener = RecordingListener()
            val controller = callbacks.binder as ICastDeviceController
            controller.registerListener(listener, null)
            controller.connect(null)
            eventually { listener.events.firstOrNull() in listOf("connected ${CastSocketStatus.IO_ERROR}", "connected ${CommonStatusCodes.DEVELOPER_ERROR}") }
        }
    }

    @Test
    fun `controllers are disposed with the service`() = FakeCastReceiver().use { receiver ->
        val controller = Robolectric.buildService(CastDeviceControllerService::class.java).create()
        val callbacks = Callbacks()
        controller.get().handleServiceRequest(callbacks, request(GmsService.CAST, deviceExtras(receiver.port)), GmsService.CAST)
        val listener = RecordingListener()
        (callbacks.binder as ICastDeviceController).run {
            registerListener(listener, null)
            connect(null)
        }
        listener.await("connected 0")
        assertEquals(1, CastConnectionPool.getInstance(context).connectionCount)
        controller.destroy()
        eventually { receiver.openConnections.isEmpty() && CastConnectionPool.getInstance(context).connectionCount == 0 }
        Unit
    }

    @Test
    fun `controller service provides cast service`() {
        val service = Robolectric.buildService(CastDeviceControllerService::class.java).create().get()
        val callbacks = Callbacks()
        service.handleServiceRequest(callbacks, request(GmsService.CAST_API), GmsService.CAST_API)
        assertEquals(CommonStatusCodes.SUCCESS, callbacks.statusCode)
        assertTrue(callbacks.binder is ICastService)
        assertTrue(callbacks.info!!.features.any { it.name == "module_flag_control" })
    }

    @Test
    fun `services are bound by their ids`() {
        val service = Robolectric.buildService(CastDeviceControllerService::class.java).create().get()
        val broker = com.google.android.gms.common.internal.IGmsServiceBroker.Stub.asInterface(service.onBind(android.content.Intent()))
        for ((id, type) in mapOf(10 to ICastDeviceController::class.java, 161 to ICastService::class.java)) {
            val callbacks = Callbacks()
            broker.getService(callbacks, GetServiceRequest(id).apply { packageName = "org.example"; extras = Bundle() })
            assertTrue("$id", type.isInstance(callbacks.binder))
        }
        val firstParty = Robolectric.buildService(CastFirstPartyService::class.java).create().get()
        val callbacks = Callbacks()
        com.google.android.gms.common.internal.IGmsServiceBroker.Stub.asInterface(firstParty.onBind(android.content.Intent()))
            .getService(callbacks, GetServiceRequest(122).apply { packageName = "org.example"; extras = Bundle() })
        assertTrue(callbacks.binder is ICastFirstPartyService)
    }

    // ICastService

    private val castService = CastServiceImpl()

    private class BundleCallback : IBundleCallback.Stub() {
        val bundles = ArrayList<Bundle>()
        val metadata = ArrayList<ApiMetadata>()

        override fun onBundle(bundle: Bundle, metadata: ApiMetadata) {
            bundles.add(bundle)
            this.metadata.add(metadata)
        }
    }

    private class StatusCallback : IStatusCallback.Stub() {
        val statusCodes = ArrayList<Int>()

        override fun onResult(status: Status) {
            statusCodes.add(status.statusCode)
        }
    }

    private fun bundle(call: (IBundleCallback) -> Unit): Bundle = BundleCallback().also(call).bundles.single()

    private val prefix = "com.google.android.gms.cast."

    @Test
    fun `feature flags`() {
        val flags = bundle {
            castService.getFeatureFlags(
                it, arrayOf(
                    "${prefix}FLAG_OUTPUT_SWITCHER_ENABLED", "${prefix}FLAG_SHOW_SYSTEM_OUTPUT_SWITCHER_ON_CAST_ICON_CLICK",
                    "${prefix}FLAG_CLIENT_SESSION_ANALYTICS_ENABLED", "${prefix}FLAG_CLIENT_SESSION_ANALYTICS_MODE", "${prefix}FLAG_UNKNOWN"
                ), null
            )
        }
        assertEquals(4, flags.size())
        assertTrue(CastServiceImpl.ENABLE_OUTPUT_SWITCHER)
        assertTrue(flags.getBoolean("${prefix}FLAG_OUTPUT_SWITCHER_ENABLED"))
        assertFalse(flags.getBoolean("${prefix}FLAG_SHOW_SYSTEM_OUTPUT_SWITCHER_ON_CAST_ICON_CLICK", true))
        assertFalse(flags.getBoolean("${prefix}FLAG_CLIENT_SESSION_ANALYTICS_ENABLED", true))
        assertEquals(0, flags.getInt("${prefix}FLAG_CLIENT_SESSION_ANALYTICS_MODE", -1))
        assertEquals(0, bundle { castService.getFeatureFlags(it, null, null) }.size())
    }

    @Suppress("DEPRECATION", "UNCHECKED_CAST")
    private fun Bundle.map(key: String) = getSerializable(key) as Map<Int, Int>

    @Test
    fun `maps of status codes`() {
        val reasonKey = "${prefix}MAP_CAST_STATUS_CODES_TO_CAST_REASON_CODES"
        val reasons = bundle { castService.getIntegerMaps(it, arrayOf(reasonKey, "other"), null) }
        assertEquals(setOf(reasonKey), reasons.keySet())
        reasons.map(reasonKey).run {
            assertEquals(1, get(8))
            assertEquals(2, get(0))
            assertEquals(3, get(2055))
            assertEquals(6, get(2250))
            assertEquals(6, get(2271))
            assertNull(get(2261))
            assertEquals(7, get(15))
            assertEquals(8, get(7))
            assertEquals(9, get(2155))
            assertEquals(10, get(2475))
            assertEquals(15, get(2430))
            assertEquals(75, size)
        }

        val errorKey = "${prefix}DICTIONARY_CAST_STATUS_CODES_TO_APP_SESSION_ERROR"
        val changeKey = "${prefix}DICTIONARY_CAST_STATUS_CODES_TO_APP_SESSION_CHANGE_REASON"
        val dictionaries = bundle { castService.getCastStatusCodeDictionary(it, arrayOf(errorKey, changeKey), null) }
        dictionaries.map(errorKey).run {
            assertEquals(34, get(0))
            assertEquals(21, get(2004))
            assertEquals(32, get(2205))
            assertEquals(28, get(2476))
            assertEquals(87, get(2271))
        }
        dictionaries.map(changeKey).run {
            assertEquals(13, get(1))
            assertEquals(8, get(2055))
            assertEquals(27, get(2005))
        }
    }

    @Test
    fun `status of cast`() {
        val status = bundle { castService.getBundle(it, mutableListOf("${prefix}BUNDLE_KEY_CAST_ENABLED_STATUS", "other"), null) }
        assertEquals(setOf("${prefix}BUNDLE_KEY_CAST_ENABLED_STATUS"), status.keySet())
        assertEquals(1, status.getInt("${prefix}BUNDLE_KEY_CAST_ENABLED_STATUS"))

        val callback = StatusCallback()
        castService.getCxLessStatus(callback, null)
        assertEquals(listOf(CommonStatusCodes.SUCCESS), callback.statusCodes)
    }

    @Test
    fun `precaching does nothing`() {
        val callback = StatusCallback()
        castService.broadcastPrecacheMessageLegacy(callback, arrayOf("A"), "data", null)
        castService.broadcastPrecacheMessage(callback, arrayOf("A"), null, mutableListOf(RequestItem()), null)
        castService.broadcastPrecacheMessage(callback, arrayOf("A"), null, null, null)
        castService.unused(ByteArray(0), null)
        assertEquals(listOf(2491, 2491, 2490), callback.statusCodes)
    }

    @Test
    fun `callbacks only have metadata if the client sent some`() {
        val callback = BundleCallback()
        castService.getFeatureFlags(callback, emptyArray(), null)
        castService.getIntegerMaps(callback, emptyArray(), ApiMetadata.SKIP)
        castService.getCastStatusCodeDictionary(callback, emptyArray(), ApiMetadata.DEFAULT)
        castService.getBundle(callback, mutableListOf(), ApiMetadata(null, true))
        castService.getBundle(null, null, null)
        assertEquals(4, callback.metadata.size)
        assertSame(ApiMetadata.SKIP, callback.metadata[0])
        assertSame(ApiMetadata.SKIP, callback.metadata[1])
        assertSame(ApiMetadata.DEFAULT, callback.metadata[2])
        assertSame(ApiMetadata.DEFAULT, callback.metadata[3])
    }

    // ICastFirstPartyService

    private val firstParty = CastFirstPartyServiceImpl(context)

    private fun settings(metadata: ApiMetadata? = null): Bundle {
        lateinit var result: Bundle
        firstParty.getCastSettings(object : ICastSettingsCallback.Stub() {
            override fun onCastSettings(settings: Bundle, apiMetadata: ApiMetadata) {
                assertSame(if (metadata == null) ApiMetadata.SKIP else ApiMetadata.DEFAULT, apiMetadata)
                result = settings
            }
        }, metadata)
        return result
    }

    @Test
    fun `settings of cast`() {
        val settings = settings()
        assertTrue(settings.getBoolean("googlecast-isEnabled"))
        assertEquals(1, settings.getInt("${prefix}BUNDLE_KEY_CAST_ENABLED_STATUS"))
        assertFalse(settings.getBoolean("SETTINGS_RELAY_CASTING_ENABLED", true))
        settings(ApiMetadata.DEFAULT)
    }

    @Test
    fun `settings of cast can be changed`() {
        firstParty.setBooleanSetting("googlecast-isEnabled", false, null)
        firstParty.setBooleanSetting("other", true, null)
        val keys = listOf("${prefix}SETTINGS_KEY_CAST_NEARBY_TOGGLE_STATE", "${prefix}SETTINGS_KEY_CAST_NEARBY_TOGGLE_TIMESTAMP")
        firstParty.setSettings(keys.toMutableList(), mutableListOf(0, 1), Bundle().apply {
            putBoolean(keys[0], true)
            putLong(keys[1], 123L)
        }, null)
        firstParty.setSettings(null, null, null, null)
        val settings = settings()
        assertFalse(settings.getBoolean("googlecast-isEnabled", true))
        assertTrue(settings.getBoolean(keys[0]))
        assertEquals(123L, settings.getLong(keys[1]))
        assertFalse(settings.containsKey("other"))
    }

    @Test
    fun `what needs the cloud fails cleanly`() {
        val results = ArrayList<String>()
        firstParty.getEncryptedWifiPassword(object : ICastFirstPartyCallbacks.Stub() {
            override fun onEncryptedWifiPassword(status: Status, encryptedPassword: String?, apiMetadata: ApiMetadata) {
                results.add("password ${status.statusCode} $encryptedPassword ${apiMetadata === ApiMetadata.SKIP}")
            }
        }, null)
        firstParty.getRemoteControlNotificationEnabledStatus(object : ICastRemoteControlNotificationEnabledStatusCallbacks.Stub() {
            override fun onEnabledStatus(enabled: Boolean, apiMetadata: ApiMetadata) {
                results.add("notification $enabled")
            }

            override fun onFailure(status: Status, apiMetadata: ApiMetadata) {
                results.add("notification failed")
            }
        }, null)
        firstParty.addDeviceConnectionStatusListener("id", object : ICastDeviceConnectionStatusListener.Stub() {
            override fun onConnectionFailed(status: Status, deviceId: String?) {
                results.add("device ${status.statusCode} $deviceId")
            }
        }, null)
        firstParty.getRelayAccessTokens(object : IRelayAccessTokenMapCallback.Stub() {
            override fun onRelayAccessTokens(status: Status, tokens: MutableMap<Any?, Any?>, apiMetadata: ApiMetadata) {
                results.add("tokens ${status.statusCode} ${tokens.size}")
            }
        }, mutableListOf("id"), null)
        firstParty.fetchLinkedDevices("account", null)
        firstParty.addDeviceByAddress("192.168.1.2", 8009, null)
        firstParty.setRelayCastingActiveAccount("account", null)
        firstParty.setStandby(true, null)
        assertEquals(listOf("password 8 null true", "notification false", "device 8 id", "tokens 2400 0"), results)
    }

    @Test
    fun `calls without metadata are understood`() {
        // Like clients of old versions of the Cast SDK do
        val callback = StatusCallback()
        val sent = withParcel { data ->
            data.writeInterfaceToken(ICastService::class.java.name)
            data.writeStrongBinder(callback)
            data.setDataPosition(0)
            (castService as Binder).transact(4, data, null, 0)
        }
        assertTrue(sent)
        assertEquals(listOf(0), callback.statusCodes)
    }
}
