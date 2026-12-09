/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.settings

import android.content.ContentValues
import android.content.pm.ProviderInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class VendingSplitInstallDefaultTest {
    @Test
    fun splitInstallDefaultsEnabledAndHonorsExplicitDisable() {
        val app = RuntimeEnvironment.getApplication()
        val info = ProviderInfo().apply {
            authority = "${app.packageName}.microg.settings"
        }
        val provider = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(info)
            .get()
        val uri = SettingsContract.Vending.getContentUri(app)
        val projection = arrayOf(SettingsContract.Vending.SPLIT_INSTALL)

        provider.query(uri, projection, null, null, null)!!.use { cursor ->
            cursor.moveToFirst()
            assertEquals(1, cursor.getInt(0))
        }

        val disable = ContentValues().apply {
            put(SettingsContract.Vending.SPLIT_INSTALL, false)
        }
        assertEquals(1, provider.update(uri, disable, null, null))

        provider.query(uri, projection, null, null, null)!!.use { cursor ->
            cursor.moveToFirst()
            assertEquals(0, cursor.getInt(0))
        }
    }
}
