/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.gass

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.google.android.gms.BuildConfig
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.gass.internal.GassRequestParcel
import com.google.android.gms.gass.internal.GassResponseParcel
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.GmsService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GassPublisherContractTest {
    @Test fun foregroundIntervalUsesOnlyTheBoundPublisherAndRequiresUsageAccess() {
        val controller = Robolectric.buildService(GassService::class.java).create()
        val service = controller.get()
        val caller = "org.microg.test.foreground"
        val apk = File.createTempFile("publisher", ".apk", service.cacheDir)
        try {
            apk.writeText("fixture")
            val owner = Binder.getCallingUid()
            shadowOf(service.packageManager).installPackage(PackageInfo().apply {
                packageName = caller
                setLongVersionCode(1)
                applicationInfo = ApplicationInfo().apply {
                    packageName = caller
                    uid = owner
                    sourceDir = apk.path
                }
            })
            val client = GassServiceImpl(service, owner, caller)
            fun duration(): Long? {
                val request = GassRequestParcel().apply { packageName = caller; appVersionCode = "1" }
                val reader = ProtoReader(Buffer().write(client.getGassResponse(request).data))
                reader.beginMessage()
                while (true) {
                    when (reader.nextTag()) {
                        -1 -> return null
                        71 -> return ProtoAdapter.INT64.decode(reader)
                        else -> reader.skip()
                    }
                }
            }
            val ops = shadowOf(service.getSystemService(AppOpsManager::class.java)!!)
            val usage = shadowOf(service.getSystemService(UsageStatsManager::class.java)!!)
            fun access(mode: Int) = ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), service.packageName, mode)
            access(AppOpsManager.MODE_IGNORED)
            assertNull(duration())
            access(AppOpsManager.MODE_ALLOWED)
            val now = System.currentTimeMillis()
            usage.addEvent(caller, now - 2_700_000, UsageEvents.Event.ACTIVITY_RESUMED)
            usage.addEvent("another.app", now - 10_000, UsageEvents.Event.ACTIVITY_RESUMED)
            assertEquals(0L, duration())
            // A pause five minutes ago with the resume outside the 30-minute
            // window counts only the 25 visible minutes, as in GMS 26.45.31.
            usage.addEvent(caller, now - 300_000, UsageEvents.Event.ACTIVITY_PAUSED)
            val visible = checkNotNull(duration())
            val elapsed = System.currentTimeMillis() - now
            assertTrue(visible in (1_500_000L - elapsed)..1_500_000L)
            usage.addEvent(caller, now - 9_000, UsageEvents.Event.ACTIVITY_RESUMED)
            usage.addEvent(caller, now - 3_000, UsageEvents.Event.ACTIVITY_PAUSED)
            usage.addEvent("another.app", now - 2_000, UsageEvents.Event.ACTIVITY_PAUSED)
            assertEquals(6_000L, duration())
            usage.addEvent(caller, now - 1_000, UsageEvents.Event.ACTIVITY_RESUMED)
            val running = checkNotNull(duration())
            assertTrue(running in 1_000L..(1_000L + System.currentTimeMillis() - now))
        } finally {
            apk.delete()
            controller.destroy()
        }
    }

    @Test fun installedPublisherGetsItsApkDigestThroughService116() {
        val controller = Robolectric.buildService(GassService::class.java).create()
        val service = controller.get()
        val apk = File.createTempFile("publisher", ".apk", service.cacheDir)
        val caller = "org.microg.test.publisher"
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            apk.writeText("abc")
            val uid = Binder.getCallingUid()
            val pm = shadowOf(service.packageManager)
            pm.installPackage(PackageInfo().apply {
                packageName = caller
                setLongVersionCode(42)
                applicationInfo = ApplicationInfo().apply {
                    packageName = caller
                    this.uid = uid
                    sourceDir = apk.path
                    publicSourceDir = apk.path
                }
            })
            pm.setPackagesForUid(uid, caller)
            lateinit var client: IBinder
            service.handleServiceRequest(object : IGmsCallbacks.Stub() {
                override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) {
                    assertEquals(0, status)
                    client = checkNotNull(binder)
                }
                override fun onAccountValidationComplete(status: Int, params: Bundle?) = fail()
                override fun onPostInitCompleteWithConnectionInfo(status: Int, binder: IBinder?, info: ConnectionInfo?) =
                    onPostInitComplete(status, binder, null)
            }, GetServiceRequest(116).apply { packageName = caller }, GmsService.GASS)

            // Construct the publisher wire request independently of microG's request model.
            data.writeInterfaceToken("com.google.android.gms.gass.internal.IGassService")
            data.writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(data)
            SafeParcelWriter.write(data, 1, 1)
            SafeParcelWriter.write(data, 2, caller, false)
            SafeParcelWriter.write(data, 3, "42", false)
            SafeParcelWriter.finishObjectHeader(data, start)
            assertTrue(client.transact(1, data, reply, 0))
            reply.readException()
            assertEquals(1, reply.readInt())
            val response = GassResponseParcel.CREATOR.createFromParcel(reply)
            assertEquals(1, response.versionCode)
            assertEquals(0, reply.dataAvail())

            // The stock service's field 27 is lowercase SHA-256 of the base APK.
            val reader = ProtoReader(Buffer().write(response.data))
            val token = reader.beginMessage()
            val digests = mutableListOf<String>()
            val versions = mutableListOf<Long>()
            val statuses = mutableListOf<Long>()
            while (true) {
                when (reader.nextTag()) {
                    -1 -> break
                    27 -> digests += ProtoAdapter.STRING.decode(reader)
                    58 -> versions += ProtoAdapter.INT64.decode(reader)
                    201 -> {
                        val status = reader.beginMessage()
                        assertEquals(1, reader.nextTag())
                        statuses += ProtoAdapter.INT64.decode(reader)
                        assertEquals(-1, reader.nextTag())
                        reader.endMessageAndGetUnknownFields(status)
                    }
                    else -> reader.skip()
                }
            }
            reader.endMessageAndGetUnknownFields(token)
            assertEquals(listOf(BuildConfig.VERSION_CODE.toLong()), versions)
            assertEquals(listOf(-2L), statuses)
            assertEquals(listOf("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), digests)

            val direct = GassServiceImpl(service, uid, caller)
            val request = GassRequestParcel().apply {
                packageName = caller
                appVersionCode = "41"
            }
            val stale = ProtoReader(Buffer().write(direct.getGassResponse(request).data))
            stale.beginMessage()
            assertEquals(27, stale.nextTag())
            assertEquals("0".repeat(64), ProtoAdapter.STRING.decode(stale))
            request.appVersionCode = "42"
            assertArrayEquals(response.data, direct.getGassResponse(request).data)
            apk.writeText("updated APK")
            assertFalse(response.data.contentEquals(direct.getGassResponse(request).data))
            val other = PackageInfo().apply {
                packageName = "org.microg.test.other"
                setLongVersionCode(42)
                applicationInfo = ApplicationInfo().apply {
                    packageName = "org.microg.test.other"
                    this.uid = uid + 1
                    sourceDir = apk.path
                }
            }
            pm.installPackage(other)
            request.packageName = other.packageName
            assertTrue(direct.getGassResponse(request).data.isEmpty())
        } finally {
            data.recycle()
            reply.recycle()
            apk.delete()
            controller.destroy()
        }
    }
}
