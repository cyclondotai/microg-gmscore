/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */

package org.microg.gms.location.manager

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Play-Services-style power policy for GPS and background network location.
 *
 * Keeps foreground and active moving navigation on uninterrupted continuous GPS while
 * duty-cycling background / slow-interval requests, backing off on indoor GPS failures,
 * substituting fresh accurate Wi-Fi fixes indoors, and pausing background GPS while
 * stationary or in Doze until hardware Significant Motion or movement wakes it.
 */
internal class LocationPowerPolicy {
    enum class GpsMode {
        OFF,
        CONTINUOUS,
        DUTY_ACQUIRE,
        DUTY_SLEEP,
        INDOOR_WIFI,
        STATIONARY_PAUSED,
        DOZE_PAUSED,
    }

    data class FixSample(
        val elapsedMs: Long,
        val accuracyM: Float,
        val lat: Double,
        val lon: Double,
    )

    data class Demand(
        val gpsRequestedIntervalMs: Long,
        val networkRequestedIntervalMs: Long,
        val hasFastBinderRequest: Boolean,
        val hasNonOneShotFastRequest: Boolean = false,
        val hasOneShotRequest: Boolean = false,
        val oneShotDeadlineElapsedMs: Long = Long.MAX_VALUE,
        val oneShotMaxUpdateAgeMs: Long = Long.MAX_VALUE,
        val deviceOrientationActive: Boolean,
        val screenOn: Boolean,
        val deviceIdle: Boolean,
        val significantMotionAvailable: Boolean = true,
    )

    data class Plan(
        val gpsIntervalMs: Long,
        val gpsDurationLimitMs: Long?,
        val networkIntervalMs: Long,
        val nextEvaluationDelayMs: Long?,
        val armSignificantMotion: Boolean,
        val mode: GpsMode,
    )

    var stationary: Boolean = false
        private set
    var indoorFailures: Int = 0
        private set
    var lastMode: GpsMode = GpsMode.OFF
        private set

    private var acquireStartedAtMs: Long? = null
    private var gpsUnfixedSinceMs: Long? = null
    private var oneShotUnfixedSinceMs: Long? = null
    private var lastOneShotActivityAtMs: Long = Long.MIN_VALUE
    private var gpsOffSinceMs: Long? = null
    private var lastFailedProbeAtMs: Long = Long.MIN_VALUE
    private var lastMotionReprobeAtMs: Long = Long.MIN_VALUE
    private var nextGpsAllowedAtMs: Long = 0L
    private var nextOneShotGpsAllowedAtMs: Long = 0L
    private var lastGpsFix: FixSample? = null
    private var lastGoodGpsFix: FixSample? = null
    private var lastNetworkFix: FixSample? = null
    private var stationaryNetworkAnchor: FixSample? = null
    private var lastStationaryReference: FixSample? = null
    private var stillFixes: Int = 0
    private var stationaryFromDozeOnly: Boolean = false
    private var stationaryEnteredAtMs: Long? = null

