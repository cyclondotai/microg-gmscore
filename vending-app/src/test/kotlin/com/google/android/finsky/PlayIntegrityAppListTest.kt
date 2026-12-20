/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.android.vending.VendingPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.settings.SettingsContract
import org.microg.gms.vending.PlayIntegrityData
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
    private val otherPkg = "com.example.other"
    private val otherSig = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    private lateinit var provider: FakeVendingSettingsProvider

    private class FakeVendingSettingsProvider : ContentProvider() {
        var playIntegrityAppList: String = ""

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(SettingsContract.Vending.PLAY_INTEGRITY_APP_LIST)
            val cursor = MatrixCursor(cols)
            cursor.addRow(cols.map { key ->
                when (key) {
                    SettingsContract.Vending.PLAY_INTEGRITY_APP_LIST -> playIntegrityAppList
                    else -> ""
                }
            })
            return cursor
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            values?.getAsString(SettingsContract.Vending.PLAY_INTEGRITY_APP_LIST)?.let {
                playIntegrityAppList = it
            }
            return 1
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Before
    fun setUp() {
        provider = FakeVendingSettingsProvider()
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(context), provider)
    }

    @Test
    fun updateAppIntegrityContentPreservesConcurrentDisableDuringInFlightRequest() {
        // An in-flight request captured allowed=true at start before any entry existed.
        val inFlight = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)

        // While the request is in flight, Core or Cyclon Services writes allowed=false (plus another app entry).
        val other = PlayIntegrityData(true, otherPkg, otherSig, 900L, "ok", true)
        val disabledByCore = PlayIntegrityData(false, zofeurPkg, zofeurSig, 0L, "Not allowed", false)
        provider.playIntegrityAppList = "$other|$disabledByCore"

        // In-flight request finishes and records its visit result: allowed MUST remain false!
        inFlight.updateAppIntegrityContent(context, 2_000L, "Delivered encrypted integrity token.", true)

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context))
        assertEquals(2, stored.size)
        val zofeur = stored.find { it.packageName == zofeurPkg && it.pkgSignSha256 == zofeurSig }
        assertNotNull(zofeur)
        assertFalse(zofeur!!.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("Delivered encrypted integrity token.", zofeur.lastResult)
        assertTrue(zofeur.lastStatus)
        assertNotNull(stored.find { it.packageName == otherPkg && it.pkgSignSha256 == otherSig })
    }

    @Test
    fun updateAppIntegrityContentPreservesConcurrentEnableDuringDeniedRequestFailure() {
        // Request started while disabled and threw API_NOT_AVAILABLE, then owner toggled it ON concurrently.
        val deniedInFlight = PlayIntegrityData(false, zofeurPkg, zofeurSig, 1_000L, "Not allowed", false)
        provider.playIntegrityAppList = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_500L, "Allowed", false).toString()

        deniedInFlight.updateAppIntegrityContent(context, 2_000L, "visited failed: code=-1")

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context))
        val zofeur = stored.single()
        assertTrue(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("visited failed: code=-1", zofeur.lastResult)
        assertFalse(zofeur.lastStatus)
    }

    @Test
    fun updateAppIntegrityContentInsertsNewEntryAndSanitizesPipes() {
        val firstVisit = PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L)
        firstVisit.updateAppIntegrityContent(context, 2_000L, "result|with|pipes", true)

        val stored = PlayIntegrityData.loadDataSet(VendingPreferences.getPlayIntegrityAppList(context))
        val zofeur = stored.single()
        assertTrue(zofeur.allowed)
        assertEquals(2_000L, zofeur.lastTime)
        assertEquals("result/with/pipes", zofeur.lastResult)
        assertTrue(zofeur.lastStatus)
    }

    @Test
    fun updateDataSetStringDefaultStillUpdatesAllowedForUiToggle() {
        val existing = setOf(PlayIntegrityData(true, zofeurPkg, zofeurSig, 1_000L, "ok", true))
        val toggled = PlayIntegrityData(false, zofeurPkg, zofeurSig, 1_000L, "ok", true)

        val updated = PlayIntegrityData.loadDataSet(PlayIntegrityData.updateDataSetString(existing, toggled))
        assertFalse(updated.single().allowed)
    }
}
