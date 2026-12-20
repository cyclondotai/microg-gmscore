// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import android.location.Location
import android.os.Bundle
import com.google.android.gms.location.Granularity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.location.EXTRA_INTERPOLATED
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LocationPostProcessorTest {
    // A network fix as the provider sends it: internal extras next to one an app may see.
    private fun location() = Location("network").apply {
        latitude = 45.0
        longitude = 10.0
        accuracy = 30f
        extras = Bundle().apply {
            putDouble("precision", 0.5)
            putBoolean(EXTRA_INTERPOLATED, true)
            putString("fallback", "lacf")
            putInt("recs", 3)
            putBoolean("noGPSLocation", true)
        }
    }

    @Test fun appsSeeOnlyAllowedExtrasHoweverManyOthersThereAre() {
        val processed = LocationPostProcessor().process(location(), Granularity.GRANULARITY_FINE, forGoogle = false)!!
        assertEquals(setOf("noGPSLocation"), processed.extras!!.keySet())
    }

    @Test fun geofenceSamplersAlsoKeepTheInterpolationMark() {
        val processed = LocationPostProcessor().process(location(), Granularity.GRANULARITY_FINE, forGoogle = false, internalSampler = true)!!
        assertEquals(setOf("noGPSLocation", EXTRA_INTERPOLATED), processed.extras!!.keySet())
    }
}