    fun evaluate(nowMs: Long, demand: Demand): Plan {
        val gpsDemanded = demand.gpsRequestedIntervalMs != Long.MAX_VALUE
        val networkDemanded = demand.networkRequestedIntervalMs != Long.MAX_VALUE

        if (!gpsDemanded) {
            acquireStartedAtMs = null
            if (gpsOffSinceMs == null) gpsOffSinceMs = nowMs
            if (nowMs - gpsOffSinceMs!! >= UNFIXED_RESET_GAP_MS) {
                gpsUnfixedSinceMs = null
            }
            val netInterval = effectiveNetworkInterval(
                nowMs = nowMs,
                requested = demand.networkRequestedIntervalMs,
                screenOn = demand.screenOn,
                deviceIdle = demand.deviceIdle,
                hasFastBinderRequest = demand.hasFastBinderRequest,
                gpsContinuous = false,
            )
            val armMotion = networkDemanded && !demand.screenOn && (stationary || demand.deviceIdle)
            return finish(Plan(Long.MAX_VALUE, null, netInterval, null, armMotion, GpsMode.OFF))
        }

        // If GPS demand was absent long enough before returning, clear stale no-fix state
        // immediately so a new session does not inherit an old failure.
        val offSince = gpsOffSinceMs
        if (offSince != null && nowMs - offSince >= UNFIXED_RESET_GAP_MS) {
            gpsUnfixedSinceMs = null
        }
        gpsOffSinceMs = null

        // Foreground interactive navigation (any non-one-shot fast request while screen-on),
        // orientation sensor, or active moving screen-off fast Binder tracking.
        // Note: hasFastBinderRequest and hasNonOneShotFastRequest exclude one-shots and internal
        // geofence samplers, so a coexisting one-shot never disrupts active navigation (Binder or
        // foreground PendingIntent) and a standalone one-shot stays bounded by its deadline.
        val allowContinuous = demand.deviceOrientationActive ||
            (demand.screenOn && (demand.hasFastBinderRequest || demand.hasNonOneShotFastRequest || (!demand.hasOneShotRequest && demand.gpsRequestedIntervalMs <= CONTINUOUS_GPS_THRESHOLD_MS))) ||
            (demand.hasFastBinderRequest && !demand.deviceIdle && !stationary && indoorFailures == 0)

        if (allowContinuous) {
            acquireStartedAtMs = null
            val screenOffContinuous = !demand.screenOn && !demand.deviceOrientationActive
            val netInterval = effectiveNetworkInterval(
                nowMs = nowMs,
                requested = demand.networkRequestedIntervalMs,
                screenOn = demand.screenOn,
                deviceIdle = demand.deviceIdle,
                hasFastBinderRequest = demand.hasFastBinderRequest,
                gpsContinuous = true,
            )
            val netResyncDelay = if (demand.networkRequestedIntervalMs != Long.MAX_VALUE && netInterval == Long.MAX_VALUE) {
                val gpsAge = lastGoodGpsFix?.let { nowMs - it.elapsedMs } ?: NETWORK_OFF_GPS_AGE_MS
                max(1_000L, NETWORK_OFF_GPS_AGE_MS - gpsAge)
            } else {
                null
            }

            if (screenOffContinuous) {
                val goodFix = lastGoodGpsFix
                val lastGoodAge = goodFix?.let { nowMs - it.elapsedMs } ?: Long.MAX_VALUE
                val watchdogRemaining = if (lastGoodAge < CONTINUOUS_NO_FIX_TIMEOUT_MS) {
                    // Anchor unfixed time at the last good fix so if fixes stop, the watchdog
                    // trips at exactly 45s after the last good fix (not 90s), while a new
                    // session with an older stale fix still gets a full 45s acquisition window.
                    gpsUnfixedSinceMs = goodFix!!.elapsedMs
                    max(1_000L, CONTINUOUS_NO_FIX_TIMEOUT_MS - lastGoodAge)
                } else {
                    val since = gpsUnfixedSinceMs ?: nowMs.also { gpsUnfixedSinceMs = it }
                    val elapsedUnfixed = nowMs - since
                    if (elapsedUnfixed >= CONTINUOUS_NO_FIX_TIMEOUT_MS) {
                        // Screen-off fast request got no good GPS fix for 45s (e.g. locked indoors
                        // or alternating 2s/60s bursts): drop into indoor duty-cycling.
                        gpsUnfixedSinceMs = null
                        recordIndoorFailure(nowMs, screenOn = false)
                        return evaluate(nowMs, demand)
                    }
                    max(1_000L, CONTINUOUS_NO_FIX_TIMEOUT_MS - elapsedUnfixed)
                }
                val nextDelay = if (netResyncDelay != null) min(watchdogRemaining, netResyncDelay) else watchdogRemaining
                return finish(
                    Plan(
                        gpsIntervalMs = demand.gpsRequestedIntervalMs,
                        gpsDurationLimitMs = watchdogRemaining,
                        networkIntervalMs = netInterval,
                        nextEvaluationDelayMs = nextDelay,
                        armSignificantMotion = false,
                        mode = GpsMode.CONTINUOUS,
                    )
                )
            }
            gpsUnfixedSinceMs = null
            return finish(
                Plan(
                    gpsIntervalMs = demand.gpsRequestedIntervalMs,
                    gpsDurationLimitMs = null,
                    networkIntervalMs = netInterval,
                    nextEvaluationDelayMs = netResyncDelay,
                    armSignificantMotion = false,
                    mode = GpsMode.CONTINUOUS,
                )
            )
        }

        // Deep Doze: keep GPS completely off and throttle background network scans.
        if (demand.deviceIdle) {
            acquireStartedAtMs = null
            gpsUnfixedSinceMs = null
            val netInterval = effectiveNetworkInterval(
                nowMs = nowMs,
                requested = demand.networkRequestedIntervalMs,
                screenOn = false,
                deviceIdle = true,
                hasFastBinderRequest = false,
                gpsContinuous = false,
            )
            return finish(Plan(Long.MAX_VALUE, null, netInterval, null, armSignificantMotion = true, mode = GpsMode.DOZE_PAUSED))
        }

        // Explicit one-shot request (getCurrentLocation or maxUpdates == 1): allow a bounded GPS
        // probe during stationary/sleep pause unless a Wi-Fi fix already satisfies its freshness
        // requirement. Track cumulative screen-off unfixed time across serial cancelled short
        // one-shots so repeated 5s one-shots cannot defeat indoor backoff, and compare against
        // the absolute oneShotDeadlineElapsedMs so unrelated request changes never double-shrink it.
        val oneShotSatisfiedByNetwork = !demand.screenOn &&
            demand.oneShotMaxUpdateAgeMs > 0L &&
            hasFreshAccurateNetworkFixForAge(nowMs, min(demand.oneShotMaxUpdateAgeMs, INDOOR_WIFI_FRESH_MS))
        val allowOneShotAcquire = demand.hasOneShotRequest &&
            (demand.screenOn || (!oneShotSatisfiedByNetwork && nowMs >= nextOneShotGpsAllowedAtMs))

        if (allowOneShotAcquire) {
            if (!demand.screenOn && lastOneShotActivityAtMs != Long.MIN_VALUE &&
                nowMs - lastOneShotActivityAtMs >= UNFIXED_RESET_GAP_MS
            ) {
                oneShotUnfixedSinceMs = null
            }
            val started = acquireStartedAtMs ?: nowMs.also { acquireStartedAtMs = it }
            val unfixedSince = if (!demand.screenOn) {
                lastOneShotActivityAtMs = nowMs
                oneShotUnfixedSinceMs ?: started.also { oneShotUnfixedSinceMs = it }
            } else {
                started
            }
            val maxWindowMs = if (demand.oneShotDeadlineElapsedMs == Long.MAX_VALUE) {
                activeAcquireWindowMs(started)
            } else {
                ONE_SHOT_MAX_WINDOW_MS
            }
            val deadlineByStart = started + maxWindowMs
            val effectiveDeadline = min(demand.oneShotDeadlineElapsedMs, deadlineByStart)
            val remainingByDeadline = effectiveDeadline - nowMs
            val remainingByUnfixed = if (!demand.screenOn) CONTINUOUS_NO_FIX_TIMEOUT_MS - (nowMs - unfixedSince) else Long.MAX_VALUE
            val remaining = min(remainingByDeadline, remainingByUnfixed)

            if (remaining > 0L) {
                val cappedRemaining = max(1_000L, remaining)
                val netInterval = effectiveNetworkInterval(
                    nowMs = nowMs,
                    requested = demand.networkRequestedIntervalMs,
                    screenOn = demand.screenOn,
                    deviceIdle = false,
                    hasFastBinderRequest = demand.hasFastBinderRequest,
                    gpsContinuous = false,
                )
                return finish(
                    Plan(
                        gpsIntervalMs = min(demand.gpsRequestedIntervalMs, GPS_ACQUIRE_INTERVAL_MS),
                        gpsDurationLimitMs = cappedRemaining,
                        networkIntervalMs = netInterval,
                        nextEvaluationDelayMs = cappedRemaining,
                        armSignificantMotion = false,
                        mode = GpsMode.DUTY_ACQUIRE,
                    )
                )
            }
            val elapsedAcquire = nowMs - started
            val unfixedExhausted = !demand.screenOn && remainingByUnfixed <= 0L
            acquireStartedAtMs = null
            if (!demand.screenOn) {
                nextOneShotGpsAllowedAtMs = nowMs + ONE_SHOT_FAILURE_COOLDOWN_MS
            }
            // Count as an indoor failure only when a full acquire window or cumulative 45s
            // screen-off unfixed budget elapsed without a fix; a single short 5s one-shot
            // expiring must not poison indoor backoff or latch stationary.
            if (unfixedExhausted || elapsedAcquire >= GPS_ACQUIRE_WINDOW_MS) {
                gpsUnfixedSinceMs = null
                oneShotUnfixedSinceMs = null
                recordIndoorFailure(nowMs, demand.screenOn)
            }
        }

        // Screen-off stationary: pause GPS completely; keep network running at stationary cadence
        // and arm Significant Motion once outside the 120s motion cooldown (with a bounded
        // recovery probe if the motion sensor is unavailable).
        if (!demand.screenOn && stationary) {
            val enteredAt = stationaryEnteredAtMs ?: nowMs.also { stationaryEnteredAtMs = it }
            if (!demand.significantMotionAvailable && nowMs - enteredAt >= NO_MOTION_SENSOR_RECOVERY_MS) {
                stationary = false
                stationaryFromDozeOnly = false
                stationaryEnteredAtMs = null
                nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
            } else {
                acquireStartedAtMs = null
                gpsUnfixedSinceMs = null
                ensureStationaryAnchor()
                val netInterval = effectiveNetworkInterval(
                    nowMs = nowMs,
                    requested = demand.networkRequestedIntervalMs,
                    screenOn = false,
                    deviceIdle = false,
                    hasFastBinderRequest = false,
                    gpsContinuous = false,
                )
                val inMotionCooldown = indoorFailures > 0 &&
                    lastMotionReprobeAtMs != Long.MIN_VALUE &&
                    nowMs - lastMotionReprobeAtMs < MIN_MOTION_REPROBE_GAP_MS
                val cooldownRemaining = if (inMotionCooldown) {
                    max(1_000L, MIN_MOTION_REPROBE_GAP_MS - (nowMs - lastMotionReprobeAtMs))
                } else {
                    null
                }
                val fallbackDelay = if (demand.significantMotionAvailable) {
                    cooldownRemaining
                } else {
                    val sensorDelay = max(1_000L, NO_MOTION_SENSOR_RECOVERY_MS - (nowMs - enteredAt))
                    if (cooldownRemaining != null) min(sensorDelay, cooldownRemaining) else sensorDelay
                }
                return finish(
                    Plan(
                        gpsIntervalMs = Long.MAX_VALUE,
                        gpsDurationLimitMs = null,
                        networkIntervalMs = netInterval,
                        nextEvaluationDelayMs = fallbackDelay,
                        armSignificantMotion = !inMotionCooldown,
                        mode = GpsMode.STATIONARY_PAUSED,
                    )
                )
            }
        }

        val netInterval = effectiveNetworkInterval(
            nowMs = nowMs,
            requested = demand.networkRequestedIntervalMs,
            screenOn = demand.screenOn,
            deviceIdle = false,
            hasFastBinderRequest = demand.hasFastBinderRequest && demand.screenOn,
            gpsContinuous = false,
        )

        val canArmMotion = !demand.screenOn && indoorFailures > 0 &&
            (lastMotionReprobeAtMs == Long.MIN_VALUE || nowMs - lastMotionReprobeAtMs >= MIN_MOTION_REPROBE_GAP_MS)

        // Indoor accurate Wi-Fi substitution while screen-off: if GPS already failed here and
        // Wi-Fi already gives <= 25m accuracy, skip waking the GNSS chip during backoff.
        if (!demand.screenOn && indoorFailures > 0 && nowMs < nextGpsAllowedAtMs) {
            if (hasFreshAccurateNetworkFix(nowMs, demand.gpsRequestedIntervalMs)) {
                acquireStartedAtMs = null
                gpsUnfixedSinceMs = null
                return finish(
                    Plan(
                        gpsIntervalMs = Long.MAX_VALUE,
                        gpsDurationLimitMs = null,
                        networkIntervalMs = netInterval,
                        nextEvaluationDelayMs = max(1_000L, nextGpsAllowedAtMs - nowMs),
                        armSignificantMotion = canArmMotion,
                        mode = GpsMode.INDOOR_WIFI,
                    )
                )
            }
        }

        // Duty-cycled sleep window between GPS probes:
        // - nextGpsAllowedAtMs holds failure backoff / motion cooldown
        // - freshGpsUntilMs dynamically recomputes from lastGoodGpsFix + current requested interval
        // - failedIntervalFloorMs ensures a slow (e.g. 600s/1800s) request indoors never retries
        //   faster than its own requested interval even under frequent hardware motion
        val minSleepFloor = if (demand.screenOn) 1_000L else MIN_DUTY_SLEEP_MS
        val targetSleepMs = demand.gpsRequestedIntervalMs.coerceIn(minSleepFloor, MAX_DUTY_SLEEP_MS)
        val freshGpsUntilMs = lastGoodGpsFix
            ?.let { it.elapsedMs + targetSleepMs }
            ?: 0L
        val failedIntervalFloorMs = if (lastFailedProbeAtMs != Long.MIN_VALUE) {
            lastFailedProbeAtMs + targetSleepMs
        } else {
            0L
        }
        val sleepUntilMs = if (acquireStartedAtMs == null) {
            maxOf(nextGpsAllowedAtMs, freshGpsUntilMs, failedIntervalFloorMs)
        } else {
            nextGpsAllowedAtMs
        }
        if (nowMs < sleepUntilMs) {
            acquireStartedAtMs = null
            gpsUnfixedSinceMs = null
            return finish(
                Plan(
                    gpsIntervalMs = Long.MAX_VALUE,
                    gpsDurationLimitMs = null,
                    networkIntervalMs = netInterval,
                    nextEvaluationDelayMs = max(1_000L, sleepUntilMs - nowMs),
                    armSignificantMotion = canArmMotion,
                    mode = GpsMode.DUTY_SLEEP,
                )
            )
        }

        // Duty-cycled GPS acquisition window: turn GPS on briefly with a platform duration cap,
        // then shut it back off. Preserve gpsUnfixedSinceMs across continuous<->duty transitions
        // while GPS stays unfixed so burst/slow alternation cannot reset the no-fix deadline.
        val started = acquireStartedAtMs ?: nowMs.also { acquireStartedAtMs = it }
        val unfixedSince = gpsUnfixedSinceMs ?: started.also { gpsUnfixedSinceMs = it }
        val acquireWindowMs = activeAcquireWindowMs(started)
        val elapsedAcquire = nowMs - started
        val elapsedUnfixed = nowMs - unfixedSince
        val remainingAcquire = acquireWindowMs - elapsedAcquire
        val remainingUnfixed = if (!demand.screenOn) CONTINUOUS_NO_FIX_TIMEOUT_MS - elapsedUnfixed else Long.MAX_VALUE
        val remaining = min(remainingAcquire, remainingUnfixed)

        if (remaining <= 0L) {
            acquireStartedAtMs = null
            gpsUnfixedSinceMs = null
            recordIndoorFailure(nowMs, demand.screenOn)
            return evaluate(nowMs, demand)
        }

        val cappedRemaining = max(1_000L, remaining)
        val acquireInterval = min(demand.gpsRequestedIntervalMs, GPS_ACQUIRE_INTERVAL_MS)
        return finish(
            Plan(
                gpsIntervalMs = acquireInterval,
                gpsDurationLimitMs = cappedRemaining,
                networkIntervalMs = netInterval,
                nextEvaluationDelayMs = cappedRemaining,
                armSignificantMotion = false,
                mode = GpsMode.DUTY_ACQUIRE,
            )
        )
    }

