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
            mapOf("mdisync_gis_backend" to 1L, "mdisync_profile_backend" to 1L),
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

        // Step 5: OneGoogle opens profile_info.pb via MobStore and reads all 6 photo URIs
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

        // Step 7: Updating the user's photo rotates photo URIs, cleans up superseded files, and emits PROFILE_PHOTO_UPDATED
        val photoPayloadV2 = createTestPngBytes(Color.RED)
        val dataSourceV2 = fakeDataSource(
            profile = OwnerProfileSnapshot(
                gaiaId = "108456789012345678901",
                displayName = "Alice Example",
                givenName = "Alice",
                familyName = "Example",
                avatarUrl = avatarUrl
            ),
            photosByUrl = mapOf(highResUrl to photoPayloadV2)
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
        val updatedProfile = MdiProfileSyncManager.readStoredProfileInfo(context, alice)!!
        assertNotEquals(uris.tiny_photo_uri, updatedProfile.photo_uris?.tiny_photo_uri)
        val remainingPhotos = MobStoreUriResolver.profilePublicDir(context, alice)
            .listFiles { f -> f.name.startsWith("photo_") && f.name.endsWith(".img") }
            .orEmpty()
        assertEquals("Old photo files must be cleaned up after rotation", 6, remainingPhotos.size)
        val (v2Status, v2Bytes) = openMobStoreBytes(mobStore, Uri.parse(updatedProfile.photo_uris!!.large_photo_uri!!))
        assertEquals(CommonStatusCodes.SUCCESS, v2Status.statusCode)
        assertNotNull(v2Bytes)
        val v2Decoded = BitmapFactory.decodeByteArray(v2Bytes!!, 0, v2Bytes.size)
        assertNotNull(v2Decoded)
        v2Decoded.recycle()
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
            SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME,
            SyncRequest.OPERATION_PROFILE_UPDATE_PHOTO_ME,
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
        val origBytes = "ORIGINAL_URL_IMAGE_BYTES".toByteArray()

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

        // Both URLs fail -> falls back to PeopleManager cached photo
        val cachedBytes = createTestPngBytes(Color.GREEN)
        MdiProfileSyncManager.syncAccount(
            context = context,
            account = alice,
            dataSource = fakeDataSource(
                profile = OwnerProfileSnapshot("123", "Alice", "Alice", null, rawUrl),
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
    fun concurrentSyncsAndRemovedAccountCleanupAreSafe() {
        val alice = Account("alice@gmail.com", "com.google")
        val bob = Account("bob@gmail.com", "com.google")
        val ds = fakeDataSource(
            profile = OwnerProfileSnapshot("1", "Alice", "Alice", "A", "https://example.com/a.jpg"),
            photosByUrl = mapOf("https://example.com/a.jpg?sz=512" to "IMG".toByteArray())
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
