/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.graphics.Bitmap
import android.os.Parcel
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.mdisync.CallerInfo
import com.google.android.gms.mdisync.SyncOptions
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks
import com.google.android.gms.mdisync.internal.SyncRequest
import com.google.android.gms.mdisync.internal.SyncResult
import com.google.android.gms.mdisync.internal.TeleportingSyncRequest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import com.squareup.wire.ProtoWriter
import com.squareup.wire.ProtoAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.mdisync.proto.MdiGetPeopleResponse
import org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoResponse
import org.microg.gms.mdisync.proto.MdiUpdatePersonResponse
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "MdiLiveOpsTest"

/**
 * Opt-in live device test (gated by `-e mdiLiveAccount <email>`) verifying MDI Sync
 * ops 1 (`GetPeople`), 3 (`UpdatePersonPhoto` via `syncWithTeleport`), and 2 (`UpdatePerson`
 * photo removal restoring the monogram) end-to-end against `people-pa.googleapis.com`.
 */
@RunWith(AndroidJUnit4::class)
class MdiProfileLiveOpsAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private fun invokeSync(
        service: MdiSyncServiceImpl,
        request: SyncRequest,
        teleport: Boolean
    ): Pair<Status, SyncResult?> {
        val latch = CountDownLatch(1)
        val statusRef = AtomicReference<Status>()
        val resultRef = AtomicReference<SyncResult?>()
        val cb = object : IMdiSyncCallbacks.Stub() {
            override fun onSyncComplete(status: Status?, result: SyncResult?, metadata: ApiMetadata?) {
                statusRef.set(status)
                resultRef.set(result)
                latch.countDown()
            }
        }
        val caller = CallerInfo("com.google.android.apps.messaging", 1L)
        if (teleport) {
            val parcel = Parcel.obtain()
            val teleportReq = try {
                TeleportingSyncRequest(request).writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                TeleportingSyncRequest.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
            service.syncWithTeleport(cb, teleportReq, caller, ApiMetadata.DEFAULT)
        } else {
            service.sync(cb, request, caller, ApiMetadata.DEFAULT)
        }
        assertTrue("MDI sync timed out for op=${request.operation}", latch.await(30, TimeUnit.SECONDS))
        return requireNotNull(statusRef.get()) to resultRef.get()
    }

    private fun makeTestPng(): ByteArray {
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF1F7A8C.toInt())
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
    }

    /**
     * Wire-exact `UpdatePersonPhotoRequest` matching Google Contacts `rsr.m` / Messages `flml.t`:
     *   1 (enum): 2 (PROFILE)
     *   5 (bytes): photo_bytes
     *   8 (msg): { 2 (varint): 2 }
     */
    private fun buildUpdatePhotoRequestBytes(pngBytes: ByteArray): ByteArray {
        val optBuf = Buffer()
        ProtoWriter(optBuf).apply {
            ProtoAdapter.INT32.encodeWithTag(this, 2, 2)
        }
        val buf = Buffer()
        ProtoWriter(buf).apply {
            ProtoAdapter.INT32.encodeWithTag(this, 1, 2)
            ProtoAdapter.BYTES.encodeWithTag(this, 5, pngBytes.toByteString())
            ProtoAdapter.BYTES.encodeWithTag(this, 8, optBuf.readByteString())
        }
        return buf.readByteArray()
    }

    /**
     * Wire-exact `UpdatePersonRequest` matching Google Messages `flmk` (remove profile photo):
     *   1 (string): "me"
     *   2 (Person msg): { 1 (string): "me", 26 (string): fingerprint }
     *   3 (FieldMask msg): { 1 (string): "person.photo" }
     *   4 (enum): 1 (PROFILE)
     *   8 (bool): false
     */
    private fun buildRemovePhotoUpdatePersonRequestBytes(fingerprint: String): ByteArray {
        val personBuf = Buffer()
        ProtoWriter(personBuf).apply {
            ProtoAdapter.STRING.encodeWithTag(this, 1, "me")
            ProtoAdapter.STRING.encodeWithTag(this, 26, fingerprint)
        }
        val maskBuf = Buffer()
        ProtoWriter(maskBuf).apply {
            ProtoAdapter.STRING.encodeWithTag(this, 1, "person.photo")
        }
        val buf = Buffer()
        ProtoWriter(buf).apply {
            ProtoAdapter.STRING.encodeWithTag(this, 1, "me")
            ProtoAdapter.BYTES.encodeWithTag(this, 2, personBuf.readByteString())
            ProtoAdapter.BYTES.encodeWithTag(this, 3, maskBuf.readByteString())
            ProtoAdapter.INT32.encodeWithTag(this, 4, 1)
            ProtoAdapter.BOOL.encodeWithTag(this, 8, false)
        }
        return buf.readByteArray()
    }

    private fun extractFingerprint(personUnknownFields: ByteString): String? {
        val bytes = personUnknownFields.toByteArray()
        var i = 0
        while (i < bytes.size) {
            var tag = 0
            var shift = 0
            while (i < bytes.size) {
                val b = bytes[i++].toInt() and 0xFF
                tag = tag or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            val field = tag ushr 3
            val wt = tag and 7
            when (wt) {
                0 -> while (i < bytes.size && (bytes[i++].toInt() and 0x80) != 0) {}
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    var len = 0
                    var lshift = 0
                    while (i < bytes.size) {
                        val b = bytes[i++].toInt() and 0xFF
                        len = len or ((b and 0x7F) shl lshift)
                        if ((b and 0x80) == 0) break
                        lshift += 7
                    }
                    if (field == 26 && i + len <= bytes.size) {
                        return String(bytes, i, len, Charsets.UTF_8)
                    }
                    i += len
                }
                else -> return null
            }
        }
        return null
    }

    @Test
    fun liveOp1Op3AndOp2RoundTrip() {
        val selected = args.getString("mdiLiveAccount")
        assumeTrue(!selected.isNullOrBlank())
        val account = AccountManager.get(context)
            .getAccountsByType("com.google")
            .single { it.name == selected }
        val service = MdiSyncServiceImpl(
            context = context,
            packageName = context.packageName,
            account = account,
            callerUid = Process.myUid()
        )

        // 1. Op 1 (PROFILE_FORCE_SYNC -> GetPeople)
        val (s1, r1) = invokeSync(
            service,
            SyncRequest(SyncRequest.OPERATION_PROFILE_FORCE_SYNC, ByteArray(0), SyncOptions(), System.currentTimeMillis()),
            teleport = false
        )
        assertEquals("Op 1 failed: ${s1.statusMessage}", 0, s1.statusCode)
        val getResp = MdiGetPeopleResponse.ADAPTER.decode(requireNotNull(r1?.data))
        val initialPerson = getResp.person_response.firstOrNull()?.person
        assertNotNull("Op 1 returned no person", initialPerson)
        Log.i(TAG, "OP1 OK: name=${initialPerson?.name?.firstOrNull()?.display_name} photo=${initialPerson?.photo?.firstOrNull()?.url} is_default=${initialPerson?.photo?.firstOrNull()?.is_default}")

        // 2. Op 3 (PROFILE_UPDATE_PHOTO_ME via syncWithTeleport -> UpdatePersonPhoto)
        val png = makeTestPng()
        val photoReqBytes = buildUpdatePhotoRequestBytes(png)
        val (s3, r3) = invokeSync(
            service,
            SyncRequest(SyncRequest.OPERATION_PROFILE_UPDATE_PHOTO_ME, photoReqBytes, SyncOptions(), 0L),
            teleport = true
        )
        assertEquals("Op 3 failed: status=${s3.statusCode} msg=${s3.statusMessage}", 0, s3.statusCode)
        val photoResp = MdiUpdatePersonPhotoResponse.ADAPTER.decode(requireNotNull(r3?.data))
        val updatedPerson = photoResp.person_response?.person
        val updatedPhoto = updatedPerson?.photo?.firstOrNull()
        val effectivePhotoUrl = photoResp.photo_url?.takeIf { it.isNotBlank() } ?: updatedPhoto?.url
        Log.i(TAG, "OP3 OK: photo_url=$effectivePhotoUrl token=${updatedPhoto?.photo_token} is_default=${updatedPhoto?.is_default}")
        assertFalse("Op 3 photo URL empty", effectivePhotoUrl.isNullOrBlank())
        assertNotNull("Op 3 person_response missing", updatedPerson)
        assertTrue("Op 3 should mark custom photo is_default != true", updatedPhoto?.is_default != true)

        // Check public MobStore photo lookup succeeds after op 3
        assertNotNull(MdiProfileSyncManager.getStoredPhotoFileForSize(context, account.name, 2))

        // 3. Op 2 (PROFILE_UPDATE_PERSON_ME -> UpdatePerson removing photo, restoring original monogram!)
        val fingerprint = extractFingerprint(updatedPerson!!.unknownFields)
        assertNotNull("Updated person missing field 26 fingerprint", fingerprint)
        Log.i(TAG, "Extracted fingerprint for OP2: $fingerprint")
        val updateReqBytes = buildRemovePhotoUpdatePersonRequestBytes(fingerprint!!)
        val (s2, r2) = invokeSync(
            service,
            SyncRequest(SyncRequest.OPERATION_PROFILE_UPDATE_PERSON_ME, updateReqBytes, SyncOptions(), 0L),
            teleport = false
        )
        assertEquals("Op 2 failed: status=${s2.statusCode} msg=${s2.statusMessage}", 0, s2.statusCode)
        val updateResp = MdiUpdatePersonResponse.ADAPTER.decode(requireNotNull(r2?.data))
        val restoredPerson = updateResp.person_response?.person
        Log.i(TAG, "OP2 OK: photo=${restoredPerson?.photo?.firstOrNull()?.url} is_default=${restoredPerson?.photo?.firstOrNull()?.is_default}")
        assertNotNull("Op 2 person_response missing", restoredPerson)
        assertEquals("Op 2 should restore monogram is_default=true", true, restoredPerson?.photo?.firstOrNull()?.is_default)
    }
}
