/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.gcm

import android.app.AlarmManager
import android.app.Application
import android.app.BroadcastOptions
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.database.MatrixCursor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.Uri
import android.os.Bundle
import android.os.Message as OsMessage
import android.os.SystemClock
import com.squareup.wire.Message
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.Constants
import org.microg.gms.gcm.GcmConstants.ACTION_C2DM_RECEIVE
import org.microg.gms.gcm.GcmConstants.ACTION_GCM_CONNECTED_GMS
import org.microg.gms.gcm.GcmConstants.ACTION_GCM_DISCONNECTED_GMS
import org.microg.gms.gcm.GcmConstants.EXTRA_DELIVERED_PRIORITY
import org.microg.gms.gcm.GcmConstants.EXTRA_ORIGINAL_PRIORITY
import org.microg.gms.gcm.GcmConstants.EXTRA_PRODUCT_ID
import org.microg.gms.gcm.McsConstants.ACTION_NETWORK_CHANGED
import org.microg.gms.gcm.McsConstants.MCS_DATA_MESSAGE_STANZA_TAG
import org.microg.gms.gcm.McsConstants.MCS_HEARTBEAT_ACK_TAG
import org.microg.gms.gcm.McsConstants.MCS_HEARTBEAT_PING_TAG
import org.microg.gms.gcm.McsConstants.MCS_IQ_STANZA_TAG
import org.microg.gms.gcm.McsConstants.MCS_LOGIN_RESPONSE_TAG
import org.microg.gms.gcm.mcs.AppData
import org.microg.gms.gcm.mcs.DataMessageStanza
import org.microg.gms.gcm.mcs.Extension
import org.microg.gms.gcm.mcs.HeartbeatAck
import org.microg.gms.gcm.mcs.HeartbeatPing
import org.microg.gms.gcm.mcs.IqStanza
import org.microg.gms.gcm.mcs.LoginResponse
import org.microg.gms.gcm.mcs.SelectiveAck
import org.microg.gms.settings.SettingsContract
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowNetworkInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [McsParityTest.TestConnectivity::class])
class McsParityTest {

    @Implements(ConnectivityManager::class)
    class TestConnectivity {
        companion object {
            var activeNetwork: Network? = null
            val capabilities = mutableMapOf<Network, NetworkCapabilities>()
            var activeNetworkInfo: NetworkInfo? = null
            var defaultCallback: ConnectivityManager.NetworkCallback? = null
        }

        @Implementation
        fun getActiveNetwork(): Network? = activeNetwork

        @Implementation
        fun getNetworkCapabilities(network: Network?): NetworkCapabilities? =
            if (network == null) null else capabilities[network]

        @Implementation
        fun getActiveNetworkInfo(): NetworkInfo? = activeNetworkInfo

        @Implementation
        fun registerDefaultNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            defaultCallback = callback
        }

