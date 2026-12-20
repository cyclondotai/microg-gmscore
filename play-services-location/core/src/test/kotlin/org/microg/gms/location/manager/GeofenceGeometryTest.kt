/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class GeofenceGeometryTest {
    /**
     * Independent numerical integration (2D grid quadrature over the uncertainty disk) to verify
     * our closed-form circle-circle overlap formula across diverse regimes.
     */
    private fun numericalOverlapFraction(distance: Double, accuracy: Double, radius: Double, samples: Int = 240): Double {
        if (accuracy == 0.0) return if (distance <= radius) 1.0 else 0.0
        var insideDisk = 0
        var insideBoth = 0
        val step = (2.0 * accuracy) / samples
        val rSq = radius * radius
        val aSq = accuracy * accuracy
        for (ix in 0 until samples) {
            val x = -accuracy + (ix + 0.5) * step
            val dx = distance + x
            for (iy in 0 until samples) {
                val y = -accuracy + (iy + 0.5) * step
                if (x * x + y * y <= aSq) {
                    insideDisk++
                    if (dx * dx + y * y <= rSq) {
                        insideBoth++
                    }
                }
            }
        }
        return insideBoth.toDouble() / insideDisk.toDouble()
    }

    @Test
    fun closedFormOverlapMatchesNumericalQuadratureAcrossRegimes() {
        val cases = listOf(
            Triple(0f, 20f, 100f),      // wholly inside
            Triple(50f, 20f, 100f),     // wholly inside off-center
            Triple(80f, 25f, 100f),     // partial high overlap (obtuse beta)
            Triple(95f, 20f, 100f),     // partial medium overlap
            Triple(100f, 20f, 100f),    // centered on perimeter (~46.8%)
            Triple(110f, 20f, 100f),    // partial low overlap (acute angles)
            Triple(120f, 20f, 100f),    // externally tangent (0%)
            Triple(150f, 20f, 100f),    // disjoint (0%)
            Triple(0f, 120f, 100f),     // fence wholly inside uncertainty disk
            Triple(15f, 120f, 100f),    // fence wholly inside uncertainty disk off-center
            Triple(40f, 120f, 100f),    // partial overlap with accuracy > radius
            Triple(35f, 35f, 35f),      // equal radii, center on perimeter
            Triple(180f, 30f, 200f),    // large radius > 100m partial overlap
            Triple(175f, 30f, 200f),    // large radius > 100m high overlap
            Triple(20f, 25f, 40f),      // small requested radius (< 100m)
        )
        for ((d, a, r) in cases) {
            val analytic = geofenceOverlapFraction(d, a, r).toDouble()
            val numeric = numericalOverlapFraction(d.toDouble(), a.toDouble(), r.toDouble())
            assertTrue(
                "Mismatch for d=$d a=$a r=$r: analytic=$analytic numeric=$numeric",
                abs(analytic - numeric) < 0.015,
            )
        }
    }

    @Test
    fun exactKnownAnalyticOverlapIdentities() {
        // Zero accuracy: point-in-disk.
        assertEquals(1f, geofenceOverlapFraction(0f, 0f, 50f), 1e-6f)
        assertEquals(1f, geofenceOverlapFraction(50f, 0f, 50f), 1e-6f)
        assertEquals(0f, geofenceOverlapFraction(50.01f, 0f, 50f), 1e-6f)

        // Concentric uncertainty disk larger than fence: exact (r / a)^2.
        assertEquals(0.25f, geofenceOverlapFraction(0f, 200f, 100f), 1e-6f)
        assertEquals((100f * 100f) / (115f * 115f), geofenceOverlapFraction(0f, 115f, 100f), 1e-5f)

        // Equal radii separated by r: classic lens area = r^2 * (2*PI/3 - sqrt(3)/2), divided by PI*r^2.
        val expectedVesica = ((2.0 * PI / 3.0 - kotlin.math.sqrt(3.0) / 2.0) / PI).toFloat()
        assertEquals(expectedVesica, geofenceOverlapFraction(100f, 100f, 100f), 1e-5f)

        // Very large fence radius with tiny accuracy (numerical stability check: centered on boundary -> ~50%).
        val hugeFenceAtEdge = geofenceOverlapFraction(50_000f, 1f, 50_000f)
        assertEquals(0.5f, hugeFenceAtEdge, 1e-4f)
        val hugeFenceInside = geofenceOverlapFraction(49_998f, 1f, 50_000f)
        assertEquals(1f, hugeFenceInside, 1e-6f)
        val hugeFenceOutside = geofenceOverlapFraction(50_002f, 1f, 50_000f)
        assertEquals(0f, hugeFenceOutside, 1e-6f)
    }

    @Test
    fun overlapIsMonotonicallyNonIncreasingWithDistance() {
        val radii = listOf(25f, 100f, 250f)
        val accuracies = listOf(5f, 30f, 120f)
        for (r in radii) {
            for (a in accuracies) {
                var prev = 1.0f
                for (step in 0..400) {
                    val d = step * ((r + a) / 300f)
                    val cur = geofenceOverlapFraction(d, a, r)
                    assertTrue("Non-monotonic at r=$r a=$a d=$d: prev=$prev cur=$cur", cur <= prev + 1e-5f)
                    assertTrue("Out of range at r=$r a=$a d=$d: cur=$cur", cur in 0f..1f)
                    prev = cur
                }
            }
        }
    }

    @Test
    fun confidentEntryThresholdIsSeventyFivePercentAtEveryRadius() {
        assertEquals(0.75f, geofenceEnterOverlapThreshold(25f), 1e-6f)
        assertEquals(0.75f, geofenceEnterOverlapThreshold(100f), 1e-6f)
        assertEquals(0.75f, geofenceEnterOverlapThreshold(100.1f), 1e-6f)
        assertEquals(0.75f, geofenceEnterOverlapThreshold(500f), 1e-6f)

        // Concentric overlap of ~80% enters at any radius; ~74.8% does not.
        // (r / a)^2 = 0.80 -> a = r / sqrt(0.80) ~= r * 1.11803.
        assertEquals(GeofenceClassification.INSIDE, geofenceClassify(0f, 111.8f, 100f))
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(0f, 115.6f, 100f)) // ~74.8% < 75%

        assertEquals(GeofenceClassification.INSIDE, geofenceClassify(0f, 223.6f, 200f))    // ~80.0% >= 75% (was 85%)
        assertEquals(GeofenceClassification.INSIDE, geofenceClassify(0f, 167.7f, 150f))    // ~80.0%
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(0f, 231.3f, 200f)) // ~74.8% < 75%

        // Small requested radius 40m uses 75% against 40m (not inflated to 100m).
        assertEquals(GeofenceClassification.INSIDE, geofenceClassify(0f, 45f, 40f))        // 79.0% >= 75%
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(0f, 47f, 40f))     // 72.4% < 75%
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(60f, 15f, 40f))      // 60 - 15 = 45 > 40
    }

    @Test
    fun disjointExitAndTangencySemantics() {
        // Externally tangent (d == r + a): NOT strictly disjoint -> AMBIGUOUS.
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(120f, 20f, 100f, previousInside = true))
        // Strictly disjoint (d > r + a) with normal accuracy: OUTSIDE.
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(120.1f, 20f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(350f, 200f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(599f, 498f, 100f, previousInside = true))
    }

    @Test
    fun veryCoarseFixGuardsConfirmedInsideAndUnknownWithoutBlockingGenuineFarExit() {
        // Confirmed inside: cell-tower fixes with accuracy >= 500m require > 3x accuracy beyond radius.
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(800f, 500f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(1_600f, 500f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(1_601f, 500f, 100f, previousInside = true))

        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(2_000f, 1_000f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(3_100f, 1_000f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(3_101f, 1_000f, 100f, previousInside = true))

        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(4_000f, 1_500f, 100f, previousInside = true))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(5_000f, 1_500f, 100f, previousInside = true))

        // Unknown initial state also avoids premature outside classification on marginal coarse fix.
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(1_500f, 1_000f, 100f, previousInside = null))
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(4_000f, 1_000f, 100f, previousInside = null))

        // Already confirmed outside: a disjoint coarse fix remains OUTSIDE so it does not trigger confirmation.
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(1_500f, 1_000f, 100f, previousInside = false))
    }

    @Test
    fun invalidGeometryInputsReturnNaNAndAmbiguous() {
        val invalids = listOf(
            Triple(Float.NaN, 10f, 100f),
            Triple(Float.POSITIVE_INFINITY, 10f, 100f),
            Triple(-1f, 10f, 100f),
            Triple(10f, Float.NaN, 100f),
            Triple(10f, Float.POSITIVE_INFINITY, 100f),
            Triple(10f, -1f, 100f),
            Triple(10f, 10f, Float.NaN),
            Triple(10f, 10f, Float.POSITIVE_INFINITY),
            Triple(10f, 10f, 0f),
            Triple(10f, 10f, -50f),
        )
        for ((d, a, r) in invalids) {
            assertTrue("Expected NaN for d=$d a=$a r=$r", geofenceOverlapFraction(d, a, r).isNaN())
            assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(d, a, r))
        }
    }
}
