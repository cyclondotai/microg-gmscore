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
        val deviceOrientationActive: Boolean,
        val screenOn: Boolean,
        val deviceIdle: Boolean,
    )

    data class Plan(
        val gpsIntervalMs: Long,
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
    private var continuousNoFixSinceMs: Long? = null
    private var nextGpsAllowedAtMs: Long = 0L
    private var lastGpsFix: FixSample? = null
    private var lastNetworkFix: FixSample? = null
    private var lastStationaryReference: FixSample? = null
    private var stillFixes: Int = 0

    fun evaluate(nowMs: Long, demand: Demand): Plan {
        val gpsDemanded = demand.gpsRequestedIntervalMs != Long.MAX_VALUE
        val networkDemanded = demand.networkRequestedIntervalMs != Long.MAX_VALUE

        if (!gpsDemanded) {
            acquireStartedAtMs = null
            continuousNoFixSinceMs = null
            val netInterval = effectiveNetworkInterval(
                requested = demand.networkRequestedIntervalMs,
                screenOn = demand.screenOn,
                deviceIdle = demand.deviceIdle,
                hasFastBinderRequest = demand.hasFastBinderRequest,
                hasGpsContinuous = false,
            )
            val armMotion = networkDemanded && !demand.screenOn && (stationary || demand.deviceIdle)
            return finish(Plan(Long.MAX_VALUE, netInterval, null, armMotion, GpsMode.OFF))
        }

        // Foreground interactive navigation, orientation sensor, or active moving fast-interval tracking.
        val allowContinuous = demand.deviceOrientationActive ||
            (demand.hasFastBinderRequest && demand.screenOn) ||
            (demand.hasFastBinderRequest && !demand.deviceIdle && !stationary && indoorFailures == 0)

        if (allowContinuous) {
            acquireStartedAtMs = null
            val screenOffContinuous = !demand.screenOn && !demand.deviceOrientationActive
            if (screenOffContinuous) {
                val since = continuousNoFixSinceMs ?: nowMs.also { continuousNoFixSinceMs = it }
                val lastFixAge = lastGpsFix?.let { nowMs - it.elapsedMs } ?: Long.MAX_VALUE
                if (lastFixAge < CONTINUOUS_NO_FIX_TIMEOUT_MS) {
                    continuousNoFixSinceMs = nowMs
                } else if (nowMs - since >= CONTINUOUS_NO_FIX_TIMEOUT_MS) {
                    // Screen-off fast request got no GPS fix for 45s (e.g. locked indoors):
                    // drop into indoor duty-cycling instead of keeping GNSS on forever.
                    continuousNoFixSinceMs = null
                    recordIndoorFailure(nowMs, screenOn = false)
                    return evaluate(nowMs, demand)
                }
                val watchdogDelay = CONTINUOUS_NO_FIX_TIMEOUT_MS - (nowMs - continuousNoFixSinceMs!!)
                return finish(
                    Plan(
                        gpsIntervalMs = demand.gpsRequestedIntervalMs,
                        networkIntervalMs = demand.networkRequestedIntervalMs,
                        nextEvaluationDelayMs = max(1_000L, watchdogDelay),
                        armSignificantMotion = false,
                        mode = GpsMode.CONTINUOUS,
                    )
                )
            }
            continuousNoFixSinceMs = null
            return finish(
                Plan(
                    gpsIntervalMs = demand.gpsRequestedIntervalMs,
                    networkIntervalMs = demand.networkRequestedIntervalMs,
                    nextEvaluationDelayMs = null,
                    armSignificantMotion = false,
                    mode = GpsMode.CONTINUOUS,
                )
            )
        }

        continuousNoFixSinceMs = null

        // Deep Doze: keep GPS completely off and throttle background network scans.
        if (demand.deviceIdle) {
            acquireStartedAtMs = null
            val netInterval = effectiveNetworkInterval(
                requested = demand.networkRequestedIntervalMs,
                screenOn = false,
                deviceIdle = true,
                hasFastBinderRequest = false,
                hasGpsContinuous = false,
            )
            return finish(Plan(Long.MAX_VALUE, netInterval, null, armSignificantMotion = true, mode = GpsMode.DOZE_PAUSED))
        }

        // Screen-off stationary: pause GPS completely and let hardware Significant Motion wake us on movement.
        if (!demand.screenOn && stationary) {
            acquireStartedAtMs = null
            val netInterval = effectiveNetworkInterval(
                requested = demand.networkRequestedIntervalMs,
                screenOn = false,
                deviceIdle = false,
                hasFastBinderRequest = false,
                hasGpsContinuous = false,
            )
            return finish(Plan(Long.MAX_VALUE, netInterval, null, armSignificantMotion = true, mode = GpsMode.STATIONARY_PAUSED))
        }

        val netInterval = effectiveNetworkInterval(
            requested = demand.networkRequestedIntervalMs,
            screenOn = demand.screenOn,
            deviceIdle = false,
            hasFastBinderRequest = demand.hasFastBinderRequest && demand.screenOn,
            hasGpsContinuous = false,
        )

        // Indoor accurate Wi-Fi substitution while screen-off: if GPS already failed here and
        // Wi-Fi already gives <= 25m accuracy, avoid waking the GNSS chip during backoff.
        if (!demand.screenOn && indoorFailures > 0 && nowMs < nextGpsAllowedAtMs) {
            val netFix = lastNetworkFix
            val maxNetAge = max(demand.gpsRequestedIntervalMs, INDOOR_WIFI_FRESH_MS)
            if (netFix != null && nowMs - netFix.elapsedMs <= maxNetAge && netFix.accuracyM <= INDOOR_WIFI_ACCURACY_M) {
                acquireStartedAtMs = null
                return finish(
                    Plan(
                        gpsIntervalMs = Long.MAX_VALUE,
                        networkIntervalMs = netInterval,
                        nextEvaluationDelayMs = max(1_000L, nextGpsAllowedAtMs - nowMs),
                        armSignificantMotion = true,
                        mode = GpsMode.INDOOR_WIFI,
                    )
                )
            }
        }

        // Duty-cycled sleep window between GPS probes (also reuse a recent good GPS fix from foreground).
        val freshGpsUntilMs = lastGpsFix
            ?.takeIf { it.accuracyM <= GOOD_GPS_ACCURACY_M }
            ?.let { it.elapsedMs + demand.gpsRequestedIntervalMs.coerceIn(MIN_DUTY_SLEEP_MS, MAX_DUTY_SLEEP_MS) }
            ?: 0L
        val sleepUntilMs = max(nextGpsAllowedAtMs, if (acquireStartedAtMs == null) freshGpsUntilMs else 0L)
        if (nowMs < sleepUntilMs) {
            acquireStartedAtMs = null
            return finish(
                Plan(
                    gpsIntervalMs = Long.MAX_VALUE,
                    networkIntervalMs = netInterval,
                    nextEvaluationDelayMs = max(1_000L, sleepUntilMs - nowMs),
                    armSignificantMotion = !demand.screenOn,
                    mode = GpsMode.DUTY_SLEEP,
                )
            )
        }

        // Duty-cycled GPS acquisition window: turn GPS on briefly, then shut it back off.
        val started = acquireStartedAtMs ?: nowMs.also { acquireStartedAtMs = it }
        val elapsed = nowMs - started
        if (elapsed >= GPS_ACQUIRE_WINDOW_MS) {
            acquireStartedAtMs = null
            recordIndoorFailure(nowMs, demand.screenOn)
            return evaluate(nowMs, demand)
        }

        val remaining = max(1_000L, GPS_ACQUIRE_WINDOW_MS - elapsed)
        val acquireInterval = min(demand.gpsRequestedIntervalMs, GPS_ACQUIRE_INTERVAL_MS)
        return finish(
            Plan(
                gpsIntervalMs = acquireInterval,
                networkIntervalMs = netInterval,
                nextEvaluationDelayMs = remaining,
                armSignificantMotion = false,
                mode = GpsMode.DUTY_ACQUIRE,
            )
        )
    }

    fun onGpsFix(fix: FixSample, nowMs: Long, gpsRequestedIntervalMs: Long, screenOn: Boolean) {
        val prevRef = lastStationaryReference
        lastGpsFix = fix
        indoorFailures = 0
        continuousNoFixSinceMs = nowMs

        if (fix.accuracyM <= GOOD_GPS_ACCURACY_M) {
            if (prevRef != null) {
                val movedM = distanceMeters(prevRef.lat, prevRef.lon, fix.lat, fix.lon)
                if (movedM > STATIONARY_DISTANCE_M) {
                    stationary = false
                    stillFixes = 0
                    lastStationaryReference = fix
                } else if (!screenOn && fix.elapsedMs - prevRef.elapsedMs >= MIN_DUTY_SLEEP_MS) {
                    stillFixes++
                    if (stillFixes >= STILL_FIXES_FOR_STATIONARY) {
                        stationary = true
                    }
                }
            } else {
                lastStationaryReference = fix
            }

            if (acquireStartedAtMs != null) {
                // Got a good fix inside a duty-cycled acquire window: shut GPS down immediately.
                acquireStartedAtMs = null
                val sleepMs = gpsRequestedIntervalMs.coerceIn(MIN_DUTY_SLEEP_MS, MAX_DUTY_SLEEP_MS)
                nextGpsAllowedAtMs = nowMs + sleepMs
            }
        }
    }

    fun onNetworkFix(fix: FixSample, nowMs: Long): Boolean {
        val prev = lastNetworkFix
        lastNetworkFix = fix
        if (prev != null) {
            val movedM = distanceMeters(prev.lat, prev.lon, fix.lat, fix.lon)
            val threshold = max(NETWORK_MOVE_DISTANCE_M, prev.accuracyM + fix.accuracyM)
            if (movedM > threshold) {
                wakeForMotion(nowMs)
                return true
            }
        }
        return false
    }

    fun onSignificantMotion(nowMs: Long) {
        wakeForMotion(nowMs)
    }

    fun onScreenChanged(screenOn: Boolean, nowMs: Long) {
        if (screenOn) {
            stationary = false
            stillFixes = 0
            continuousNoFixSinceMs = null
        } else {
            continuousNoFixSinceMs = nowMs
        }
    }

    fun onDeviceIdleChanged(deviceIdle: Boolean, nowMs: Long) {
        if (deviceIdle) {
            stationary = true
            acquireStartedAtMs = null
            continuousNoFixSinceMs = null
        } else if (!stationary) {
            nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
        }
    }

    fun reset() {
        stationary = false
        indoorFailures = 0
        lastMode = GpsMode.OFF
        acquireStartedAtMs = null
        continuousNoFixSinceMs = null
        nextGpsAllowedAtMs = 0L
        lastGpsFix = null
        lastNetworkFix = null
        lastStationaryReference = null
        stillFixes = 0
    }

    fun summary(nowMs: Long): String {
        val nextIn = if (nextGpsAllowedAtMs > nowMs) "${(nextGpsAllowedAtMs - nowMs) / 1000}s" else "now"
        return "mode=$lastMode stationary=$stationary indoorFailures=$indoorFailures nextGpsIn=$nextIn"
    }

    private fun recordIndoorFailure(nowMs: Long, screenOn: Boolean) {
        indoorFailures++
        val backoff = INDOOR_BACKOFF_MS[(indoorFailures - 1).coerceAtMost(INDOOR_BACKOFF_MS.lastIndex)]
        nextGpsAllowedAtMs = nowMs + backoff
        if (!screenOn && indoorFailures >= INDOOR_FAILURES_FOR_STATIONARY) {
            stationary = true
        }
    }

    private fun wakeForMotion(nowMs: Long) {
        stationary = false
        stillFixes = 0
        indoorFailures = 0
        nextGpsAllowedAtMs = min(nextGpsAllowedAtMs, nowMs)
        lastStationaryReference = null
    }

    private fun effectiveNetworkInterval(
        requested: Long,
        screenOn: Boolean,
        deviceIdle: Boolean,
        hasFastBinderRequest: Boolean,
        hasGpsContinuous: Boolean,
    ): Long {
        if (requested == Long.MAX_VALUE || hasGpsContinuous) return requested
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
        const val GPS_ACQUIRE_INTERVAL_MS = 1_000L
        const val MIN_DUTY_SLEEP_MS = 60_000L
        const val MAX_DUTY_SLEEP_MS = 1_800_000L
        const val CONTINUOUS_NO_FIX_TIMEOUT_MS = 45_000L
        const val GOOD_GPS_ACCURACY_M = 50f
        const val STATIONARY_DISTANCE_M = 25f
        const val STILL_FIXES_FOR_STATIONARY = 2
        const val INDOOR_FAILURES_FOR_STATIONARY = 2
        const val INDOOR_WIFI_ACCURACY_M = 25f
        const val INDOOR_WIFI_FRESH_MS = 120_000L
        const val NETWORK_MOVE_DISTANCE_M = 100f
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
