/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.nearby.uwb

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.common.internal.safeparcel.SafeParcelable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.chimera.ServiceProvider
import org.microg.gms.common.GmsService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class NearbyUwbServiceTest {
    private lateinit var context: Context
    private val callerPackage = "com.waymo.carapp"

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = callerPackage
            applicationInfo = ApplicationInfo().apply {
                packageName = callerPackage
                uid = Binder.getCallingUid()
            }
        })
    }

    private fun Parcel.writeSafeObject(writeFields: Parcel.() -> Unit) {
        val start = SafeParcelWriter.writeObjectHeader(this)
        writeFields()
        SafeParcelWriter.finishObjectHeader(this, start)
    }

    private fun transactWithCallback(
        binder: IBinder,
        txCode: Int,
        expectedDescriptor: String,
        expectedCallbackCode: Int,
        writeRequest: Parcel.(IBinder) -> Unit = { cb ->
            writeInt(1)
            writeSafeObject {
                SafeParcelWriter.write(this, 1, cb, false)
            }
        }
    ): Parcel {
        val payload = Parcel.obtain()
        var received = false
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(expectedDescriptor)
                assertEquals(expectedCallbackCode, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                payload.appendFrom(data, data.dataPosition(), data.dataAvail())
                payload.setDataPosition(0)
                received = true
                return true
            }
        }
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            data.writeRequest(callback)
            assertTrue(binder.transact(txCode, data, null, IBinder.FLAG_ONEWAY))
            assertTrue("Expected callback for tx $txCode", received)
            return payload
        } catch (t: Throwable) {
            payload.recycle()
            throw t
        } finally {
            data.recycle()
        }
    }

    @Test
    fun gmsServiceMapsActionAndServiceId() {
        assertEquals(298, GmsService.NEARBY_UWB.SERVICE_ID)
        assertEquals(NEARBY_UWB_ACTION, GmsService.NEARBY_UWB.ACTION)
        assertEquals(GmsService.NEARBY_UWB, GmsService.byAction(NEARBY_UWB_ACTION))
        assertEquals(GmsService.NEARBY_UWB, GmsService.byServiceId(298))
    }

    @Test
    fun brokerReturnsSuccessBinderAndAllNearbyUwbFeatures() {
        val service = Robolectric.buildService(NearbyUwbService::class.java).create().get()
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent(NEARBY_UWB_ACTION)))

        var statusCode = -1
        var serviceBinder: IBinder? = null
        var connectionInfo: ConnectionInfo? = null
        val callbacks = object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) {
                statusCode = status
                serviceBinder = binder
            }

            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit

            override fun onPostInitCompleteWithConnectionInfo(
                status: Int,
                binder: IBinder?,
                info: ConnectionInfo?
            ) {
                statusCode = status
                serviceBinder = binder
                connectionInfo = info
            }
        }

        val request = GetServiceRequest(GmsService.NEARBY_UWB.SERVICE_ID).apply {
            packageName = callerPackage
            gmsVersion = 264531138
            extras = Bundle().apply {
                putLong("clientId", 1L)
                putInt("deviceType", 1)
                putBoolean("isTestOnly", false)
            }
        }
        broker.getService(callbacks, request)

        assertEquals(ConnectionResult.SUCCESS, statusCode)
        assertNotNull(serviceBinder)
        assertEquals(NEARBY_UWB_DESCRIPTOR, serviceBinder!!.interfaceDescriptor)
        val advertised = connectionInfo?.features?.associate { it.name to it.version }.orEmpty()
        assertEquals(
            mapOf(
                "nearby_uwb" to 3L,
                "nearby_uwb_add_controlee" to 2L,
                "nearby_uwb_remove_controlee" to 2L,
                "nearby_uwb_get_chip_ids" to 1L,
                "nearby_uwb_add_controlee_with_session_params" to 1L,
                "nearby_uwb_reconfigure_range_data_ntf" to 1L,
                "nearby_uwb_reconfigure_ranging_interval" to 1L,
                "nearby_uwb_get_local_address_with_chip_id" to 1L,
                "nearby_uwb_subscribe_to_uwb_availability" to 1L,
                "nearby_uwb_unsubscribe_from_uwb_availability" to 1L
            ),
            advertised
        )

        // Verify the binder handed back by the broker answers isAvailable() == false.
        transactWithCallback(
            binder = serviceBinder!!,
            txCode = TX_IS_AVAILABLE,
            expectedDescriptor = BOOLEAN_RESULT_LISTENER_DESCRIPTOR,
            expectedCallbackCode = CB_TX_BOOLEAN_RESULT
        ).useParcel {
            assertEquals(0, readInt())
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun brokerRejectsSpoofedPackageName() {
        val service = Robolectric.buildService(NearbyUwbService::class.java).create().get()
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent(NEARBY_UWB_ACTION)))

        var statusCode = -1
        var serviceBinder: IBinder? = Binder()
        val callbacks = object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) {
                statusCode = status
                serviceBinder = binder
            }

            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit

            override fun onPostInitCompleteWithConnectionInfo(
                status: Int,
                binder: IBinder?,
                info: ConnectionInfo?
            ) {
                statusCode = status
                serviceBinder = binder
            }
        }

        val request = GetServiceRequest(GmsService.NEARBY_UWB.SERVICE_ID).apply {
            packageName = "com.spoofed.other"
            gmsVersion = 264531138
            extras = Bundle()
        }
        broker.getService(callbacks, request)

        assertEquals(ConnectionResult.DEVELOPER_ERROR, statusCode)
        assertNull(serviceBinder)
    }

    @Test
    fun isAvailableReturnsFalse() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        // Wire literal: tx 1001 -> IBooleanResultListener tx 1.
        transactWithCallback(
            binder = binder,
            txCode = 1001,
            expectedDescriptor = "com.google.android.gms.nearby.uwb.internal.IBooleanResultListener",
            expectedCallbackCode = 1
        ).useParcel {
            assertEquals(0, readInt())
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun getRangingCapabilitiesReturnsAllUnsupportedSafeParcelable() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        transactWithCallback(
            binder = binder,
            txCode = TX_GET_RANGING_CAPABILITIES,
            expectedDescriptor = RANGING_CAPABILITIES_RESULT_LISTENER_DESCRIPTOR,
            expectedCallbackCode = CB_TX_RANGING_CAPABILITIES_RESULT
        ).useParcel {
            assertEquals(1, readInt())
            val end = SafeParcelReader.readObjectHeader(this)
            val seenFields = mutableSetOf<Int>()
            while (dataPosition() < end) {
                val header = SafeParcelReader.readHeader(this)
                val id = SafeParcelReader.getFieldId(header)
                seenFields.add(id)
                when (id) {
                    1, 2, 3, 12, 13 -> assertFalse("Field $id must be false", SafeParcelReader.readBool(this, header))
                    4, 5 -> assertEquals("Field $id must be 0", 0, SafeParcelReader.readInt(this, header))
                    8 -> assertEquals(0f, SafeParcelReader.readFloat(this, header), 0f)
                    6, 7, 9, 10, 11 -> assertArrayEquals(
                        "Field $id must be empty",
                        IntArray(0),
                        SafeParcelReader.readIntArray(this, header)
                    )
                    else -> throw AssertionError("Unexpected RangingCapabilitiesParams field $id")
                }
            }
            assertEquals((1..13).toSet(), seenFields)
            assertEquals(end, dataPosition())
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun getLocalAddressReturnsEmptyAddressParams() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        transactWithCallback(
            binder = binder,
            txCode = TX_GET_LOCAL_ADDRESS,
            expectedDescriptor = UWB_ADDRESS_RESULT_LISTENER_DESCRIPTOR,
            expectedCallbackCode = CB_TX_UWB_ADDRESS_RESULT
        ).useParcel {
            assertEquals(1, readInt())
            val end = SafeParcelReader.readObjectHeader(this)
            var address: ByteArray? = null
            var type = -1
            while (dataPosition() < end) {
                val header = SafeParcelReader.readHeader(this)
                when (SafeParcelReader.getFieldId(header)) {
                    1 -> address = SafeParcelReader.readByteArray(this, header)
                    2 -> type = SafeParcelReader.readInt(this, header)
                    else -> throw AssertionError("Unexpected UwbAddressParams field")
                }
            }
            assertArrayEquals(ByteArray(0), address)
            assertEquals(0, type)
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun getComplexChannelReturnsZeroedChannelParams() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        transactWithCallback(
            binder = binder,
            txCode = TX_GET_COMPLEX_CHANNEL,
            expectedDescriptor = UWB_COMPLEX_CHANNEL_RESULT_LISTENER_DESCRIPTOR,
            expectedCallbackCode = CB_TX_UWB_COMPLEX_CHANNEL_RESULT
        ).useParcel {
            assertEquals(1, readInt())
            val end = SafeParcelReader.readObjectHeader(this)
            val fields = mutableMapOf<Int, Int>()
            while (dataPosition() < end) {
                val header = SafeParcelReader.readHeader(this)
                fields[SafeParcelReader.getFieldId(header)] = SafeParcelReader.readInt(this, header)
            }
            assertEquals(mapOf(1 to 0, 2 to 0, 3 to 0), fields)
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun rangingAndControleeOperationsReturnServiceNotAvailable() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        val unavailableTxs = listOf(
            TX_START_RANGING,
            TX_ADD_CONTROLEE,
            TX_REMOVE_CONTROLEE,
            TX_ADD_CONTROLEE_WITH_SESSION_PARAMS,
            TX_RECONFIGURE_RANGING_INTERVAL,
            TX_RECONFIGURE_RANGE_DATA_NTF
        )
        for (tx in unavailableTxs) {
            transactWithCallback(
                binder = binder,
                txCode = tx,
                expectedDescriptor = RESULT_LISTENER_DESCRIPTOR,
                expectedCallbackCode = CB_TX_RESULT,
                writeRequest = { cb ->
                    writeInt(1)
                    writeSafeObject {
                        // Put a non-callback field before field 1 to verify SafeParcel field scanning.
                        SafeParcelWriter.write(this, 2, 200)
                        SafeParcelWriter.write(this, 1, cb, false)
                        SafeParcelWriter.write(this, 3, Binder(), false)
                    }
                }
            ).useParcel {
                assertEquals("Expected SERVICE_NOT_AVAILABLE for tx $tx", UWB_STATUS_SERVICE_NOT_AVAILABLE, readInt())
                assertEquals(0, dataAvail())
            }
        }
    }

    @Test
    fun stopRangingReturnsOk() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        transactWithCallback(
            binder = binder,
            txCode = TX_STOP_RANGING,
            expectedDescriptor = RESULT_LISTENER_DESCRIPTOR,
            expectedCallbackCode = CB_TX_RESULT
        ).useParcel {
            assertEquals(UWB_STATUS_OK, readInt())
            assertEquals(0, dataAvail())
        }
    }

    @Test
    fun noCallbackTransactionsSucceedWithoutInvokingObserver() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        var observerCalled = false
        val observer = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                observerCalled = true
                return true
            }
        }
        // Wire literals from play-services-nearby:19.5.1 (all sent oneway).
        val txs = listOf(1007, 1016, 1017, 1018, 1019)
        for (tx in txs) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken("com.google.android.gms.nearby.uwb.internal.INearbyUwbService")
                data.writeInt(1)
                data.writeSafeObject {
                    if (tx == 1016 || tx == 1017) {
                        SafeParcelWriter.write(this, 1, observer, false)
                    }
                }
                assertTrue("Expected oneway tx $tx to be handled", binder.transact(tx, data, null, IBinder.FLAG_ONEWAY))
            } finally {
                data.recycle()
            }
        }
        assertFalse("Availability observer must not fire when state has not changed", observerCalled)
    }

    @Test
    fun chimeraServiceProviderResolvesNearbyUwbServiceFromManifest() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must declare exported NearbyUwbService",
            Regex("""<service\b[^>]*android:name="org\.microg\.gms\.nearby\.uwb\.NearbyUwbService"[^>]*android:exported="true"[^>]*>""").containsMatchIn(manifest)
        )
        assertTrue(
            "AndroidManifest.xml must declare Nearby UWB START action",
            manifest.contains("""<action android:name="com.google.android.gms.nearby.uwb.service.START" />""")
        )

        val component = android.content.ComponentName(context.packageName, NearbyUwbService::class.java.name)
        shadowOf(context.packageManager).addServiceIfNotPresent(component)
        shadowOf(context.packageManager).addIntentFilterForService(
            component,
            IntentFilter("com.google.android.gms.nearby.uwb.service.START")
        )
        val provider = Robolectric.setupContentProvider(ServiceProvider::class.java, "${context.packageName}.chimera")
        val response = provider.call(
            "serviceIntentCall",
            null,
            Bundle().apply { putString("serviceActionBundleKey", "com.google.android.gms.nearby.uwb.service.START") }
        )
        val resolvedIntent = response?.getParcelable<Intent>("serviceResponseIntentKey")
        assertNotNull(resolvedIntent)
        assertEquals(NearbyUwbService::class.java.name, resolvedIntent!!.component?.className)
    }

    @Test(timeout = 5000)
    fun craftedMalformedFieldLengthsAndTruncatedTrailersDoNotSpinOrCrash() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        var callbackInvoked = false
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                callbackInvoked = true
                return true
            }
        }

        // Case 1 (infinite-loop regression): object size 8, field id 2 with size 1, leaving <4 trailing bytes.
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeInt((8 shl 16) or SafeParcelable.SAFE_PARCEL_OBJECT_MAGIC)
            writeInt((1 shl 16) or 2)
            writeInt(0)
            assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
        }

        // Case 2: negative extended field sizes (Int.MIN_VALUE and -1) that would abort native Parcel::setDataPosition.
        for (badSize in listOf(Int.MIN_VALUE, -1, Int.MAX_VALUE, 1024)) {
            Parcel.obtain().useParcel {
                writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
                writeInt(1)
                writeInt((12 shl 16) or SafeParcelable.SAFE_PARCEL_OBJECT_MAGIC)
                writeInt(0xFFFF0002.toInt())
                writeInt(badSize)
                writeInt(0)
                assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
            }
        }

        // Case 3: negative or past-end extended object size.
        for (badObjSize in listOf(Int.MIN_VALUE, -4, Int.MAX_VALUE, 9999)) {
            Parcel.obtain().useParcel {
                writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
                writeInt(1)
                writeInt(0xFFFF0000.toInt() or SafeParcelable.SAFE_PARCEL_OBJECT_MAGIC)
                writeInt(badObjSize)
                writeStrongBinder(callback)
                assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
            }
        }

        // Case 4: field 1 with extended negative size (must not call readStrongBinder or move cursor negatively).
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeInt((8 shl 16) or SafeParcelable.SAFE_PARCEL_OBJECT_MAGIC)
            writeInt(0xFFFF0001.toInt())
            writeInt(-1)
            assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
        }

        assertFalse("Malformed requests must never invoke a callback", callbackInvoked)
    }

    @Test
    fun unknownTransactionsReturnFalse() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())
        for (unknownTx in listOf(1010, 1011, 1015, 1099)) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
                assertFalse(binder.transact(unknownTx, data, null, IBinder.FLAG_ONEWAY))
            } finally {
                data.recycle()
            }
        }
    }

    @Test
    fun nullMalformedAndDeadCallbacksDoNotCrashService() {
        val binder = NearbyUwbBinder(Binder.getCallingUid())

        // Null SafeParcelable marker (0)
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(0)
            assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
        }

        // SafeParcelable missing field 1
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeSafeObject { SafeParcelWriter.write(this, 2, 123) }
            assertTrue(binder.transact(TX_START_RANGING, this, null, IBinder.FLAG_ONEWAY))
        }

        // Malformed SafeParcelable header
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeInt(0x12345678)
            assertTrue(binder.transact(TX_GET_LOCAL_ADDRESS, this, null, IBinder.FLAG_ONEWAY))
        }

        // Client dies before oneway callback completes
        val deadCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                throw DeadObjectException()
            }
        }
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeSafeObject { SafeParcelWriter.write(this, 1, deadCallback, false) }
            assertTrue(binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY))
        }
    }

    @Test
    fun binderRejectsWrongCallingUid() {
        val binder = NearbyUwbBinder(Binder.getCallingUid() + 1)
        var callbackInvoked = false
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                callbackInvoked = true
                return true
            }
        }

        // Oneway call: exception is swallowed by Binder transport, but callback must not fire.
        Parcel.obtain().useParcel {
            writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            writeInt(1)
            writeSafeObject { SafeParcelWriter.write(this, 1, callback, false) }
            binder.transact(TX_IS_AVAILABLE, this, null, IBinder.FLAG_ONEWAY)
        }
        assertFalse("Callback must not run for wrong calling UID", callbackInvoked)

        // Synchronous call: SecurityException surfaces via reply.readException().
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(NEARBY_UWB_DESCRIPTOR)
            data.writeInt(1)
            data.writeSafeObject { SafeParcelWriter.write(this, 1, callback, false) }
            assertThrows(SecurityException::class.java) {
                binder.transact(TX_IS_AVAILABLE, data, reply, 0)
                reply.readException()
            }
        } finally {
            data.recycle()
            reply.recycle()
        }
        assertFalse("Callback must not run for wrong calling UID", callbackInvoked)
    }

    private fun Parcel.useParcel(action: Parcel.() -> Unit) {
        try {
            action()
        } finally {
            recycle()
        }
    }
}