    fun onGpsFix(fix: FixSample, nowMs: Long, gpsRequestedIntervalMs: Long, screenOn: Boolean) {
        // Ignore stale or non-monotonic GPS samples when updating power state.
        if (nowMs - fix.elapsedMs > MAX_FIX_AGE_FOR_POLICY_MS) return
        val prevFix = lastGpsFix
        if (prevFix != null && fix.elapsedMs < prevFix.elapsedMs) return
        lastGpsFix = fix

        // Only fixes meeting the accuracy bar update lastGoodGpsFix, reset indoor failures, or feed the watchdog.
        if (fix.accuracyM > GOOD_GPS_ACCURACY_M) return
        lastGoodGpsFix = fix

        indoorFailures = 0
        nextGpsAllowedAtMs = 0L
        nextOneShotGpsAllowedAtMs = 0L
        lastFailedProbeAtMs = Long.MIN_VALUE
        lastMotionReprobeAtMs = Long.MIN_VALUE
        gpsUnfixedSinceMs = null
        oneShotUnfixedSinceMs = null
        lastOneShotActivityAtMs = Long.MIN_VALUE
        stationaryFromDozeOnly = false

        val inDutyAcquire = acquireStartedAtMs != null || lastMode != GpsMode.CONTINUOUS
        if (inDutyAcquire) {
            // Apply still-fix stationary detection only on the duty-cycled path (never during
            // continuous screen-off navigation, e.g. waiting at a traffic light).
            val prevRef = lastStationaryReference
            if (prevRef != null) {
                val movedM = distanceMeters(prevRef.lat, prevRef.lon, fix.lat, fix.lon)
                if (movedM > STATIONARY_DISTANCE_M) {
                    stationary = false
                    stationaryEnteredAtMs = null
                    stillFixes = 0
                    stationaryNetworkAnchor = null
                    lastStationaryReference = fix
                } else if (!screenOn && fix.elapsedMs - prevRef.elapsedMs >= MIN_DUTY_SLEEP_MS) {
                    stillFixes++
                    lastStationaryReference = fix
                    if (stillFixes >= STILL_FIXES_FOR_STATIONARY) {
                        stationary = true
                        ensureStationaryAnchor()
                    }
                }
            } else {
                lastStationaryReference = fix
            }

            // Got a good fix inside a duty-cycled acquire window: shut GPS down immediately.
            // Sleep duration is computed dynamically from lastGoodGpsFix + current requested interval
            // in evaluate() so adding a faster request wakes immediately.
            acquireStartedAtMs = null
        } else {
            // Continuous navigation received a good fix: clear any stale stationary state.
            stationary = false
            stationaryEnteredAtMs = null
            stillFixes = 0
            stationaryNetworkAnchor = null
            lastStationaryReference = null
        }
    }