        @Implementation
        fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            if (defaultCallback === callback) defaultCallback = null
        }
    }

    class FakeSettingsProvider : ContentProvider() {
        var gcmEnabled = 1
        var lastPersistentId: String = ""
        var networkWifi = 0
        var networkMobile = 0
        var networkRoaming = 0
        var networkOther = 0
        var learntWifi = 10 * 60 * 1000
        var learntMobile = 10 * 60 * 1000
        var learntOther = 10 * 60 * 1000
        var androidId = 123456789L
        var securityToken = 987654321L

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): MatrixCursor {
            val cols = projection ?: arrayOf()
            return MatrixCursor(cols).apply {
                addRow(cols.map { col ->
                    when (col) {
                        SettingsContract.Gcm.ENABLE_GCM -> gcmEnabled
                        SettingsContract.Gcm.LAST_PERSISTENT_ID -> lastPersistentId
                        SettingsContract.Gcm.CONFIRM_NEW_APPS -> 0
                        SettingsContract.Gcm.NETWORK_WIFI -> networkWifi
                        SettingsContract.Gcm.NETWORK_MOBILE -> networkMobile
                        SettingsContract.Gcm.NETWORK_ROAMING -> networkRoaming
                        SettingsContract.Gcm.NETWORK_OTHER -> networkOther
                        SettingsContract.Gcm.LEARNT_WIFI -> learntWifi
                        SettingsContract.Gcm.LEARNT_MOBILE -> learntMobile
                        SettingsContract.Gcm.LEARNT_OTHER -> learntOther
                        SettingsContract.CheckIn.ANDROID_ID -> androidId
                        SettingsContract.CheckIn.SECURITY_TOKEN -> securityToken
                        SettingsContract.CheckIn.ENABLED -> 1
                        else -> 0
                    }
                })
            }
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            values ?: return 0
            if (values.containsKey(SettingsContract.Gcm.LAST_PERSISTENT_ID)) {
                lastPersistentId = values.getAsString(SettingsContract.Gcm.LAST_PERSISTENT_ID) ?: ""
            }
            if (values.containsKey(SettingsContract.Gcm.ENABLE_GCM)) {
                gcmEnabled = if (values.getAsBoolean(SettingsContract.Gcm.ENABLE_GCM) == true) 1 else 0
            }
            if (values.containsKey(SettingsContract.Gcm.LEARNT_WIFI)) {
                learntWifi = values.getAsInteger(SettingsContract.Gcm.LEARNT_WIFI)
            }
            if (values.containsKey(SettingsContract.Gcm.LEARNT_MOBILE)) {
                learntMobile = values.getAsInteger(SettingsContract.Gcm.LEARNT_MOBILE)
            }
            if (values.containsKey(SettingsContract.Gcm.LEARNT_OTHER)) {
                learntOther = values.getAsInteger(SettingsContract.Gcm.LEARNT_OTHER)
            }
            return 1
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    class FakeInputStream(private var streamIdValue: Int) : McsInputStream(ByteArrayInputStream(ByteArray(0)), null, true) {
        private var reported = -1
        private val latch = java.util.concurrent.CountDownLatch(1)

        init {
            isDaemon = true
            start()
        }

        override fun run() {
            try {
                latch.await()
            } catch (_: InterruptedException) {
            }
        }

        override fun close() {
            latch.countDown()
            interrupt()
            try {
                join(1000)
            } catch (_: InterruptedException) {
            }
        }

        fun advanceStreamId(): Int {
            streamIdValue++
            return streamIdValue
        }

        override fun getStreamId(): Int {
            reported = streamIdValue
            return streamIdValue
        }

        override fun newStreamIdAvailable(): Boolean = reported != streamIdValue
    }

    class FakeOutputStream : McsOutputStream(ByteArrayOutputStream(), null, true) {
        private val latch = java.util.concurrent.CountDownLatch(1)

        init {
            isDaemon = true
            start()
        }

        override fun run() {
            try {
                latch.await()
            } catch (_: InterruptedException) {
            }
        }

        override fun close() {
            latch.countDown()
            interrupt()
            try {
                join(1000)
            } catch (_: InterruptedException) {
            }
        }
    }

    class TestMcsService : McsService() {
        val sentFrames = CopyOnWriteArrayList<Pair<Int, Message<*, *>>>()
        val reconnectRequests = CopyOnWriteArrayList<Network?>()
        val orderedBroadcasts = CopyOnWriteArrayList<Triple<Intent, String?, Bundle?>>()

        override fun send(type: Int, message: Message<*, *>) {
            sentFrames.add(type to message)
        }

        override fun connectOnNetwork(preferredNetwork: Network?) {
            reconnectRequests.add(preferredNetwork)
        }

        override fun sendOrderedBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) {
            orderedBroadcasts.add(Triple(Intent(intent), receiverPermission, options?.let { Bundle(it) }))
            super.sendOrderedBroadcast(intent, receiverPermission, options)
        }

        override fun sendOrderedBroadcast(intent: Intent, receiverPermission: String?) {
            orderedBroadcasts.add(Triple(Intent(intent), receiverPermission, null))
            super.sendOrderedBroadcast(intent, receiverPermission)
        }
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var settings: FakeSettingsProvider
    private var service: TestMcsService? = null

    private fun makeNetwork(netId: Int): Network =
        Network::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(netId)

    private fun makeCaps(transport: Int, vararg caps: Int): NetworkCapabilities =
        NetworkCapabilities().apply {
            NetworkCapabilities::class.java.getMethod("addTransportType", Int::class.javaPrimitiveType).invoke(this, transport)
            val addCap = NetworkCapabilities::class.java.getMethod("addCapability", Int::class.javaPrimitiveType)
            for (cap in caps) addCap.invoke(this, cap)
        }

    @Before
    fun setUp() {
        settings = FakeSettingsProvider()
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(app), settings)
        TestConnectivity.activeNetwork = null
        TestConnectivity.capabilities.clear()
        TestConnectivity.activeNetworkInfo = null
        TestConnectivity.defaultCallback = null
        McsService.setTestConnectionState(null, null, null, -1, null, false, false, -1L, -1L, 0L)
        McsService.resetCurrentDelay()
    }

    @After
    fun tearDown() {
        McsService.setTestConnectionState(null, null, null, -1, null, false, false, -1L, -1L, 0L)
        service?.let {
            try {
                it.onDestroy()
            } catch (_: Exception) {
            }
        }
        service = null
    }

    private fun createService(): TestMcsService {
        return Robolectric.buildService(TestMcsService::class.java).create().get().also { service = it }
    }

    @Test
    fun dataMessageStanzaFields24_29_30RoundTripOverWire() {
        val original = DataMessageStanza.Builder()
            .from("1234567890")
            .category("com.google.android.apps.messaging")
            .persistent_id("0:1700000000000001%abcd")
            .immediate_ack(true)
            .priority(McsDelivery.PRIORITY_HIGH)
            .product_id(111881503)
            .app_data(listOf(AppData.Builder().key("tickle").value_("gditto").build()))
            .build()

        val wire = ByteArrayOutputStream()
        McsOutputStream(wire, null, false).write(original, MCS_DATA_MESSAGE_STANZA_TAG)
        val decoded = McsInputStream(ByteArrayInputStream(wire.toByteArray()), null, false).readMessage() as DataMessageStanza

        assertEquals(true, decoded.immediate_ack)
        assertEquals(10, decoded.priority)
        assertEquals(111881503, decoded.product_id)
        assertEquals(original, decoded)
    }

    @Test
    fun priorityExtrasAndForegroundFlagMatchStockGms() {
        val highMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .persistent_id("0:1")
            .priority(McsDelivery.PRIORITY_HIGH)
            .product_id(42)
            .app_data(listOf(
                AppData.Builder().key("google.original_priority").value_("spoof").build(),
                AppData.Builder().key("tickle").value_("1").build(),
            ))
            .build()
        val highIntent = Intent()
        McsDelivery.populateMessageIntent(highIntent, highMsg, wakeForDelivery = true)
        assertEquals(ACTION_C2DM_RECEIVE, highIntent.action)
        assertEquals("high", highIntent.getStringExtra(EXTRA_ORIGINAL_PRIORITY))
        assertEquals("high", highIntent.getStringExtra(EXTRA_DELIVERED_PRIORITY))
        assertEquals(42, highIntent.getIntExtra(EXTRA_PRODUCT_ID, 0))
        assertEquals("1", highIntent.getStringExtra("tickle"))
        assertTrue((highIntent.flags and Intent.FLAG_RECEIVER_FOREGROUND) != 0)
        assertTrue((highIntent.flags and Intent.FLAG_INCLUDE_STOPPED_PACKAGES) != 0)

        val reducedMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .priority(McsDelivery.PRIORITY_REDUCED)
            .build()
        val reducedIntent = Intent()
        McsDelivery.populateMessageIntent(reducedIntent, reducedMsg, wakeForDelivery = true)
        assertEquals("high", reducedIntent.getStringExtra(EXTRA_ORIGINAL_PRIORITY))
        assertEquals("normal", reducedIntent.getStringExtra(EXTRA_DELIVERED_PRIORITY))
        assertFalse(reducedIntent.hasExtra(EXTRA_PRODUCT_ID))
        assertTrue((reducedIntent.flags and Intent.FLAG_RECEIVER_FOREGROUND) != 0)

        val normalMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .priority(McsDelivery.PRIORITY_NORMAL)
            .build()
        val normalIntent = Intent()
        McsDelivery.populateMessageIntent(normalIntent, normalMsg, wakeForDelivery = false)
        assertEquals("normal", normalIntent.getStringExtra(EXTRA_ORIGINAL_PRIORITY))
        assertEquals("normal", normalIntent.getStringExtra(EXTRA_DELIVERED_PRIORITY))
        assertTrue((normalIntent.flags and Intent.FLAG_RECEIVER_FOREGROUND) == 0)
        assertTrue((normalIntent.flags and Intent.FLAG_EXCLUDE_STOPPED_PACKAGES) != 0)
    }

    @Test
    fun broadcastOptionsTemporaryAllowlistMatchesStockGmsForHighReducedAndNormalPriority() {
        shadowOf(app).grantPermissions(McsDelivery.PERMISSION_CHANGE_DEVICE_IDLE_TEMP_WHITELIST)
        val svc = createService()

        val highMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .priority(McsDelivery.PRIORITY_HIGH)
            .build()
        svc.handleAppMessage(highMsg)
        val (highIntent, _, highBundle) = svc.orderedBroadcasts.last()
        assertTrue((highIntent.flags and Intent.FLAG_RECEIVER_FOREGROUND) != 0)
        assertNotNull("Expected BroadcastOptions bundle for high-prio FCM", highBundle)
        val highOpts = BroadcastOptions.fromBundle(highBundle!!)
        assertEquals(McsDelivery.HIGH_PRIO_ALLOWLIST_DURATION_MS, readAllowlistLong(highOpts, "getTemporaryAppAllowlistDuration"))
        assertEquals(McsDelivery.TEMPORARY_ALLOW_LIST_TYPE_FOREGROUND_SERVICE_ALLOWED, readAllowlistInt(highOpts, "getTemporaryAppAllowlistType"))
        assertEquals(McsDelivery.REASON_PUSH_MESSAGING, readAllowlistInt(highOpts, "getTemporaryAppAllowlistReasonCode"))
        assertEquals("high-prio FCM", readAllowlistString(highOpts, "getTemporaryAppAllowlistReason"))

        val reducedMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .priority(McsDelivery.PRIORITY_REDUCED)
            .build()
        svc.handleAppMessage(reducedMsg)
        val (_, _, reducedBundle) = svc.orderedBroadcasts.last()
        val reducedOpts = BroadcastOptions.fromBundle(reducedBundle!!)
        assertEquals(McsDelivery.REASON_PUSH_MESSAGING_OVER_QUOTA, readAllowlistInt(reducedOpts, "getTemporaryAppAllowlistReasonCode"))
        assertEquals(McsDelivery.TEMPORARY_ALLOW_LIST_TYPE_FOREGROUND_SERVICE_ALLOWED, readAllowlistInt(reducedOpts, "getTemporaryAppAllowlistType"))

        val normalMsg = DataMessageStanza.Builder()
            .from("12345")
            .category("com.google.android.apps.messaging")
            .priority(McsDelivery.PRIORITY_NORMAL)
            .build()
        svc.handleAppMessage(normalMsg)
        val (normalIntent, _, normalBundle) = svc.orderedBroadcasts.last()
        assertTrue((normalIntent.flags and Intent.FLAG_RECEIVER_FOREGROUND) == 0)
        val normalOpts = BroadcastOptions.fromBundle(normalBundle!!)
        assertEquals(McsDelivery.NORMAL_PRIO_FREEZE_DELAY_DURATION_MS, readAllowlistLong(normalOpts, "getTemporaryAppAllowlistDuration"))
        assertEquals(McsDelivery.TEMPORARY_ALLOW_LIST_TYPE_APP_FREEZING_DELAYED, readAllowlistInt(normalOpts, "getTemporaryAppAllowlistType"))
        assertEquals(McsDelivery.REASON_PUSH_MESSAGING_DEFERRABLE, readAllowlistInt(normalOpts, "getTemporaryAppAllowlistReasonCode"))
        assertEquals("normal-prio FCM", readAllowlistString(normalOpts, "getTemporaryAppAllowlistReason"))
    }

    @Test
    fun normalPrioritySkipsAllowlistWhenReceiverDeclaresFinishedAfterHandledMetadata() {
        shadowOf(app).grantPermissions(McsDelivery.PERMISSION_CHANGE_DEVICE_IDLE_TEMP_WHITELIST)
        val targetIntent = Intent(ACTION_C2DM_RECEIVE).setPackage("com.example.fcm")
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.example.fcm"
                name = "com.example.fcm.Receiver"
                metaData = Bundle().apply { putBoolean(McsDelivery.METADATA_FINISHED_AFTER_HANDLED, true) }
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(targetIntent, resolveInfo)

        assertNull(McsDelivery.allowlistSpecFor(app, targetIntent, McsDelivery.PRIORITY_NORMAL, wakeForDelivery = true))
        assertNotNull(McsDelivery.allowlistSpecFor(app, targetIntent, McsDelivery.PRIORITY_HIGH, wakeForDelivery = true))
    }

    @Test
    fun gcmPrefsSplitsPipeDelimitedPersistentIdsAndPrunesAcknowledgedOnes() {
        GcmPrefs.get(app).extendLastPersistedId(app, "0:101")
        GcmPrefs.get(app).extendLastPersistedId(app, "0:102")
        GcmPrefs.get(app).extendLastPersistedId(app, "0:103")
        // Deduplication check
        GcmPrefs.get(app).extendLastPersistedId(app, "0:102")

        assertEquals(listOf("0:101", "0:102", "0:103"), GcmPrefs.get(app).lastPersistedIds)

        GcmPrefs.removeLastPersistedIds(app, listOf("0:101", "0:102"))
        assertEquals(listOf("0:103"), GcmPrefs.get(app).lastPersistedIds)
    }

    @Test
    fun streamAckFiresOnImmediateAckAndEveryTwoMessagesAndPrunesConfirmedIds() {
        val svc = createService()
        val fakeIn = FakeInputStream(1)
        val fakeOut = FakeOutputStream()
        val now = SystemClock.elapsedRealtime()
        McsService.setTestConnectionState(fakeIn, fakeOut, makeNetwork(100), ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)

        // Message 1 (normal, immediate_ack=false): no StreamAck yet.
        fakeIn.advanceStreamId() // streamId = 2
        svc.handleInput(
            MCS_DATA_MESSAGE_STANZA_TAG,
            DataMessageStanza.Builder()
                .from("123").category("com.google.android.apps.messaging")
                .persistent_id("0:201").immediate_ack(false).build()
        )
        assertTrue("Single non-immediate message should not trigger StreamAck yet", svc.sentFrames.isEmpty())
        assertEquals(listOf("0:201"), GcmPrefs.get(app).lastPersistedIds)

        // Message 2 (normal): hits RMQ_ACK_INTERVAL=2 -> sends StreamAck carrying streamId=3.
        fakeIn.advanceStreamId() // streamId = 3
        svc.handleInput(
            MCS_DATA_MESSAGE_STANZA_TAG,
            DataMessageStanza.Builder()
                .from("123").category("com.google.android.apps.messaging")
                .persistent_id("0:202").build()
        )
        assertEquals(1, svc.sentFrames.size)
        assertEquals(MCS_IQ_STANZA_TAG, svc.sentFrames[0].first)
        val firstAck = svc.sentFrames[0].second as IqStanza
        assertEquals(13, firstAck.extension?.id)
        assertEquals(3, firstAck.last_stream_id_received)

        // Simulate McsOutputStream reporting outgoing streamId=2 for that StreamAck.
        svc.handleOutputDone(OsMessage.obtain().apply {
            arg1 = MCS_IQ_STANZA_TAG
            arg2 = 2
            obj = firstAck
        })

        // Message 3 (immediate_ack=true, server confirms last_stream_id_received=2):
        // prunes 0:201 & 0:202, persists 0:203, and immediately sends StreamAck carrying streamId=4.
        fakeIn.advanceStreamId() // streamId = 4
        svc.handleInput(
            MCS_DATA_MESSAGE_STANZA_TAG,
            DataMessageStanza.Builder()
                .from("123").category("com.google.android.apps.messaging")
                .persistent_id("0:203").immediate_ack(true).last_stream_id_received(2).build()
        )
        assertEquals(listOf("0:203"), GcmPrefs.get(app).lastPersistedIds)
        assertEquals(2, svc.sentFrames.size)
        val immediateAck = svc.sentFrames[1].second as IqStanza
        assertEquals(13, immediateAck.extension?.id)
        assertEquals(4, immediateAck.last_stream_id_received)

        // SelectiveAck IQ removes 0:203 immediately.
        val selectivePayload = ByteString.of(*SelectiveAck.Builder().id(listOf("0:203")).build().encode())
        svc.handleInput(
            MCS_IQ_STANZA_TAG,
            IqStanza.Builder()
                .type(IqStanza.IqType.SET)
                .id("")
                .extension(Extension.Builder().id(12).data_(selectivePayload).build())
                .build()
        )
        assertTrue(GcmPrefs.get(app).lastPersistedIds.isEmpty())
    }

    @Test
    fun loginAndTeardownBroadcastGcmConnectedAndDisconnectedToGmsAndMessages() {
        val svc = createService()
        val fakeIn = FakeInputStream(1)
        val fakeOut = FakeOutputStream()
        val now = SystemClock.elapsedRealtime()
        McsService.setTestConnectionState(fakeIn, fakeOut, makeNetwork(100), ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, false, false, now, now, now)

        // Failed connect before login must NOT broadcast DISCONNECTED.
        shadowOf(app).clearBroadcastIntents()
        svc.handleTeardown(null)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == ACTION_GCM_DISCONNECTED_GMS })

        // LoginResponse success broadcasts org.microg.gms.gcm.CONNECTED + com.google.android.gcm.CONNECTED to GMS & Messages.
        shadowOf(app).clearBroadcastIntents()
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), makeNetwork(100), ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, false, false, now, now, now)
        svc.handleInput(MCS_LOGIN_RESPONSE_TAG, LoginResponse.Builder().id("1").build())
        val connectedBroadcasts = shadowOf(app).broadcastIntents
        assertTrue(connectedBroadcasts.any { it.action == ACTION_GCM_CONNECTED && it.`package` == Constants.GMS_PACKAGE_NAME })
        assertTrue(connectedBroadcasts.any { it.action == ACTION_GCM_CONNECTED_GMS && it.`package` == Constants.GMS_PACKAGE_NAME })
        assertTrue(connectedBroadcasts.any { it.action == ACTION_GCM_CONNECTED_GMS && it.`package` == "com.google.android.apps.messaging" })

        // Teardown after login broadcasts com.google.android.gcm.DISCONNECTED to GMS & Messages.
        shadowOf(app).clearBroadcastIntents()
        svc.handleTeardown(null)
        val disconnectedBroadcasts = shadowOf(app).broadcastIntents
        assertTrue(disconnectedBroadcasts.any { it.action == ACTION_GCM_DISCONNECTED_GMS && it.`package` == Constants.GMS_PACKAGE_NAME })
        assertTrue(disconnectedBroadcasts.any { it.action == ACTION_GCM_DISCONNECTED_GMS && it.`package` == "com.google.android.apps.messaging" })

        // McsService.stop() notifies DISCONNECTED once even when onDestroy runs afterward.
        shadowOf(app).clearBroadcastIntents()
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), makeNetwork(100), ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)
        McsService.stop(app)
        assertEquals(2, shadowOf(app).broadcastIntents.count { it.action == ACTION_GCM_DISCONNECTED_GMS })
        shadowOf(app).clearBroadcastIntents()
        svc.onDestroy()
        service = null
        assertEquals(0, shadowOf(app).broadcastIntents.count { it.action == ACTION_GCM_DISCONNECTED_GMS })

        // Disabling active network while logged in closes the session and broadcasts DISCONNECTED.
        shadowOf(app).clearBroadcastIntents()
        settings.networkWifi = -1
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), makeNetwork(100), ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)
        assertFalse(McsService.isConnected(app))
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == ACTION_GCM_DISCONNECTED_GMS && it.`package` == "com.google.android.apps.messaging" })
    }

    @Test
    fun networkSwitchAndLossTriggerImmediateReconnectOrTeardownWithoutWaitingForHeartbeat() {
        val svc = createService()
        val wifi = makeNetwork(100)
        val cell = makeNetwork(200)
        TestConnectivity.capabilities[wifi] = makeCaps(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
        )
        TestConnectivity.capabilities[cell] = makeCaps(
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
        )
        TestConnectivity.activeNetwork = cell
        val now = SystemClock.elapsedRealtime()
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), wifi, ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)

        assertFalse("Connected on Wi-Fi while active network is cellular", McsService.isConnectedOnCurrentNetwork(app))

        // Active network switched from Wi-Fi -> Cellular: immediately reconnects on Cellular.
        svc.handleNetworkChanged(cell)
        assertEquals(listOf(cell), svc.reconnectRequests)

        // Connected on Cellular, Cellular is lost with NO replacement: tears down immediately & emits DISCONNECTED.
        svc.reconnectRequests.clear()
        shadowOf(app).clearBroadcastIntents()
        TestConnectivity.activeNetwork = null
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), cell, ConnectivityManager.TYPE_MOBILE, GcmPrefs.PREF_NETWORK_MOBILE, true, false, now, now, now)
        svc.handleNetworkLost(cell)
        assertFalse(McsService.isConnected(app))
        assertTrue(svc.reconnectRequests.isEmpty())
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == ACTION_GCM_DISCONNECTED_GMS && it.`package` == "com.google.android.apps.messaging" })
    }

    @Test
    fun triggerReceiverDispatchesImmediateNetworkChangedOnConnectivitySwitch() {
        val wifi = makeNetwork(100)
        val cell = makeNetwork(200)
        TestConnectivity.activeNetwork = cell
        TestConnectivity.activeNetworkInfo = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_MOBILE, 0, true, NetworkInfo.State.CONNECTED
        )
        val now = SystemClock.elapsedRealtime()
        McsService.setTestConnectionState(FakeInputStream(1), FakeOutputStream(), wifi, ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)

        TriggerReceiver().onReceive(app, Intent(ConnectivityManager.CONNECTIVITY_ACTION))
        val started = shadowOf(app).nextStartedService
        assertNotNull("TriggerReceiver must notify McsService immediately on network switch", started)
        assertEquals(ACTION_NETWORK_CHANGED, started.action)
    }

    @Test
    fun heartbeatArmsBoundedAckTimeoutAndReconnectsImmediatelyOnTimeout() {
        val svc = createService()
        val wifi = makeNetwork(100)
        val now = SystemClock.elapsedRealtime()
        val fakeIn = FakeInputStream(1)
        val fakeOut = FakeOutputStream()
        McsService.setTestConnectionState(fakeIn, fakeOut, wifi, ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI, true, false, now, now, now)

        val alarmManager = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        alarmManager.scheduledAlarms.clear()

        // Step 1: heartbeat fires -> sends HeartbeatPing and schedules bounded 60s ACK timeout (not 10-minute interval).
        svc.handleHeartbeat()
        assertEquals(1, svc.sentFrames.size)
        assertEquals(MCS_HEARTBEAT_PING_TAG, svc.sentFrames[0].first)
        assertTrue(McsService.isWaitingForHeartbeatAckForTest())
        val ackTimeoutAlarm = alarmManager.scheduledAlarms.last()
        val timeoutDelay = ackTimeoutAlarm.triggerAtTime - SystemClock.elapsedRealtime()
        assertTrue("Expected ~60s ACK timeout alarm, got ${timeoutDelay}ms", timeoutDelay in 55_000L..65_000L)

        // Step 2: receiving HeartbeatAck clears waitingForHeartbeatAck and restores 10-minute heartbeat interval.
        alarmManager.scheduledAlarms.clear()
        svc.handleInput(MCS_HEARTBEAT_ACK_TAG, HeartbeatAck.Builder().build())
        assertFalse(McsService.isWaitingForHeartbeatAckForTest())
        val normalAlarm = alarmManager.scheduledAlarms.last()
        val normalDelay = normalAlarm.triggerAtTime - SystemClock.elapsedRealtime()
        assertTrue("Expected ~10m normal heartbeat interval, got ${normalDelay}ms", normalDelay in 590_000L..610_000L)

        // Step 3: simulate ping sent 61s ago with no ACK -> next heartbeat alarm triggers immediate reconnect.
        McsService.setTestConnectionState(
            fakeIn, fakeOut, wifi, ConnectivityManager.TYPE_WIFI, GcmPrefs.PREF_NETWORK_WIFI,
            true, true, SystemClock.elapsedRealtime() - McsService.HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS - 1_000L, now, now
        )
        svc.reconnectRequests.clear()
        svc.handleHeartbeat()
        assertEquals(1, svc.reconnectRequests.size)
    }

    private fun readAllowlistLong(options: BroadcastOptions, method: String): Long =
        BroadcastOptions::class.java.getMethod(method).invoke(options) as Long

    private fun readAllowlistInt(options: BroadcastOptions, method: String): Int =
        BroadcastOptions::class.java.getMethod(method).invoke(options) as Int

    private fun readAllowlistString(options: BroadcastOptions, method: String): String? =
        BroadcastOptions::class.java.getMethod(method).invoke(options) as String?
}
