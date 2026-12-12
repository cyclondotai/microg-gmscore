// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import com.google.android.gms.location.Geofence
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class GeofenceApproachTest {
    private val owner = GeofenceOwner("driver", 42)
    private val fence = GeofenceSpec("store", 0.0, 0.0, 100f, Geofence.NEVER_EXPIRE, 3, 60_000, 0)
    private val env = object : GeofenceEnvironment {
        override val ownAvailable = true
        override fun ownerAccess(owner: GeofenceOwner) = GeofenceOwnerAccess.ALLOWED
    }

    private fun engine() = GeofenceLifecycleEngine<String, Long, String>().apply {
        check(add(owner, "pi", listOf(fence to "store"), 5, 0, env) is GeofenceAddResult.Accepted)
    }

    private fun fix(t: Long, east: Double, north: Double = 0.0, accuracy: Float = 20f) =
        GeofenceFix(Math.toDegrees(north / 6_371_000), Math.toDegrees(east / 6_371_000), accuracy, true, t, t)

    private fun GeofenceLifecycleEngine<String, Long, String>.send(vararg fixes: GeofenceFix<Long>) =
        onLocationBatch(owner.packageName, fixes.toList(), fixes.maxOf { it.elapsedMs }, env)

    private val GeofenceStepOutcome<String, Long, String>.interval
        get() = desiredSamplers.getValue(owner.packageName).plan.intervalMs

    @Test
    fun earlyProbeOnlySchedulesMeasurementsAndExpiresWithoutAResult() {
        val engine = engine()
        val step = engine.send(fix(0, -380.0), fix(10_000, -180.0))
        assertTrue(step.deliveries.isEmpty())
        assertEquals(8_000L, step.interval)
        assertEquals(GeofenceProbeReason.APPROACH, step.probeRequests.single().reason)
        assertEquals(15_000L, step.probeRequests.single().targetElapsedMs)
        val deadline = requireNotNull(step.nextDeadlineElapsedMs)
        assertEquals(25_000L, deadline)
        val timeout = engine.onDeadline(deadline, env)
        assertEquals(10_000L, timeout.interval)
        assertNull(timeout.nextDeadlineElapsedMs)
        assertTrue(timeout.probeRequests.isEmpty())
        assertTrue(timeout.deliveries.isEmpty())
    }

    @Test
    fun turnAwayCancelsFastSamplingAndCooldownAlsoAppliesToAmbiguity() {
        val engine = engine()
        assertEquals(1, engine.send(fix(0, -380.0), fix(10_000, -180.0)).probeRequests.size)
        val away = engine.send(fix(15_000, -280.0))
        assertEquals(10_000L, away.interval)
        assertTrue(away.deliveries.isEmpty())
        assertTrue(engine.send(fix(20_000, -180.0)).probeRequests.isEmpty())
        assertTrue(engine.send(fix(25_000, -105.0)).probeRequests.isEmpty())
        val actual = engine.send(fix(28_000, -50.0, accuracy = 8f))
        assertEquals(listOf(1), actual.deliveries.map { it.transitionType })
        assertEquals(28_000L, actual.deliveries.single().triggeringLocation)
    }

    @Test
    fun ignoresTangentsDriftImplausibleSpeedsAndOldOrUnavailableHistory() {
        for ((first, second) in listOf(
            fix(0, -380.0, 105.0) to fix(10_000, -180.0, 105.0),
            fix(0, -380.0, 90.0) to fix(10_000, -180.0, 90.0),
            fix(0, -230.0) to fix(10_000, -180.0),
            fix(0, -210.0) to fix(2_000, -180.0),
            fix(0, -1_180.0) to fix(10_000, -180.0),
            fix(0, -380.0, accuracy = 300f) to fix(10_000, -180.0),
            fix(0, -3_180.0) to fix(150_000, -180.0),
        )) {
            val step = engine().send(first, second)
            assertTrue(step.probeRequests.isEmpty())
            assertTrue(step.interval >= 10_000L)
        }
        val engine = engine()
        engine.send(fix(0, -380.0))
        engine.onLocationAvailabilityChanged(owner.packageName, false, 1_000L, env)
        assertTrue(engine.send(fix(10_000, -180.0)).probeRequests.isEmpty())
    }

    @Test
    fun onlyFreshLatestFixCanStartApproach() {
        val engine = engine()
        val batch = listOf(fix(10_000, -180.0), fix(0, -380.0))
        val stale = engine.onLocationBatch(owner.packageName, batch, 16_000, env)
        assertTrue(stale.probeRequests.isEmpty())
        assertTrue(engine.onLocationBatch(owner.packageName, batch, 16_001, env).probeRequests.isEmpty())
        val passed = engine().send(fix(10_000, -180.0), fix(20_000, 140.0), fix(0, -380.0))
        assertTrue(passed.probeRequests.isEmpty())
        assertTrue(passed.deliveries.isEmpty())
    }

    @Test
    fun eastboundAcrossDateLineAndNorthboundHaveSameTiming() {
        fun westOfDateLine(t: Long, meters: Double) =
            fix(t, meters).let { it.copy(longitude = 180 + it.longitude) }
        val current = westOfDateLine(10_000, -180.0)
        val motion = requireNotNull(GeofenceMotion.between(westOfDateLine(0, -380.0), current))
        val east = motion.approach(current, fence.copy(longitude = -180.0), 10_000)
        val north = engine().send(fix(0, 0.0, -380.0), fix(10_000, 0.0, -180.0))
        assertEquals(north.probeRequests.single().targetElapsedMs, requireNotNull(east).probeTargetMs)
        assertEquals(north.interval, east.intervalMs)
    }

    // Run the real lifecycle. GPS acquisition and balanced observations run concurrently.
    // Stress runs add independent position errors and up to three seconds of scan delay.
    private fun drive(
        speed: Double, gpsAvailable: Boolean, offset: Int, north: Double = 0.0, noisy: Boolean = false,
    ): List<Int> {
        val engine = engine()
        val center = (if (speed < 2) 300_000L else 175_000L) + (offset % 100) * 100L
        val seed = Random(0x2949abdef123L * (offset + 1))
        val errors = Random(seed.nextLong())
        val delays = Random(seed.nextLong())
        val gpsErrors = Random(seed.nextLong())
        val events = mutableListOf<Int>()
        var networkAt = 0L
        var gpsAt = Long.MAX_VALUE
        var probes = 0
        while (minOf(networkAt, gpsAt) <= center + 180_000L) {
            val now = minOf(networkAt, gpsAt)
            val gps = now == gpsAt
            if (gps) gpsAt = Long.MAX_VALUE
            val accuracy = if (gps) 8f else 20f
            val random = if (gps) gpsErrors else errors
            fun error() = if (noisy) random.nextGaussian() * accuracy / 2 else 0.0
            val east = (now - center) * speed / 1000 + error()
            val result = engine.send(fix(now, east, north + error(), accuracy))
            events += result.deliveries.map { it.transitionType }
            for (probe in result.probeRequests) {
                probes++
                if (gpsAvailable) gpsAt = maxOf(now + 2_000L, probe.targetElapsedMs ?: now)
            }
            if (now == networkAt) networkAt = now + result.interval + if (noisy) delays.nextInt(3001) else 0
        }
        assertTrue(probes <= 1)
        return events
    }

    @Test
    fun crossingAtDifferentOffsetsWithinTheNetworkInterval() {
        for (speed in listOf(1.4, 10.0, 20.0, 30.0)) for (gpsAvailable in listOf(true, false)) {
            for (offset in 0 until 100) {
                assertEquals("speed=$speed GPS=$gpsAvailable offset=$offset", listOf(1, 2),
                    drive(speed, gpsAvailable, offset))
            }
        }
    }

    @Test
    fun noisyDriveThroughAndParallelNearMissWithGpsTimeout() {
        // Regression ceilings for these deterministic tracks, not field reliability estimates.
        for (speed in listOf(20.0, 30.0)) {
            val misses = (0 until 1000).count { 1 !in drive(speed, false, it, noisy = true) }
            val falseEntries = (0 until 1000).count { 1 in drive(speed, false, it, north = 105.0, noisy = true) }
            assertTrue("speed=$speed misses=$misses", misses <= 60)
            assertTrue("speed=$speed false entries=$falseEntries", falseEntries <= 30)
        }
    }
}
