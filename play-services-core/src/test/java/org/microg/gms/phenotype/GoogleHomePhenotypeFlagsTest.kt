/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.api.Status
import com.google.android.gms.phenotype.Configurations
import com.google.android.gms.phenotype.Flag
import com.google.android.gms.phenotype.internal.IPhenotypeCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GoogleHomePhenotypeFlagsTest {
    private val serviceDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeService"
    private val callbacksDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeCallbacks"
    private val googleHomePackage = "com.google.android.apps.chromecast.app"
    private val googleHomeNamespace = "com.google.android.apps.chromecast.app#com.google.android.apps.chromecast.app"
    private val updateAction = "com.google.android.gms.phenotype.UPDATE"
    private val extraPackageName = "com.google.android.gms.phenotype.PACKAGE_NAME"
    private val extraUrgent = "com.google.android.gms.phenotype.URGENT"

    private val txGetConfigurationSnapshot = IBinder.FIRST_CALL_TRANSACTION + 3 // tx 4
    private val txCommitToConfiguration = IBinder.FIRST_CALL_TRANSACTION + 4 // tx 5
    private val txGetConfigurationSnapshotWithToken = IBinder.FIRST_CALL_TRANSACTION + 10 // tx 11
    private val txRegisterSync = IBinder.FIRST_CALL_TRANSACTION + 12 // tx 13

    private val expectedTrueFlags = listOf(
        "45355922", // bulh.b: CameraCustomizedNotificationPayload media gate
        "45618344", // bulh.G: Android 14+ WebP BigPictureStyle.bigPicture(Icon) clip preview
    )

    private fun configurationCallback(read: (Configurations) -> Unit): IPhenotypeCallbacks =
        IPhenotypeCallbacks.Stub.asInterface(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(callbacksDescriptor)
                assertEquals(4, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                assertEquals(0, Status.CREATOR.createFromParcel(data).statusCode)
                assertEquals(1, data.readInt())
                read(Configurations.CREATOR.createFromParcel(data))
                assertEquals(0, data.dataAvail())
                return true
            }
        })

    private fun commitCallback(onStatus: (Status) -> Unit): IPhenotypeCallbacks =
        IPhenotypeCallbacks.Stub.asInterface(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(callbacksDescriptor)
                assertEquals(5, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                onStatus(Status.CREATOR.createFromParcel(data))
                assertEquals(0, data.dataAvail())
                return true
            }
        })

    private fun transactSync(binder: IBinder, code: Int, writeArgs: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(serviceDescriptor)
            writeArgs(data)
            assertTrue(binder.transact(code, data, reply, 0))
            assertTrue("Expected synchronous Binder exception header for tx $code", reply.dataSize() > 0)
            reply.setDataPosition(0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun assertGoogleHomeFlags(configs: Configurations) {
        assertFalse("Full snapshot required so stale empty sharedPrefs_ph is cleared", configs.field5)
        assertTrue("Non-empty serverToken required by Google Home abso.c()", !configs.serverToken.isNullOrEmpty())
        assertTrue("Non-empty snapshotToken required for commitToConfiguration", !configs.snapshotToken.isNullOrEmpty())
        val flags = configs.field4.flatMap { it.flags.toList() }.associateBy { it.name }
        for (name in expectedTrueFlags) {
            val flag = requireNotNull(flags[name]) { "Missing Google Home Phenotype flag $name" }
            assertEquals(Flag.DATA_TYPE_BOOL, flag.dataType)
            assertTrue("Expected $name to be true", flag.bool)
        }
        // How long Favorites and Devices wait for Home Platform reads that microG never answers (CYC-6301).
        val platformWait = requireNotNull(flags["45707942"]) { "Missing Google Home Platform wait limit" }
        assertEquals(Flag.DATA_TYPE_LONG, platformWait.dataType)
        assertEquals(1000L, platformWait.long)
    }

    private fun assertValidUpdateIntent(sent: Intent) {
        assertEquals(updateAction, sent.action)
        assertEquals(googleHomePackage, sent.`package`)
        assertEquals(googleHomeNamespace, sent.getStringExtra(extraPackageName))
        assertTrue(sent.getBooleanExtra(extraUrgent, false))
    }

    @Test
    fun googleHomeSnapshotAndCommitSucceedForInitialAndRepeatFetches() {
        val binder = PhenotypeServiceImpl(googleHomePackage).asBinder()

        var noTokenCaptured: Configurations? = null
        transactSync(binder, txGetConfigurationSnapshot) { data ->
            data.writeStrongInterface(configurationCallback { noTokenCaptured = it })
            data.writeString(googleHomeNamespace)
            data.writeString("user@example.com")
        }
        val initial = requireNotNull(noTokenCaptured) { "No snapshot from getConfigurationSnapshot" }
        assertGoogleHomeFlags(initial)

        var commitStatus: Status? = null
        transactSync(binder, txCommitToConfiguration) { data ->
            data.writeStrongInterface(commitCallback { commitStatus = it })
            data.writeString(initial.snapshotToken)
        }
        assertEquals(0, requireNotNull(commitStatus).statusCode)

        for (priorToken in listOf(null, "unknown")) {
            var captured: Configurations? = null
            transactSync(binder, txGetConfigurationSnapshotWithToken) { data ->
                data.writeStrongInterface(configurationCallback { captured = it })
                data.writeString(googleHomeNamespace)
                data.writeString("user@example.com")
                data.writeString(priorToken)
            }
            assertGoogleHomeFlags(requireNotNull(captured) { "No snapshot for token=$priorToken" })
        }
    }

    @Test
    fun registerSyncReturnsGoogleHomeFlags() {
        val binder = PhenotypeServiceImpl(googleHomePackage).asBinder()

        var captured: Configurations? = null
        transactSync(binder, txRegisterSync) { data ->
            data.writeStrongInterface(configurationCallback { captured = it })
            data.writeString(googleHomeNamespace)
            data.writeInt(30596140)
            data.writeStringArray(arrayOf("ANDROID_CAST"))
            data.writeByteArray(ByteArray(0))
            data.writeString("user@example.com")
            data.writeString(null)
        }
        assertGoogleHomeFlags(requireNotNull(captured))
    }

    @Test
    fun packageReplacedNotifiesGoogleHomeImmediatelyAndFollowsUpOnce() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        val receiver = PhenotypeUpdateReceiver()
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_MY_PACKAGE_REPLACED), Context.RECEIVER_NOT_EXPORTED)
        try {
            shadowApp.clearBroadcastIntents()
            var orderedComplete = false
            app.sendOrderedBroadcast(
                Intent(Intent.ACTION_MY_PACKAGE_REPLACED),
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        orderedComplete = true
                    }
                },
                null,
                0,
                null,
                null,
            )
            ShadowLooper.idleMainLooper()

            val immediate = shadowApp.broadcastIntents.filter {
                it.action == updateAction && it.`package` == googleHomePackage
            }
            assertEquals("Expected one immediate broadcast on upgrade", 1, immediate.size)
            assertValidUpdateIntent(immediate[0])
            assertFalse("PendingResult should remain open until follow-up completes", orderedComplete)

            ShadowLooper.idleMainLooper(PhenotypeUpdateReceiver.FOLLOW_UP_DELAY_MS, TimeUnit.MILLISECONDS)
            val afterFollowUp = shadowApp.broadcastIntents.filter {
                it.action == updateAction && it.`package` == googleHomePackage
            }
            assertEquals("Expected one follow-up broadcast on upgrade", 2, afterFollowUp.size)
            assertValidUpdateIntent(afterFollowUp[1])
            assertTrue("Expected PendingResult.finish() after follow-up", orderedComplete)
        } finally {
            app.unregisterReceiver(receiver)
        }
    }

    @Test
    fun bootCompletedNotifiesGoogleHomeWithoutHoldingOrderedBroadcast() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        val receiver = PhenotypeUpdateReceiver()
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_BOOT_COMPLETED), Context.RECEIVER_NOT_EXPORTED)
        try {
            shadowApp.clearBroadcastIntents()
            var orderedComplete = false
            app.sendOrderedBroadcast(
                Intent(Intent.ACTION_BOOT_COMPLETED),
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        orderedComplete = true
                    }
                },
                null,
                0,
                null,
                null,
            )
            ShadowLooper.idleMainLooper()

            val updates = shadowApp.broadcastIntents.filter {
                it.action == updateAction && it.`package` == googleHomePackage
            }
            assertEquals("Expected one immediate broadcast on boot", 1, updates.size)
            assertValidUpdateIntent(updates[0])
            assertTrue("BOOT_COMPLETED must not hold ordered broadcast with goAsync()", orderedComplete)
        } finally {
            app.unregisterReceiver(receiver)
        }
    }
}
