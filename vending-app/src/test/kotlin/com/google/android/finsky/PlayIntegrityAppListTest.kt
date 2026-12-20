/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.preference.PreferenceManager
import com.android.vending.VendingPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsProvider
import org.microg.gms.vending.PlayIntegrityData
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PlayIntegrityAppListTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val zofeurPkg = "production.zofeur.customer"
    private val zofeurSig = "6fsjSvI8lrhQdjNqYgEvY3btsr4i91SScye9H3cv0Cw="
    private val altZofeurSig = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
    private val otherPkg = "com.example.other"
    private val otherSig = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    private lateinit var provider: SettingsProvider

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val info = ProviderInfo().apply {
            authority = SettingsContract.getAuthority(context)
        }
        provider = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(info)
            .get()
    }

    private fun setAllowedAtomically(entry: PlayIntegrityData) {
        SettingsContract.setSettings(context, SettingsContract.Vending.getContentUri(context)) {
            put(SettingsContract.Vending.PLAY_INTEGRITY_APP_ALLOWED, entry.toString())
        }
    }

    @Test
    fun atomicVisitUpdatePreservesConcurrentDisableAndUnrelatedEntries() {
        // An in-flight request captured allowed=true at start before any entry existed.
        val inFlight = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)

        // While the request is in flight, Core seeds allowed=false plus another app and another signer exist.
        val other = PlayIntegrityData(true, otherPkg, otherSig, 900L, "other ok", true)
        val altSigner = PlayIntegrityData(true, zofeurPkg, altZofeurSig, 950L, "alt ok", true)
        val disabledByCore = PlayIntegrityData(false, zofeurPkg, zofeurSig, 0L, "Not allowed", false)
        VendingPreferences.setPlayIntegrityAppList(context, "$other|$altSigner|$disabledByCore")

        // In-flight request finishes and records its visit atomically: allowed MUST remain false!
        inFlight.updateAppIntegrityContent(context, 2_000L, "Delivered encrypted integrity token.", true)

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context))
        assertEquals(3, stored.size)

        val zofeur = stored.find { it.packageName == zofeurPkg && it.pkgSignSha256 == zofeurSig }!!
        assertFalse(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("Delivered encrypted integrity token.", zofeur.lastResult)
        assertTrue(zofeur.lastStatus)

        // Unrelated app and same-package alternate signer keep all fields intact.
        val storedOther = stored.find { it.packageName == otherPkg && it.pkgSignSha256 == otherSig }!!
        assertTrue(storedOther.allowed)
        assertEquals(900L, storedOther.lastTime)
        assertEquals("other ok", storedOther.lastResult)
        assertTrue(storedOther.lastStatus)

        val storedAlt = stored.find { it.packageName == zofeurPkg && it.pkgSignSha256 == altZofeurSig }!!
        assertTrue(storedAlt.allowed)
        assertEquals(950L, storedAlt.lastTime)
        assertEquals("alt ok", storedAlt.lastResult)
        assertTrue(storedAlt.lastStatus)
    }

    @Test
    fun atomicVisitUpdatePreservesConcurrentEnableDuringDeniedRequestFailure() {
        // Request started while disabled, then owner toggled it ON atomically before failure logged.
        val deniedInFlight = PlayIntegrityData(false, zofeurPkg, zofeurSig, 1_000L, "Not allowed", false)
        VendingPreferences.setPlayIntegrityAppList(context, deniedInFlight.toString())
        setAllowedAtomically(PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L, "Not allowed", false))

        deniedInFlight.updateAppIntegrityContent(context, 2_000L, "visited failed: code=-1")

        val zofeur = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context)).single()
        assertTrue(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("visited failed: code=-1", zofeur.lastResult)
        assertFalse(zofeur.lastStatus)
    }

    @Test
    fun atomicAllowedTogglePreservesConcurrentVisitMetadataAndNewApps() {
        // UI loaded stale snapshot before a visit completed and another app was added.
        val staleUiSnapshot = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L, "old", false)
        VendingPreferences.setPlayIntegrityAppList(context, staleUiSnapshot.toString())

        // Visit updates Zofeur metadata AND another app records its first visit.
        PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)
            .updateAppIntegrityContent(context, 2_000L, "Delivered encrypted integrity token.", true)
        PlayIntegrityData(true, otherPkg, otherSig, 2_100L)
            .updateAppIntegrityContent(context, 2_100L, "other visit", true)

        // UI submits toggle using its stale snapshot: BOTH the toggle AND the newer visit/app MUST survive.
        setAllowedAtomically(
            PlayIntegrityData(
                allowed = false,
                packageName = staleUiSnapshot.packageName,
                pkgSignSha256 = staleUiSnapshot.pkgSignSha256,
                lastTime = staleUiSnapshot.lastTime,
                lastResult = staleUiSnapshot.lastResult,
                lastStatus = staleUiSnapshot.lastStatus,
            )
        )

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context))
        assertEquals(2, stored.size)
        val zofeur = stored.find { it.packageName == zofeurPkg && it.pkgSignSha256 == zofeurSig }!!
        assertFalse(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("Delivered encrypted integrity token.", zofeur.lastResult)
        assertTrue(zofeur.lastStatus)
        assertNotNull(stored.find { it.packageName == otherPkg && it.pkgSignSha256 == otherSig })
    }

    @Test
    fun atomicVisitUpdateInsertsNewEntryAndSanitizesPipes() {
        val firstVisit = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)
        firstVisit.updateAppIntegrityContent(context, 2_000L, "result|with|pipes", true)

        val zofeur = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context)).single()
        assertTrue(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("result/with/pipes", zofeur.lastResult)
        assertTrue(zofeur.lastStatus)
    }

    @Test
    fun atomicKeysRejectMalformedEntriesWithoutCorruptingStoredList() {
        val existing = PlayIntegrityData(false, zofeurPkg, zofeurSig, 1_000L, "Not allowed", false)
        VendingPreferences.setPlayIntegrityAppList(context, existing.toString())

        for (key in listOf(SettingsContract.Vending.PLAY_INTEGRITY_APP_VISIT, SettingsContract.Vending.PLAY_INTEGRITY_APP_ALLOWED)) {
            assertThrows(IllegalArgumentException::class.java) {
                SettingsContract.setSettings(context, SettingsContract.Vending.getContentUri(context)) {
                    put(key, "{not-valid-json")
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                SettingsContract.setSettings(context, SettingsContract.Vending.getContentUri(context)) {
                    put(key, PlayIntegrityData(true, "", zofeurSig, 1L, "", false).toString())
                }
            }
        }

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context)).single()
        assertFalse(stored.allowed)
        assertEquals(1_000L, stored.lastTime)
    }

    @Test
    fun updateAppIntegrityContentFallsBackCleanlyAgainstLegacyProvider() {
        val legacyProvider = object : ContentProvider() {
            var list: String = PlayIntegrityData(false, zofeurPkg, zofeurSig, 0L, "Not allowed", false).toString()

            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor {
                val cols = projection ?: arrayOf(SettingsContract.Vending.PLAY_INTEGRITY_APP_LIST)
                return MatrixCursor(cols).apply { addRow(cols.map { list }) }
            }

            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
                if (values?.containsKey(SettingsContract.Vending.PLAY_INTEGRITY_APP_VISIT) == true) {
                    throw IllegalArgumentException("Unknown key: ${SettingsContract.Vending.PLAY_INTEGRITY_APP_VISIT}")
                }
                values?.getAsString(SettingsContract.Vending.PLAY_INTEGRITY_APP_LIST)?.let { list = it }
                return 1
            }

            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(context), legacyProvider)

        val inFlight = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)
        inFlight.updateAppIntegrityContent(context, 3_000L, "fallback ok", true)

        val stored = PlayIntegrityData.loadDataSet(legacyProvider.list).single()
        assertFalse(stored.allowed)
        assertEquals(3_000L, stored.lastTime)
        assertEquals("fallback ok", stored.lastResult)
        assertTrue(stored.lastStatus)
    }

    @Test
    fun updateDataSetStringDefaultStillUpdatesAllowedForDirectCallers() {
        val existing = setOf(PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L, "ok", true))
        val toggled = PlayIntegrityData(false, zofeurPkg, zofeurSig, 1_000L, "ok", true)

        val updated = PlayIntegrityData.loadDataSet(PlayIntegrityData.updateDataSetString(existing, toggled))
        assertFalse(updated.single().allowed)
    }
}