    fun onNetworkFix(fix: FixSample, nowMs: Long): Boolean {
        val prev = lastNetworkFix
        lastNetworkFix = fix
        val anchor = stationaryNetworkAnchor ?: prev
        if (anchor != null) {
            val movedM = distanceMeters(anchor.lat, anchor.lon, fix.lat, fix.lon)
            val threshold = max(NETWORK_MOVE_DISTANCE_M, anchor.accuracyM + fix.accuracyM)
            if (movedM > threshold) {
                wakeForMotion(nowMs, fromNetworkJump = true)
                return true
            }
        }
        return false
    }

    fun onSignificantMotion(nowMs: Long) {
        wakeForMotion(nowMs, fromNetworkJump = false)
    }

    fun onScreenChanged(screenOn: Boolean, nowMs: Long) {
        if (screenOn) {
            stationary = false
            stationaryFromDozeOnly = false
            stationaryEnteredAtMs = null
            stillFixes = 0
            stationaryNetworkAnchor = null
            // Cap accumulated indoor backoff on screen-on so foreground/slower requests
            // don't wait up to 30 min after the user picks up the phone or walks outside.
            if (indoorFailures > 1) indoorFailures = 1
            if (nextGpsAllowedAtMs > nowMs) nextGpsAllowedAtMs = nowMs
            lastFailedProbeAtMs = Long.MIN_VALUE
            nextOneShotGpsAllowedAtMs = 0L
            gpsUnfixedSinceMs = null
            oneShotUnfixedSinceMs = null
            lastOneShotActivityAtMs = Long.MIN_VALUE
        } else {
            val lastGoodAge = lastGoodGpsFix?.let { nowMs - it.elapsedMs } ?: Long.MAX_VALUE
            if (lastMode == GpsMode.CONTINUOUS && lastGoodAge >= CONTINUOUS_NO_FIX_TIMEOUT_MS && gpsUnfixedSinceMs == null) {
                gpsUnfixedSinceMs = nowMs
            }
        }
    }

