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
    fun coldStartGetsABearingBeforeTravellingTheWholeDistance() {
        val engine = engine()
        val first = engine.send(fix(0, -1903.0))
        assertTrue(first.interval in 10_000L..35_000L)
        val stationary = engine.send(fix(first.interval, -1903.0))
        assertEquals(65_000L, stationary.interval)
        assertTrue(stationary.probeRequests.isEmpty())
    }

    @Test
    fun firstMotorwayCrossingWithScanDelayAndNoProbeResponse() {
        val engine = GeofenceLifecycleEngine<String, Long, String>()
        engine.add(owner, "pi", listOf(fence.copy(notificationResponsiveness = 0) to "store"), 3, 0, env)
        val delays = Random(5001)
        val events = mutableListOf<Int>()
        var now = 0L
        // At 30 m/s the old first interval of 65 s plus 2891 ms skipped both edges.
        while (now <= 126_000L) {
            val step = engine.send(fix(now, (now - 63_436L) * 0.03))
            events += step.deliveries.map { it.transitionType }
            now += step.interval + delays.nextInt(3001)
        }
        assertEquals(listOf(2, 1, 2), events)
    }

    private fun dwellEngine() = GeofenceLifecycleEngine<String, Long, String>().apply {
        val dwell = fence.copy(radius = 200f, transitionTypes = 7, loiteringDelay = 10_000)
        check(add(owner, "pi", listOf(dwell to "store"), 5, 0, env) is GeofenceAddResult.Accepted)
    }

    @Test
    fun fastPassAcrossNestedFencesUsesOneHertzFixesWithoutProbeResults() {
        for (speed in listOf(20.0, 30.0)) for (phase in 0 until 50) {
            val engine = GeofenceLifecycleEngine<String, Long, String>()
            val fences = listOf(50, 100, 200, 500).map { radius ->
                val id = "r$radius"
                fence.copy(requestId = id, radius = radius.toFloat(), transitionTypes = 7,
                    notificationResponsiveness = 5_000, loiteringDelay = 10_000) to id
            }
            engine.add(owner, "pi", fences, 0, 0, env)
            val events = mutableListOf<GeofenceDelivery<String, Long, String>>()
            var nextAllowed = 0L
            val start = 15_000L + phase * 100L
            for (now in 0L..100_000L step 1_000L) {
                if (now < nextAllowed) continue
                val position = -650.0 + (now - start).coerceAtLeast(0) * speed / 1000
                // No probe responses. Deliver only fixes admitted by the real sampler.
                val step = engine.send(fix(now, position, accuracy = 5f))
                events += step.deliveries
                nextAllowed = now + step.desiredSamplers.getValue(owner.packageName).minUpdateIntervalMs
            }
            val context = "speed=$speed phase=$phase"
            val visit = events.filter { "r200" in it.fences }
            assertEquals(context, listOf(1, 4, 2), visit.map { it.transitionType })
            assertTrue(context, visit[1].triggeringLocation - visit[0].triggeringLocation >= 10_000)
            assertFalse(context, events.any { it.transitionType == 4 && ("r100" in it.fences || "r50" in it.fences) })
        }
    }

    @Test
    fun fastDwellUsesPassiveFixesAndOnlyConfirmsAfterTheFullDelay() {
        val engine = dwellEngine()
        val approach = engine.send(fix(0, -650.0), fix(10_000, -350.0))
        assertTrue(approach.desiredSamplers.getValue(owner.packageName).minUpdateIntervalMs <= 1_000)
        val enter = engine.send(fix(16_000, -170.0))
        assertEquals(listOf(1), enter.deliveries.map { it.transitionType })
        val wake = requireNotNull(enter.nextDeadlineElapsedMs)
        assertTrue(wake in 16_001L until 26_000L)
        val early = engine.onDeadline(wake, env)
        assertEquals(GeofenceProbeReason.DWELL_CONFIRMATION, early.probeRequests.single().reason)
        assertEquals(26_000L, early.probeRequests.single().targetElapsedMs)
        assertTrue(early.deliveries.isEmpty())
        val before = engine.send(fix(25_999, 130.0))
        assertTrue(before.deliveries.isEmpty())
        assertTrue(requireNotNull(before.nextDeadlineElapsedMs) > 25_999)
        assertTrue(engine.onDeadline(26_000, env).deliveries.isEmpty())
        val confirmed = engine.send(fix(26_100, 133.0))
        assertEquals(listOf(4), confirmed.deliveries.map { it.transitionType })
        assertEquals(listOf(2), engine.send(fix(30_000, 250.0)).deliveries.map { it.transitionType })
    }

    @Test
    fun overlappingDwellsDoNotRepeatTheEarlyWakeOrKeepFastSamplingAfterLossOfLocation() {
        val engine = dwellEngine()
        val other = fence.copy(requestId = "other", radius = 200f, transitionTypes = 7, loiteringDelay = 11_000)
        engine.add(owner, "pi", listOf(other to "other"), 5, 0, env)
        engine.send(fix(0, -650.0), fix(10_000, -350.0), fix(16_000, -170.0))
        val first = engine.onDeadline(22_000, env)
        assertEquals(26_000L, first.probeRequests.single().targetElapsedMs)
        assertEquals(23_000L, first.nextDeadlineElapsedMs)
        val second = engine.onDeadline(23_000, env)
        assertEquals(27_000L, second.probeRequests.single().targetElapsedMs)
        assertEquals(26_000L, second.nextDeadlineElapsedMs)
        val lost = engine.onLocationAvailabilityChanged(owner.packageName, false, 23_500, env)
        assertEquals(5_000L, lost.desiredSamplers.getValue(owner.packageName).minUpdateIntervalMs)
        assertEquals(26_000L, lost.nextDeadlineElapsedMs)
    }

    @Test
    fun earlyExitDuringAcquisitionCancelsDwellAndMissingFixesNeverSynthesizeIt() {
        for (leave in listOf(true, false)) {
            val engine = dwellEngine()
            engine.send(fix(0, -650.0), fix(10_000, -350.0))
            val enter = engine.send(fix(16_000, -170.0))
            val early = engine.onDeadline(requireNotNull(enter.nextDeadlineElapsedMs), env)
            assertEquals(26_000L, early.probeRequests.single().targetElapsedMs)
            if (leave) assertEquals(listOf(2), engine.send(fix(25_999, 225.0)).deliveries.map { it.transitionType })
            val timeout = engine.onDeadline(45_000L, env)
            assertTrue(timeout.deliveries.isEmpty())
            assertEquals(leave, timeout.probeRequests.isEmpty())
            assertEquals(5_000L, timeout.desiredSamplers.getValue(owner.packageName).minUpdateIntervalMs)
            if (leave) assertFalse(engine.send(fix(46_000, -50.0)).deliveries.any { it.transitionType == 4 })
        }
    }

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
    fun anApproachProbeChargesOnlyTheFencesWithTheChosenTarget() {
        val engine = GeofenceLifecycleEngine<String, Long, String>()
        // A twin of the store at the same place, a kiosk 60m further along the road, and a fence off to the side.
        val kiosk = fence.copy(requestId = "kiosk", longitude = Math.toDegrees(60.0 / 6_371_000))
        val aside = fence.copy(requestId = "aside", latitude = Math.toDegrees(1_000.0 / 6_371_000))
        val fences = listOf(fence, fence.copy(requestId = "twin"), kiosk, aside)
        check(engine.add(owner, "pi", fences.map { it to it.requestId }, 5, 0, env) is GeofenceAddResult.Accepted)
        val probe = engine.send(fix(0, -380.0), fix(10_000, -180.0)).probeRequests.single()
        assertEquals(GeofenceProbeReason.APPROACH, probe.reason)
        assertEquals(15_000L, probe.targetElapsedMs)
        // The kiosk's own, later target was not chosen, so it keeps its budget for a probe of its own.
        assertEquals(setOf("store", "twin"), requireNotNull(probe.charge).previous.keys)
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
