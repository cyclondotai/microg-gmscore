/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.moduleinstall

import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus
import com.google.android.gms.common.moduleinstall.ModuleInstallIntentResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusCodes
import com.google.android.gms.common.moduleinstall.internal.ApiFeatureRequest
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ModuleInstallServiceTest {
    private class Answers : IModuleInstallCallbacks.Stub() {
        val availability = mutableListOf<Pair<Status, ModuleAvailabilityResponse>>()
        val installs = mutableListOf<Pair<Status, ModuleInstallResponse>>()
        override fun onModuleAvailabilityResponse(status: Status, response: ModuleAvailabilityResponse) {
            availability.add(status to response)
        }
        override fun onModuleInstallResponse(status: Status, response: ModuleInstallResponse) {
            installs.add(status to response)
        }
        override fun onModuleInstallIntentResponse(status: Status, response: ModuleInstallIntentResponse) = Unit
        override fun onStatus(status: Status) = Unit
    }

    private fun ask(vararg modules: String) = Answers().also { answers ->
        val request = ApiFeatureRequest().apply { features = modules.map { Feature(it, 1) } }
        ModuleInstallServiceImpl().areModulesAvailable(answers, request)
        ModuleInstallServiceImpl().installModules(answers, request, null)
    }

    private fun assertMissing(answers: Answers) {
        val (status, response) = answers.availability.single()
        assertTrue(status.isSuccess)
        assertFalse(response.areModulesAvailable())
        assertEquals(AvailabilityStatus.STATUS_UNKNOWN_MODULE, response.availabilityStatus)
        assertEquals(ModuleInstallStatusCodes.UNKNOWN_MODULE, answers.installs.single().first.statusCode)
    }

    private fun assertInstalled(answers: Answers) {
        val (status, response) = answers.availability.single()
        assertTrue(status.isSuccess)
        assertTrue(response.areModulesAvailable())
        assertEquals(AvailabilityStatus.STATUS_ALREADY_AVAILABLE, response.availabilityStatus)
        assertTrue(answers.installs.single().first.isSuccess)
        assertTrue(answers.installs.single().second.areModulesAlreadyInstalled())
    }

    // Google Home 4.43 asks for exactly this before it reads devices, and uses its cloud data at once on a "no".
    @Test
    fun homeModuleIsReportedMissing() = assertMissing(ask("home"))

    @Test
    fun oneMissingModuleMakesTheWholeRequestMissing() = assertMissing(ask("vision.barcode", "home"))

    @Test
    fun otherModulesStillPassAsInstalled() {
        assertInstalled(ask("mlkit.docscan.ui", "mlkit.docscan.stain", "mlkit.docscan.shadow"))
        assertInstalled(ask("vision.barcode", "tflite_dynamite"))
        assertInstalled(ask("get_storage_info_api"))
        assertInstalled(ask())
    }
}