    fun onDeviceIdleChanged(deviceIdle: Boolean, nowMs: Long) {
        if (deviceIdle) {
            if (!stationary) stationaryFromDozeOnly = true
            stationary = true
            ensureStationaryAnchor()
            acquireStartedAtMs = null
            gpsUnfixedSinceMs = null
        } else {
            if (stationaryFromDozeOnly) {
                stationary = false
                stationaryFromDozeOnly = false
                stationaryEnteredAtMs = null
                stationaryNetworkAnchor = null
            }
            if (!stationary) {
                nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
            }
        }
    }

    fun reset() {
        stationary = false
        stationaryFromDozeOnly = false
        stationaryEnteredAtMs = null
        indoorFailures = 0
        lastMode = GpsMode.OFF
        acquireStartedAtMs = null
        gpsUnfixedSinceMs = null
        oneShotUnfixedSinceMs = null
        lastOneShotActivityAtMs = Long.MIN_VALUE
        gpsOffSinceMs = null
        lastFailedProbeAtMs = Long.MIN_VALUE
        lastMotionReprobeAtMs = Long.MIN_VALUE
        nextGpsAllowedAtMs = 0L
        nextOneShotGpsAllowedAtMs = 0L
        lastGpsFix = null
        lastGoodGpsFix = null
        lastNetworkFix = null
        stationaryNetworkAnchor = null
        lastStationaryReference = null
        stillFixes = 0
    }

