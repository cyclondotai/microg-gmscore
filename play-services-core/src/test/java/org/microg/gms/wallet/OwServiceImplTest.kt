/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.wallet

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cyclon.UnsupportedApiProvider
import org.microg.gms.cyclon.UnsupportedApiRecorder
import org.microg.gms.cyclon.UnsupportedApiStore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.io.File

/**
 * Google Pay calls as Google's own play-services-wallet 19.4.0 sends them: the transaction codes and argument order are
 * written out here, not taken from our AIDL, because apps ship that library (CYC-6614).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class OwServiceImplTest {
    private val shopPkg = "com.example.shop"
    private val shopUid = 10345
    private val corePkg = "ai.cyclon.core"
    private val coreUid = 10123
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: UnsupportedApiProvider
    private var told = 0
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { told++ }
    }

    /** The app's side, read as Google's callback stub reads it: every argument, and nothing may be left over. */
    private open class App : Binder() {
        val answers = ArrayList<Triple<Int, Int, Boolean?>>()
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
            if (code !in 9..10) assertTrue("one-way, as in the library", flags and FLAG_ONEWAY != 0)
            data.enforceInterface(CALLBACKS)
            var offered: Boolean? = null
            val status = if (code == 4) data.readInt() else {
                assertEquals("a status comes first", 1, data.readInt())
                Status.CREATOR.createFromParcel(data).statusCode
            }
            when (code) {
                9 -> offered = data.readInt() != 0
                14, 19 -> assertEquals("no payment data or intent", 0, data.readInt())
            }
            if (code != 10) { // The old client token answer, which this change leaves alone.
                assertEquals("the library reads the bundle without a null check", 1, data.readInt())
                Bundle.CREATOR.createFromParcel(data)
                assertEquals("nothing is left over", 0, data.dataAvail())
            }
            answers.add(Triple(code, status, offered))
            return true
        }
    }

    @Before
    fun setup() {
        install(shopPkg, shopUid, 0)
        install(corePkg, coreUid, ApplicationInfo.FLAG_SYSTEM)
        reset()
        UnsupportedApiRecorder.init(context)
        UnsupportedApiRecorder.flushPersist()
        provider = UnsupportedApiProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = UnsupportedApiProvider.AUTHORITY; packageName = "com.google.android.gms" })
        }
        context.contentResolver.registerContentObserver(Uri.parse(UnsupportedApiRecorder.OPERATION_URI), true, observer)
    }

    @After
    fun tearDown() {
        context.contentResolver.unregisterContentObserver(observer)
        reset()
        ShadowBinder.reset()
    }

    private fun reset() {
        UnsupportedApiRecorder.flushPersist()
        UnsupportedApiRecorder.store.clear()
        File(context.noBackupFilesDir, UnsupportedApiRecorder.DIR_NAME).deleteRecursively()
    }

    private fun install(pkg: String, packageUid: Int, systemFlags: Int) {
        val packages = shadowOf(context.packageManager)
        packages.installPackage(PackageInfo().apply {
            packageName = pkg
            versionName = "3.2"
            longVersionCode = 32
            applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = packageUid; flags = systemFlags }
        })
        packages.setPackagesForUid(packageUid, pkg)
    }

    /** Google's library writes: token, request (1 + safe parcel), arguments (1 + bundle), callback; and sends it one-way. */
    private fun send(code: Int, app: App = App()): App {
        ShadowBinder.setCallingUid(shopUid)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE)
            data.writeInt(1)
            writeRequest(data)
            data.writeInt(1)
            Bundle().apply { putString("androidPackageName", shopPkg) }.writeToParcel(data, 0)
            data.writeStrongBinder(app)
            data.setDataPosition(0)
            (OwServiceImpl(context) as IBinder).transact(code, data, reply, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
            reply.recycle()
        }
        return app
    }

    /** A safe parcel with one field microG doesn't know: the purchase as JSON, field 10. */
    private fun writeRequest(data: Parcel) {
        data.writeInt(0x4F45 or (-0x10000))
        val size = data.dataPosition()
        data.writeInt(0)
        data.writeInt(10 or (-0x10000))
        val field = data.dataPosition()
        data.writeInt(0)
        data.writeString("""{"totalPrice":"12.34"}""")
        val end = data.dataPosition()
        data.setDataPosition(size); data.writeInt(end - size - 4)
        data.setDataPosition(field); data.writeInt(end - field - 4)
        data.setDataPosition(end)
    }

    private fun entries(method: String, arg: String?): List<JSONObject> {
        ShadowBinder.setCallingUid(coreUid)
        val array = JSONArray(provider.call(method, arg, null).getString(UnsupportedApiProvider.KEY_ENTRIES))
        return List(array.length()) { array.getJSONObject(it) }
    }

    @Test
    fun payingIsAnsweredWithAnErrorRecordedAndToldToCore() {
        assertEquals(listOf(Triple(14, CommonStatusCodes.INTERNAL_ERROR, null)), send(19).answers)

        val entry = entries(UnsupportedApiProvider.METHOD_RECENT, shopPkg).single()
        assertEquals(UnsupportedApiStore.KIND_UNSUPPORTED_OPERATION, entry.getString("kind"))
        assertEquals("WALLET", entry.getString("service"))
        assertEquals("loadPaymentData", entry.getJSONArray("features").getString(0))
        assertFalse("the purchase stays out of the record", entry.toString().contains("12.34"))
        assertEquals(1, told)
    }

    @Test
    fun askingWhetherGooglePayIsThereIsNoFailure() {
        assertEquals(listOf(Triple(9, CommonStatusCodes.SUCCESS, false)), send(14).answers)
        assertEquals(UnsupportedApiStore.KIND_AVAILABILITY_CHECK,
            entries(UnsupportedApiProvider.METHOD_RECENT, shopPkg).single().getString("kind"))
        assertTrue("no diagnostic", entries(UnsupportedApiProvider.METHOD_PEEK, null).isEmpty())
        send(14)
        assertTrue("nor on a repeat", entries(UnsupportedApiProvider.METHOD_PEEK, null).isEmpty())
        assertEquals(0, told)
    }

    @Test
    fun theOtherWalletCallsAreAnsweredAndRecordedButDoNotTellCore() {
        assertEquals(listOf(Triple(4, CommonStatusCodes.INTERNAL_ERROR, null)), send(6).answers)
        assertEquals(listOf(Triple(19, CommonStatusCodes.INTERNAL_ERROR, null)), send(24).answers)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, send(15).answers.single().second)
        assertTrue(send(22).answers.isEmpty())
        val operations = entries(UnsupportedApiProvider.METHOD_PEEK, null).map { it.getJSONArray("features").getString(0) }.toSet()
        assertEquals(setOf("createWalletObjects", "getPaymentCardRecognitionIntent", "getClientToken", "transaction_22"), operations)
        assertEquals(0, told)
    }

    @Test
    fun anAppThatDiedStillLeavesARecord() {
        send(19, object : App() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = throw IllegalStateException("gone")
        })
        assertEquals(1, entries(UnsupportedApiProvider.METHOD_RECENT, shopPkg).size)
    }

    private companion object {
        const val SERVICE = "com.google.android.gms.wallet.internal.IOwService"
        const val CALLBACKS = "com.google.android.gms.wallet.internal.IWalletServiceCallbacks"
    }
}
