/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.gservices

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.settings.SettingsProvider
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowContentProvider
import org.robolectric.shadows.ShadowContentResolver

private const val SETTINGS = "com.google.android.gms.microg.settings"
private const val GSERVICES = "com.google.android.gsf.gservices"
private const val ANDROID_ID = 1234567890123456789L
private const val STORED_ID = "4242424242424242"
private const val SECURITY_TOKEN = -987654321012345678L // gitleaks:allow synthetic test value
private const val READER = "com.example.reader"
private const val READER_UID = 10_123
private const val HOME = "com.cyclon.app"
private const val HOME_UID = 10_124

/**
 * android_id reaches Google, owner and microG callers even while gservices.db has no row for it, as after a
 * factory-baseline restore (CYC-3890), and never reaches anyone else but the image's own Home (CYC-6067).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GServicesAndroidIdTest {
    private lateinit var context: Context
    private lateinit var provider: GServicesProvider

    @Before fun setup() {
        val app: Context = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getPackageName() = "com.google.android.gms"
            override fun getApplicationContext(): Context = this
        }
        val settings = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(ProviderInfo().apply { authority = SETTINGS }).get()
        ShadowContentResolver.registerProviderInternal(SETTINGS, settings)
        provider = GServicesProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = GSERVICES })
        }
        ShadowContentResolver.registerProviderInternal(GSERVICES, provider)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = READER
            requestedPermissions = arrayOf("com.google.android.providers.gsf.permission.READ_GSERVICES")
            applicationInfo = ApplicationInfo().apply {
                packageName = READER
                uid = READER_UID
            }
        })
    }

    @After fun cleanup() {
        ShadowBinder.reset()
    }

    private fun checkIn(androidId: Long) =
        LastCheckinInfo(1L, androidId, SECURITY_TOKEN, "1-synced", "version", "device-version").write(context)

    private fun androidId(): String? = GServices.getString(context.contentResolver, "android_id")

    private fun callAs(packageName: String, uid: Int) {
        ShadowBinder.setCallingUid(uid)
        Shadow.extract<ShadowContentProvider>(provider).setCallingPackage(packageName)
    }

    @Test fun microgGetsTheCheckinIdentityWhileGServicesHasNoRow() {
        checkIn(ANDROID_ID)
        assertEquals(ANDROID_ID.toString(), androidId())
        // What FakeStore sends as X-DFE-Device-Id: never the "1" default while the phone has an identity.
        assertEquals(ANDROID_ID, GServices.getString(context.contentResolver, "android_id", "1")!!.toLong())
    }

    @Test fun noIdentityAndNoRowIsNoValue() {
        assertNull(androidId())
        assertEquals("1", GServices.getString(context.contentResolver, "android_id", "1"))
    }

    @Test fun anIdentitySavedAfterAnEmptyReadShowsAtOnce() {
        assertNull(androidId())
        checkIn(ANDROID_ID)
        assertEquals(ANDROID_ID.toString(), androidId())
    }

    @Test fun aStoredRowWinsAndIsCachedAndAnUpdateReplacesIt() {
        checkIn(ANDROID_ID)
        GServices.setString(context.contentResolver, "android_id", STORED_ID)
        assertEquals(STORED_ID, androidId())
        GServices.setString(context.contentResolver, "android_id", ANDROID_ID.toString())
        assertEquals(ANDROID_ID.toString(), androidId())
    }

    @Test fun otherKeysKeepTheirStoredValues() {
        checkIn(ANDROID_ID)
        GServices.setString(context.contentResolver, "some_flag", "true")
        val cursor = context.contentResolver.query(
            GServicesProvider.CONTENT_URI, null, null, arrayOf("some_flag", "missing", "android_id"), null,
        )!!
        val rows = cursor.use { generateSequence { if (it.moveToNext()) it.getString(0) to it.getString(1) else null }.toList() }
        assertEquals(listOf("some_flag" to "true", "android_id" to ANDROID_ID.toString()), rows)
    }

    @Test fun anotherAppNeverGetsAndroidIdFromTheRowOrTheIdentity() {
        checkIn(ANDROID_ID)
        GServices.setString(context.contentResolver, "some_flag", "true")
        callAs(READER, READER_UID)

        assertNull(androidId())
        // The same caller still reads other keys, so only android_id is withheld.
        assertEquals("true", GServices.getString(context.contentResolver, "some_flag"))

        ShadowBinder.reset()
        GServices.setString(context.contentResolver, "android_id", STORED_ID)
        callAs(READER, READER_UID)
        assertNull(androidId())
    }

    @Test fun aDeviceOwnerGetsTheCheckinIdentity() {
        checkIn(ANDROID_ID)
        shadowOf(context.getSystemService(DevicePolicyManager::class.java))
            .setDeviceOwner(ComponentName(READER, "$READER.Admin"))
        callAs(READER, READER_UID)
        assertEquals(ANDROID_ID.toString(), androidId())
    }

    @Test fun cyclonHomeGetsAndroidIdOnlyAsTheImagesOwnApp() {
        checkIn(ANDROID_ID)
        fun install(systemFlags: Int) = shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = HOME
            requestedPermissions = arrayOf("com.google.android.providers.gsf.permission.READ_GSERVICES")
            applicationInfo = ApplicationInfo().apply {
                packageName = HOME
                uid = HOME_UID
                flags = systemFlags
            }
        })
        install(0)
        callAs(HOME, HOME_UID)
        assertNull(androidId())
        install(ApplicationInfo.FLAG_SYSTEM)
        assertEquals(ANDROID_ID.toString(), androidId())
    }

    @Test fun concurrentReadsDoNotRepopulateAStaleCachedAndroidIdAfterUpdate() {
        checkIn(ANDROID_ID)
        GServices.setString(context.contentResolver, "android_id", STORED_ID)
        assertEquals(STORED_ID, androidId())

        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val reader = Thread {
            try {
                while (!done.get()) {
                    val value = androidId()
                    if (value != STORED_ID && value != ANDROID_ID.toString()) {
                        errors.add(AssertionError("Unexpected android_id=$value"))
                    }
                }
            } catch (t: Throwable) {
                errors.add(t)
            }
        }.apply { start() }

        repeat(20) { Thread.yield() }
        GServices.setString(context.contentResolver, "android_id", ANDROID_ID.toString())
        repeat(20) { Thread.yield() }
        done.set(true)
        reader.join()

        assertTrue("Concurrent reader errors: $errors", errors.isEmpty())
        assertEquals(ANDROID_ID.toString(), androidId())
    }
}