    fun summary(nowMs: Long): String {
        val nextIn = if (nextGpsAllowedAtMs > nowMs) "${(nextGpsAllowedAtMs - nowMs) / 1000}s" else "now"
        return "mode=$lastMode stationary=$stationary indoorFailures=$indoorFailures nextGpsIn=$nextIn"
    }

    private fun activeAcquireWindowMs(nowMs: Long): Long {
        val coldStart = indoorFailures == 0 && (lastGoodGpsFix == null || nowMs - lastGoodGpsFix!!.elapsedMs >= COLD_START_GAP_MS)
        return if (coldStart) GPS_COLD_ACQUIRE_WINDOW_MS else GPS_ACQUIRE_WINDOW_MS
    }

    private fun hasFreshAccurateNetworkFix(nowMs: Long, gpsRequestedIntervalMs: Long): Boolean {
        val maxNetAge = max(gpsRequestedIntervalMs.coerceAtMost(MAX_DUTY_SLEEP_MS), INDOOR_WIFI_FRESH_MS)
        return hasFreshAccurateNetworkFixForAge(nowMs, maxNetAge)
    }

    private fun hasFreshAccurateNetworkFixForAge(nowMs: Long, maxNetAgeMs: Long): Boolean {
        val netFix = lastNetworkFix ?: return false
        return nowMs - netFix.elapsedMs <= maxNetAgeMs && netFix.accuracyM <= INDOOR_WIFI_ACCURACY_M
    }

