/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.api.Status
import com.google.android.gms.phenotype.Configurations
import com.google.android.gms.phenotype.Flag
import com.google.android.gms.phenotype.internal.IPhenotypeCallbacks
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GearheadPhenotypeFlagsTest {
    private val serviceDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeService"
    private val callbacksDescriptor = "com.google.android.gms.phenotype.internal.IPhenotypeCallbacks"
    private val gearheadNamespace = "com.google.android.projection.gearhead"
    private val carNamespace = "com.google.android.gms.car"

    private val txGetConfigurationSnapshotWithToken = IBinder.FIRST_CALL_TRANSACTION + 10 // tx 11
    private val txRegisterSync = IBinder.FIRST_CALL_TRANSACTION + 12 // tx 13

    private fun configurationCallback(expectedCode: Int = 4, read: (Configurations) -> Unit): IPhenotypeCallbacks =
        IPhenotypeCallbacks.Stub.asInterface(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(callbacksDescriptor)
                assertEquals(expectedCode, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                assertEquals(0, Status.CREATOR.createFromParcel(data).statusCode)
                assertEquals(1, data.readInt())
                read(Configurations.CREATOR.createFromParcel(data))
                assertEquals(0, data.dataAvail())
                return true
            }
        })

    private fun flagCallback(read: (Flag?) -> Unit): IPhenotypeCallbacks =
        IPhenotypeCallbacks.Stub.asInterface(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(callbacksDescriptor)
                assertEquals(9, code)
                assertEquals(1, data.readInt())
                assertEquals(0, Status.CREATOR.createFromParcel(data).statusCode)
                read(if (data.readInt() != 0) Flag.CREATOR.createFromParcel(data) else null)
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

    private fun providerRows(namespace: String): Map<String, String> {
        val provider = Robolectric.buildContentProvider(ConfigurationProvider::class.java).create().get()
        val uri = Uri.parse("content://com.google.android.gms.phenotype/$namespace")
        val cursor = requireNotNull(provider.query(uri, null, null, null, null))
        return cursor.use {
            buildMap {
                while (it.moveToNext()) {
                    put(it.getString(0), it.getString(1))
                }
            }
        }
    }

    @Test
    fun gearheadSnapshotAndRegisterSyncIncludeCarAppApiLevelAndEmptyTtsRequirement() {
        val binder = PhenotypeServiceImpl(gearheadNamespace).asBinder()

        var snapshot: Configurations? = null
        transactSync(binder, txGetConfigurationSnapshotWithToken) { data ->
            data.writeStrongInterface(configurationCallback { snapshot = it })
            data.writeString(gearheadNamespace)
            data.writeString("")
            data.writeString(null)
        }
        val snapshotFlags = requireNotNull(snapshot).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertEquals(Flag.DATA_TYPE_BYTES, snapshotFlags.getValue("Watevra__host_max_api_level").dataType)
        assertArrayEquals(
            byteArrayOf(0x0A, 0x09) + "DEFAULT:8".toByteArray(),
            snapshotFlags.getValue("Watevra__host_max_api_level").bytes,
        )
        assertEquals(Flag.DATA_TYPE_STRING, snapshotFlags.getValue("LegacyFrx__frx_tts_package").dataType)
        assertEquals("", snapshotFlags.getValue("LegacyFrx__frx_tts_package").string)
        assertEquals(Flag.DATA_TYPE_STRING, snapshotFlags.getValue("frx_tts_package").dataType)
        assertEquals("", snapshotFlags.getValue("frx_tts_package").string)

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
        assertEquals("", syncFlags.getValue("frx_tts_package").string)
    }

    @Test
    fun legacyCarNamespaceExposesEmptyTtsRequirementViaServiceAndContentProvider() {
        val service = PhenotypeServiceImpl(gearheadNamespace)

        var committed: Configurations? = null
        service.getCommitedConfiguration(configurationCallback(expectedCode = 10) { committed = it }, carNamespace)
        val committedFlags = requireNotNull(committed).field4.flatMap { it.flags.toList() }.associateBy { it.name }
        assertEquals("", committedFlags.getValue("frx_tts_package").string)

        var singleFlag: Flag? = null
        service.getFlag(flagCallback { singleFlag = it }, carNamespace, "frx_tts_package", 0)
        assertNotNull(singleFlag)
        assertEquals(Flag.DATA_TYPE_STRING, singleFlag!!.dataType)
        assertEquals("", singleFlag!!.string)

        assertEquals(mapOf("frx_tts_package" to ""), providerRows(carNamespace))
        assertEquals(
            mapOf("LegacyFrx__frx_tts_package" to "", "frx_tts_package" to ""),
            providerRows(gearheadNamespace),
        )
    }

    @Test
    fun carSpeedPermissionIsDeclaredNormalInManifest() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("play-services-core/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifestFile)
        val permissions = doc.getElementsByTagName("permission")
        var protectionLevel: String? = null
        for (i in 0 until permissions.length) {
            val element = permissions.item(i) as Element
            if (element.getAttributeNS("http://schemas.android.com/apk/res/android", "name") == "com.google.android.gms.permission.CAR_SPEED") {
                protectionLevel = element.getAttributeNS("http://schemas.android.com/apk/res/android", "protectionLevel")
                break
            }
        }
        assertEquals("normal", protectionLevel)
    }
}
