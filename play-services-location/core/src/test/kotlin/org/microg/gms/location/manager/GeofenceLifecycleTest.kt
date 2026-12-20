/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Geofence
import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofenceLifecycleTest {

    private data class TestLocation(
        val id: String,
        val latitude: Double,
        val longitude: Double,
        val accuracy: Float,
        val elapsedMs: Long,
        val hasAccuracy: Boolean = true,
    )

    private class FakeWakeLock : WakeLockAdapter {
        var held = false
            private set
        var acquireCount = 0
            private set
        var releaseCount = 0
            private set
        var lastTimeoutMs: Long = 0L
            private set

        override fun acquire(timeoutMs: Long) {
            acquireCount++
            lastTimeoutMs = timeoutMs
            held = true
        }

        override fun release() {
            assertTrue("WakeLock released while not held", held)
            releaseCount++
            held = false
        }
    }

    private class FakeEnvironment : GeofenceEnvironment {
        override var ownAvailable: Boolean = true
        val accessByOwner = mutableMapOf<GeofenceOwner, GeofenceOwnerAccess>()

        override fun ownerAccess(owner: GeofenceOwner): GeofenceOwnerAccess =
            accessByOwner[owner] ?: GeofenceOwnerAccess.ALLOWED
    }

    private class Harness {
        var nowMs: Long = 10_000L
        val env = FakeEnvironment()
        val wakeLock = FakeWakeLock()
        val wakeGate = WakeLeaseGate(wakeLock)
        val engine = GeofenceLifecycleEngine<String, TestLocation, String>()

        var scheduledDeadlineMs: Long? = null
        var activeSamplers: Map<String, GeofenceSamplerRequest> = emptyMap()
        val deliveries = mutableListOf<GeofenceDelivery<String, TestLocation, String>>()
        val probes = mutableListOf<GeofenceProbeRequest>()
        val removedHistory = mutableListOf<Pair<String, String>>()
        val savedHistory = mutableListOf<GeofenceRecord<String, String>>()
        var holdingService = false

        fun apply(outcome: GeofenceStepOutcome<String, TestLocation, String>): GeofenceStepOutcome<String, TestLocation, String> {
            deliveries += outcome.deliveries
            probes += outcome.probeRequests
            removedHistory += outcome.removedKeys
            savedHistory += outcome.saved
            activeSamplers = outcome.desiredSamplers
            scheduledDeadlineMs = outcome.nextDeadlineElapsedMs
            holdingService = outcome.hasEntries
            return outcome
        }

        fun addFence(
            owner: GeofenceOwner = OWNER_A,
            destination: String = "pi-a",
            spec: GeofenceSpec,
            initialTrigger: Int = INITIAL_ENTER_DWELL,
        ): GeofenceAddResult<String, TestLocation, String> {
            val result = engine.add(owner, destination, listOf(spec to spec.requestId), initialTrigger, nowMs, env)
            when (result) {
                is GeofenceAddResult.Accepted -> apply(result.outcome)
                is GeofenceAddResult.Rejected -> result.outcome?.let { apply(it) }
            }
            return result
        }

        fun addFences(
            owner: GeofenceOwner = OWNER_A,
            destination: String = "pi-a",
            specs: List<GeofenceSpec>,
            initialTrigger: Int = INITIAL_ENTER_DWELL,
        ): GeofenceAddResult<String, TestLocation, String> {
            val result = engine.add(owner, destination, specs.map { it to it.requestId }, initialTrigger, nowMs, env)
            when (result) {
                is GeofenceAddResult.Accepted -> apply(result.outcome)
                is GeofenceAddResult.Rejected -> result.outcome?.let { apply(it) }
            }
            return result
        }

        fun removeByIds(owner: GeofenceOwner = OWNER_A, vararg ids: String) =
            apply(engine.remove(owner, ids.toSet(), null, nowMs, env))

        fun removeByDestination(owner: GeofenceOwner = OWNER_A, destination: String) =
            apply(engine.remove(owner, emptySet(), destination, nowMs, env))

        fun removeAll(owner: GeofenceOwner = OWNER_A) =
            apply(engine.removeAll(owner, nowMs, env))

        fun sendFix(
            ownerPackage: String = OWNER_A.packageName,
            latitude: Double,
            longitude: Double,
            accuracy: Float = 5f,
            elapsedMs: Long = nowMs,
            id: String = "fix-$elapsedMs",
            hasAccuracy: Boolean = true,
        ): GeofenceStepOutcome<String, TestLocation, String> {
            val loc = TestLocation(id, latitude, longitude, accuracy, elapsedMs, hasAccuracy)
            val fix = GeofenceFix(latitude, longitude, accuracy, hasAccuracy, elapsedMs, loc)
            return apply(engine.onLocationBatch(ownerPackage, listOf(fix), nowMs, env))
        }

        fun sendBatch(
            ownerPackage: String = OWNER_A.packageName,
            locations: List<TestLocation>,
        ): GeofenceStepOutcome<String, TestLocation, String> {
            val fixes = locations.map { loc ->
                GeofenceFix(loc.latitude, loc.longitude, loc.accuracy, loc.hasAccuracy, loc.elapsedMs, loc)
            }
            return apply(engine.onLocationBatch(ownerPackage, fixes, nowMs, env))
        }

        fun fireDeadline(): GeofenceStepOutcome<String, TestLocation, String> {
            val target = requireNotNull(scheduledDeadlineMs) { "No deadline scheduled" }
            if (target > nowMs) nowMs = target
            val outcome = apply(engine.onDeadline(nowMs, env))
            val next = outcome.nextDeadlineElapsedMs
            assertTrue(
                "onDeadline($nowMs) must not return a non-advancing deadline (got $next)",
                next == null || next > nowMs,
            )
            return outcome
        }

        fun notifyEnvironmentChanged(): GeofenceStepOutcome<String, TestLocation, String> =
            apply(engine.onEnvironmentChanged(nowMs, env))

        fun cancelSampler(ownerPackage: String = OWNER_A.packageName): GeofenceStepOutcome<String, TestLocation, String> =
            apply(engine.onSamplerCancelled(ownerPackage, nowMs, env))
    }

    // region CYC-4881: Preserve state on unchanged re-registration

    @Test
    fun unchangedReRegistrationWhileInsidePreservesStateAndDwellTimeline() {
        val h = Harness()
        val initialSpec = fenceSpec(
            id = "home",
            lat = HOME_LAT,
            lon = HOME_LON,
            radius = 100f,
            loiteringDelay = 30_000,
            responsiveness = 60_000,
            expirationTime = h.nowMs + 120_000L,
        )
        assertTrue(h.addFence(spec = initialSpec) is GeofenceAddResult.Accepted)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 5f)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertEquals(41_000L, h.scheduledDeadlineMs)

        // Refresh the same fence while inside (extending expiry and tightening responsiveness).
        h.nowMs = 25_000L
        val refreshedSpec = initialSpec.copy(
            notificationResponsiveness = 10_000,
            expirationTime = h.nowMs + 300_000L,
        )
        assertTrue(h.addFence(spec = refreshedSpec) is GeofenceAddResult.Accepted)

        // Subsequent inside fix before original dwell deadline must NOT re-fire ENTER or reset enteredAt.
        h.nowMs = 30_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 5f)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertEquals(11_000L, h.engine.getRecord(OWNER_A.packageName, "home")?.state?.enteredAt)
        assertEquals(41_000L, h.scheduledDeadlineMs)

        // Fresh post-deadline fix confirms dwell on the ORIGINAL 11_000 + 30_000 = 41_000 timeline!
        h.nowMs = 41_500L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 5f)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun unchangedReRegistrationAfterDwellDoesNotDuplicateEnterOrDwell() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 10_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        h.nowMs = 22_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })

        // Refresh unchanged fence while already dwelled.
        h.nowMs = 30_000L
        h.addFence(spec = spec.copy(expirationTime = h.nowMs + 600_000L))
        h.nowMs = 35_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun unchangedReRegistrationWhileOutsideAvoidsDuplicateInitialExitAndDeliversRealEntry() {
        val h = Harness()
        val spec = fenceSpec(id = "office", loiteringDelay = 15_000)
        h.addFence(spec = spec, initialTrigger = INITIAL_ALL)

        h.nowMs = 11_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(EXIT), h.deliveries.map { it.transitionType })

        // Refresh unchanged registration while outside -> no duplicate initial EXIT.
        h.nowMs = 15_000L
        h.addFence(spec = spec.copy(expirationTime = h.nowMs + 300_000L), initialTrigger = INITIAL_ALL)
        h.nowMs = 20_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(EXIT), h.deliveries.map { it.transitionType })

        // Real entry emits ENTER once.
        h.nowMs = 25_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(EXIT, ENTER), h.deliveries.map { it.transitionType })
    }

    @Test
    fun changedLocationReplacementResetsStateAndEvaluatesNewPlace() {
        val h = Harness()
        val placeA = fenceSpec(id = "target", lat = HOME_LAT, lon = HOME_LON, radius = 100f, loiteringDelay = 30_000)
        h.addFence(spec = placeA)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Replace same requestId with a DIFFERENT place (FAR_LAT) where the user currently is after moving.
        h.nowMs = 20_000L
        val placeB = placeA.copy(latitude = FAR_LAT)
        h.addFence(spec = placeB)
        assertNull(h.engine.getRecord(OWNER_A.packageName, "target")?.state?.inside)

        // Fresh fix at placeB triggers initial ENTER for the new place (not treated as previous placeA).
        h.nowMs = 25_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, ENTER), h.deliveries.map { it.transitionType })
        assertEquals(25_000L, h.engine.getRecord(OWNER_A.packageName, "target")?.state?.enteredAt)
    }

    @Test
    fun removalFollowedByReAddResetsStateAndDeliversInitialEvent() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Explicit removal deletes state completely.
        h.nowMs = 15_000L
        h.removeByIds(OWNER_A, "home")
        assertFalse(h.engine.hasEntries())
        assertFalse(h.holdingService)
        assertNull(h.scheduledDeadlineMs)

        // Re-adding the exact same fence starts fresh and emits initial ENTER again.
        h.nowMs = 20_000L
        h.addFence(spec = spec)
        h.nowMs = 21_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, ENTER), h.deliveries.map { it.transitionType })
    }

    @Test
    fun exitFollowedByReEntryDeliversExactlyOneReEnterAndRearmsDwell() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 20_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        h.nowMs = 31_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })

        // Real exit.
        h.nowMs = 40_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL, EXIT), h.deliveries.map { it.transitionType })

        // Real re-entry emits exactly one ENTER and re-arms dwell for 50_000 + 20_000 = 70_000.
        h.nowMs = 50_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL, EXIT, ENTER), h.deliveries.map { it.transitionType })
        assertEquals(70_000L, h.scheduledDeadlineMs)

        // Refresh while re-entered must not emit a second ENTER.
        h.nowMs = 55_000L
        h.addFence(spec = spec)
        h.nowMs = 60_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL, EXIT, ENTER), h.deliveries.map { it.transitionType })

        // Confirm dwell after re-entry deadline.
        h.nowMs = 71_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL, EXIT, ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun reAddingAfterExpiryStartsFresh() {
        val h = Harness()
        val expiring = fenceSpec(id = "temp", expirationTime = 20_000L, loiteringDelay = 30_000)
        h.addFence(spec = expiring)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Advance past expiration without firing alarm first; add() prunes expired entry before replacement.
        h.nowMs = 25_000L
        val renewed = expiring.copy(expirationTime = 100_000L)
        h.addFence(spec = renewed)
        assertNull(h.engine.getRecord(OWNER_A.packageName, "temp")?.state?.inside)

        h.nowMs = 26_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, ENTER), h.deliveries.map { it.transitionType })
    }

    // endregion

    // region CYC-4882: Positive dwell confirmation, stale fixes & chronological batches

    @Test
    fun positiveDwellDoesNotFireOnGapWithoutFreshFixAndRequestsProbe() {
        val h = Harness()
        val spec = fenceSpec(id = "dwell-gap", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertEquals(41_000L, h.scheduledDeadlineMs)

        // No location fix arrives during the entire 30s dwell window!
        // Deadline wakes at 41_000 -> MUST request dwell confirmation probe, MUST NOT emit DWELL.
        val wake1 = h.fireDeadline()
        assertEquals(41_000L, h.nowMs)
        assertTrue(wake1.deliveries.isEmpty())
        assertEquals(
            listOf(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.DWELL_CONFIRMATION)),
            wake1.probeRequests,
        )
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        // Bounded retry backoff: first retry at +15s = 56_000.
        assertEquals(56_000L, h.scheduledDeadlineMs)

        // Still no fix at 56_000 -> second probe, backs off to +30s = 86_000, still no false DWELL.
        val wake2 = h.fireDeadline()
        assertEquals(56_000L, h.nowMs)
        assertTrue(wake2.deliveries.isEmpty())
        assertEquals(1, wake2.probeRequests.size)
        assertEquals(86_000L, h.scheduledDeadlineMs)
    }

    @Test
    fun positiveDwellConfirmsOnceOnFreshOrderedPostDeadlineFix() {
        val h = Harness()
        val spec = fenceSpec(id = "dwell-ok", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, id = "enter-fix")
        h.fireDeadline() // 41_000: requests probe, no dwell yet.
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Fresh confident post-deadline fix at 42_000 confirms DWELL with the fresh fix as triggering location.
        h.nowMs = 42_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, id = "dwell-fix")
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
        assertEquals("dwell-fix", h.deliveries.last().triggeringLocation.id)
        // Permanent fence with completed dwell -> no periodic ticker or alarm scheduled!
        assertNull(h.scheduledDeadlineMs)

        // Further inside fixes do not duplicate DWELL.
        h.nowMs = 60_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, id = "later-fix")
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun positiveDwellRejectsStalePreDeadlineTooOldFutureAndOutOfOrderFixes() {
        val h = Harness()
        val spec = fenceSpec(id = "dwell-stale", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 10_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertEquals(40_000L, h.scheduledDeadlineMs)

        // Clock is past dwell deadline (45_000), but fix timestamp (35_000) is BEFORE dwell deadline (40_000).
        h.nowMs = 45_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 35_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Duplicate timestamp (35_000) and out-of-order older timestamp (30_000) are rejected.
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, elapsedMs = 35_000L)
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, elapsedMs = 30_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertEquals(true, h.engine.getRecord(OWNER_A.packageName, "dwell-stale")?.state?.inside)

        // Future-dated fix (elapsedMs > nowMs) is rejected.
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 50_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Too-old fix (> 120_000ms old) even with elapsedMs >= 40_000 is rejected.
        h.nowMs = 200_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 45_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Finally a fresh, ordered, post-deadline fix confirms DWELL once.
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 199_000L, id = "fresh-confirm")
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
        assertEquals("fresh-confirm", h.deliveries.last().triggeringLocation.id)
    }

    @Test
    fun positiveDwellDoesNotConfirmOnAmbiguousFixAndAvoidsAlarmSpin() {
        val h = Harness()
        val spec = fenceSpec(id = "dwell-ambig", radius = 100f, loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 5f)
        h.fireDeadline() // 40_000 -> probe 1, next retry 55_000.
        assertEquals(55_000L, h.scheduledDeadlineMs)

        // Ambiguous post-deadline fix: ~90m away with 30m accuracy straddles the 100m radius.
        h.nowMs = 42_000L
        h.sendFix(latitude = BOUNDARY_90M_LAT, longitude = HOME_LON, accuracy = 30f)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        // Must preserve backoff (55_000) instead of resetting to immediate spin!
        assertEquals(55_000L, h.scheduledDeadlineMs)

        // Confident post-deadline inside fix resolves dwell cleanly.
        h.nowMs = 44_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 5f)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
        assertNull(h.scheduledDeadlineMs)
    }

    @Test
    fun exitBeforePositiveDwellDeadlineCancelsDwellAndClearsAlarm() {
        val h = Harness()
        val spec = fenceSpec(id = "dwell-exit", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(40_000L, h.scheduledDeadlineMs)

        // Exit at 25_000 cancels pending dwell and removes the dwell deadline.
        h.nowMs = 25_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, EXIT), h.deliveries.map { it.transitionType })
        assertNull(h.scheduledDeadlineMs)
    }

    @Test
    fun chronologicalBatchProcessingOrdersUnsortedFixesAndPreventsFalseDwell() {
        val h = Harness()
        val spec = fenceSpec(id = "batch-fence", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 10_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Deliver an UNSORTED batch: newer inside fix (42s) listed before older outside fix (25s).
        // Chronological order MUST process 25s EXIT first, then 42s ENTER (re-arming dwell to 72s),
        // rather than taking lastLocation or firing a false DWELL!
        h.nowMs = 43_000L
        h.sendBatch(
            locations = listOf(
                TestLocation("reenter-42s", HOME_LAT, HOME_LON, 5f, 42_000L),
                TestLocation("exit-25s", FAR_LAT, HOME_LON, 5f, 25_000L),
            ),
        )
        assertEquals(listOf(ENTER, EXIT, ENTER), h.deliveries.map { it.transitionType })
        assertEquals("exit-25s", h.deliveries[1].triggeringLocation.id)
        assertEquals("reenter-42s", h.deliveries[2].triggeringLocation.id)
        assertEquals(42_000L, h.engine.getRecord(OWNER_A.packageName, "batch-fence")?.state?.enteredAt)
        assertEquals(72_000L, h.scheduledDeadlineMs)
    }

    @Test
    fun chronologicalBatchProducesOrderedDeliveriesWithPerFixTriggeringLocation() {
        val h = Harness()
        val spec = fenceSpec(id = "batch-dwell-exit", loiteringDelay = 20_000)
        h.addFence(spec = spec)

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, elapsedMs = 10_000L)

        // Batch crosses dwell at 31s then exits at 35s.
        h.nowMs = 36_000L
        h.sendBatch(
            locations = listOf(
                TestLocation("exit-35s", FAR_LAT, HOME_LON, 5f, 35_000L),
                TestLocation("dwell-31s", HOME_LAT, HOME_LON, 5f, 31_000L),
            ),
        )
        assertEquals(listOf(ENTER, DWELL, EXIT), h.deliveries.map { it.transitionType })
        assertEquals("dwell-31s", h.deliveries[1].triggeringLocation.id)
        assertEquals("exit-35s", h.deliveries[2].triggeringLocation.id)
    }

    @Test
    fun zeroDwellStillEmitsEnterAndDwellImmediatelyOnEnteringFix() {
        val h = Harness()
        val spec = fenceSpec(id = "zero-dwell", loiteringDelay = 0)
        h.addFence(spec = spec, initialTrigger = INITIAL_ENTER_DWELL)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
        assertNull(h.scheduledDeadlineMs)
    }

    // endregion

    // region CYC-4884: Temporary unavailability, permission withdrawal & recovery

    @Test
    fun temporaryGlobalUnavailabilityPreservesRegistrationsAndRecoversWithoutDuplicateInitial() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertTrue(OWNER_A.packageName in h.activeSamplers)

        // System location toggled off (temporary unavailability).
        h.nowMs = 20_000L
        h.env.ownAvailable = false
        h.notifyEnvironmentChanged()

        // Registration MUST survive; sampler is unbound; service remains held; recovery deadline scheduled.
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "home"))
        assertTrue(h.activeSamplers.isEmpty())
        assertTrue(h.holdingService)
        assertEquals(35_000L, h.scheduledDeadlineMs)

        // Any fix arriving while unavailable is dropped without delivery or destroying entry.
        h.nowMs = 45_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "home"))

        // System location toggled back ON at 50_000 -> sampler re-binds, RECOVERY probe requested.
        h.nowMs = 50_000L
        h.env.ownAvailable = true
        val restored = h.notifyEnvironmentChanged()
        assertTrue(OWNER_A.packageName in h.activeSamplers)
        assertTrue(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.RECOVERY) in restored.probeRequests)

        // Fresh post-restoration inside fix confirms pending dwell WITHOUT duplicating initial ENTER!
        h.nowMs = 51_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun appOpDenialStopsSamplingBlocksDeliveryAndReEvaluatesOnRestoration() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 10_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        h.nowMs = 22_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })

        // Temporarily deny AppOps for OWNER_A.
        h.nowMs = 30_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.notifyEnvironmentChanged()

        // Sampler unbound immediately, registration preserved, new add() rejected with permission error.
        assertFalse(OWNER_A.packageName in h.activeSamplers)
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "home"))
        val rejected = h.addFence(spec = fenceSpec(id = "second"))
        assertTrue(rejected is GeofenceAddResult.Rejected)
        assertEquals(
            GeofenceAddError.INSUFFICIENT_LOCATION_PERMISSION,
            (rejected as GeofenceAddResult.Rejected).error,
        )

        // Stray fix while AppOps denies location must deliver NOTHING (not even EXIT).
        h.nowMs = 35_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })

        // Restore AppOps at 45_000 (picked up via recovery deadline!).
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.ALLOWED
        val recovered = h.fireDeadline()
        assertEquals(45_000L, h.nowMs)
        assertTrue(OWNER_A.packageName in h.activeSamplers)
        assertTrue(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.RECOVERY) in recovered.probeRequests)

        // Fresh post-restoration fix still inside -> NO duplicate initial ENTER, NO duplicate DWELL!
        h.nowMs = 46_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun appOpRestorationAfterMovementEmitsGenuineExitNotDuplicateInitial() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Block AppOps while inside; user leaves during the blocked period.
        h.nowMs = 15_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.notifyEnvironmentChanged()

        // Restore AppOps at 50_000; fresh fix is now OUTSIDE -> emits genuine EXIT, no false DWELL!
        h.nowMs = 50_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.ALLOWED
        h.notifyEnvironmentChanged()

        h.nowMs = 51_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, EXIT), h.deliveries.map { it.transitionType })
    }

    @Test
    fun appOpRestorationRejectsStalePreRestorationFix() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)

        h.nowMs = 20_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.notifyEnvironmentChanged()

        // Restore at 50_000.
        h.nowMs = 50_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.ALLOWED
        h.notifyEnvironmentChanged()

        // Pre-restoration fix (elapsedMs = 45_000 < 50_000) must be ignored!
        h.nowMs = 51_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, elapsedMs = 45_000L)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Post-restoration fix (elapsedMs = 51_000 >= 50_000) is evaluated cleanly!
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, elapsedMs = 51_000L)
        assertEquals(listOf(ENTER, EXIT), h.deliveries.map { it.transitionType })
    }

    @Test
    fun transientSamplerCancellationDoesNotDestroyRegistrationsAndRecoversWithBackoff() {
        val h = Harness()
        val spec = fenceSpec(id = "home", loiteringDelay = 30_000)
        h.addFence(spec = spec)

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // LocationRequestManager cancels our sampler transiently while owner is still permitted.
        h.nowMs = 15_000L
        h.cancelSampler(OWNER_A.packageName)

        // Entry MUST NOT be destroyed! Sampler pauses for 5s backoff to avoid spin loops.
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "home"))
        assertFalse(OWNER_A.packageName in h.activeSamplers)
        assertEquals(20_000L, h.scheduledDeadlineMs)

        // Backoff deadline fires at 20_000 -> sampler re-binds!
        h.fireDeadline()
        assertEquals(20_000L, h.nowMs)
        assertTrue(OWNER_A.packageName in h.activeSamplers)

        // A second immediate cancellation backs off to +15s = 35_000.
        h.cancelSampler(OWNER_A.packageName)
        assertFalse(OWNER_A.packageName in h.activeSamplers)
        assertEquals(35_000L, h.scheduledDeadlineMs)

        // Recovers at 35_000 and delivers subsequent EXIT cleanly.
        h.fireDeadline()
        assertTrue(OWNER_A.packageName in h.activeSamplers)
        h.nowMs = 36_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, EXIT), h.deliveries.map { it.transitionType })
    }

    @Test
    fun uninstalledOwnerPendingIntentCancellationAndExpiryStillRemovePermanently() {
        val h = Harness()
        val fence1 = fenceSpec(id = "f1", expirationTime = 25_000L)
        val fence2 = fenceSpec(id = "f2", expirationTime = Geofence.NEVER_EXPIRE)
        val fenceB = fenceSpec(id = "fb", expirationTime = Geofence.NEVER_EXPIRE)
        h.addFence(owner = OWNER_A, destination = "pi-1", spec = fence1)
        h.addFence(owner = OWNER_A, destination = "pi-2", spec = fence2)
        h.addFence(owner = OWNER_B, destination = "pi-b", spec = fenceB)

        // Block OWNER_A: expiry at 25_000 MUST STILL remove f1 while f2 stays preserved!
        h.nowMs = 15_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.notifyEnvironmentChanged()
        assertEquals(25_000L, h.scheduledDeadlineMs)

        h.fireDeadline() // 25_000
        assertNull(h.engine.getRecord(OWNER_A.packageName, "f1"))
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "f2"))
        assertTrue((OWNER_A.packageName to "f1") in h.removedHistory)

        // PendingIntent.CanceledException for pi-2 removes only f2, leaving OWNER_B intact.
        h.apply(h.engine.onDestinationCanceled("pi-2", h.nowMs, h.env))
        assertNull(h.engine.getRecord(OWNER_A.packageName, "f2"))
        assertNotNull(h.engine.getRecord(OWNER_B.packageName, "fb"))

        // Uninstalling OWNER_B permanently removes fb.
        h.env.accessByOwner[OWNER_B] = GeofenceOwnerAccess.REMOVED
        h.notifyEnvironmentChanged()
        assertFalse(h.engine.hasEntries())
        assertFalse(h.holdingService)
        assertNull(h.scheduledDeadlineMs)
    }

    @Test
    fun cacheRestorePreservesBlockedEntriesAndDiscardsExpiredOrUninstalled() {
        val h = Harness()
        h.nowMs = 50_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.env.accessByOwner[OWNER_B] = GeofenceOwnerAccess.REMOVED

        val blockedActive = GeofenceRecord(
            owner = OWNER_A,
            destination = "pi-a",
            spec = fenceSpec(id = "active", expirationTime = 200_000L),
            initialTrigger = INITIAL_ENTER_DWELL,
            payload = "active",
            state = GeofenceState(inside = true, enteredAt = 10_000L, dwelled = false, dwellArmed = true),
        )
        val expired = GeofenceRecord(
            owner = OWNER_A,
            destination = "pi-a",
            spec = fenceSpec(id = "expired", expirationTime = 40_000L),
            initialTrigger = INITIAL_ENTER_DWELL,
            payload = "expired",
        )
        val uninstalled = GeofenceRecord(
            owner = OWNER_B,
            destination = "pi-b",
            spec = fenceSpec(id = "gone", expirationTime = Geofence.NEVER_EXPIRE),
            initialTrigger = INITIAL_ENTER_DWELL,
            payload = "gone",
        )

        assertTrue(h.engine.restoreEntry(blockedActive, h.nowMs, h.env))
        assertFalse(h.engine.restoreEntry(expired, h.nowMs, h.env))
        assertFalse(h.engine.restoreEntry(uninstalled, h.nowMs, h.env))

        h.apply(h.engine.reconcile(h.nowMs, h.env))
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "active"))
        assertTrue(h.activeSamplers.isEmpty()) // Blocked -> not sampling yet.
        assertEquals(65_000L, h.scheduledDeadlineMs) // Recovery scheduled.

        // Restore permission -> recovers persisted state without duplicate initial ENTER.
        h.nowMs = 60_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.ALLOWED
        h.notifyEnvironmentChanged()
        assertTrue(OWNER_A.packageName in h.activeSamplers)

        h.nowMs = 61_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(DWELL), h.deliveries.map { it.transitionType })
    }

    // endregion

    // region CYC-4049: Earliest deadlines, passive 5s floor, and bounded wake locks

    @Test
    fun earliestDeadlineSchedulingHasNoPeriodicIdleTickerAndTracksMinimumDeadline() {
        val h = Harness()
        val permanent = fenceSpec(
            id = "perm",
            transitionTypes = ENTER or EXIT,
            expirationTime = Geofence.NEVER_EXPIRE,
        )
        h.addFence(spec = permanent)

        // Steady-state permanent fence with no pending dwell -> ZERO periodic ticker alarms!
        assertNull(h.scheduledDeadlineMs)

        // Add a fence expiring at 120_000 -> deadline becomes 120_000.
        h.addFence(spec = fenceSpec(id = "exp-later", expirationTime = 120_000L, loiteringDelay = 30_000))
        assertEquals(120_000L, h.scheduledDeadlineMs)

        // Enter exp-later at 15_000 -> positive dwell at 45_000 is earlier than 120_000!
        h.nowMs = 15_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(45_000L, h.scheduledDeadlineMs)

        // Add an even earlier expiration at 30_000 -> deadline tightens immediately to 30_000!
        h.nowMs = 16_000L
        h.addFence(spec = fenceSpec(id = "exp-soon", expirationTime = 30_000L))
        assertEquals(30_000L, h.scheduledDeadlineMs)

        // Firing 30_000 expires exp-soon and advances deadline directly to 45_000!
        h.fireDeadline()
        assertNull(h.engine.getRecord(OWNER_A.packageName, "exp-soon"))
        assertEquals(45_000L, h.scheduledDeadlineMs)

        // Confirming dwell at 46_000 advances deadline directly to 120_000!
        h.nowMs = 46_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(120_000L, h.scheduledDeadlineMs)

        // Firing 120_000 expires exp-later -> only permanent fence left -> deadline returns to null!
        h.fireDeadline()
        assertNull(h.engine.getRecord(OWNER_A.packageName, "exp-later"))
        assertNull(h.scheduledDeadlineMs)
    }

    @Test
    fun passiveIntermediateUpdatesAllowedAtFiveSecondMinimum() {
        val h = Harness()
        val spec = fenceSpec(
            id = "far-fence",
            lat = HOME_LAT,
            lon = HOME_LON,
            radius = 100f,
            responsiveness = 60_000,
        )
        h.addFence(spec = spec)

        // Send a fix 5 km away so geofenceSamplingPlan selects BALANCED at 120s.
        h.nowMs = 12_000L
        h.sendFix(latitude = VERY_FAR_LAT, longitude = HOME_LON, accuracy = 15f)
        val sampler = requireNotNull(h.activeSamplers[OWNER_A.packageName])
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, sampler.plan.priority)
        assertEquals(120_000L, sampler.plan.intervalMs)
        assertEquals(GEOFENCE_PASSIVE_MIN_UPDATE_INTERVAL_MS, sampler.minUpdateIntervalMs)
    }

    @Test
    fun wakeLeaseGateHoldsContinuouslyAcrossOverlappingDeliveriesAndReleasesReliably() {
        val wakeLock = FakeWakeLock()
        val gate = WakeLeaseGate(wakeLock, defaultTimeoutMs = 10_000L)

        // Work lease acquired on location result.
        val workLease = gate.acquire(nowMs = 1_000L, timeoutMs = 10_000L)
        assertTrue(wakeLock.held)
        assertEquals(1, gate.activeCount())

        // Two PendingIntent deliveries acquire their own leases before work lease completes.
        val delivery1 = gate.acquire(nowMs = 1_100L, timeoutMs = 10_000L)
        val delivery2 = gate.acquire(nowMs = 1_150L, timeoutMs = 5_000L)
        // Shorter nested lease must NOT shorten the OS wake-lock timeout below delivery1's remaining expiry (9_950ms).
        assertEquals(9_950L, wakeLock.lastTimeoutMs)

        // Work completes; wake lock MUST remain held while PendingIntent sends are in flight.
        gate.release(workLease, nowMs = 1_200L)
        assertTrue(wakeLock.held)
        assertEquals(2, gate.activeCount())

        // delivery2 fails immediately with CanceledException -> releases its lease; delivery1 still holds wake.
        gate.release(delivery2, nowMs = 1_210L)
        assertTrue(wakeLock.held)
        assertEquals(1, gate.activeCount())

        // delivery1 finishes via onSendFinished -> wake lock releases immediately!
        gate.release(delivery1, nowMs = 1_500L)
        assertFalse(wakeLock.held)
        assertEquals(0, gate.activeCount())
        assertEquals(1, wakeLock.releaseCount)

        // Duplicate release calls are idempotent and never double-release.
        gate.release(delivery1, nowMs = 1_600L)
        gate.release(workLease, nowMs = 1_600L)
        assertFalse(wakeLock.held)
        assertEquals(1, wakeLock.releaseCount)
    }

    @Test
    fun wakeLeaseGateBoundsHungDeliveryAndHandlesStopCleanup() {
        val wakeLock = FakeWakeLock()
        val gate = WakeLeaseGate(wakeLock, defaultTimeoutMs = 10_000L)

        // Hung delivery never calls onSendFinished -> expires deterministically at +10s bound.
        gate.acquire(nowMs = 1_000L, timeoutMs = 10_000L)
        gate.pruneExpired(nowMs = 10_999L)
        assertTrue(wakeLock.held)
        gate.pruneExpired(nowMs = 11_000L)
        assertFalse(wakeLock.held)
        assertEquals(0, gate.activeCount())

        // stop() releaseAll() immediately releases any active leases.
        gate.acquire(nowMs = 20_000L, timeoutMs = 10_000L)
        gate.acquire(nowMs = 20_100L, timeoutMs = 10_000L)
        assertTrue(wakeLock.held)
        gate.releaseAll()
        assertFalse(wakeLock.held)
        assertEquals(0, gate.activeCount())
        // Idempotent second releaseAll().
        gate.releaseAll()
        assertFalse(wakeLock.held)
    }

    // endregion

    // region Validation, caps & atomic rollback

    @Test
    fun enforcesLimitsPrunesExpiredFirstAndSupportsAtomicRollback() {
        val h = Harness()

        // Fill 100 fences where one expires at 15_000.
        val hundred = (0 until 100).map { i ->
            fenceSpec(
                id = "cap-$i",
                expirationTime = if (i == 0) 15_000L else Geofence.NEVER_EXPIRE,
            )
        }
        assertTrue(h.addFences(specs = hundred) is GeofenceAddResult.Accepted)

        // At 12_000, adding a 101st fails with TOO_MANY_GEOFENCES.
        h.nowMs = 12_000L
        val overflow = h.addFence(spec = fenceSpec(id = "cap-100"))
        assertEquals(
            GeofenceAddError.TOO_MANY_GEOFENCES,
            (overflow as GeofenceAddResult.Rejected).error,
        )

        // At 16_000, cap-0 is expired; add() prunes it first so cap-100 succeeds!
        h.nowMs = 16_000L
        val accepted = h.addFence(spec = fenceSpec(id = "cap-100"))
        assertTrue(accepted is GeofenceAddResult.Accepted)
        assertNull(h.engine.getRecord(OWNER_A.packageName, "cap-0"))
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "cap-100"))

        // Atomic rollback restores previous state cleanly if binding fails during add().
        val beforeRollback = h.engine.getRecord(OWNER_A.packageName, "cap-1")!!
        val replaced = h.addFence(spec = fenceSpec(id = "cap-1", lat = FAR_LAT)) as GeofenceAddResult.Accepted
        assertEquals(FAR_LAT, h.engine.getRecord(OWNER_A.packageName, "cap-1")?.spec?.latitude)
        h.apply(h.engine.rollbackAdd(OWNER_A.packageName, replaced.previousEntries, h.nowMs, h.env))
        assertEquals(beforeRollback, h.engine.getRecord(OWNER_A.packageName, "cap-1"))
    }

    @Test
    fun groupsSameDestinationTransitionsAndIsolatesBlockedOwnerFromHealthyOwner() {
        val h = Harness()
        // OWNER_A has two fences sharing pi-a1 and one on pi-a2; OWNER_B has one on pi-b.
        h.addFences(
            owner = OWNER_A,
            destination = "pi-a1",
            specs = listOf(fenceSpec(id = "a1", loiteringDelay = 30_000), fenceSpec(id = "a2", loiteringDelay = 30_000)),
        )
        h.addFence(owner = OWNER_A, destination = "pi-a2", spec = fenceSpec(id = "a3", loiteringDelay = 30_000))
        h.addFence(owner = OWNER_B, destination = "pi-b", spec = fenceSpec(id = "b1", loiteringDelay = 20_000))

        h.nowMs = 11_000L
        h.sendFix(ownerPackage = OWNER_A.packageName, latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(2, h.deliveries.size)
        assertEquals("pi-a1", h.deliveries[0].destination)
        assertEquals(listOf("a1", "a2"), h.deliveries[0].fences)
        assertEquals("pi-a2", h.deliveries[1].destination)
        assertEquals(listOf("a3"), h.deliveries[1].fences)

        // Block OWNER_A only; OWNER_B must stay bound and continue delivering transitions normally.
        h.nowMs = 15_000L
        h.env.accessByOwner[OWNER_A] = GeofenceOwnerAccess.BLOCKED
        h.notifyEnvironmentChanged()
        assertFalse(OWNER_A.packageName in h.activeSamplers)
        assertTrue(OWNER_B.packageName in h.activeSamplers)

        h.nowMs = 16_000L
        h.sendFix(ownerPackage = OWNER_B.packageName, latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(3, h.deliveries.size)
        assertEquals("pi-b", h.deliveries[2].destination)
        assertEquals(ENTER, h.deliveries[2].transitionType)
    }

    @Test
    fun locationAvailabilityTransitionPreservesEntriesAndRequestsRecoveryProbe() {
        val h = Harness()
        h.addFence(spec = fenceSpec(id = "home", loiteringDelay = 30_000))

        h.nowMs = 11_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER), h.deliveries.map { it.transitionType })

        // Location temporarily unavailable -> keep entry & sampler, clear cached fix.
        h.nowMs = 20_000L
        h.apply(h.engine.onLocationAvailabilityChanged(OWNER_A.packageName, false, h.nowMs, h.env))
        assertNotNull(h.engine.getRecord(OWNER_A.packageName, "home"))
        assertTrue(OWNER_A.packageName in h.activeSamplers)

        // Location available again -> requests RECOVERY probe and re-evaluates without duplicate initial ENTER.
        h.nowMs = 45_000L
        val restored = h.apply(h.engine.onLocationAvailabilityChanged(OWNER_A.packageName, true, h.nowMs, h.env))
        assertTrue(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.RECOVERY) in restored.probeRequests)

        h.nowMs = 46_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun secondPositiveDwellDeadlineWakesOnTimeWhileFirstDwellIsOverdue() {
        val h = Harness()
        // Fence A at HOME_LAT (dwell 30s) and Fence B at HOME_LAT (dwell 35s).
        h.addFence(spec = fenceSpec(id = "dwell-a", loiteringDelay = 30_000))
        h.addFence(spec = fenceSpec(id = "dwell-b", loiteringDelay = 35_000))

        h.nowMs = 10_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
        // Earliest dwell deadline is Fence A at 40_000.
        assertEquals(40_000L, h.scheduledDeadlineMs)

        // At 40_000, Fence A becomes overdue and sets retry at 55_000,
        // BUT Fence B's deadline at 45_000 is earlier so alarm MUST target 45_000!
        val wakeA = h.fireDeadline()
        assertEquals(40_000L, h.nowMs)
        assertEquals(1, wakeA.probeRequests.size)
        assertEquals(45_000L, h.scheduledDeadlineMs)

        // At 45_000, Fence B newly hits its deadline and triggers a probe!
        val wakeB = h.fireDeadline()
        assertEquals(45_000L, h.nowMs)
        assertEquals(
            listOf(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.DWELL_CONFIRMATION)),
            wakeB.probeRequests,
        )
        assertTrue(wakeB.deliveries.isEmpty())
    }

    // endregion

    // region cyclon#4444: Indoor confirmation, per-fence probe budget, and stats diagnostics

    private fun Harness.indoorFix(
        latitude: Double = INDOOR_40M_LAT,
        longitude: Double = HOME_LON,
        accuracy: Float = 200f,
        timeMs: Long = 0L,
        interpolated: Boolean = false,
    ): GeofenceStepOutcome<String, TestLocation, String> {
        val loc = TestLocation("fix-$nowMs", latitude, longitude, accuracy, nowMs)
        return apply(engine.onLocationBatch(OWNER_A.packageName,
            listOf(GeofenceFix(latitude, longitude, accuracy, true, nowMs, loc, timeMs, interpolated)), nowMs, env))
    }

    private fun Harness.ambiguousFix(): GeofenceStepOutcome<String, TestLocation, String> =
        sendFix(latitude = BOUNDARY_90M_LAT, longitude = HOME_LON, accuracy = 30f)

    @Test
    fun indoorEntryNeedsTwoFreshFixesAfterARestore() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT), initialTrigger = ENTER or EXIT)
        // Wi-Fi 200m at 40m from the center of a 150m fence: too coarse to enter on its own.
        val first = h.indoorFix()
        assertTrue(first.deliveries.isEmpty())
        // Evidence alone is not written to the cache...
        assertTrue(first.saved.isEmpty())
        val pending = h.engine.getRecord(OWNER_A.packageName, "home")!!
        assertEquals(10_000L, pending.state.pendingInsideAtMs)
        assertNull(pending.state.inside)

        // The manager excludes pending evidence even if another fence caused a cache write.
        val restarted = Harness().apply { nowMs = 20_000L }
        assertTrue(restarted.engine.restoreEntry(pending.copy(state = pending.state.durable()), restarted.nowMs, restarted.env))
        restarted.apply(restarted.engine.reconcile(restarted.nowMs, restarted.env))
        restarted.nowMs = 26_000L
        assertTrue(restarted.indoorFix().deliveries.isEmpty())
        restarted.nowMs = 41_000L
        val confirmed = restarted.indoorFix()
        val delivery = confirmed.deliveries.single()
        assertEquals(ENTER, delivery.transitionType)
        assertEquals(listOf("home"), delivery.fences)
        // The confirming fix is the triggering location.
        assertEquals(TestLocation("fix-41000", INDOOR_40M_LAT, HOME_LON, 200f, 41_000L), delivery.triggeringLocation)
        assertEquals(GeofenceState(inside = true, enteredAt = 41_000L, enteredViaIndoor = true),
            restarted.engine.getRecord(OWNER_A.packageName, "home")!!.state)
        assertEquals(listOf(true), confirmed.saved.map { it.state.inside })

        // Without the restart the same second fix confirms too, and nothing repeats afterwards.
        h.nowMs = 25_000L
        assertEquals(listOf(ENTER), h.indoorFix().deliveries.map { it.transitionType })
        h.nowMs = 85_000L
        assertTrue(h.indoorFix().deliveries.isEmpty())
        // An unchanged re-registration keeps the confirmed side.
        h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT), initialTrigger = ENTER or EXIT)
        h.nowMs = 95_000L
        assertTrue(h.indoorFix().deliveries.isEmpty())
        assertEquals(true, h.engine.getRecord(OWNER_A.packageName, "home")!!.state.inside)
    }

    @Test
    fun oneAmbiguousFenceDoesNotStarveTheOwnersOtherFences() {
        val h = Harness()
        val places = mapOf("home" to (HOME_LAT to HOME_LON), "work" to (FAR_LAT to HOME_LON),
            "gym" to (37.06 to HOME_LON), "store" to (HOME_LAT to -121.9))
        h.addFences(specs = places.map { (id, at) -> fenceSpec(id, lat = at.first, lon = at.second) })
        // 90m from a 100m fence's center with 30m accuracy: ambiguous for that fence, clearly outside the others.
        fun nearEdgeOf(id: String) = places.getValue(id).let { (lat, lon) ->
            h.sendFix(latitude = lat - 0.00081, longitude = lon, accuracy = 30f)
        }
        fun probeAt(atMs: Long, id: String): List<GeofenceProbeReason> {
            h.nowMs = atMs
            return nearEdgeOf(id).probeRequests.map { it.reason }
        }

        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), probeAt(10_000L, "home"))
        // Home keeps its own 10 minute cooldown.
        assertTrue(probeAt(20_000L, "home").isEmpty())
        // Work is not blocked by it, but waits out the owner's 60s spacing.
        assertTrue(probeAt(30_000L, "work").isEmpty())
        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), probeAt(75_000L, "work"))
        assertTrue(probeAt(140_000L, "work").isEmpty())
        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), probeAt(145_000L, "gym"))
        // At most three probes per 10 minutes for the owner, whatever the fences.
        assertTrue(probeAt(210_000L, "store").isEmpty())
        assertTrue(probeAt(500_000L, "store").isEmpty())
        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), probeAt(610_000L, "store"))
        // Home's cooldown has run out, but the owner spacing still applies; then it can probe again.
        assertTrue(probeAt(620_000L, "home").isEmpty())
        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), probeAt(680_000L, "home"))
    }

    @Test
    fun anotherOwnerHasItsOwnProbeBudget() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home"))
        h.addFence(owner = OWNER_B, destination = "pi-b", spec = fenceSpec("home"))
        val a = h.sendFix(latitude = BOUNDARY_90M_LAT, longitude = HOME_LON, accuracy = 30f)
        assertEquals(listOf(OWNER_A.packageName), a.probeRequests.map { it.ownerPackage })
        h.nowMs = 11_000L
        val b = h.sendFix(ownerPackage = OWNER_B.packageName, latitude = BOUNDARY_90M_LAT, longitude = HOME_LON, accuracy = 30f)
        assertEquals(listOf(OWNER_B.packageName), b.probeRequests.map { it.ownerPackage })
    }

    @Test
    fun statsDescribeWhatThisProcessHasSeenOfAFence() {
        val h = Harness()
        val spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT)
        h.addFence(spec = spec, initialTrigger = ENTER or EXIT)
        assertEquals(mapOf("ambiguousCount" to 0, "pendingConfirm" to false), h.engine.stats(OWNER_A, "home", h.nowMs))
        // Only the registering owner, and only a fence it holds.
        assertNull(h.engine.stats(OWNER_A.copy(uid = 1), "home", h.nowMs))
        assertNull(h.engine.stats(OWNER_B, "home", h.nowMs))
        assertNull(h.engine.stats(OWNER_A, "work", h.nowMs))
        assertNull(h.engine.diagnostics(OWNER_A.packageName, "work", h.nowMs))

        h.indoorFix(timeMs = 1_800_000_000_000L)
        val pending = requireNotNull(h.engine.stats(OWNER_A, "home", h.nowMs))
        assertEquals(1, pending["ambiguousCount"])
        assertEquals(true, pending["pendingConfirm"])
        assertEquals(200f, pending["lastAccuracyM"])
        assertEquals(40f, pending["lastDistanceM"] as Float, 1f)
        assertEquals(1_800_000_000_000L, pending["lastFixAt"])
        assertFalse("inside" in pending)
        // Pending only while a second fix could still confirm it: not once the window has run out.
        assertEquals(true, h.engine.stats(OWNER_A, "home", 10_000L + GEOFENCE_INDOOR_CONFIRM_MAX_MS)!!["pendingConfirm"])
        assertEquals(false, h.engine.stats(OWNER_A, "home", 10_000L + GEOFENCE_INDOOR_CONFIRM_MAX_MS + 1)!!["pendingConfirm"])

        h.nowMs = 30_000L
        h.indoorFix(timeMs = 1_800_000_020_000L)
        val entered = requireNotNull(h.engine.stats(OWNER_A, "home", h.nowMs))
        assertEquals(2, entered["ambiguousCount"])
        assertEquals(false, entered["pendingConfirm"])
        assertEquals(true, entered["inside"])
        assertEquals(1_800_000_020_000L, entered["lastFixAt"])

        // A confident fix updates the last fix but is not ambiguous; a fix without a wall-clock time leaves it out.
        h.nowMs = 40_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 8f)
        val confident = requireNotNull(h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        assertEquals(GeofenceDiagnostics(ambiguousCount = 2, lastAccuracyM = 8f, lastDistanceM = 0f), confident)
        assertFalse("lastFixAt" in h.engine.stats(OWNER_A, "home", h.nowMs)!!)

        // An unchanged re-registration keeps them, a changed one starts over, and removal forgets them.
        h.addFence(spec = spec, initialTrigger = ENTER or EXIT)
        assertEquals(confident, h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        h.addFence(spec = spec.copy(radius = 200f), initialTrigger = ENTER or EXIT)
        assertEquals(GeofenceDiagnostics(), h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        h.nowMs = 50_000L
        h.indoorFix()
        h.removeByIds(OWNER_A, "home")
        assertNull(h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        h.addFence(spec = spec, initialTrigger = ENTER or EXIT)
        assertEquals(GeofenceDiagnostics(), h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
    }

    @Test
    fun evidenceAloneDoesNotRewriteTheCache() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT), initialTrigger = ENTER or EXIT)
        fun record() = h.engine.getRecord(OWNER_A.packageName, "home")!!
        // The first confident outside fix settles the side: that is written.
        val outside = h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, accuracy = 10f)
        assertEquals(listOf(false), outside.saved.map { it.state.inside })
        // An indoor fix only arms a confirmation, and the GPS fix that contradicts it only starts a hold-off.
        h.nowMs = 20_000L
        assertTrue(h.indoorFix().saved.isEmpty())
        assertEquals(20_000L, record().state.pendingInsideAtMs)
        h.nowMs = 25_000L
        assertTrue(h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, accuracy = 10f).saved.isEmpty())
        assertEquals(25_000L + GEOFENCE_INDOOR_RECHECK_MS, record().state.indoorSuppressedUntilMs)
        // Indoor fixes noted while suppressed are not written either.
        h.nowMs = 45_000L
        assertTrue(h.indoorFix().saved.isEmpty())
        assertEquals(45_000L, record().state.lastIndoorCandidateAtMs)
        // The entry indoor evidence confirms once the hold-off is over is written, with how it was entered.
        h.nowMs = 25_000L + GEOFENCE_INDOOR_RECHECK_MS
        assertTrue(h.indoorFix().saved.isEmpty())
        h.nowMs += 20_000L
        val entered = h.indoorFix()
        assertEquals(listOf(ENTER), entered.deliveries.map { it.transitionType })
        assertEquals(listOf(true), entered.saved.map { it.state.inside })
        assertTrue(entered.saved.single().state.enteredViaIndoor)
    }

    @Test
    fun anArrivalFromOutdoorsIsConfirmedIndoorsWithoutGps() {
        val h = Harness()
        h.addFence(spec = fenceSpec("cafe", radius = 150f, transitionTypes = ENTER or EXIT), initialTrigger = ENTER or EXIT)
        // Outdoors, GPS puts the phone 1.1km away.
        assertEquals(listOf(EXIT), h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, accuracy = 8f).deliveries.map { it.transitionType })
        // 30s later it is in the cafe. The first Wi-Fi fix asks for GPS, which finds no lock indoors.
        h.nowMs = 40_000L
        val first = h.indoorFix()
        assertTrue(first.deliveries.isEmpty())
        assertEquals(listOf(GeofenceProbeReason.AMBIGUOUS), first.probeRequests.map { it.reason })
        // The second one, 20s later, confirms the arrival.
        h.nowMs = 60_000L
        val second = h.indoorFix()
        assertEquals(listOf(ENTER), second.deliveries.map { it.transitionType })
        assertEquals("fix-60000", second.deliveries.single().triggeringLocation.id)
    }

    @Test
    fun aStayKeptOnIndoorEvidenceProbesGpsHalfHourlyOnceOffTrial() {
        fun indoorHours(enterIndoors: Boolean): Pair<List<Long>, Long?> {
            val h = Harness()
            h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT, responsiveness = 60_000),
                initialTrigger = ENTER or EXIT)
            if (!enterIndoors) {
                // Arrives on a confident GPS fix at the door.
                assertEquals(listOf(ENTER), h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 8f).deliveries.map { it.transitionType })
            }
            // Then two hours indoors: Wi-Fi 40m from the center with 200m accuracy every 30s, GPS never better.
            val probes = mutableListOf<Long>()
            for (t in 40_000L..7_240_000L step 30_000L) {
                h.nowMs = t
                val outcome = h.indoorFix()
                if (outcome.probeRequests.any { it.reason == GeofenceProbeReason.AMBIGUOUS }) probes += t
            }
            assertEquals(true, h.engine.getRecord(OWNER_A.packageName, "home")!!.state.inside)
            return probes to h.activeSamplers[OWNER_A.packageName]?.plan?.intervalMs
        }
        // Entered on GPS: indoor evidence confirms the stay, so GPS is asked every 30 minutes, not every 10, and
        // the sampler runs at the fence's responsiveness instead of the boundary rate.
        val (confident, confidentInterval) = indoorHours(enterIndoors = false)
        assertEquals(listOf(40_000L, 1_840_000L, 3_640_000L, 5_440_000L, 7_240_000L), confident)
        assertEquals(60_000L, confidentInterval)
        // Entered on Wi-Fi at 70s: on trial for 15 minutes, with the ordinary cooldown, then the same.
        val (indoors, indoorsInterval) = indoorHours(enterIndoors = true)
        assertEquals(listOf(40_000L, 640_000L, 2_440_000L, 4_240_000L, 6_040_000L), indoors)
        assertEquals(60_000L, indoorsInterval)
    }

    @Test
    fun anOutsideReadingDuringTheFirstPauseCannotPostponeARealArrival() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT))
        fun outside(at: Long) {
            h.nowMs = at
            h.sendFix(latitude = 37.00167, longitude = HOME_LON, accuracy = 8f)
        }
        h.indoorFix()
        outside(13_000)
        h.nowMs = 33_000
        h.indoorFix()
        outside(48_000)
        for (t in 70_000L..130_000L step 20_000L) {
            h.nowMs = t
            assertTrue(h.indoorFix().deliveries.isEmpty())
        }
        h.nowMs = 150_000
        assertEquals(GeofenceProbeReason.AMBIGUOUS, h.indoorFix().probeRequests.single().reason)
        h.nowMs = 170_000
        assertEquals(listOf(ENTER), h.indoorFix().deliveries.map { it.transitionType })
    }

    @Test
    fun aRecheckDelayedByOwnerSpacingCanContradictWifiBeforeEnter() {
        val h = Harness()
        h.addFences(specs = listOf(fenceSpec("home", radius = 150f), fenceSpec("other", lat = FAR_LAT)))
        h.indoorFix()
        h.nowMs = 13_000
        h.sendFix(latitude = 37.00167, longitude = HOME_LON, accuracy = 8f)
        h.nowMs = 80_000
        assertEquals(setOf("other"), h.indoorFix(latitude = FAR_LAT + 0.00081, accuracy = 30f)
            .probeRequests.single().charge!!.previous.keys)
        h.nowMs = 133_000
        assertTrue(h.indoorFix().probeRequests.isEmpty())
        h.nowMs = 149_000
        val recheck = h.indoorFix()
        assertEquals(setOf("home"), recheck.probeRequests.single().charge!!.previous.keys)
        assertTrue(recheck.deliveries.isEmpty())
        h.nowMs = 153_000
        assertTrue(h.sendFix(latitude = 37.00167, longitude = HOME_LON, accuracy = 8f).deliveries.isEmpty())
        assertTrue(h.deliveries.isEmpty())
    }

    @Test
    fun aFullOwnerBudgetDefersTheRecheckWithoutLockingOutAnArrival() {
        val h = Harness()
        h.addFences(specs = listOf(fenceSpec("home", radius = 150f), fenceSpec("a", lat = FAR_LAT),
            fenceSpec("b", lat = VERY_FAR_LAT)))
        h.indoorFix()
        h.nowMs = 13_000
        h.sendFix(latitude = 37.00167, longitude = HOME_LON, accuracy = 8f)
        h.nowMs = 70_000
        h.indoorFix(latitude = FAR_LAT + 0.00081, accuracy = 30f)
        h.nowMs = 130_000
        h.indoorFix(latitude = VERY_FAR_LAT + 0.00081, accuracy = 30f)
        assertEquals(3, h.probes.size)
        for (t in listOf(133_000L, 149_000L, 193_000L)) {
            h.nowMs = t
            assertTrue(h.indoorFix().deliveries.isEmpty())
        }
        h.nowMs = 213_000
        assertEquals(listOf(ENTER), h.indoorFix().deliveries.map { it.transitionType })
        assertEquals(3, h.probes.size)
    }

    @Test
    fun lateStayProbeExitGetsARecheckButAnUnrelatedExitDoesNot() {
        fun exitAfter(delayMs: Long): Long {
            val h = Harness()
            h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT))
            h.sendFix(latitude = HOME_LAT, longitude = HOME_LON)
            h.nowMs = 3_600_000
            assertEquals(GeofenceProbeReason.AMBIGUOUS, h.indoorFix().probeRequests.single().reason)
            h.nowMs += delayMs
            val exit = h.sendFix(latitude = 37.00167, longitude = HOME_LON, accuracy = 8f)
            assertEquals(listOf(EXIT), exit.deliveries.map { it.transitionType })
            return h.engine.getRecord(OWNER_A.packageName, "home")!!.state.indoorSuppressedUntilMs
        }
        // 50 ms dispatch time plus 9.97 seconds to acquire the fix.
        assertEquals(3_610_020L + GEOFENCE_INDOOR_RECHECK_MS, exitAfter(10_020))
        assertEquals(0L, exitAfter(15_001))
    }

    @Test
    fun aRecheckIsChargedOnceAndDoesNotBypassTheOwnerCap() {
        val budget = GeofenceProbeBudget()
        val state = GeofenceState(inside = false, indoorSuppressedUntilMs = 130_000L)
        assertNotNull(budget.tryAcquire(1_000L, listOf("shop")))
        assertNotNull(budget.tryAcquire(61_000L, listOf("other")))
        assertFalse(budget.canRecheck("shop", state, 129_999L))
        assertTrue(budget.canRecheck("shop", state, 130_000L))
        val charge = requireNotNull(budget.tryAcquire(130_000L, listOf("shop")) { 0L })
        assertFalse(budget.canRecheck("shop", state, 131_000L))
        assertFalse(budget.ownerReady(200_000L))
        budget.release(charge)
        assertTrue(budget.canRecheck("shop", state, 131_000L))
        assertTrue(budget.ownerReady(200_000L))
    }

    @Test
    fun aDriftingBlendDoesNotSpendTheRecheckOrPolluteDiagnostics() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f))
        h.indoorFix()
        h.nowMs += 3_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, accuracy = 10f)
        h.nowMs += GEOFENCE_INDOOR_RECHECK_MS
        assertTrue(h.indoorFix().probeRequests.isNotEmpty())
        h.nowMs += 3_000L
        h.sendFix(latitude = FAR_LAT, longitude = HOME_LON, accuracy = 10f)
        h.nowMs += GEOFENCE_CONFIRMATION_COOLDOWN_MS
        val before = h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs)
        assertTrue(h.indoorFix(latitude = 37.00135, accuracy = 350f, interpolated = true).probeRequests.isEmpty())
        assertEquals(before, h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        assertTrue(h.indoorFix().probeRequests.isEmpty())
    }

    @Test
    fun anInterpolatedFixNeitherStartsNorCompletesAnIndoorEntry() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT), initialTrigger = ENTER or EXIT)
        fun pendingAt() = h.engine.getRecord(OWNER_A.packageName, "home")!!.state.pendingInsideAtMs
        assertTrue(h.indoorFix(interpolated = true).deliveries.isEmpty())
        assertEquals(0L, pendingAt())
        h.nowMs = 25_000L
        assertTrue(h.indoorFix().deliveries.isEmpty())
        assertEquals(25_000L, pendingAt())
        h.nowMs = 40_000L
        assertTrue(h.indoorFix(interpolated = true).deliveries.isEmpty())
        assertNull(h.engine.getRecord(OWNER_A.packageName, "home")!!.state.inside)
        h.nowMs = 45_000L
        assertEquals(listOf(ENTER), h.indoorFix().deliveries.map { it.transitionType })
    }

    @Test
    fun staggeredFencesAtOnePlaceSettleToOneProbePerTenMinutes() {
        val h = Harness()
        val probes = mutableListOf<Long>()
        // Three 100m fences around one place, added 70s apart; the phone sits 90m out with 30m accuracy.
        for (t in 10_000L..3_810_000L step 10_000L) {
            h.nowMs = t
            when (t) {
                10_000L -> h.addFence(spec = fenceSpec("a"))
                80_000L -> h.addFence(spec = fenceSpec("b"))
                150_000L -> h.addFence(spec = fenceSpec("c"))
            }
            val reasons = h.ambiguousFix().probeRequests.map { it.reason }
            if (GeofenceProbeReason.AMBIGUOUS in reasons) probes += t
        }
        // Each new fence gets its first probe, which also charges the others it is judged against...
        assertEquals(listOf(10_000L, 80_000L, 150_000L), probes.take(3))
        // ...so they share one probe per 10 minutes from then on instead of taking turns at three.
        assertEquals(listOf(750_000L, 1_350_000L, 1_950_000L, 2_550_000L, 3_150_000L, 3_750_000L), probes.drop(3))
    }

    @Test
    fun removingTheLastFenceKeepsTheOwnersProbeCap() {
        val h = Harness()
        fun probesWithOnlyFence(at: Long, id: String): Boolean {
            h.nowMs = at
            h.addFence(spec = fenceSpec(id))
            val probed = h.ambiguousFix().probeRequests.isNotEmpty()
            h.removeByIds(OWNER_A, id)
            assertFalse(h.engine.hasOwner(OWNER_A.packageName))
            return probed
        }
        assertTrue(probesWithOnlyFence(10_000L, "one"))
        // A new fence right after the owner's last one went away still waits out the owner's spacing...
        assertFalse(probesWithOnlyFence(20_000L, "two"))
        assertTrue(probesWithOnlyFence(70_000L, "two"))
        assertTrue(probesWithOnlyFence(130_000L, "three"))
        // ...and its cap of three per 10 minutes.
        assertFalse(probesWithOnlyFence(190_000L, "four"))
        assertFalse(probesWithOnlyFence(609_999L, "four"))
        assertTrue(probesWithOnlyFence(610_000L, "four"))
        // A removed fence's own cooldown is forgotten with it.
        assertTrue(probesWithOnlyFence(670_000L, "one"))
    }

    @Test
    fun aProbeThatIsNeverDispatchedSpendsNoBudget() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home"))
        val first = h.ambiguousFix().probeRequests.single()
        assertEquals(setOf("home"), first.charge!!.previous.keys)
        // The manager could not run it (a probe was already in flight) and gives the budget back.
        h.engine.releaseProbe(first)
        h.nowMs = 15_000L
        val retry = h.ambiguousFix().probeRequests.single()
        assertEquals(GeofenceProbeReason.AMBIGUOUS, retry.reason)
        // A dispatched one keeps its cost, and a probe without a charge gives nothing back.
        h.engine.releaseProbe(GeofenceProbeRequest(OWNER_A.packageName, GeofenceProbeReason.DWELL_CONFIRMATION))
        h.nowMs = 80_000L
        assertTrue(h.ambiguousFix().probeRequests.isEmpty())
        h.nowMs = 615_000L
        assertEquals(1, h.ambiguousFix().probeRequests.size)
    }

    @Test
    fun indoorDwellRetriesStartAtTrialEndAndStopOnceTheScheduleIsSpent() {
        val h = Harness()
        h.addFence(spec = fenceSpec("home", radius = 150f, loiteringDelay = 30_000))
        h.indoorFix()
        h.nowMs = 25_000L
        assertEquals(listOf(ENTER), h.indoorFix().deliveries.map { it.transitionType })
        assertEquals(925_000L, h.scheduledDeadlineMs)
        val dwellProbes = mutableListOf<Long>()
        var wakes = 0
        while (h.scheduledDeadlineMs != null && wakes++ < 20) {
            val wake = h.fireDeadline()
            assertTrue(wake.deliveries.isEmpty())
            if (wake.probeRequests.any { it.reason == GeofenceProbeReason.DWELL_CONFIRMATION }) dwellProbes += h.nowMs
            // Indoors every fix stays ambiguous: none of them confirms the dwell or restarts the schedule.
            h.nowMs += 1_000L
            assertTrue(h.indoorFix(latitude = 37.00135, accuracy = 30f).deliveries.isEmpty())
        }
        assertEquals(listOf(925_000L, 940_000L, 970_000L, 1_030_000L, 1_150_000L), dwellProbes)
        assertNull(h.scheduledDeadlineMs)
        // A clearer fix later still confirms the stay.
        h.nowMs = 1_200_000L
        h.sendFix(latitude = HOME_LAT, longitude = HOME_LON, accuracy = 10f)
        assertEquals(listOf(ENTER, DWELL), h.deliveries.map { it.transitionType })
    }

    @Test
    fun rollbackRestoresTheReplacedFencesDiagnostics() {
        val h = Harness()
        val spec = fenceSpec("home", radius = 150f, transitionTypes = ENTER or EXIT)
        h.addFence(spec = spec, initialTrigger = ENTER or EXIT)
        h.indoorFix(timeMs = 1_800_000_000_000L)
        val before = requireNotNull(h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        assertEquals(1, before.ambiguousCount)
        // A changed re-registration starts over; then the binding fails and the add is rolled back.
        val replaced = h.addFence(spec = spec.copy(latitude = FAR_LAT), initialTrigger = ENTER or EXIT) as GeofenceAddResult.Accepted
        assertEquals(GeofenceDiagnostics(), h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        h.apply(h.engine.rollbackAdd(OWNER_A.packageName, replaced.previousEntries, h.nowMs, h.env, replaced.previousDiagnostics))
        assertEquals(before, h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
        assertEquals(true, h.engine.stats(OWNER_A, "home", h.nowMs)!!["pendingConfirm"])
        // A fence that was new is dropped with whatever it had seen.
        val added = h.addFence(spec = fenceSpec("work")) as GeofenceAddResult.Accepted
        assertTrue(added.previousDiagnostics.isEmpty())
        h.apply(h.engine.rollbackAdd(OWNER_A.packageName, added.previousEntries, h.nowMs, h.env, added.previousDiagnostics))
        assertNull(h.engine.diagnostics(OWNER_A.packageName, "work", h.nowMs))
        assertEquals(before, h.engine.diagnostics(OWNER_A.packageName, "home", h.nowMs))
    }

    // endregion

    companion object {
        private const val ENTER = Geofence.GEOFENCE_TRANSITION_ENTER
        private const val EXIT = Geofence.GEOFENCE_TRANSITION_EXIT
        private const val DWELL = Geofence.GEOFENCE_TRANSITION_DWELL
        private const val INITIAL_ENTER_DWELL = ENTER or DWELL
        private const val INITIAL_ALL = ENTER or EXIT or DWELL

        private const val HOME_LAT = 37.0
        private const val HOME_LON = -122.0
        // ~90m north of HOME_LAT (1 degree lat ≈ 111.195 km).
        private const val BOUNDARY_90M_LAT = 37.00081
        // ~40m north of HOME_LAT.
        private const val INDOOR_40M_LAT = 37.00036
        // ~1.1 km north of HOME_LAT.
        private const val FAR_LAT = 37.01
        // ~5.5 km north of HOME_LAT.
        private const val VERY_FAR_LAT = 37.05

        private val OWNER_A = GeofenceOwner("com.example.alpha", 10100)
        private val OWNER_B = GeofenceOwner("com.example.beta", 10200)

        private fun fenceSpec(
            id: String,
            lat: Double = HOME_LAT,
            lon: Double = HOME_LON,
            radius: Float = 100f,
            expirationTime: Long = Geofence.NEVER_EXPIRE,
            transitionTypes: Int = ENTER or EXIT or DWELL,
            responsiveness: Int = 5_000,
            loiteringDelay: Int = 30_000,
        ): GeofenceSpec = GeofenceSpec(
            requestId = id,
            latitude = lat,
            longitude = lon,
            radius = radius,
            expirationTime = expirationTime,
            transitionTypes = transitionTypes,
            notificationResponsiveness = responsiveness,
            loiteringDelay = loiteringDelay,
        )
    }
}
