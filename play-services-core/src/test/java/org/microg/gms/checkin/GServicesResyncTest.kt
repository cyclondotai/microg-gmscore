/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.checkin

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
import java.io.IOException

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

    private fun response(
        digest: String,
        vararg settings: Pair<String, String>,
        settingsDiff: Boolean? = null,
    ) = CheckinResponse.Builder()
        .androidId(ANDROID_ID)
        .securityToken(SECURITY_TOKEN)
        .digest(digest)
        .timeMs(1_800_000_000_000L)
        .versionInfo("version")
        .deviceDataVersionInfo("device-version")
        .settingsDiff(settingsDiff)
        .setting(settings.map { (name, value) ->
            CheckinResponse.GservicesSetting.Builder().name(name.encodeUtf8()).value_(value.encodeUtf8()).build()
        })
        .build()

    private fun storedAndroidId(): String? {
        val database = DatabaseHelper(context)
        try {
            return database.get("android_id")
        } finally {
            database.close()
        }
    }

    private fun interceptGServicesWrites(onUpdate: (name: String, value: String?, delegate: () -> Int) -> Int) {
        val real = GServicesProvider().also { it.attachInfo(context, ProviderInfo().apply { authority = GSERVICES }) }
        val wrapper = object : ContentProvider() {
            override fun onCreate() = true
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
                val name = values!!.getAsString("name")
                val value = values.getAsString("value")
                return onUpdate(name, value) { real.update(uri, values, selection, args) }
            }
            override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? =
                real.query(u, p, s, a, o)
            override fun getType(uri: Uri): String? = real.getType(uri)
            override fun insert(uri: Uri, values: ContentValues?): Uri? = real.insert(uri, values)
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) =
                real.delete(uri, selection, args)
        }
        wrapper.attachInfo(context, ProviderInfo().apply { authority = GSERVICES })
        ShadowContentResolver.registerProviderInternal(GSERVICES, wrapper)
    }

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

    @Test fun aHealthyIncrementalNoOpResponseStaysIncremental() {
        identity(SYNCED).write(context)
        CheckinManager.handleResponse(context, response("1-full", "gms:feature" to "true"), ANDROID_ID)
        assertEquals(2, storedRows())

        CheckinManager.handleResponse(context, response("1-next"), ANDROID_ID)
        assertEquals(2, storedRows())
        val next = LastCheckinInfo.read(context)
        assertEquals("1-next", next.digest)
        assertSame(next, CheckinManager.forRequest(context, next))
        assertFalse(CheckinManager.needsGServicesResync(context, next))
    }

    @Test fun anEmptyRepairResponseKeepsAskingForAllSettingsUntilSettingsArrive() {
        identity(SYNCED).write(context)
        assertEquals(0, storedRows())

        val empty = CheckinManager.handleResponse(context, response("1-empty"), ANDROID_ID)
        assertNotNull(empty)
        assertEquals(0, storedRows())
        assertNull(storedAndroidId())
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
        assertEquals(INITIAL_DIGEST, CheckinManager.forRequest(context, LastCheckinInfo.read(context)).digest)
        assertTrue(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))
        // Readers still get android_id from LastCheckinInfo while waiting for settings.
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id"))

        // An android_id-only response also does not mark an empty gservices.db as synced.
        CheckinManager.handleResponse(context, response("1-id-only", "android_id" to ANDROID_ID.toString()), ANDROID_ID)
        assertEquals(0, storedRows())
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)

        // A real full response heals the phone and restores incremental check-ins.
        CheckinManager.handleResponse(context, response("1-full", "gms:feature" to "true"), ANDROID_ID)
        assertEquals(2, storedRows())
        val healed = LastCheckinInfo.read(context)
        assertEquals("1-full", healed.digest)
        assertSame(healed, CheckinManager.forRequest(context, healed))
        assertFalse(CheckinManager.needsGServicesResync(context, healed))
    }

    @Test fun aDiffOnlyResponseDuringRepairDoesNotMarkSyncComplete() {
        identity(SYNCED).write(context)
        assertEquals(0, storedRows())

        val partial = CheckinManager.handleResponse(
            context,
            response("1-diff", "gms:partial" to "1", settingsDiff = true),
            ANDROID_ID,
        )
        assertNotNull(partial)
        assertEquals(INITIAL_DIGEST, partial!!.digest)
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
        assertNull(storedAndroidId())
        assertTrue(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))
    }

    @Test fun aServerSuppliedAndroidIdIsDeferredUntilAfterAllOtherSettings() {
        identity(SYNCED).write(context)
        val written = mutableListOf<String>()
        interceptGServicesWrites { name, _, delegate ->
            written += name
            if (name == "gms:second") throw IllegalStateException("disk full")
            delegate()
        }

        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(
                context,
                response("1-full", "android_id" to ANDROID_ID.toString(), "gms:first" to "1", "gms:second" to "2"),
                ANDROID_ID,
            )
        }
        assertEquals(listOf("gms:first", "gms:second"), written)
        assertNull(storedAndroidId())
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
        assertTrue(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))

        // When writes succeed, android_id is still written last.
        written.clear()
        interceptGServicesWrites { name, _, delegate ->
            written += name
            delegate()
        }
        CheckinManager.handleResponse(
            context,
            response("1-full", "android_id" to ANDROID_ID.toString(), "gms:first" to "1", "gms:second" to "2"),
            ANDROID_ID,
        )
        assertEquals(listOf("gms:first", "gms:second", "android_id"), written)
        assertEquals("1-full", LastCheckinInfo.read(context).digest)
        assertEquals(ANDROID_ID.toString(), storedAndroidId())
    }

    @Test fun anInterruptedLaterCheckinResyncsAndIgnoresEmptyFollowUp() {
        identity(SYNCED).write(context)
        CheckinManager.handleResponse(context, response("1-v1", "gms:base" to "1"), ANDROID_ID)
        assertEquals("1-v1", LastCheckinInfo.read(context).digest)

        interceptGServicesWrites { name, _, delegate ->
            if (name == "gms:missed") throw IllegalStateException("interrupted")
            delegate()
        }
        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(
                context,
                response("1-v2", "gms:applied" to "1", "gms:missed" to "2"),
                ANDROID_ID,
            )
        }
        // Digest was held at INITIAL_DIGEST before writing settings, so the missed setting triggers a resync.
        val afterFailure = LastCheckinInfo.read(context)
        assertEquals(INITIAL_DIGEST, afterFailure.digest)
        assertTrue(CheckinManager.needsGServicesResync(context, afterFailure))
        assertEquals(INITIAL_DIGEST, CheckinManager.forRequest(context, afterFailure).digest)

        // Even though the old android_id row is still present, an empty response must not advance past INITIAL_DIGEST.
        interceptGServicesWrites { _, _, delegate -> delegate() }
        CheckinManager.handleResponse(context, response("1-v2"), ANDROID_ID)
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)

        // A full response completes recovery and commits the new digest.
        CheckinManager.handleResponse(context, response("1-v2", "gms:base" to "1", "gms:missed" to "2"), ANDROID_ID)
        assertEquals("1-v2", LastCheckinInfo.read(context).digest)
        assertEquals("2", GServices.getString(context.contentResolver, "gms:missed"))
        assertFalse(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))
    }

    @Test fun aRejectedGServicesWriteFailsTheCheckinAndLeavesDigestAtInitial() {
        identity(SYNCED).write(context)
        CheckinManager.handleResponse(context, response("1-v1", "gms:base" to "1"), ANDROID_ID)

        interceptGServicesWrites { name, _, delegate ->
            if (name == "gms:rejected") 0 else delegate()
        }
        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(context, response("1-v2", "gms:rejected" to "1"), ANDROID_ID)
        }
        assertEquals(INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
        assertTrue(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))
    }

    @Test fun aResponseMissingIdentityFieldsDoesNotEraseTheStoredIdentity() {
        val stored = identity(SYNCED)
        stored.write(context)

        val missingAndroidId = CheckinResponse.Builder()
            .timeMs(1_800_000_000_000L)
            .digest("1-empty")
            .build()
        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(context, missingAndroidId, stored, INITIAL_DIGEST)
        }
        assertEquals(stored, LastCheckinInfo.read(context))
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id"))

        val missingToken = CheckinResponse.Builder()
            .androidId(ANDROID_ID)
            .timeMs(1_800_000_000_000L)
            .digest("1-empty")
            .build()
        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(context, missingToken, stored, INITIAL_DIGEST)
        }
        assertEquals(stored, LastCheckinInfo.read(context))
    }

    @Test fun aStaleConcurrentResponseForTheSameAndroidIdIsDropped() {
        val initial = identity(SYNCED)
        initial.write(context)
        CheckinManager.handleResponse(context, response("1-v1", "gms:base" to "1"), ANDROID_ID)
        val startedAt = LastCheckinInfo.read(context)

        // Process 1 commits a newer check-in (1-v2) first.
        assertNotNull(CheckinManager.handleResponse(
            context, response("1-v2", "gms:new" to "yes"), startedAt, startedAt.digest,
        ))
        val committed = LastCheckinInfo.read(context)
        assertEquals("1-v2", committed.digest)

        // Process 2 finishes later with an empty reply carrying the older digest: must be dropped.
        assertNull(CheckinManager.handleResponse(
            context, response("1-v1"), startedAt, startedAt.digest,
        ))
        assertEquals(committed, LastCheckinInfo.read(context))
        assertEquals("yes", GServices.getString(context.contentResolver, "gms:new"))
    }

    @Test fun aDiffFramedResponseWithSettingsCompletesSyncWhenInitialDigestWasSent() {
        val stored = identity(SYNCED)
        stored.write(context)
        assertEquals(0, storedRows())

        val result = CheckinManager.handleResponse(
            context,
            response("1-full-diff", "gms:feature" to "true", settingsDiff = true),
            stored,
            INITIAL_DIGEST,
        )
        assertNotNull(result)
        assertEquals("1-full-diff", LastCheckinInfo.read(context).digest)
        assertEquals(ANDROID_ID.toString(), storedAndroidId())
        assertFalse(CheckinManager.needsGServicesResync(context, LastCheckinInfo.read(context)))
    }
}
