/*
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.gass

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.LruCache
import com.google.android.gms.BuildConfig
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.gass.internal.GassRequestParcel
import com.google.android.gms.gass.internal.GassResponseParcel
import com.google.android.gms.gass.internal.IGassService
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoWriter
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val TAG = "GassService"

class GassService : BaseService(TAG, GmsService.GASS) {
    override fun handleServiceRequest(callback: IGmsCallbacks?, request: GetServiceRequest?, service: GmsService?) {
        if (callback == null) return
        val uid = Binder.getCallingUid()
        val pkg = request?.packageName
        if (pkg.isNullOrEmpty() || pkg !in packageManager.getPackagesForUid(uid).orEmpty()) {
            callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
            return
        }
        callback.onPostInitComplete(ConnectionResult.SUCCESS, GassServiceImpl(applicationContext, uid, pkg), null)
    }
}

internal class GassServiceImpl(
    private val context: Context,
    private val uid: Int,
    private val publisher: String
) : IGassService.Stub() {
    override fun getGassBundle(bundle: Bundle?, code: Int): Bundle? = null

    override fun getGassResponse(request: GassRequestParcel?): GassResponseParcel {
        val pkg = request?.packageName
        val version = request?.appVersionCode
        if (pkg.isNullOrEmpty() || version.isNullOrEmpty()) return GassResponseParcel(1, byteArrayOf())

        if (pkg != publisher || uid != Binder.getCallingUid()) return GassResponseParcel(1, byteArrayOf())
        val info = try {
            context.packageManager.getPackageInfo(pkg, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return GassResponseParcel(1, byteArrayOf())
        }
        val app = info.applicationInfo ?: return GassResponseParcel(1, byteArrayOf())
        if (app.uid != uid) return GassResponseParcel(1, byteArrayOf())

        // PAL sends the decimal 32-bit PackageInfo.versionCode. A digest of a
        // newer APK would describe the wrong installation during an update.
        @Suppress("DEPRECATION")
        val digest = try {
            if (version == info.versionCode.toString()) app.sourceDir?.let { publisherDigest(File(it), info.lastUpdateTime) }
            else null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        val payload = Buffer()
        val writer = ProtoWriter(payload)
        ProtoAdapter.STRING.encodeWithTag(writer, 27, digest ?: "0".repeat(64))
        ProtoAdapter.INT64.encodeWithTag(writer, 58, BuildConfig.VERSION_CODE.toLong())
        if (digest != null) foregroundMillis()?.let { ProtoAdapter.INT64.encodeWithTag(writer, 71, it) }
        // The reference service reports -2 in field 201.1 when no cached
        // ad attestation is available. Do not supply an attestation payload.
        val unavailable = Buffer()
        ProtoAdapter.INT64.encodeWithTag(ProtoWriter(unavailable), 1, -2L)
        ProtoAdapter.BYTES.encodeWithTag(writer, 201, unavailable.readByteString())
        return GassResponseParcel(1, payload.readByteArray())
    }

    // Usage access is optional. Lint cannot infer the AppOps grant below.
    // Omit field 71 if access is absent or revoked during the query.
    @SuppressLint("MissingPermission")
    private fun foregroundMillis(): Long? {
        val identity = Binder.clearCallingIdentity()
        try {
            val ops = context.getSystemService(AppOpsManager::class.java) ?: return null
            val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            if (mode != AppOpsManager.MODE_ALLOWED && !(mode == AppOpsManager.MODE_DEFAULT &&
                    context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED)) {
                return null
            }
            val usage = context.getSystemService(UsageStatsManager::class.java) ?: return null
            val now = System.currentTimeMillis()
            val start = now - TimeUnit.MINUTES.toMillis(30)
            val events = usage.queryEvents(start, now) ?: return null
            val event = UsageEvents.Event()
            var resumed = -1L
            var paused = -1L
            while (events.getNextEvent(event)) {
                if (event.packageName != publisher) continue
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> resumed = maxOf(resumed, event.timeStamp)
                    UsageEvents.Event.ACTIVITY_PAUSED -> paused = maxOf(paused, event.timeStamp)
                }
            }
            return when {
                resumed > paused -> now - resumed
                paused < 0 -> 0L
                resumed < 0 -> paused - start
                else -> paused - resumed
            }
        } catch (_: SecurityException) {
            return null
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun publisherDigest(apk: File, updated: Long): String {
        val key = ApkKey(apk.path, updated, apk.length(), apk.lastModified())
        digests.get(key)?.let { return it }
        val sha = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        return sha.digest().toByteString().hex().also { digests.put(key, it) }
    }

    private data class ApkKey(val path: String, val updated: Long, val length: Long, val modified: Long)

    companion object {
        // PAL may reconnect while waiting for an attestation. Avoid re-reading
        // the entire APK on each retry, including across broker connections.
        private val digests = LruCache<ApkKey, String>(32)
    }
}
