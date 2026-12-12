/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.telephony.TelephonyManager
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest
import com.google.android.gms.constellation.VerificationCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** getPnvCapabilities: which SIMs are reported and their TS.43 status, as Play services 26.45 computes them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PnvCapabilitiesTest {
    private val tmobile = ActiveSim(0, "310260000000001", 1, "T-Mobile", "us", TelephonyManager.SIM_STATE_READY)
    private val otherCarrier = ActiveSim(1, null, 99999, "Other", "de", TelephonyManager.SIM_STATE_READY)
    private val lockedSim = ActiveSim(1, "310260000000002", 1, "T-Mobile", "us", TelephonyManager.SIM_STATE_PIN_REQUIRED)

    private fun request(methods: List<Int>?, slots: List<Int>? = null) = GetPnvCapabilitiesRequest("firebase-pnv-pilot", methods, slots)

    @Test
    fun simFieldsAreReported() {
        val sim = pnvCapabilities(listOf(tmobile), request(listOf(9))).simCapabilities!!.single()
        assertEquals(0, sim.simSlotIndex)
        assertEquals("f8G1z+he3xU1S0aB83moRwYXxG+LwXRI+7uV3Oxqg/A=", sim.imsiHash)
        assertEquals(1, sim.carrierId)
        assertEquals("T-Mobile", sim.simOperatorName)
        assertEquals("us", sim.simCountryIso)
    }

    @Test
    fun ts43StatusFollowsCarrierAndSimState() {
        val carrier = TS43_CARRIER_IDS.first()
        val sims = listOf(
            tmobile.copy(carrierId = carrier),
            otherCarrier,
            lockedSim.copy(slotIndex = 2, carrierId = carrier),
        )
        val statuses = pnvCapabilities(sims, request(listOf(9))).simCapabilities!!.map { it.verificationCapabilities!!.single().capabilityStatus }
        assertEquals(
            listOf(VerificationCapability.STATUS_SUPPORTED, VerificationCapability.STATUS_CARRIER_NOT_SUPPORTED, VerificationCapability.STATUS_SIM_NOT_READY),
            statuses
        )
    }

    @Test
    fun onlyKnownMethodsAreReportedOnce() {
        val capabilities = pnvCapabilities(listOf(tmobile), request(listOf(1, 9, 9, 2))).simCapabilities!!.single().verificationCapabilities!!
        assertEquals(listOf(9), capabilities.map { it.verificationMethod })
        assertTrue(pnvCapabilities(listOf(tmobile), request(null)).simCapabilities!!.single().verificationCapabilities!!.isEmpty())
    }

    @Test
    fun slotFilter() {
        assertEquals(listOf(0, 1), pnvCapabilities(listOf(tmobile, otherCarrier), request(listOf(9))).simCapabilities!!.map { it.simSlotIndex })
        assertEquals(listOf(1), pnvCapabilities(listOf(tmobile, otherCarrier), request(listOf(9), listOf(1))).simCapabilities!!.map { it.simSlotIndex })
        assertEquals(listOf(0, 1), pnvCapabilities(listOf(tmobile, otherCarrier), null).simCapabilities!!.map { it.simSlotIndex })
    }

    @Test
    fun missingSubscriberIdHashesToEmpty() {
        assertEquals("", imsiHash(null))
        assertEquals("", pnvCapabilities(listOf(otherCarrier), null).simCapabilities!!.single().imsiHash)
    }
}
