/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.content.Intent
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
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GearheadPhenotypeFlagsTest {
    private val serviceDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeService"
    private val callbacksDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeCallbacks"
    private val gearheadNamespace = "com.google.android.projection.gearhead"
    private val gsaPackage = "com.google.android.googlequicksearchbox"
    private val gsaAutoLibrariesNamespace = "assistant_auto_tng_libraries_device#$gsaPackage"
    private val gsaAssistantDeviceNamespace = "com.google.android.apps.search.assistant.device#$gsaPackage"

    private val txGetConfigurationSnapshotWithToken = IBinder.FIRST_CALL_TRANSACTION + 10 // tx 11
    private val txRegisterSync = IBinder.FIRST_CALL_TRANSACTION + 12 // tx 13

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

    private fun parseManifest(): org.w3c.dom.Document {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("play-services-core/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifestFile)
    }

    @Test
    fun gearheadSnapshotClearsTtsRequirementWithoutPinningHostMaxApiLevel() {
        val binder = PhenotypeServiceImpl(gearheadNamespace).asBinder()

        var snapshot: Configurations? = null
        transactSync(binder, txGetConfigurationSnapshotWithToken) { data ->
            data.writeStrongInterface(configurationCallback { snapshot = it })
            data.writeString(gearheadNamespace)
            data.writeString("")
            data.writeString(null)
        }
        val snapshotFlags = requireNotNull(snapshot).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertFalse(
            "Watevra__host_max_api_level should not be pinned so Gearhead 18.1+ uses its own built-in default",
            "Watevra__host_max_api_level" in snapshotFlags,
        )
        assertEquals(Flag.DATA_TYPE_STRING, snapshotFlags.getValue("LegacyFrx__frx_tts_package").dataType)
        assertEquals("", snapshotFlags.getValue("LegacyFrx__frx_tts_package").string)
        assertEquals(
            Flag.DATA_TYPE_LONG,
            snapshotFlags.getValue("Messaging__maximum_smart_action_display_text_length").dataType,
        )
        assertEquals(
            25L,
            snapshotFlags.getValue("Messaging__maximum_smart_action_display_text_length").getLong(),
        )

        var registerSync: Configurations? = null
        transactSync(binder, txRegisterSync) { data ->
            data.writeStrongInterface(configurationCallback { registerSync = it })
            data.writeString(gearheadNamespace)
            data.writeInt(1)
            data.writeStringArray(arrayOf("CAR"))
            data.writeByteArray(ByteArray(0))
            data.writeString("")
            data.writeString(null)
        }
        val syncFlags = requireNotNull(registerSync).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertEquals("", syncFlags.getValue("LegacyFrx__frx_tts_package").string)
    }

    @Test
    fun phenotypeUpdateReceiverNotifiesGearheadOnBootAndMicroGUpgrade() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)

        shadowApp.clearBroadcastIntents()
        PhenotypeUpdateReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        val bootUpdates = shadowApp.broadcastIntents.filter {
            it.action == PhenotypeUpdateReceiver.ACTION_PHENOTYPE_UPDATE && it.`package` == gearheadNamespace
        }
        assertEquals(1, bootUpdates.size)
        assertEquals(gearheadNamespace, bootUpdates[0].getStringExtra(PhenotypeUpdateReceiver.EXTRA_PACKAGE_NAME))
        assertTrue(bootUpdates[0].getBooleanExtra(PhenotypeUpdateReceiver.EXTRA_URGENT, false))

        shadowApp.clearBroadcastIntents()
        PhenotypeUpdateReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        ShadowLooper.idleMainLooper()
        assertEquals(
            1,
            shadowApp.broadcastIntents.count {
                it.action == PhenotypeUpdateReceiver.ACTION_PHENOTYPE_UPDATE && it.`package` == gearheadNamespace
            },
        )
        ShadowLooper.idleMainLooper(1_500, TimeUnit.MILLISECONDS)
        assertEquals(
            2,
            shadowApp.broadcastIntents.count {
                it.action == PhenotypeUpdateReceiver.ACTION_PHENOTYPE_UPDATE && it.`package` == gearheadNamespace
            },
        )
    }

    @Test
    fun gsaAutoLibrariesSnapshotEnablesSmartActionsAndBroadcastsUpdate() {
        val binder = PhenotypeServiceImpl(gsaPackage).asBinder()

        var snapshot: Configurations? = null
        transactSync(binder, txGetConfigurationSnapshotWithToken) { data ->
            data.writeStrongInterface(configurationCallback { snapshot = it })
            data.writeString(gsaAutoLibrariesNamespace)
            data.writeString("")
            data.writeString(null)
        }
        val flags = requireNotNull(snapshot).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertEquals(Flag.DATA_TYPE_BOOL, flags.getValue("45430851").dataType)
        assertTrue(flags.getValue("45430851").bool)

        var assistantDeviceSnapshot: Configurations? = null
        transactSync(binder, txGetConfigurationSnapshotWithToken) { data ->
            data.writeStrongInterface(configurationCallback { assistantDeviceSnapshot = it })
            data.writeString(gsaAssistantDeviceNamespace)
            data.writeString("")
            data.writeString(null)
        }
        val deviceFlags = requireNotNull(assistantDeviceSnapshot).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertEquals(Flag.DATA_TYPE_STRING, deviceFlags.getValue("45461903").dataType)
        assertEquals("/system/etc/textclassifier/textclassifier.en.model", deviceFlags.getValue("45461903").string)
        assertEquals(Flag.DATA_TYPE_STRING, deviceFlags.getValue("45429862").dataType)
        assertEquals("/system/etc/textclassifier/lang_id.model", deviceFlags.getValue("45429862").string)
        // Without the product model file present on disk, 45429861 is omitted so older OS images
        // preserve GSA's default /data/misc/textclassifier/actions_suggestions.model fallback.
        assertFalse(deviceFlags.containsKey("45429861"))

        val binderWithModel = PhenotypeServiceImpl(gsaPackage, hasProductActionsModel = { true }).asBinder()
        var assistantDeviceWithModelSnapshot: Configurations? = null
        transactSync(binderWithModel, txGetConfigurationSnapshotWithToken) { data ->
            data.writeStrongInterface(configurationCallback { assistantDeviceWithModelSnapshot = it })
            data.writeString(gsaAssistantDeviceNamespace)
            data.writeString("")
            data.writeString(null)
        }
        val deviceFlagsWithModel = requireNotNull(assistantDeviceWithModelSnapshot).field4
            .flatMap { it.flags.toList() }
            .associateBy { it.name }
        assertEquals(Flag.DATA_TYPE_STRING, deviceFlagsWithModel.getValue("45461903").dataType)
        assertEquals("/system/etc/textclassifier/textclassifier.en.model", deviceFlagsWithModel.getValue("45461903").string)
        assertEquals(Flag.DATA_TYPE_STRING, deviceFlagsWithModel.getValue("45429862").dataType)
        assertEquals("/system/etc/textclassifier/lang_id.model", deviceFlagsWithModel.getValue("45429862").string)
        assertEquals(Flag.DATA_TYPE_STRING, deviceFlagsWithModel.getValue("45429861").dataType)
        assertEquals("/product/etc/textclassifier/actions_suggestions.en.model", deviceFlagsWithModel.getValue("45429861").string)

        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        shadowApp.clearBroadcastIntents()
        PhenotypeUpdateReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)
        val gsaUpdates = shadowApp.broadcastIntents.filter {
            it.action == PhenotypeUpdateReceiver.ACTION_PHENOTYPE_UPDATE && it.`package` == gsaPackage
        }
        assertEquals(2, gsaUpdates.size)
        assertEquals(
            setOf(gsaAutoLibrariesNamespace, gsaAssistantDeviceNamespace),
            gsaUpdates.map { it.getStringExtra(PhenotypeUpdateReceiver.EXTRA_PACKAGE_NAME) }.toSet(),
        )
        assertTrue(gsaUpdates.all { it.getBooleanExtra(PhenotypeUpdateReceiver.EXTRA_URGENT, false) })
    }

    @Test
    fun manifestDeclaresCarSpeedNormalAndPhenotypeUpdateBroadcastSignature() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val doc = parseManifest()
        val permissions = mutableMapOf<String, String>()
        val nodes = doc.getElementsByTagName("permission")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            permissions[el.getAttributeNS(androidNs, "name")] = el.getAttributeNS(androidNs, "protectionLevel")
        }
        assertEquals("normal", permissions["com.google.android.gms.permission.CAR_SPEED"])
        assertEquals("signature", permissions["com.google.android.gms.permission.PHENOTYPE_UPDATE_BROADCAST"])

        val usesNodes = doc.getElementsByTagName("uses-permission")
        val uses = (0 until usesNodes.length).map { (usesNodes.item(it) as Element).getAttributeNS(androidNs, "name") }.toSet()
        assertTrue("com.google.android.gms.permission.PHENOTYPE_UPDATE_BROADCAST" in uses)
    }
}
