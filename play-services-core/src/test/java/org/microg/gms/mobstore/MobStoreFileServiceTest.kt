/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.accounts.Account
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.mobstore.DeleteFileRequest
import com.google.android.gms.mobstore.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.IMobStoreFileService
import com.google.android.gms.mobstore.OpenFileDescriptorRequest
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.google.android.gms.mobstore.RenameRequest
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
import java.io.FileInputStream
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class MobStoreFileServiceTest {
    private lateinit var context: Context
    private val googlePackage = "com.google.android.gm"
    private val quickSearchPackage = "com.google.android.googlequicksearchbox"
    private val thirdPartyPackage = "com.example.thirdparty"

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        for (pkg in listOf(googlePackage, quickSearchPackage, thirdPartyPackage)) {
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    uid = Binder.getCallingUid()
                }
            })
        }
    }

    private fun openViaService(
        impl: MobStoreFileServiceImpl,
        uri: Uri,
        mode: Int = OpenFileDescriptorRequest.MODE_READ,
        apiMetadata: ApiMetadata? = ApiMetadata.DEFAULT
    ): Pair<Status, OpenFileDescriptorResponse?> {
        var gotStatus: Status? = null
        var gotResponse: OpenFileDescriptorResponse? = null
        val cb = object : IMobStoreFileCallbacks.Stub() {
            override fun onFileDescriptorOpened(status: Status?, response: OpenFileDescriptorResponse?, meta: ApiMetadata?) {
                gotStatus = status
                gotResponse = response
            }
            override fun onFileDeleted(status: Status?, meta: ApiMetadata?) = Unit
            override fun onRenamed(status: Status?, meta: ApiMetadata?) = Unit
        }
        impl.openFileDescriptor(cb, OpenFileDescriptorRequest(uri, mode), apiMetadata)
        return requireNotNull(gotStatus) to gotResponse
    }

    private fun deleteViaService(impl: MobStoreFileServiceImpl, uri: Uri): Status {
        var gotStatus: Status? = null
        val cb = object : IMobStoreFileCallbacks.Stub() {
            override fun onFileDescriptorOpened(status: Status?, response: OpenFileDescriptorResponse?, meta: ApiMetadata?) = Unit
            override fun onFileDeleted(status: Status?, meta: ApiMetadata?) {
                gotStatus = status
            }
            override fun onRenamed(status: Status?, meta: ApiMetadata?) = Unit
        }
        impl.deleteFile(cb, DeleteFileRequest(uri), ApiMetadata.DEFAULT)
        return requireNotNull(gotStatus)
    }

    private fun renameViaService(impl: MobStoreFileServiceImpl, from: Uri, to: Uri): Status {
        var gotStatus: Status? = null
        val cb = object : IMobStoreFileCallbacks.Stub() {
            override fun onFileDescriptorOpened(status: Status?, response: OpenFileDescriptorResponse?, meta: ApiMetadata?) = Unit
            override fun onFileDeleted(status: Status?, meta: ApiMetadata?) = Unit
            override fun onRenamed(status: Status?, meta: ApiMetadata?) {
                gotStatus = status
            }
        }
        impl.rename(cb, RenameRequest(from, to), ApiMetadata.DEFAULT)
        return requireNotNull(gotStatus)
    }

    @Test
    fun gmsServiceMapsActionAndServiceId() {
        assertEquals(160, GmsService.MOBSTORE_FILE.SERVICE_ID)
        assertEquals("com.google.android.mobstore.service.START", GmsService.MOBSTORE_FILE.ACTION)
        assertEquals(GmsService.MOBSTORE_FILE, GmsService.byServiceId(160))
    }

    @Test
    fun brokerReturnsSuccessBinderAndAllMobStoreFeatures() {
        val service = Robolectric.buildService(MobStoreFileService::class.java).create().get()
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent("com.google.android.mobstore.service.START")))

        var statusCode = -1
        var binder: IBinder? = null
        var info: ConnectionInfo? = null
        val callbacks = object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, b: IBinder?, params: Bundle?) {
                statusCode = status
                binder = b
            }
            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
            override fun onPostInitCompleteWithConnectionInfo(status: Int, b: IBinder?, ci: ConnectionInfo?) {
                statusCode = status
                binder = b
                info = ci
            }
        }

        broker.getService(callbacks, GetServiceRequest(GmsService.MOBSTORE_FILE.SERVICE_ID).apply {
            packageName = googlePackage
            gmsVersion = 264531144
        })

        assertEquals(ConnectionResult.SUCCESS, statusCode)
        assertNotNull(binder)
        assertEquals("com.google.android.gms.mobstore.IMobStoreFileService", binder!!.interfaceDescriptor)
        val features = info?.features?.associate { it.name to it.version }.orEmpty()
        assertEquals(
            mapOf(
                "mdd_download_right_now" to 1L,
                "mdd_delayed_download" to 1L,
                "mobstore_write_api" to 1L,
                "mobstore_rename" to 1L,
                "icing_get_document" to 1L
            ),
            features
        )
    }

    @Test
    fun brokerRejectsSpoofedPackageName() {
        val service = Robolectric.buildService(MobStoreFileService::class.java).create().get()
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent("com.google.android.mobstore.service.START")))

        var statusCode = -1
        var binder: IBinder? = Binder()
        val callbacks = object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, b: IBinder?, params: Bundle?) {
                statusCode = status
                binder = b
            }
            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
            override fun onPostInitCompleteWithConnectionInfo(status: Int, b: IBinder?, ci: ConnectionInfo?) {
                statusCode = status
                binder = b
            }
        }

        broker.getService(callbacks, GetServiceRequest(GmsService.MOBSTORE_FILE.SERVICE_ID).apply {
            packageName = "com.spoofed.other"
            gmsVersion = 264531144
        })

        assertEquals(ConnectionResult.DEVELOPER_ERROR, statusCode)
        assertNull(binder)
    }

    @Test
    fun missingManagedProfileInfoReturnsStockStatus33500() {
        val impl = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        val account = Account("alice@gmail.com", "com.google")
        val uri = MobStoreUriResolver.buildMdiProfileInfoUri(account)

        val (status, resp) = openViaService(impl, uri)
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, status.statusCode)
        assertNull(resp)
    }

    @Test
    fun readsManagedProfileInfoBytesOverRawBinderTransaction() {
        val account = Account("alice@gmail.com", "com.google")
        val payload = byteArrayOf(0x0A, 0x05, 0x1A, 0x03, 0x01, 0x02, 0x03)
        val file = MobStoreUriResolver.profileInfoFile(context, account)
        file.parentFile!!.mkdirs()
        file.writeBytes(payload)

        val impl = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        val uri = MobStoreUriResolver.buildMdiProfileInfoUri(account)

        // Verify raw wire transaction code 1 (IMobStoreFileService.openFileDescriptor) and callback tx 1.
        var gotStatus: Status? = null
        var gotBytes: ByteArray? = null
        var gotApiMetadata: ApiMetadata? = null
        val rawCb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.mobstore.IMobStoreFileCallbacks")
                assertEquals(1, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                gotStatus = Status.CREATOR.createFromParcel(data)
                assertEquals(1, data.readInt())
                val resp = OpenFileDescriptorResponse.CREATOR.createFromParcel(data)
                gotBytes = FileInputStream(resp.fileDescriptor!!.fileDescriptor).use { it.readBytes() }
                resp.fileDescriptor!!.close()
                if (data.dataAvail() > 0 && data.readInt() != 0) {
                    gotApiMetadata = ApiMetadata.CREATOR.createFromParcel(data)
                }
                assertEquals(0, data.dataAvail())
                return true
            }
        }
        val reqParcel = Parcel.obtain()
        val replyParcel = Parcel.obtain()
        try {
            reqParcel.writeInterfaceToken("com.google.android.gms.mobstore.IMobStoreFileService")
            reqParcel.writeStrongBinder(rawCb)
            reqParcel.writeInt(1)
            OpenFileDescriptorRequest(uri, OpenFileDescriptorRequest.MODE_READ).writeToParcel(reqParcel, 0)
            reqParcel.writeInt(1)
            ApiMetadata.DEFAULT.writeToParcel(reqParcel, 0)
            assertTrue(impl.asBinder().transact(1, reqParcel, replyParcel, 0))
            replyParcel.readException()
        } finally {
            reqParcel.recycle()
            replyParcel.recycle()
        }

        assertEquals(CommonStatusCodes.SUCCESS, gotStatus?.statusCode)
        assertArrayEquals(payload, gotBytes)
        assertNotNull(gotApiMetadata)
        assertFalse(gotApiMetadata!!.skip)
    }

    @Test
    fun rejectsTraversalHiddenDeviceAccountAndUnauthorizedCallers() {
        val googleImpl = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        val thirdPartyImpl = MobStoreFileServiceImpl(context, thirdPartyPackage, Binder.getCallingUid()) { _, _ -> false }

        // Traversal and malformed URIs
        val badUris = listOf(
            "file:///etc/passwd",
            "android://com.other.pkg/managed/mdisync/shared/a.pb",
            "android://com.google.android.gms/managed/mdisync/shared/../../../databases/pluscontacts.db",
            "android://com.google.android.gms/managed/mdisync/shared/./profile_info.pb",
            "android://com.google.android.gms/managed/mdisync/shared/a.pb?q=1",
            "android://com.google.android.gms/managed/mdisync/shared/a.pb#frag",
            "android://com.google.android.gms/files/folsom/secret.key",
            "android://com.google.android.gms/databases/pluscontacts.db"
        )
        for (raw in badUris) {
            val (status, resp) = openViaService(googleImpl, Uri.parse(raw))
            assertEquals("Expected DEVELOPER_ERROR for $raw", CommonStatusCodes.DEVELOPER_ERROR, status.statusCode)
            assertNull(resp)
        }

        // Hidden Cyclon device account must return 33500 even if a file exists
        val deviceAccount = Account("cyclondevice@gmail.com", "com.google")
        val devFile = MobStoreUriResolver.profileInfoFile(context, deviceAccount)
        devFile.parentFile!!.mkdirs()
        devFile.writeBytes(byteArrayOf(1, 2, 3))
        val (devStatus, devResp) = openViaService(googleImpl, MobStoreUriResolver.buildMdiProfileInfoUri(deviceAccount))
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, devStatus.statusCode)
        assertNull(devResp)

        // Third-party caller denied on /managed/mdisync/, allowed on /files/datadownload/shared/public_3p/
        val alice = Account("alice@gmail.com", "com.google")
        val (deniedStatus, _) = openViaService(thirdPartyImpl, MobStoreUriResolver.buildMdiProfileInfoUri(alice))
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, deniedStatus.statusCode)

        val pub3pFile = File(context.filesDir, "datadownload/shared/public_3p/sample.bin")
        pub3pFile.parentFile!!.mkdirs()
        pub3pFile.writeBytes("hello".toByteArray())
        val (pubStatus, pubResp) = openViaService(
            thirdPartyImpl,
            Uri.parse("android://com.google.android.gms/files/datadownload/shared/public_3p/sample.bin")
        )
        assertEquals(CommonStatusCodes.SUCCESS, pubStatus.statusCode)
        assertNotNull(pubResp?.fileDescriptor)
        pubResp!!.fileDescriptor!!.close()
    }

    @Test
    fun writeRenameAndDeleteEnforceAllowlistAndFlatDirectory() {
        val qsImpl = MobStoreFileServiceImpl(context, quickSearchPackage, Binder.getCallingUid()) { _, _ -> true }
        val gmImpl = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }

        val srcUri = Uri.parse("android://com.google.android.gms/files/mobstore/shared/assistant_geo_voice_biasing/public/tmp.pb")
        val dstUri = Uri.parse("android://com.google.android.gms/files/mobstore/shared/assistant_geo_voice_biasing/public/final.pb")
        val subUri = Uri.parse("android://com.google.android.gms/files/mobstore/shared/assistant_geo_voice_biasing/public/sub/a.pb")

        // Gmail is not in write allowlist
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, openViaService(gmImpl, srcUri, OpenFileDescriptorRequest.MODE_WRITE).first.statusCode)
        // Subdirectory writes rejected
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, openViaService(qsImpl, subUri, OpenFileDescriptorRequest.MODE_WRITE).first.statusCode)
        // Unsupported open mode rejected
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, openViaService(qsImpl, srcUri, 99).first.statusCode)
        // Missing file on rename returns 33500; missing file on delete returns 10
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, renameViaService(qsImpl, srcUri, dstUri).statusCode)
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, deleteViaService(qsImpl, srcUri).statusCode)

        // Write -> Rename -> Read -> Delete lifecycle
        val (wStatus, wResp) = openViaService(qsImpl, srcUri, OpenFileDescriptorRequest.MODE_WRITE)
        assertEquals(CommonStatusCodes.SUCCESS, wStatus.statusCode)
        FileOutputStream(wResp!!.fileDescriptor!!.fileDescriptor).use { it.write("bias-v1".toByteArray()) }
        wResp.fileDescriptor!!.close()

        assertEquals(CommonStatusCodes.SUCCESS, renameViaService(qsImpl, srcUri, dstUri).statusCode)

        val (rStatus, rResp) = openViaService(gmImpl, dstUri, OpenFileDescriptorRequest.MODE_READ)
        assertEquals(CommonStatusCodes.SUCCESS, rStatus.statusCode)
        val content = FileInputStream(rResp!!.fileDescriptor!!.fileDescriptor).use { it.readBytes() }
        rResp.fileDescriptor!!.close()
        assertEquals("bias-v1", String(content))

        assertEquals(CommonStatusCodes.SUCCESS, deleteViaService(qsImpl, dstUri).statusCode)
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, openViaService(gmImpl, dstUri, OpenFileDescriptorRequest.MODE_READ).first.statusCode)
    }

    @Test
    fun binderRejectsWrongCallingUid() {
        val impl = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid() + 1) { _, _ -> true }
        val uri = MobStoreUriResolver.buildMdiProfileInfoUri(Account("alice@gmail.com", "com.google"))
        assertThrows(SecurityException::class.java) {
            openViaService(impl, uri)
        }
    }

    @Test
    fun manifestDeclaresMobStoreServiceOutsideDummyServiceAndChimeraResolvesIt() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must declare exported MobStoreFileService",
            Regex("""<service\b[^>]*android:name="org\.microg\.gms\.mobstore\.MobStoreFileService"[^>]*android:exported="true"[^>]*>""").containsMatchIn(manifest)
        )
        val occurrences = Regex("""com\.google\.android\.mobstore\.service\.START""").findAll(manifest).count()
        assertEquals("mobstore START action must appear exactly once (removed from DummyService)", 1, occurrences)

        val component = ComponentName(context.packageName, MobStoreFileService::class.java.name)
        shadowOf(context.packageManager).addServiceIfNotPresent(component)
        shadowOf(context.packageManager).addIntentFilterForService(
            component,
            IntentFilter("com.google.android.mobstore.service.START")
        )
        val provider = Robolectric.setupContentProvider(ServiceProvider::class.java, "${context.packageName}.chimera")
        val response = provider.call(
            "serviceIntentCall",
            null,
            Bundle().apply { putString("serviceActionBundleKey", "com.google.android.mobstore.service.START") }
        )
        val resolved = response?.getParcelable<Intent>("serviceResponseIntentKey")
        assertNotNull(resolved)
        assertEquals(MobStoreFileService::class.java.name, resolved!!.component?.className)
    }
}