    private fun ensureStationaryAnchor() {
        if (stationaryNetworkAnchor == null) {
            stationaryNetworkAnchor = lastNetworkFix ?: lastGoodGpsFix ?: lastGpsFix
        }
    }

    private fun recordIndoorFailure(nowMs: Long, screenOn: Boolean) {
        indoorFailures++
        if (screenOn && indoorFailures > SCREEN_ON_MAX_INDOOR_FAILURES) {
            indoorFailures = SCREEN_ON_MAX_INDOOR_FAILURES
        }
        lastFailedProbeAtMs = nowMs
        var backoff = INDOOR_BACKOFF_MS[(indoorFailures - 1).coerceAtMost(INDOOR_BACKOFF_MS.lastIndex)]
        if (screenOn) {
            backoff = min(backoff, SCREEN_ON_MAX_BACKOFF_MS)
        }
        nextGpsAllowedAtMs = nowMs + backoff
        ensureStationaryAnchor()
        if (!screenOn && indoorFailures >= INDOOR_FAILURES_FOR_STATIONARY) {
            stationary = true
            stationaryFromDozeOnly = false
        }
    }

    private fun wakeForMotion(nowMs: Long, fromNetworkJump: Boolean) {
        if (fromNetworkJump) {
            // Network location genuinely moved >100m: clear stationary and indoor backoff immediately.
            stationary = false
            stationaryFromDozeOnly = false
            stationaryEnteredAtMs = null
            stillFixes = 0
            stationaryNetworkAnchor = null
            lastStationaryReference = null
            indoorFailures = 0
            lastFailedProbeAtMs = Long.MIN_VALUE
            lastMotionReprobeAtMs = Long.MIN_VALUE
            nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
            nextOneShotGpsAllowedAtMs = 0L
            return
        }
        // Hardware motion while previously failing indoors (e.g. walking inside a large building
        // or subway): enforce the 120s re-probe gap and keep indoorFailures >= 1 until an actual
        // good GPS fix arrives, so fast screen-off requests run a bounded duty probe instead of
        // jumping back into 97% continuous GPS indoors.
        if (indoorFailures > 0 && lastFailedProbeAtMs != Long.MIN_VALUE) {
            if (lastMotionReprobeAtMs != Long.MIN_VALUE && nowMs - lastMotionReprobeAtMs < MIN_MOTION_REPROBE_GAP_MS) {
                return
            }
            lastMotionReprobeAtMs = nowMs
            stationary = false
            stationaryFromDozeOnly = false
            stationaryEnteredAtMs = null
            stillFixes = 0
            stationaryNetworkAnchor = null
            lastStationaryReference = null
            indoorFailures = max(1, indoorFailures / 2)
            val earliestRetry = lastFailedProbeAtMs + MIN_MOTION_REPROBE_GAP_MS
            nextGpsAllowedAtMs = max(nowMs, earliestRetry)
            return
        }
        stationary = false
        stationaryFromDozeOnly = false
        stationaryEnteredAtMs = null
        stillFixes = 0
        stationaryNetworkAnchor = null
        lastStationaryReference = null
        indoorFailures = 0
        nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
    }

