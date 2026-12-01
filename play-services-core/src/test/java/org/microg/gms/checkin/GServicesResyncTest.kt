/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.checkin

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.gservices.DatabaseHelper
import org.microg.gms.gservices.GServices
import org.microg.gms.gservices.GServicesProvider
import org.microg.gms.settings.SettingsContract.CheckIn.INITIAL_DIGEST
import org.microg.gms.settings.SettingsProvider
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

private const val SETTINGS = "com.google.android.gms.microg.settings"
private const val GSERVICES = "com.google.android.gsf.gservices"
private const val ANDROID_ID = 1234567890123456789L
private const val SECURITY_TOKEN = -987654321012345678L // gitleaks:allow synthetic test value
private const val SYNCED = "1-already-synced"

/**
 * A phone whose gservices.db holds no android_id for its identity asks Google for every setting again, so a
 * factory-baseline restore or an interrupted check-in does not leave GServices empty for good (CYC-3890).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GServicesResyncTest {
    private lateinit var context: Context

    @Before fun setup() {
        val app: Context = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getPackageName() = "com.google.android.gms"
            override fun getApplicationContext(): Context = this
        }
        val settings = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(ProviderInfo().apply { authority = SETTINGS }).get()
        ShadowContentResolver.registerProviderInternal(SETTINGS, settings)
        val gservices = GServicesProvider().also { it.attachInfo(context, ProviderInfo().apply { authority = GSERVICES }) }
        ShadowContentResolver.registerProviderInternal(GSERVICES, gservices)
    }

    private fun identity(digest: String, androidId: Long = ANDROID_ID) =
        LastCheckinInfo(1_700_000_000_000L, androidId, SECURITY_TOKEN, digest, "version", "device-version")

    private fun response(digest: String, vararg settings: Pair<String, String>) = CheckinResponse.Builder()
        .androidId(ANDROID_ID)
        .securityToken(SECURITY_TOKEN)
        .digest(digest)
        .timeMs(1_800_000_000_000L)
        .versionInfo("version")
        .deviceDataVersionInfo("device-version")
        .setting(settings.map { (name, value) ->
            CheckinResponse.GservicesSetting.Builder().name(name.encodeUtf8()).value_(value.encodeUtf8()).build()
        })
        .build()

    private fun storedRows(): Int {
        val database = DatabaseHelper(context)
        try {
            return database.readableDatabase.rawQuery("SELECT COUNT(*) FROM main", null).use {
                it.moveToFirst()
                it.getInt(0)
            }
        } finally {
            database.close()
        }
    }

    @Test fun anAffectedPhoneAsksForAllSettingsAndKeepsItsIdentity() {
        // A factory-reset phone of CYC-3890: identity and a synced digest, no GServices rows at all.
        val stored = identity(SYNCED)
        stored.write(context)
        assertEquals(0, storedRows())

        val request = CheckinManager.forRequest(context, stored)
        assertEquals(INITIAL_DIGEST, request.digest)
        assertEquals(stored.copy(digest = INITIAL_DIGEST), request)
        // Only the request changes: the phone keeps its digest until a response replaces it.
        assertEquals(SYNCED, LastCheckinInfo.read(context).digest)
    }

    @Test fun theFullResponseHealsThePhoneAndLaterCheckinsSendTheirDigest() {
        identity(SYNCED).write(context)
        assertEquals(INITIAL_DIGEST, CheckinManager.forRequest(context, LastCheckinInfo.read(context)).digest)

        assertNotNull(CheckinManager.handleResponse(
            context, response("1-full", "gms:feature" to "true", "checkin_interval" to "43200"), ANDROID_ID,
        ))

        assertEquals(3, storedRows())
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id"))
        assertEquals("true", GServices.getString(context.contentResolver, "gms:feature"))
        val next = LastCheckinInfo.read(context)
        assertEquals("1-full", next.digest)
        assertSame(next, CheckinManager.forRequest(context, next))
    }

    @Test fun aRestoredPhoneSendsTheInitialDigestAndIsHealedByItsResponse() {
        // FactoryBaseline.applyIdentity writes the sealed identity with the initial digest and no GServices rows.
        val restored = identity(INITIAL_DIGEST)
        restored.write(context)
        assertSame(restored, CheckinManager.forRequest(context, restored))
        // Readers see the identity before that check-in answers.
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id"))

        CheckinManager.handleResponse(context, response("1-full", "gms:feature" to "true"), ANDROID_ID)
        val next = LastCheckinInfo.read(context)
        assertSame(next, CheckinManager.forRequest(context, next))
    }

    @Test fun anAndroidIdOfAnotherIdentityAsksAgain() {
        GServices.setString(context.contentResolver, "android_id", "42")
        val stored = identity(SYNCED)
        assertEquals(INITIAL_DIGEST, CheckinManager.forRequest(context, stored).digest)
    }

    @Test fun aPhoneWithoutIdentityIsUnchanged() {
        val fresh = identity(INITIAL_DIGEST, androidId = 0L)
        assertSame(fresh, CheckinManager.forRequest(context, fresh))
        val odd = identity(SYNCED, androidId = 0L)
        assertSame(odd, CheckinManager.forRequest(context, odd))
    }

    @Test fun aDiffResponseKeepsTheRowSoTheNextCheckinStaysIncremental() {
        identity(SYNCED).write(context)
        CheckinManager.handleResponse(context, response("1-next"), ANDROID_ID)
        assertEquals(1, storedRows())
        val next = LastCheckinInfo.read(context)
        assertSame(next, CheckinManager.forRequest(context, next))
    }
}
