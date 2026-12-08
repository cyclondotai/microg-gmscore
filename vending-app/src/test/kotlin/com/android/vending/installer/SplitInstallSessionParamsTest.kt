/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.vending.installer

import android.content.pm.PackageInstaller.SessionParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SplitInstallSessionParamsTest {
    private fun readField(params: SessionParams, name: String): Any? {
        val field = SessionParams::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(params)
    }

    @Test
    fun splitInstallPreservesExternalUpdateOwnerWhenInstallPackagesGranted() {
        val app = RuntimeEnvironment.getApplication()
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING)

        app.configureSplitInstallSessionParams(
            params = params,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { "com.aurora.store" },
        )

        assertEquals(SessionParams.USER_ACTION_NOT_REQUIRED, readField(params, "requireUserAction"))
        assertEquals("com.aurora.store", readField(params, "installerPackageName"))
    }

    @Test
    fun splitInstallLeavesInstallerUnsetWithoutInstallPackagesPermission() {
        val app = RuntimeEnvironment.getApplication()
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING)

        app.configureSplitInstallSessionParams(
            params = params,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = false,
            updateOwnerResolver = { "com.aurora.store" },
        )

        assertEquals(SessionParams.USER_ACTION_NOT_REQUIRED, readField(params, "requireUserAction"))
        assertNull(readField(params, "installerPackageName"))
    }

    @Test
    fun splitInstallLeavesInstallerUnsetWhenOwnerIsNullOrSelf() {
        val app = RuntimeEnvironment.getApplication()

        val noOwnerParams = SessionParams(SessionParams.MODE_INHERIT_EXISTING)
        app.configureSplitInstallSessionParams(
            params = noOwnerParams,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { null },
        )
        assertNull(readField(noOwnerParams, "installerPackageName"))

        val selfOwnerParams = SessionParams(SessionParams.MODE_INHERIT_EXISTING)
        app.configureSplitInstallSessionParams(
            params = selfOwnerParams,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { app.packageName },
        )
        assertNull(readField(selfOwnerParams, "installerPackageName"))
    }
}