    private fun effectiveNetworkInterval(
        nowMs: Long,
        requested: Long,
        screenOn: Boolean,
        deviceIdle: Boolean,
        hasFastBinderRequest: Boolean,
        gpsContinuous: Boolean,
    ): Long {
        if (requested == Long.MAX_VALUE) return Long.MAX_VALUE
        // Only suppress network scans while GPS is actively running CONTINUOUS with a fresh <=10m fix.
        if (gpsContinuous) {
            val gps = lastGoodGpsFix
            if (gps != null && gps.accuracyM <= NETWORK_OFF_GPS_ACCURACY_M && nowMs - gps.elapsedMs <= NETWORK_OFF_GPS_AGE_MS) {
                return Long.MAX_VALUE
            }
            return requested
        }
        if (deviceIdle) return max(requested, DOZE_NETWORK_MIN_INTERVAL_MS)
        if (!screenOn && stationary && !hasFastBinderRequest) return max(requested, STATIONARY_NETWORK_MIN_INTERVAL_MS)
        return requested
    }

    private fun finish(plan: Plan): Plan {
        lastMode = plan.mode
        return plan
    }

    companion object {
        const val CONTINUOUS_GPS_THRESHOLD_MS = 15_000L
        const val GPS_ACQUIRE_WINDOW_MS = 20_000L
        const val GPS_COLD_ACQUIRE_WINDOW_MS = 30_000L
        const val COLD_START_GAP_MS = 300_000L
        const val ONE_SHOT_MAX_WINDOW_MS = 30_000L
        const val ONE_SHOT_FAILURE_COOLDOWN_MS = 60_000L
        const val GPS_ACQUIRE_INTERVAL_MS = 1_000L
        const val MIN_DUTY_SLEEP_MS = 60_000L
        const val MAX_DUTY_SLEEP_MS = 1_800_000L
        const val CONTINUOUS_NO_FIX_TIMEOUT_MS = 45_000L
        const val UNFIXED_RESET_GAP_MS = 15_000L
        const val MAX_FIX_AGE_FOR_POLICY_MS = 30_000L
        const val GOOD_GPS_ACCURACY_M = 50f
        const val NETWORK_OFF_GPS_ACCURACY_M = 10f
        const val NETWORK_OFF_GPS_AGE_MS = 5_000L
        const val STATIONARY_DISTANCE_M = 25f
        const val STILL_FIXES_FOR_STATIONARY = 2
        const val INDOOR_FAILURES_FOR_STATIONARY = 2
        const val SCREEN_ON_MAX_INDOOR_FAILURES = 2
        const val SCREEN_ON_MAX_BACKOFF_MS = 180_000L
        const val INDOOR_WIFI_ACCURACY_M = 25f
        const val INDOOR_WIFI_FRESH_MS = 120_000L
        const val NETWORK_MOVE_DISTANCE_M = 100f
        const val MIN_MOTION_REPROBE_GAP_MS = 120_000L
        const val NO_MOTION_SENSOR_RECOVERY_MS = 900_000L
        const val STATIONARY_NETWORK_MIN_INTERVAL_MS = 180_000L
        const val DOZE_NETWORK_MIN_INTERVAL_MS = 900_000L
        val INDOOR_BACKOFF_MS = longArrayOf(120_000L, 300_000L, 900_000L, 1_800_000L)

        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val sinLat = sin(dLat / 2.0)
            val sinLon = sin(dLon / 2.0)
            val a = sinLat * sinLat + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sinLon * sinLon
            return (2.0 * r * asin(min(1.0, sqrt(a)))).toFloat()
        }
    }
}
