/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.mdisync.CallerInfo
import com.google.android.gms.mdisync.SyncOptions
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks
import com.google.android.gms.mdisync.internal.SyncRequest
import com.google.android.gms.mdisync.internal.SyncResult
import com.google.android.gms.mdisync.internal.TeleportingSyncRequest
import com.google.android.gms.mobstore.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.OpenFileDescriptorRequest
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.squareup.wire.ProtoReader
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.chimera.ServiceProvider
import org.microg.gms.common.GmsService
import org.microg.gms.mdisync.proto.MdiGetPeopleResponse
import org.microg.gms.mdisync.proto.MdiProfileInfo
import org.microg.gms.mobstore.MOBSTORE_STATUS_FILE_NOT_FOUND
import org.microg.gms.mobstore.MobStoreFileServiceImpl
import org.microg.gms.mobstore.MobStoreUriResolver
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class MdiSyncServiceTest {
    private lateinit var context: Context
    private val googlePackage = "com.google.android.apps.photos"
    private val directExecutor = Executor { it.run() }

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = googlePackage
            applicationInfo = ApplicationInfo().apply {
                packageName = googlePackage
                uid = Binder.getCallingUid()
            }
        })
    }

    private fun createTestPngBytes(color: Int, size: Int = 256): ByteArray {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = java.io.ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
    }

    private fun fakeDataSource(
        profile: OwnerProfileSnapshot?,
        photosByUrl: Map<String, ByteArray> = emptyMap(),
        cachedPhoto: ByteArray? = null
    ) = object : MdiProfileDataSource {
        override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? = profile
        override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = profile
        override fun downloadPhoto(url: String): ByteArray =
            photosByUrl[url] ?: throw IOException("404 for $url")
        override fun readCachedPhoto(context: Context, account: Account): ByteArray? = cachedPhoto
    }

    private fun openMobStoreBytes(mobStore: MobStoreFileServiceImpl, uri: Uri): Pair<Status, ByteArray?> {
        var status: Status? = null
        var bytes: ByteArray? = null
        val cb = object : IMobStoreFileCallbacks.Stub() {
            override fun onFileDescriptorOpened(s: Status?, response: OpenFileDescriptorResponse?, meta: ApiMetadata?) {
                status = s
                val pfd = response?.fileDescriptor
                if (pfd != null) {
                    bytes = FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                    pfd.close()
                }
            }
            override fun onFileDeleted(s: Status?, meta: ApiMetadata?) = Unit
            override fun onRenamed(s: Status?, meta: ApiMetadata?) = Unit
        }
        mobStore.openFileDescriptor(cb, OpenFileDescriptorRequest(uri, OpenFileDescriptorRequest.MODE_READ), ApiMetadata.DEFAULT)
        return requireNotNull(status) to bytes
    }

    @Test
    fun gmsServiceMapsActionAndServiceId() {
        assertEquals(215, GmsService.MDI_SYNC.SERVICE_ID)
        assertEquals("com.google.android.gms.mdisync.service.START", GmsService.MDI_SYNC.ACTION)
        assertEquals(GmsService.MDI_SYNC, GmsService.byServiceId(215))
    }

    @Test
    fun brokerRejectsNonGoogleAndSpoofedPackages() {
        val service = Robolectric.buildService(MdiSyncService::class.java).create().get()
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent("com.google.android.gms.mdisync.service.START")))

        fun bindAs(pkg: String): Pair<Int, IBinder?> {
            var code = -1
            var binder: IBinder? = Binder()
            val cb = object : IGmsCallbacks.Stub() {
                override fun onPostInitComplete(status: Int, b: IBinder?, params: Bundle?) {
                    code = status
                    binder = b
                }
                override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
                override fun onPostInitCompleteWithConnectionInfo(status: Int, b: IBinder?, info: ConnectionInfo?) {
                    code = status
                    binder = b
                }
            }
            broker.getService(cb, GetServiceRequest(GmsService.MDI_SYNC.SERVICE_ID).apply {
                packageName = pkg
                gmsVersion = 264531144
            })
            return code to binder
        }

        // Spoofed package name not owned by calling UID
        val (spoofCode, spoofBinder) = bindAs("com.spoofed.pkg")
        assertEquals(ConnectionResult.DEVELOPER_ERROR, spoofCode)
        assertNull(spoofBinder)

        // Installed unsigned third-party package -> API_UNAVAILABLE
        val (nonGoogleCode, nonGoogleBinder) = bindAs(googlePackage)
        assertEquals(ConnectionResult.API_UNAVAILABLE, nonGoogleCode)
        assertNull(nonGoogleBinder)

        // Self-bind from GMS package succeeds and advertises both stock features
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = context.packageName
            applicationInfo = ApplicationInfo().apply {
                packageName = context.packageName
                uid = Binder.getCallingUid()
            }
        })
        var selfCode = -1
        var selfBinder: IBinder? = null
        var selfInfo: ConnectionInfo? = null
        val selfCb = object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, b: IBinder?, params: Bundle?) {
                selfCode = status
                selfBinder = b
            }
            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
            override fun onPostInitCompleteWithConnectionInfo(status: Int, b: IBinder?, info: ConnectionInfo?) {
                selfCode = status
                selfBinder = b
                selfInfo = info
            }
        }
        broker.getService(selfCb, GetServiceRequest(GmsService.MDI_SYNC.SERVICE_ID).apply {
            packageName = context.packageName
            gmsVersion = 264531144
            account = Account("alice@gmail.com", "com.google")
        })
        assertEquals(ConnectionResult.SUCCESS, selfCode)
        assertNotNull(selfBinder)
        assertEquals("com.google.android.gms.mdisync.internal.IMdiSyncService", selfBinder!!.interfaceDescriptor)
        assertEquals(
            mapOf("mdisync_profile_backend" to 1L),
            selfInfo?.features?.associate { it.name to it.version }.orEmpty()
        )
    }

    @Test
    fun endToEndOneGoogleFlowSyncsProfileAndServesAllSixPhotosViaMobStore() {
        val deviceAccount = Account("cyclondevice@gmail.com", "com.google")
        val otherAccount = Account("user", "com.whatsapp")
        val alice = Account("alice@gmail.com", "com.google")
        // Non-microG apps see [otherAccount, alice] (index 1 for alice), NOT deviceAccount.
        val visibleAccounts = arrayOf(otherAccount, alice)

        val avatarUrl = "https://lh3.googleusercontent.com/a/ACg8ocTestAvatar123=s96-c"
        val highResUrl = MdiProfileSyncManager.buildSizedPhotoUrl(avatarUrl, 512)
        assertEquals("https://lh3.googleusercontent.com/a/ACg8ocTestAvatar123=s512-c", highResUrl)

        val photoPayloadV1 = createTestPngBytes(Color.BLUE)
        val dataSource = fakeDataSource(
            profile = OwnerProfileSnapshot(
                gaiaId = "108456789012345678901",
                displayName = "Alice Example",
                givenName = "Alice",
                familyName = "Example",
                avatarUrl = avatarUrl
            ),
            photosByUrl = mapOf(highResUrl to photoPayloadV1)
        )
        val broadcasts = mutableListOf<Intent>()
        val mobStore = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        val profileInfoUri = MobStoreUriResolver.buildMdiProfileInfoUri(alice)

        // Step 1: OneGoogle tries reading profile_info.pb before sync -> gets stock 33500 (FileNotFound)
        val (initialStatus, initialBytes) = openMobStoreBytes(mobStore, profileInfoUri)
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, initialStatus.statusCode)
        assertNull(initialBytes)

        // Step 2: OneGoogle calls IMdiSyncService.sync (raw Binder tx 1) with PROFILE_FORCE_SYNC (op 1)
        val mdiImpl = MdiSyncServiceImpl(
            context = context,
            packageName = googlePackage,
            account = alice,
            callerUid = Binder.getCallingUid(),
            executor = directExecutor,
            syncHandler = { ctx, acct, ts ->
                MdiProfileSyncManager.syncAccount(
                    context = ctx,
                    account = acct,
                    nowMillis = ts,
                    dataSource = dataSource,
                    visibleAccountsProvider = { visibleAccounts },
                    broadcastSender = { _, intent -> broadcasts.add(intent) }
                ).encode()
            }
        )

        var syncStatus: Status? = null
        var syncResultBytes: ByteArray? = null
        val rawCb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.mdisync.internal.IMdiSyncCallbacks")
                assertEquals(1, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                syncStatus = Status.CREATOR.createFromParcel(data)
                assertEquals(1, data.readInt())
                syncResultBytes = SyncResult.CREATOR.createFromParcel(data).data
                assertEquals(1, data.readInt())
                val meta = ApiMetadata.CREATOR.createFromParcel(data)
                assertFalse(meta.skip)
                assertEquals(0, data.dataAvail())
                return true
            }
        }
        val reqParcel = Parcel.obtain()
        val replyParcel = Parcel.obtain()
        try {
            reqParcel.writeInterfaceToken("com.google.android.gms.mdisync.internal.IMdiSyncService")
            reqParcel.writeStrongBinder(rawCb)
            reqParcel.writeInt(1)
            SyncRequest(SyncRequest.OPERATION_PROFILE_FORCE_SYNC, ByteArray(0), SyncOptions(), 1_700_000_000_000L)
                .writeToParcel(reqParcel, 0)
            reqParcel.writeInt(1)
            CallerInfo("profile-OneGoogle", 1L).writeToParcel(reqParcel, 0)
            reqParcel.writeInt(1)
            ApiMetadata.DEFAULT.writeToParcel(reqParcel, 0)
            assertTrue(mdiImpl.asBinder().transact(1, reqParcel, replyParcel, 0))
            replyParcel.readException()
        } finally {
            reqParcel.recycle()
            replyParcel.recycle()
        }

        assertEquals(CommonStatusCodes.SUCCESS, syncStatus?.statusCode)
        assertNotNull(syncResultBytes)

        // Step 3: Verify exact stock GMS protobuf wire field numbers on SyncResult.data (iboj -> ibpm[3] -> gxgy[3,4,48])
        assertExactPersonWireTags(syncResultBytes!!)
        val getPeople = MdiGetPeopleResponse.ADAPTER.decode(syncResultBytes!!)
        assertEquals(1, getPeople.person_response.size)
        val person = getPeople.person_response[0].person!!
        assertEquals("Alice Example", person.name[0].display_name)
        assertEquals("Alice", person.name[0].given_name)
        assertEquals("Example", person.name[0].family_name)
        assertEquals(true, person.name[0].metadata?.primary)
        assertEquals(avatarUrl, person.photo[0].url)
        assertEquals(false, person.photo[0].is_default)
        assertEquals(true, person.photo[0].metadata?.primary)
        assertEquals("108456789012345678901", person.read_only_profile_info[0].owner_id)

        // Step 4: Verify broadcasts fired with exact visible account_index = 1 (not shifted by hidden deviceAccount!)
        assertEquals(2, broadcasts.size)
        assertEquals(ACTION_PROFILE_INFO_UPDATED, broadcasts[0].action)
        assertEquals(1, broadcasts[0].getIntExtra(EXTRA_ACCOUNT_INDEX, -1))
        assertEquals(ACTION_PROFILE_PHOTO_UPDATED, broadcasts[1].action)
        assertEquals(1, broadcasts[1].getIntExtra(EXTRA_ACCOUNT_INDEX, -1))
        assertTrue(deviceAccount != alice)

        // Step 5: OneGoogle locks profile_info.pb.lock, opens profile_info.pb via MobStore, and reads all 6 photo URIs
        val lockUri = MobStoreUriResolver.buildMdiProfileInfoLockUri(alice)
        var lockStatus: Status? = null
        var lockPfd: ParcelFileDescriptor? = null
        val lockCb = object : IMobStoreFileCallbacks.Stub() {
            override fun onFileDescriptorOpened(status: Status?, response: OpenFileDescriptorResponse?, meta: ApiMetadata?) {
                lockStatus = status
                lockPfd = response?.fileDescriptor
            }
            override fun onFileDeleted(status: Status?, meta: ApiMetadata?) = Unit
            override fun onRenamed(status: Status?, meta: ApiMetadata?) = Unit
        }
        mobStore.openFileDescriptor(lockCb, OpenFileDescriptorRequest(lockUri, 0), ApiMetadata.DEFAULT)
        assertEquals("profile_info.pb.lock must exist for OneGoogle ProtoDataStore locking", CommonStatusCodes.SUCCESS, lockStatus?.statusCode)
        assertNotNull(lockPfd)
        ParcelFileDescriptor.AutoCloseInputStream(lockPfd!!).use { fis ->
            val sharedLock = fis.channel.lock(0L, Long.MAX_VALUE, true)
            assertNotNull(sharedLock)
            sharedLock.release()
        }

        val (afterStatus, afterBytes) = openMobStoreBytes(mobStore, profileInfoUri)
        assertEquals(CommonStatusCodes.SUCCESS, afterStatus.statusCode)
        val profileInfo = MdiProfileInfo.ADAPTER.decode(afterBytes!!)
        assertEquals(getPeople, profileInfo.get_people_response)
        val uris = profileInfo.photo_uris!!
        val allSix = listOf(
            uris.tiny_photo_uri,
            uris.small_photo_uri,
            uris.medium_photo_uri,
            uris.large_photo_uri,
            uris.thumbnail_photo_uri,
            uris.x_large_photo_uri
        )
        for (photoUriStr in allSix) {
            assertNotNull(photoUriStr)
            val (pStatus, pBytes) = openMobStoreBytes(mobStore, Uri.parse(photoUriStr!!))
            assertEquals("Expected SUCCESS opening $photoUriStr", CommonStatusCodes.SUCCESS, pStatus.statusCode)
            assertNotNull(pBytes)
            assertTrue("Photo bytes must be non-empty", pBytes!!.isNotEmpty())
            val decoded = BitmapFactory.decodeByteArray(pBytes, 0, pBytes.size)
            assertNotNull("Cached photo at $photoUriStr must be decodable as a Bitmap", decoded)
            decoded.recycle()
        }

        // Step 6: Re-syncing unchanged data emits zero broadcasts
        broadcasts.clear()
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 1_700_000_001_000L,
            dataSource = dataSource,
            visibleAccountsProvider = { visibleAccounts },
            broadcastSender = { _, intent -> broadcasts.add(intent) }
        )
        assertTrue("Unchanged sync must not emit broadcasts", broadcasts.isEmpty())

        // Step 7: Updating the user's photo URL rotates photo URIs, cleans up superseded files & orphan .tmp files, and emits PROFILE_PHOTO_UPDATED
        val avatarUrlV2 = "https://lh3.googleusercontent.com/a/ACg8ocNewPhotoV2=s96-c"
        val highResUrlV2 = MdiProfileSyncManager.buildSizedPhotoUrl(avatarUrlV2, 512)
        val photoPayloadV2 = createTestPngBytes(Color.RED)
        val orphanTmp = File(MobStoreUriResolver.profilePublicDir(context, alice), "photo_deadbeef_0.img.tmp.12345")
        orphanTmp.writeBytes(byteArrayOf(1, 2, 3))
        val dataSourceV2 = fakeDataSource(
            profile = OwnerProfileSnapshot(
                gaiaId = "108456789012345678901",
                displayName = "Alice Example",
                givenName = "Alice",
                familyName = "Example",
                avatarUrl = avatarUrlV2
            ),
            photosByUrl = mapOf(highResUrlV2 to photoPayloadV2)
        )
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 1_700_000_002_000L,
            dataSource = dataSourceV2,
            visibleAccountsProvider = { visibleAccounts },
            broadcastSender = { _, intent -> broadcasts.add(intent) }
        )
        assertTrue(broadcasts.any { it.action == ACTION_PROFILE_PHOTO_UPDATED && it.getIntExtra(EXTRA_ACCOUNT_INDEX, -1) == 1 })
        assertFalse("Orphaned .tmp files must be removed during sync cleanup", orphanTmp.exists())
        val updatedProfile = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertNotEquals(uris.tiny_photo_uri, updatedProfile.photo_uris?.tiny_photo_uri)
        val remainingPhotos = MobStoreUriResolver.profilePublicDir(context, alice)
            .listFiles { f -> f.name.startsWith("photo_") && f.name.endsWith(".img") }
            .orEmpty()
        assertEquals("Previous photo generation must remain alongside V2 to avoid mid-rotation 33500", 12, remainingPhotos.size)
        val (v1StillOpenStatus, _) = openMobStoreBytes(mobStore, Uri.parse(uris.large_photo_uri!!))
        assertEquals("Old V1 URI must remain readable immediately after rotation to V2", CommonStatusCodes.SUCCESS, v1StillOpenStatus.statusCode)
        val (v2Status, v2Bytes) = openMobStoreBytes(mobStore, Uri.parse(updatedProfile.photo_uris!!.large_photo_uri!!))
        assertEquals(CommonStatusCodes.SUCCESS, v2Status.statusCode)
        assertNotNull(v2Bytes)
        val v2Decoded = BitmapFactory.decodeByteArray(v2Bytes!!, 0, v2Bytes.size)
        assertNotNull(v2Decoded)
        v2Decoded.recycle()

        // Step 8: Rotating a second time (V2 -> V3) cleans up V1 while keeping V2 + V3 (12 files total)
        val avatarUrlV3 = "https://lh3.googleusercontent.com/a/ACg8ocNewPhotoV3=s96-c"
        val highResUrlV3 = MdiProfileSyncManager.buildSizedPhotoUrl(avatarUrlV3, 512)
        val photoPayloadV3 = createTestPngBytes(Color.MAGENTA)
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 1_700_000_003_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("108456789012345678901", "Alice Example", "Alice", "Example", avatarUrlV3),
                photosByUrl = mapOf(highResUrlV3 to photoPayloadV3)
            ),
            visibleAccountsProvider = { visibleAccounts },
            broadcastSender = { _, _ -> }
        )
        val afterV3Photos = MobStoreUriResolver.profilePublicDir(context, alice)
            .listFiles { f -> f.name.startsWith("photo_") && f.name.endsWith(".img") }
            .orEmpty()
        assertEquals("V1 must be cleaned up on V2->V3 rotation leaving V2+V3", 12, afterV3Photos.size)
        assertEquals(MOBSTORE_STATUS_FILE_NOT_FOUND, openMobStoreBytes(mobStore, Uri.parse(uris.large_photo_uri!!)).first.statusCode)
        assertEquals(CommonStatusCodes.SUCCESS, openMobStoreBytes(mobStore, Uri.parse(updatedProfile.photo_uris!!.large_photo_uri!!)).first.statusCode)
    }

    @Test
    fun syncWithTeleportUnmarshalsUnlinkedFileDescriptorAndCompletes() {
        val alice = Account("alice@gmail.com", "com.google")
        var capturedOp = -1
        var capturedTs = -1L
        val mdiImpl = MdiSyncServiceImpl(
            context = context,
            packageName = googlePackage,
            account = alice,
            callerUid = Binder.getCallingUid(),
            executor = directExecutor,
            syncHandler = { _, _, ts ->
                capturedOp = SyncRequest.OPERATION_PROFILE_FORCE_SYNC
                capturedTs = ts
                MdiGetPeopleResponse().encode()
            }
        )

        // Simulate cross-process Binder FD transport: marshal SafeParcelable field 1 into a temp file
        // and pass a live read-only FileDescriptor into the Parcel for TeleportingSyncRequest.CREATOR.
        val inner = Parcel.obtain()
        val wireBytes = try {
            val header = com.google.android.gms.common.internal.safeparcel.SafeParcelWriter.writeObjectHeader(inner)
            com.google.android.gms.common.internal.safeparcel.SafeParcelWriter.write(
                inner,
                1,
                SyncRequest(SyncRequest.OPERATION_PROFILE_FORCE_SYNC, ByteArray(0), SyncOptions(), 42_000L),
                0,
                false
            )
            com.google.android.gms.common.internal.safeparcel.SafeParcelWriter.finishObjectHeader(inner, header)
            inner.marshall()
        } finally {
            inner.recycle()
        }
        val tmpFile = File.createTempFile("teleport-test", ".tmp", context.cacheDir)
        tmpFile.writeBytes(wireBytes)
        val pfd = ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val roundTripped = Parcel.obtain().let { p ->
            try {
                p.writeFileDescriptor(pfd.fileDescriptor)
                p.setDataPosition(0)
                TeleportingSyncRequest.CREATOR.createFromParcel(p)
            } finally {
                p.recycle()
                runCatching { pfd.close() }
                tmpFile.delete()
            }
        }

        var gotStatus: Status? = null
        val cb = object : IMdiSyncCallbacks.Stub() {
            override fun onSyncComplete(status: Status?, result: SyncResult?, meta: ApiMetadata?) {
                gotStatus = status
            }
        }
        mdiImpl.syncWithTeleport(cb, roundTripped, CallerInfo("profile-OneGoogle", 1L), ApiMetadata.DEFAULT)
        assertEquals(CommonStatusCodes.SUCCESS, gotStatus?.statusCode)
        assertEquals(SyncRequest.OPERATION_PROFILE_FORCE_SYNC, capturedOp)
        assertEquals(42_000L, capturedTs)
    }

    @Test
    fun errorCodesMatchStockGmsAndHiddenDeviceAccountIsRefused() {
        val alice = Account("alice@gmail.com", "com.google")
        val mdiImpl = MdiSyncServiceImpl(
            context = context,
            packageName = googlePackage,
            account = alice,
            callerUid = Binder.getCallingUid(),
            executor = directExecutor
        )

        fun callSync(req: SyncRequest?, impl: MdiSyncServiceImpl = mdiImpl): Status {
            var got: Status? = null
            val cb = object : IMdiSyncCallbacks.Stub() {
                override fun onSyncComplete(status: Status?, result: SyncResult?, meta: ApiMetadata?) {
                    got = status
                }
            }
            impl.sync(cb, req, CallerInfo("profile-OneGoogle", 1L), ApiMetadata.DEFAULT)
            return requireNotNull(got)
        }

        assertEquals(MDI_STATUS_MALFORMED_REQUEST, callSync(null).statusCode)
        for (unsupportedOp in listOf(
            SyncRequest.OPERATION_UNKNOWN,
            SyncRequest.OPERATION_GIS_SYNC,
            99
        )) {
            assertEquals(
                "Expected 38001 for op $unsupportedOp",
                MDI_STATUS_UNSUPPORTED_OPERATION,
                callSync(SyncRequest(unsupportedOp, ByteArray(0), SyncOptions(), 1L)).statusCode
            )
        }

        // Null account -> 38003
        val noAccountImpl = MdiSyncServiceImpl(context, googlePackage, null, Binder.getCallingUid(), directExecutor)
        assertEquals(
            MDI_STATUS_AUTH_ERROR,
            callSync(SyncRequest(SyncRequest.OPERATION_PROFILE_FORCE_SYNC, ByteArray(0), SyncOptions(), 1L), noAccountImpl).statusCode
        )

        // Hidden device account -> 38003 and zero files written
        val deviceAccount = Account("cyclondevice@gmail.com", "com.google")
        val ex = assertThrows(MdiSyncException::class.java) {
            MdiProfileSyncManager.syncAccount(
                context = context,
                account = deviceAccount,
                visibleAccountsProvider = { arrayOf(deviceAccount) }
            )
        }
        assertEquals(MDI_STATUS_AUTH_ERROR, ex.statusCode)
        assertFalse(MobStoreUriResolver.profileInfoFile(context, deviceAccount).exists())
    }

    @Test
    fun fallsBackToOriginalUrlAndOfflineCachedPhoto() {
        val alice = Account("alice@gmail.com", "com.google")
        val rawUrl = "https://lh3.googleusercontent.com/a/ACg8ocFallback=s96-c"
        val origBytes = createTestPngBytes(Color.BLUE)

        // High-res =s512-c fails (404), original =s96-c succeeds
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", null, rawUrl),
                photosByUrl = mapOf(rawUrl to origBytes)
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val stored1 = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertNotNull(stored1.photo_uris?.medium_photo_uri)

        // New URL where both network URLs fail -> falls back to PeopleManager cached photo
        val newUrl = "https://lh3.googleusercontent.com/a/ACg8ocFallbackV2=s96-c"
        val cachedBytes = createTestPngBytes(Color.GREEN)
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", null, newUrl),
                photosByUrl = emptyMap(),
                cachedPhoto = cachedBytes
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val stored2 = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        val mobStore = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        val (status, bytes) = openMobStoreBytes(mobStore, Uri.parse(stored2.photo_uris!!.small_photo_uri!!))
        assertEquals(CommonStatusCodes.SUCCESS, status.statusCode)
        assertNotNull(bytes)
        val cachedDecoded = BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size)
        assertNotNull(cachedDecoded)
        cachedDecoded.recycle()
    }

    @Test
    fun offlineOrFailedSyncPreservesGoodAvatarAndReturnsNetworkError() {
        val alice = Account("alice@gmail.com", "com.google")
        val urlV1 = "https://lh3.googleusercontent.com/a/ACg8ocGoodV1=s96-c"
        val highResV1 = MdiProfileSyncManager.buildSizedPhotoUrl(urlV1, 512)
        val pngV1 = createTestPngBytes(Color.BLUE)

        // 1. Initial successful sync writes profile_info.pb + 6 photo files
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 10_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", "L", urlV1),
                photosByUrl = mapOf(highResV1 to pngV1)
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val goodProfile = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        val goodUri = Uri.parse(goodProfile.photo_uris!!.large_photo_uri!!)

        // 2. Offline userinfo fetch throws IOException -> NETWORK_ERROR, existing pb & photos untouched, 0 broadcasts
        val broadcasts = mutableListOf<Intent>()
        val offlineDataSource = object : MdiProfileDataSource {
            override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? {
                throw IOException("Offline")
            }
            override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun downloadPhoto(url: String): ByteArray = throw IOException("Offline")
            override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
        }
        val ex = assertThrows(MdiSyncException::class.java) {
            MdiProfileSyncManager.syncAccount(
                context = context,
                account = alice,
                nowMillis = 20_000L,
                dataSource = offlineDataSource,
                visibleAccountsProvider = { arrayOf(alice) },
                broadcastSender = { _, intent -> broadcasts.add(intent) }
            )
        }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, ex.statusCode)
        assertTrue(broadcasts.isEmpty())
        assertEquals(goodProfile, MdiProfileSyncManager.readStoredProfileInfo(context, alice))
        val mobStore = MobStoreFileServiceImpl(context, googlePackage, Binder.getCallingUid()) { _, _ -> true }
        assertEquals(CommonStatusCodes.SUCCESS, openMobStoreBytes(mobStore, goodUri).first.statusCode)

        // 3. New avatar URL where photo download fails (and non-image 200 HTML response) -> keeps good V1 photo intact!
        val urlV2 = "https://lh3.googleusercontent.com/a/ACg8ocBrokenV2=s96-c"
        val highResV2 = MdiProfileSyncManager.buildSizedPhotoUrl(urlV2, 512)
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 30_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice Updated", "Alice", "Updated", urlV2),
                photosByUrl = mapOf(highResV2 to "<html>502 Bad Gateway</html>".toByteArray())
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, intent -> broadcasts.add(intent) }
        )
        val afterPhotoFail = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertEquals("Good photo URIs must be preserved when new photo download fails", goodProfile.photo_uris, afterPhotoFail.photo_uris)
        assertEquals(urlV1, afterPhotoFail.get_people_response!!.person_response[0].person!!.photo[0].url)
        assertEquals("Alice Updated", afterPhotoFail.get_people_response!!.person_response[0].person!!.name[0].display_name)
        assertEquals(CommonStatusCodes.SUCCESS, openMobStoreBytes(mobStore, goodUri).first.statusCode)

        // 4. First sync for a fresh account where photo download returns non-image HTML -> matches stock GMS gbtz.d:
        // persists Charlie's name & Photo.url with photo_uris = null (never saves HTML as avatar, never blocks name!)
        val charlie = Account("charlie@gmail.com", "com.google")
        val charlieResp = MdiProfileSyncManager.syncAccount(
            context = context,
            account = charlie,
            nowMillis = 40_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("999", "Charlie", "Charlie", null, urlV2),
                photosByUrl = mapOf(highResV2 to "<html>not-an-image</html>".toByteArray())
            ),
            visibleAccountsProvider = { arrayOf(alice, charlie) },
            broadcastSender = { _, _ -> }
        )
        assertEquals("Charlie", charlieResp.person_response[0].person!!.name[0].display_name)
        assertEquals(urlV2, charlieResp.person_response[0].person!!.photo[0].url)
        val charlieStored = MdiProfileSyncManager.readStoredProfileInfo(context, charlie)!!
        assertNull("Non-image HTTP 200 payload must never be stored in photo_uris", charlieStored.photo_uris)
        val charlieImgs = MobStoreUriResolver.profilePublicDir(context, charlie)
            .listFiles { f -> f.name.endsWith(".img") }.orEmpty()
        assertTrue("Non-image HTTP 200 payload must never create .img files", charlieImgs.isEmpty())
    }

    @Test
    fun degradedFallbackPhotoUpgradesWhenHighResRecoversAndOwnerUserTypesAndPathFifeWork() {
        // 1. Legacy path-style FIFE URL resizes segment in place instead of appending =s512-c
        assertEquals(
            "https://lh3.googleusercontent.com/-abc/AAA/BBB/s512-c/photo.jpg",
            MdiProfileSyncManager.buildSizedPhotoUrl(
                "https://lh3.googleusercontent.com/-abc/AAA/BBB/s96-c/photo.jpg",
                512
            )
        )

        // 2. Owner user types derived from Workspace (4), child (7), and Google One (10)
        assertEquals(
            listOf(OWNER_USER_TYPE_WORKSPACE, OWNER_USER_TYPE_CHILD, OWNER_USER_TYPE_GOOGLE_ONE),
            MdiProfileSyncManager.deriveOwnerUserTypes(
                isDasher = true,
                dasherDomain = "cyclon.ai",
                servicesCsv = "mail,uca,googleone,hosted_or_google"
            )
        )
        assertTrue(
            "Consumer hosted_or_google alone must not be flagged as Workspace",
            MdiProfileSyncManager.deriveOwnerUserTypes(
                isDasher = false,
                dasherDomain = null,
                servicesCsv = "mail,hosted_or_google"
            ).isEmpty()
        )

        // 3. Degraded 96px fallback is stored with photo_lowres_ prefix and upgrades on next sync
        val alice = Account("alice@gmail.com", "com.google")
        val rawUrl = "https://lh3.googleusercontent.com/a/ACg8ocUpgrade=s96-c"
        val highResUrl = MdiProfileSyncManager.buildSizedPhotoUrl(rawUrl, 512)
        val lowResPng = createTestPngBytes(Color.YELLOW)
        val highResPng = createTestPngBytes(Color.CYAN)

        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 10_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", null, rawUrl, isDasher = true, dasherDomain = "cyclon.ai"),
                photosByUrl = mapOf(rawUrl to lowResPng)
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val lowResStored = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertTrue(lowResStored.photo_uris!!.large_photo_uri!!.contains("photo_lowres_"))
        assertEquals(
            listOf(OWNER_USER_TYPE_WORKSPACE),
            lowResStored.get_people_response!!.person_response[0].person!!.read_only_profile_info[0].owner_user_type
        )

        // Next sync with same URL retries high-res because stored files are degraded photo_lowres_
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 20_000L,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", null, rawUrl, isDasher = true, dasherDomain = "cyclon.ai"),
                photosByUrl = mapOf(highResUrl to highResPng)
            ),
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val upgradedStored = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertFalse(upgradedStored.photo_uris!!.large_photo_uri!!.contains("photo_lowres_"))
        assertNotEquals(lowResStored.photo_uris!!.large_photo_uri, upgradedStored.photo_uris!!.large_photo_uri)

        // 4. last_sync_time is stamped at completion time (not start time)
        var currentTime = 50_000L
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            clock = { currentTime },
            dataSource = object : MdiProfileDataSource {
                override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot {
                    currentTime = 55_000L
                    return OwnerProfileSnapshot("123", "Alice", "Alice", null, rawUrl)
                }
                override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
                override fun downloadPhoto(url: String): ByteArray = highResPng
                override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
            },
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        val ts = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!.last_sync_time!!
        assertEquals(55L, ts.seconds)
    }

    @Test
    fun unchangedUrlSkipsPhotoDownloadAndFreshnessAndCoalescingWork() {
        val alice = Account("alice@gmail.com", "com.google")
        val url = "https://lh3.googleusercontent.com/a/ACg8ocStable=s96-c"
        val highRes = MdiProfileSyncManager.buildSizedPhotoUrl(url, 512)
        val png = createTestPngBytes(Color.BLUE)
        var profileFetches = 0
        var photoDownloads = 0

        val countingDs = object : MdiProfileDataSource {
            override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot {
                profileFetches++
                return OwnerProfileSnapshot("123", "Alice", "Alice", null, url)
            }
            override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot =
                OwnerProfileSnapshot("123", "Alice From Cache", "Alice", null, url)
            override fun downloadPhoto(url: String): ByteArray {
                photoDownloads++
                return if (url == highRes) png else throw IOException("404")
            }
            override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
        }

        // 1. Initial sync downloads photo once
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 100_000L,
            dataSource = countingDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        assertEquals(1, profileFetches)
        assertEquals(1, photoDownloads)

        // 2. Second sync with unchanged URL skips photo download completely
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 105_000L,
            dataSource = countingDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        assertEquals(2, profileFetches)
        assertEquals("Unchanged URL with intact files must skip photo download", 1, photoDownloads)

        // 3. minFreshnessMillis <= last_sync_time short-circuits without hitting fetchProfile
        val cachedResp = MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 110_000L,
            minFreshnessMillis = 104_000L,
            dataSource = countingDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        assertEquals(2, profileFetches)
        assertEquals("Alice", cachedResp.person_response[0].person!!.name[0].display_name)

        // 4. refreshRemote = false (used after updateOwnerAvatar / loadUserInfo) uses cached profile without calling fetchProfile
        val fromCacheResp = MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            nowMillis = 120_000L,
            refreshRemote = false,
            dataSource = countingDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        assertEquals(2, profileFetches)
        assertEquals("Alice From Cache", fromCacheResp.person_response[0].person!!.name[0].display_name)

        // 5. Concurrent syncAccountFuture calls coalesce into a single in-flight fetchProfile
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        var coalescedFetches = 0
        val slowDs = object : MdiProfileDataSource {
            override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot {
                coalescedFetches++
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                return OwnerProfileSnapshot("123", "Alice Coalesced", "Alice", null, url)
            }
            override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun downloadPhoto(url: String): ByteArray = png
            override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = MdiProfileSyncManager.syncAccountFuture(
                context = context,
                account = alice,
                executor = pool,
                nowMillis = 200_000L,
                dataSource = slowDs,
                visibleAccountsProvider = { arrayOf(alice) },
                broadcastSender = { _, _ -> }
            )
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val f2 = MdiProfileSyncManager.syncAccountFuture(
                context = context,
                account = alice,
                executor = pool,
                nowMillis = 200_100L,
                dataSource = slowDs,
                visibleAccountsProvider = { arrayOf(alice) },
                broadcastSender = { _, _ -> }
            )
            gate.countDown()
            assertEquals("Alice Coalesced", f1.get(5, TimeUnit.SECONDS).person_response[0].person!!.name[0].display_name)
            assertEquals("Alice Coalesced", f2.get(5, TimeUnit.SECONDS).person_response[0].person!!.name[0].display_name)
            assertEquals("Concurrent calls for the same account must coalesce into 1 fetch", 1, coalescedFetches)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun tinyImageUnder32PxScalesSafelyAndOnlyImplementedFeatureIsAdvertised() {
        val tinyBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            tinyBitmap.eraseColor(Color.RED)
            val encoded = MdiProfileSyncManager.encodeScaledBitmap(tinyBitmap, 64)
            assertNotNull("16x16 bitmap must encode cleanly without IllegalArgumentException", encoded)
            assertTrue(encoded!!.isNotEmpty())
        } finally {
            tinyBitmap.recycle()
        }

        val featureNames = MDI_SYNC_FEATURES.map { it.name }.toSet()
        assertEquals(setOf("mdisync_profile_backend"), featureNames)
    }

    @Test
    fun concurrentSyncsAndRemovedAccountCleanupAreSafe() {
        val alice = Account("alice@gmail.com", "com.google")
        val bob = Account("bob@gmail.com", "com.google")
        val ds = fakeDataSource(
            profile = OwnerProfileSnapshot("1", "Alice", "Alice", "A", "https://example.com/a.jpg"),
            photosByUrl = mapOf("https://example.com/a.jpg?sz=512" to createTestPngBytes(Color.BLUE))
        )
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(8)
        val errors = mutableListOf<Throwable>()
        try {
            repeat(8) {
                pool.execute {
                    try {
                        MdiProfileSyncManager.syncAccount(
                            context = context,
                            account = alice,
                            dataSource = ds,
                            visibleAccountsProvider = { arrayOf(alice, bob) },
                            broadcastSender = { _, _ -> }
                        )
                    } catch (t: Throwable) {
                        synchronized(errors) { errors.add(t) }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertTrue("Concurrent sync errors: $errors", errors.isEmpty())
        assertNotNull(MdiProfileSyncManager.readStoredProfileInfo(context, alice))

        // Sync bob, then remove bob from visible accounts and verify cleanup
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = bob,
            dataSource = ds,
            visibleAccountsProvider = { arrayOf(alice, bob) },
            broadcastSender = { _, _ -> }
        )
        assertTrue(MobStoreUriResolver.profileInfoFile(context, bob).exists())
        val removed = MdiProfileSyncManager.cleanupRemovedAccounts(context) { arrayOf(alice) }
        assertEquals(1, removed)
        assertFalse(MobStoreUriResolver.profileInfoFile(context, bob).exists())
        assertTrue(MobStoreUriResolver.profileInfoFile(context, alice).exists())
    }

    @Test
    fun manifestDeclaresMdiSyncServiceAndChimeraResolvesIt() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "AndroidManifest.xml must declare exported MdiSyncService",
            Regex("""<service\b[^>]*android:name="org\.microg\.gms\.mdisync\.MdiSyncService"[^>]*android:exported="true"[^>]*>""").containsMatchIn(manifest)
        )
        assertTrue(
            manifest.contains("""<action android:name="com.google.android.gms.mdisync.service.START" />""")
        )
        assertTrue(
            manifest.contains("""android:name="org.microg.gms.mdisync.MdiProfileAccountsReceiver"""")
        )
        assertTrue(
            manifest.contains("""android:name="org.microg.gms.mdisync.MdiProfilePushReceiver"""")
        )

        val component = ComponentName(context.packageName, MdiSyncService::class.java.name)
        shadowOf(context.packageManager).addServiceIfNotPresent(component)
        shadowOf(context.packageManager).addIntentFilterForService(
            component,
            IntentFilter("com.google.android.gms.mdisync.service.START")
        )
        val provider = Robolectric.setupContentProvider(ServiceProvider::class.java, "${context.packageName}.chimera")
        val response = provider.call(
            "serviceIntentCall",
            null,
            Bundle().apply { putString("serviceActionBundleKey", "com.google.android.gms.mdisync.service.START") }
        )
        val resolved = response?.getParcelable<Intent>("serviceResponseIntentKey")
        assertNotNull(resolved)
        assertEquals(MdiSyncService::class.java.name, resolved!!.component?.className)
    }

    @Test
    fun ops2And3ForwardRequestsPreserveUnknownFieldsUpdateProfileAndNotifyLegacyListeners() {
        val alice = Account("alice@gmail.com", "com.google")
        val updatedUrl = "https://lh3.googleusercontent.com/a/ACg8ocUpdatedPhoto=s96-c"
        val updatedHighResUrl = MdiProfileSyncManager.buildSizedPhotoUrl(updatedUrl, 512)
        val updatedPng = createTestPngBytes(Color.GREEN)

        // 1. Verify request enrichment preserves unknown client fields and injects stock base GetPeopleRequest
        val rawOp2Req = org.microg.gms.mdisync.proto.MdiUpdatePersonRequest(
            person_id = "me",
            skip_get_people = true,
            unknownFields = okio.Buffer().apply {
                val writer = com.squareup.wire.ProtoWriter(this)
                writer.writeTag(8, com.squareup.wire.FieldEncoding.VARINT)
                writer.writeVarint32(1)
            }.readByteString()
        ).encode()
        val enrichedOp2 = InternalPeopleGrpcClient.enrichUpdatePersonRequest(rawOp2Req)
        assertNull("skip_get_people must be omitted (implicit false) on wire", enrichedOp2.skip_get_people)
        assertEquals("profile-sync-client", enrichedOp2.get_people_request?.merged_person_source_options?.client_version?.client_type)
        assertEquals(listOf(5, 7, 1), enrichedOp2.get_people_request?.request_mask?.include_container)
        assertTrue(enrichedOp2.unknownFields.size > 0)

        val rawOp3Req = org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoRequest(
            type = 1,
            photo_bytes = okio.ByteString.of(*updatedPng),
            skip_get_people = true
        ).encode()
        val enrichedOp3 = InternalPeopleGrpcClient.enrichUpdatePersonPhotoRequest(rawOp3Req)
        assertNull("skip_get_people must be omitted (implicit false) on wire", enrichedOp3.skip_get_people)
        assertEquals(2, enrichedOp3.get_people_request?.extension_set?.photo_options?.private_photo_url_format)
        assertEquals(okio.ByteString.of(*updatedPng), enrichedOp3.photo_bytes)

        // Verify stock dcik gRPC -> GMS status code mapping
        assertEquals(MDI_STATUS_AUTH_ERROR, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.UNAUTHENTICATED, "")).statusCode)
        assertEquals(MDI_STATUS_PRECONDITION_FAILED, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.FAILED_PRECONDITION, "")).statusCode)
        assertEquals(CommonStatusCodes.NETWORK_ERROR, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.CANCELLED, "")).statusCode)
        assertEquals(CommonStatusCodes.NETWORK_ERROR, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.ABORTED, "")).statusCode)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.PERMISSION_DENIED, "")).statusCode)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, InternalPeopleGrpcClient.mapRpcFailure(com.squareup.wire.GrpcException(com.squareup.wire.GrpcStatus.INVALID_ARGUMENT, "")).statusCode)

        // 2. Register a legacy PeopleServiceImpl data-changed listener
        val legacyNotifs = mutableListOf<Bundle>()
        val peopleSvc = org.microg.gms.people.PeopleServiceImpl(context)
        val legacyCb = object : com.google.android.gms.people.internal.IPeopleCallbacks.Stub() {
            override fun onBundle(code: Int, resolution: Bundle?, content: Bundle?) {
                if (content != null) legacyNotifs.add(content)
            }
            override fun onDataHolder(code: Int, resolution: Bundle?, holder: com.google.android.gms.common.data.DataHolder?) = Unit
            override fun onDataHolders(code: Int, resolution: Bundle?, holders: Array<out com.google.android.gms.common.data.DataHolder>?) = Unit
            override fun onParcelFileDescriptor(code: Int, resolution: Bundle?, fd: ParcelFileDescriptor?, extras: Bundle?) = Unit
        }
        peopleSvc.registerDataChangedListener(legacyCb, true, alice.name, null, org.microg.gms.people.PeopleServiceImpl.DATA_CHANGED_SCOPE_ALL)

        try {
            val broadcasts = mutableListOf<Intent>()
            val personRespV2 = org.microg.gms.mdisync.proto.MdiPersonResponse(
                person = org.microg.gms.mdisync.proto.MdiPerson(
                    person_id = "108456789",
                    name = listOf(org.microg.gms.mdisync.proto.MdiPersonName(display_name = "Alice Renamed", given_name = "Alice", family_name = "Renamed")),
                    photo = listOf(org.microg.gms.mdisync.proto.MdiPersonPhoto(url = updatedUrl, is_default = false, photo_token = "tok-v2")),
                    read_only_profile_info = listOf(org.microg.gms.mdisync.proto.MdiReadOnlyProfileInfo(owner_id = "108456789", owner_user_type = listOf(OWNER_USER_TYPE_WORKSPACE))),
                    age_range = listOf(org.microg.gms.mdisync.proto.MdiAgeRangeType(age_range = 3))
                )
            )
            val fakeRpc = object : MdiPeopleRpcClient {
                override fun getPeopleMe(context: Context, account: Account): MdiGetPeopleResponse =
                    MdiGetPeopleResponse(person_response = listOf(personRespV2))
                override fun updatePerson(context: Context, account: Account, requestBytes: ByteArray): org.microg.gms.mdisync.proto.MdiUpdatePersonResponse =
                    org.microg.gms.mdisync.proto.MdiUpdatePersonResponse(person_response = personRespV2)
                override fun updatePersonPhoto(context: Context, account: Account, requestBytes: ByteArray): org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoResponse =
                    org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoResponse(photo_url = updatedUrl, photo_token = "tok-v2", person_response = personRespV2)
            }
            val photoDs = fakeDataSource(
                profile = OwnerProfileSnapshot("108456789", "Alice", "Alice", "Old", updatedUrl),
                photosByUrl = mapOf(updatedHighResUrl to updatedPng)
            )

            // 3. Execute op 2 and op 3 through MdiSyncServiceImpl
            val mdiImpl = MdiSyncServiceImpl(
                context = context,
                packageName = googlePackage,
                account = alice,
                callerUid = Binder.getCallingUid(),
                executor = directExecutor,
                updatePersonHandler = { ctx, acct, bytes ->
                    MdiProfileSyncManager.updatePersonMe(
                        context = ctx,
                        account = acct,
                        requestBytes = bytes,
                        rpcClient = fakeRpc,
                        dataSource = photoDs,
                        visibleAccountsProvider = { arrayOf(alice) },
                        broadcastSender = { _, intent -> broadcasts.add(intent) },
                        syncPeopleDb = false
                    )
                },
                updatePhotoHandler = { ctx, acct, bytes ->
                    MdiProfileSyncManager.updatePhotoMe(
                        context = ctx,
                        account = acct,
                        requestBytes = bytes,
                        rpcClient = fakeRpc,
                        dataSource = photoDs,
                        visibleAccountsProvider = { arrayOf(alice) },
                        broadcastSender = { _, intent -> broadcasts.add(intent) },
                        syncPeopleDb = false
                    )
                }
            )

            var op2Status: Status? = null
            var op2ResultBytes: ByteArray? = null
            val op2Cb = object : IMdiSyncCallbacks.Stub() {
                override fun onSyncComplete(status: Status?, result: SyncResult?, meta: ApiMetadata?) {
                    op2Status = status
                    op2ResultBytes = result?.data
                }
            }
            mdiImpl.sync(op2Cb, SyncRequest(SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME, rawOp2Req, SyncOptions(), 0L), CallerInfo("profile-Contacts", 1L), ApiMetadata.DEFAULT)
            assertEquals(CommonStatusCodes.SUCCESS, op2Status?.statusCode)
            val decodedOp2 = org.microg.gms.mdisync.proto.MdiUpdatePersonResponse.ADAPTER.decode(op2ResultBytes!!)
            assertEquals("Alice Renamed", decodedOp2.person_response?.person?.name?.firstOrNull()?.display_name)
            assertEquals(3, decodedOp2.person_response?.person?.age_range?.firstOrNull()?.age_range)

            var op3Status: Status? = null
            var op3ResultBytes: ByteArray? = null
            val op3Cb = object : IMdiSyncCallbacks.Stub() {
                override fun onSyncComplete(status: Status?, result: SyncResult?, meta: ApiMetadata?) {
                    op3Status = status
                    op3ResultBytes = result?.data
                }
            }
            mdiImpl.syncWithTeleport(op3Cb, TeleportingSyncRequest(SyncRequest(SyncRequest.OPERATION_PROFILE_UPDATE_PHOTO_ME, rawOp3Req, SyncOptions(), 0L)), CallerInfo("profile-Messages", 1L), ApiMetadata.DEFAULT)
            assertEquals(CommonStatusCodes.SUCCESS, op3Status?.statusCode)
            val decodedOp3 = org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoResponse.ADAPTER.decode(op3ResultBytes!!)
            assertEquals(updatedUrl, decodedOp3.photo_url)
            assertEquals("tok-v2", decodedOp3.photo_token)
            assertNotNull(decodedOp3.person_response?.person)

            // Verify legacy PeopleServiceImpl listener received onBundle notification and size-aware photo lookup works
            assertTrue("Legacy PeopleService listener must receive data-changed notification", legacyNotifs.isNotEmpty())
            assertEquals(alice.name, legacyNotifs[0].getString("account"))
            val storedSmall = MdiProfileSyncManager.getStoredPhotoFileForSize(context, alice.name, 1)
            val storedLarge = MdiProfileSyncManager.getStoredPhotoFileForSize(context, alice.name, 3)
            assertNotNull(storedSmall)
            assertNotNull(storedLarge)
            assertNotEquals(storedSmall!!.name, storedLarge!!.name)
        } finally {
            peopleSvc.registerDataChangedListener(legacyCb, false, alice.name, null, 0)
        }
    }

    @Test
    fun pushReceiverHandlesSgbeUpdateProfileAndGetPeoplePreservesIsDefaultAndAgeRange() {
        val alice = Account("alice@gmail.com", "com.google")
        val bob = Account("bob@gmail.com", "com.google")
        val synced = mutableListOf<Account>()

        // 1. Unrelated push notification is ignored
        MdiProfilePushReceiver.handlePushIntent(
            context = context,
            intent = Intent("com.google.android.c2dm.intent.RECEIVE").putExtra("notification_type", "other"),
            visibleAccountsProvider = { arrayOf(alice, bob) },
            gaiaIdLookup = { _, _ -> "111" },
            syncTrigger = { _, a -> synced.add(a) }
        )
        assertTrue(synced.isEmpty())

        // 2. sgbe_update_profile with matching user_id syncs only that account
        MdiProfilePushReceiver.handlePushIntent(
            context = context,
            intent = Intent("com.google.android.c2dm.intent.RECEIVE")
                .putExtra("notification_type", "sgbe_update_profile")
                .putExtra("user_id", "222"),
            visibleAccountsProvider = { arrayOf(alice, bob) },
            gaiaIdLookup = { _, a -> if (a == alice) "111" else "222" },
            syncTrigger = { _, a -> synced.add(a) }
        )
        assertEquals(listOf(bob), synced)

        // 3. sgbe_update_profile without user_id syncs all visible accounts
        synced.clear()
        MdiProfilePushReceiver.handlePushIntent(
            context = context,
            intent = Intent("com.google.android.c2dm.intent.RECEIVE")
                .putExtra("notification_type", "sgbe_update_profile"),
            visibleAccountsProvider = { arrayOf(alice, bob) },
            gaiaIdLookup = { _, _ -> null },
            syncTrigger = { _, a -> synced.add(a) }
        )
        assertEquals(listOf(alice, bob), synced)

        // 4. GetPeople gRPC response with is_default=true and AgeRangeType (field 50) flows verbatim into profile_info.pb
        val monogramUrl = "https://lh3.googleusercontent.com/a/ACg8ocMonogram=s96-c"
        val monogramHighRes = MdiProfileSyncManager.buildSizedPhotoUrl(monogramUrl, 512)
        val monogramPng = createTestPngBytes(Color.DKGRAY)
        val richDs = object : MdiProfileDataSource {
            override fun fetchGetPeopleResponse(context: Context, account: Account): MdiGetPeopleResponse =
                MdiGetPeopleResponse(
                    person_response = listOf(
                        org.microg.gms.mdisync.proto.MdiPersonResponse(
                            person = org.microg.gms.mdisync.proto.MdiPerson(
                                person_id = "111",
                                name = listOf(org.microg.gms.mdisync.proto.MdiPersonName(display_name = "Alice")),
                                photo = listOf(org.microg.gms.mdisync.proto.MdiPersonPhoto(url = monogramUrl, is_default = true, photo_token = "mono-tok")),
                                age_range = listOf(org.microg.gms.mdisync.proto.MdiAgeRangeType(age_range = 3))
                            )
                        )
                    )
                )
            override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun downloadPhoto(url: String): ByteArray =
                if (url == monogramHighRes) monogramPng else throw IOException("404")
            override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
        }
        val resp = MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            dataSource = richDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, _ -> }
        )
        assertEquals(true, resp.person_response[0].person!!.photo[0].is_default)
        assertEquals(3, resp.person_response[0].person!!.age_range[0].age_range)
        val stored = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertEquals(true, stored.get_people_response!!.person_response[0].person!!.photo[0].is_default)
        assertEquals(3, stored.get_people_response!!.person_response[0].person!!.age_range[0].age_range)

        // 5. Cache-only sync (refreshRemote=false) preserves prior GetPeople is_default & age_range
        val cacheOnlyBroadcasts = mutableListOf<Intent>()
        val cacheOnlyDs = fakeDataSource(
            profile = OwnerProfileSnapshot("111", "Alice", "Alice", null, monogramUrl),
            photosByUrl = mapOf(monogramHighRes to monogramPng)
        )
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            refreshRemote = false,
            dataSource = cacheOnlyDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, intent -> cacheOnlyBroadcasts.add(intent) }
        )
        val afterCacheOnly = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertEquals(true, afterCacheOnly.get_people_response!!.person_response[0].person!!.photo[0].is_default)
        assertEquals(3, afterCacheOnly.get_people_response!!.person_response[0].person!!.age_range[0].age_range)

        // 6. Photo-only change emits PROFILE_PHOTO_UPDATED without spurious PROFILE_INFO_UPDATED
        val newPhotoUrl = "https://lh3.googleusercontent.com/a/ACg8ocNewPhotoOnly=s96-c"
        val newPhotoHighRes = MdiProfileSyncManager.buildSizedPhotoUrl(newPhotoUrl, 512)
        val newPhotoPng = createTestPngBytes(Color.MAGENTA)
        val photoOnlyBroadcasts = mutableListOf<Intent>()
        val basePersonAfterCache = afterCacheOnly.get_people_response!!.person_response[0].person!!
        val photoOnlyDs = object : MdiProfileDataSource {
            override fun fetchGetPeopleResponse(context: Context, account: Account): MdiGetPeopleResponse =
                MdiGetPeopleResponse(
                    person_response = listOf(
                        org.microg.gms.mdisync.proto.MdiPersonResponse(
                            person = basePersonAfterCache.copy(
                                photo = listOf(org.microg.gms.mdisync.proto.MdiPersonPhoto(url = newPhotoUrl, is_default = false, photo_token = "new-tok"))
                            )
                        )
                    )
                )
            override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? = null
            override fun downloadPhoto(url: String): ByteArray =
                if (url == newPhotoHighRes) newPhotoPng else throw IOException("404")
            override fun readCachedPhoto(context: Context, account: Account): ByteArray? = null
        }
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            dataSource = photoOnlyDs,
            visibleAccountsProvider = { arrayOf(alice) },
            broadcastSender = { _, intent -> photoOnlyBroadcasts.add(intent) }
        )
        assertEquals(listOf(ACTION_PROFILE_PHOTO_UPDATED), photoOnlyBroadcasts.map { it.action })
    }

    /**
     * Parses raw protobuf wire tags directly to pin exact stock GMS 26.11.36 field numbers:
     * GetPeopleResponse[1] -> PersonResponse[3] -> Person[3=Name(1,2,4,5), 4=Photo(1,2,3,4), 48=ReadOnlyProfileInfo(2)].
     */
    private fun assertExactPersonWireTags(bytes: ByteArray) {
        val topFields = collectFieldTags(bytes)
        assertEquals(setOf(1), topFields.keys)
        val personRespFields = collectFieldTags(topFields[1]!!.first())
        assertTrue("PersonResponse must carry Person at field 3", personRespFields.containsKey(3))
        val personFields = collectFieldTags(personRespFields[3]!!.first())
        assertTrue("Person must carry Name at field 3", personFields.containsKey(3))
        assertTrue("Person must carry Photo at field 4", personFields.containsKey(4))
        assertTrue("Person must carry ReadOnlyProfileInfo at field 48", personFields.containsKey(48))
        val photoFields = collectFieldTags(personFields[4]!!.first())
        assertTrue("Photo must carry FieldMetadata at field 1", photoFields.containsKey(1))
        assertTrue("Photo must carry url at field 2", photoFields.containsKey(2))
        assertTrue("Photo must carry explicit is_default at field 3", photoFields.containsKey(3))
        val metaFields = collectFieldTags(photoFields[1]!!.first())
        assertTrue("FieldMetadata must carry primary at field 3", metaFields.containsKey(3))
    }

    private fun collectFieldTags(bytes: ByteArray): Map<Int, List<ByteArray>> {
        val result = LinkedHashMap<Int, MutableList<ByteArray>>()
        val reader = ProtoReader(Buffer().write(bytes))
        val token = reader.beginMessage()
        while (true) {
            val tag = reader.nextTag()
            if (tag == -1) break
            val raw = when (reader.peekFieldEncoding()) {
                com.squareup.wire.FieldEncoding.LENGTH_DELIMITED -> reader.readBytes().toByteArray()
                com.squareup.wire.FieldEncoding.VARINT -> reader.readVarint64().toString().toByteArray()
                com.squareup.wire.FieldEncoding.FIXED32 -> reader.readFixed32().toString().toByteArray()
                com.squareup.wire.FieldEncoding.FIXED64 -> reader.readFixed64().toString().toByteArray()
                null -> ByteArray(0)
            }
            result.computeIfAbsent(tag) { mutableListOf() }.add(raw)
        }
        reader.endMessageAndGetUnknownFields(token)
        return result
    }
}
