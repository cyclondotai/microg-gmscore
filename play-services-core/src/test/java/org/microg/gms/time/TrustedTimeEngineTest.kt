/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import android.content.Intent
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.time.trustedtime.dto.GlobalState
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class TrustedTimeEngineTest {
    private var now = 1_000_000L
    private var bootCount = 7
    private val network = FakeNetworkSource()
    private val executor = QueueExecutor()
    private val broadcasts = mutableListOf<TimeSignalResult>()
    private var fallback: TimeAnchor? = null
    private val cache = AnchorCache(testPrefs()) { bootCount }

    private val fix = TimeAnchor(1_796_644_800_000, 990_000, 65, TimeAnchor.SOURCE_SNTP)

    private fun engine(fallbacks: List<TimeSource> = listOf(TimeSource { fallback })) =
        TrustedTimeEngine({ now }, network, fallbacks, cache, executor) { broadcasts += it }

    @Test
    fun withoutAnySourceThereIsNoSignalYetAndAFixIsRequested() {
        val engine = engine()
        assertNull(engine.latestSignal())
        assertEquals(1, executor.tasks.size)
        executor.runAll()
        assertEquals(1, network.reads)
    }

    @Test
    fun aNetworkFixBecomesTheSignalAndIsBroadcast() {
        network.answers += fix
        val engine = engine()
        engine.refreshIfStale()
        executor.runAll()

        val signal = engine.latestSignal()!!
        assertEquals(fix.unixEpochMillis, signal.currentTime.toEpochMilli())
        assertEquals(fix.elapsedRealtimeMillis, signal.acquisitionTicks.value)
        assertEquals(65L, signal.estimatedError.toMillis())
        assertEquals(27, signal.pastUnixEpochClockAdjustments.size)
        assertEquals(listOf(signal), broadcasts)
        assertTrue("a fresh fix needs no refresh", executor.tasks.isEmpty())
    }

    @Test
    fun projectedTimeAdvancesExactlyWithElapsedRealtime() {
        network.answers += fix
        val engine = engine()
        engine.refreshIfStale()
        executor.runAll()

        var previous = Long.MIN_VALUE
        for (step in 0 until 50) {
            now += 997 * step
            val signal = engine.latestSignal()!!
            val projected = signal.projectAt(now)
            assertEquals(fix.unixEpochMillis + (now - fix.elapsedRealtimeMillis), projected)
            assertTrue(projected > previous)
            previous = projected
        }
    }

    @Test
    fun theSystemClockDoesNotMoveTheSignal() {
        network.answers += fix
        var wallClock = 1_796_644_800_000L
        val autoClock = AutoSystemClockSource({ true }, { wallClock }, { now })
        val engine = engine(listOf(autoClock))
        engine.refreshIfStale()
        executor.runAll()

        val before = engine.latestSignal()!!.projectAt(now)
        wallClock -= 86_400_000 // someone sets the clock back a day
        now += 1_000
        assertEquals(before + 1_000, engine.latestSignal()!!.projectAt(now))
    }

    @Test
    fun fallbacksAnswerUntilTheFirstFix() {
        fallback = TimeAnchor(1_796_644_799_000, now, NetworkClockSource.ERROR_MILLIS, TimeAnchor.SOURCE_NETWORK_CLOCK)
        network.answers += fix
        val engine = engine()

        val first = engine.latestSignal()!!
        assertEquals(fallback!!.unixEpochMillis, first.currentTime.toEpochMilli())
        assertEquals(5_000L, first.estimatedError.toMillis())

        executor.runAll()
        assertEquals(fix.unixEpochMillis, engine.latestSignal()!!.currentTime.toEpochMilli())
    }

    @Test
    fun fallbacksAreTriedInOrder() {
        val engine = TrustedTimeEngine(
            { now }, network,
            listOf(TimeSource { null }, TimeSource { throw IllegalStateException() }, AutoSystemClockSource({ true }, { 42L }, { now })),
            cache, executor
        ) {}
        val signal = engine.latestSignal()!!
        assertEquals(42L, signal.currentTime.toEpochMilli())
        assertEquals(AutoSystemClockSource.ERROR_MILLIS, signal.estimatedError.toMillis())
    }

    @Test
    fun aManuallySetClockIsNeverOffered() {
        assertNull(AutoSystemClockSource({ false }, { 42L }, { now }).read())
    }

    @Test
    fun anOldFixIsKeptWhileItIsRefreshed() {
        network.answers += fix
        val engine = engine()
        engine.refreshIfStale()
        executor.runAll()

        now = fix.elapsedRealtimeMillis + TrustedTimeEngine.REFRESH_AFTER_MILLIS
        val newer = TimeAnchor(fix.unixEpochMillis + TrustedTimeEngine.REFRESH_AFTER_MILLIS + 3, now, 40, TimeAnchor.SOURCE_SNTP)
        network.answers += newer
        assertEquals(fix.unixEpochMillis, engine.latestSignal()!!.currentTime.toEpochMilli())
        executor.runAll()
        assertEquals(newer.unixEpochMillis, engine.latestSignal()!!.currentTime.toEpochMilli())
        assertEquals(2, broadcasts.size)
    }

    @Test
    fun failedFixesAreRetriedAfterAMinuteOnly() {
        val engine = engine()
        engine.latestSignal()
        executor.runAll()
        engine.latestSignal()
        assertTrue(executor.tasks.isEmpty())
        now += TrustedTimeEngine.RETRY_AFTER_MILLIS
        engine.latestSignal()
        executor.runAll()
        assertEquals(2, network.reads)
        assertTrue(broadcasts.isEmpty())
    }

    @Test
    fun onlyOneFixRunsAtATime() {
        val engine = engine()
        engine.latestSignal()
        now += TrustedTimeEngine.RETRY_AFTER_MILLIS * 2
        engine.latestSignal()
        assertEquals(1, executor.tasks.size)
    }

    @Test
    fun aRebootDropsTheFix() {
        network.answers += fix
        val engine = engine()
        engine.refreshIfStale()
        executor.runAll()
        assertNotNull(engine.latestSignal())

        bootCount++
        now = 5_000
        assertNull(engine.latestSignal())
    }

    @Test
    fun aFixFromTheFutureOfThisBootIsIgnored() {
        cache.store(TimeAnchor(1_796_644_800_000, now + 1, 10, TimeAnchor.SOURCE_SNTP))
        assertNull(engine().latestSignal())
    }

    @Test
    fun anExpiredFixFallsBackToFresherPlatformTimeWhenRefreshFails() {
        network.answers += fix
        val engine = engine()
        engine.refreshIfStale()
        executor.runAll()
        assertEquals(fix.unixEpochMillis, engine.latestSignal()!!.currentTime.toEpochMilli())

        now = fix.elapsedRealtimeMillis + TrustedTimeEngine.MAX_ANCHOR_AGE_MILLIS
        fallback = TimeAnchor(fix.unixEpochMillis + TrustedTimeEngine.MAX_ANCHOR_AGE_MILLIS + 500, now, NetworkClockSource.ERROR_MILLIS, TimeAnchor.SOURCE_NETWORK_CLOCK)
        val signal = engine.latestSignal()!!
        executor.runAll()
        assertEquals(fallback!!.unixEpochMillis, signal.currentTime.toEpochMilli())
        assertEquals(NetworkClockSource.ERROR_MILLIS, signal.estimatedError.toMillis())
    }

    @Test
    fun theFixSurvivesANewEngine() {
        network.answers += fix
        engine().also { it.refreshIfStale() }
        executor.runAll()
        assertEquals(fix.unixEpochMillis, engine().latestSignal()!!.currentTime.toEpochMilli())
    }

    @Test
    fun globalStateNamesTheBroadcastAndABoundedDrift() {
        val state = engine().globalState()
        assertEquals("com.google.android.gms.time.NEW_TIME_SIGNAL", state.timeSignalIntentAction)
        assertEquals(50L, state.basicPhysicalTickerErrorRateMicrosPerSecond)
        assertEquals(0, state.clockErrorConfidence)
    }

    @Test
    fun broadcasterSendsTheSignalLikePlayServices() {
        val application = RuntimeEnvironment.getApplication()
        val signal = fix.toSignal()
        TimeSignalBroadcaster(application).invoke(signal)

        val intent = shadowOf(application).broadcastIntents.single()
        assertEquals(GlobalState.ACTION_NEW_TIME_SIGNAL, intent.action)
        assertTrue(intent.flags and Intent.FLAG_RECEIVER_REGISTERED_ONLY != 0)
        val bytes = intent.getByteArrayExtra("om.google.android.gms.time.TIME_SIGNAL_RESULT")!!
        assertEquals(signal, SafeParcelableSerializer.deserializeFromBytes(bytes, TimeSignalResult.CREATOR))
    }
}
