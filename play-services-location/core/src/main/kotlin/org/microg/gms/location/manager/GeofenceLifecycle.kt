/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Geofence
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal const val GEOFENCE_MAX_FIX_AGE_MS = 120_000L
internal const val GEOFENCE_PASSIVE_MIN_UPDATE_INTERVAL_MS = 5_000L
internal const val GEOFENCE_DELIVERY_WAKE_TIMEOUT_MS = 10_000L
internal const val GEOFENCE_MAX_WAKE_TIMEOUT_MS = 30_000L

// Reuse 1 Hz GPS with some timestamp jitter. This never starts GPS on its own.
private const val FAST_PASSIVE_INTERVAL_MS = 750L
private const val FIRST_FIX_TRAVEL_MPS = 40f
private const val DWELL_ACQUISITION_LEAD_MS = 4_000L
private const val GEOFENCE_MAX_PER_OWNER = 100
private const val GEOFENCE_MAX_TOTAL = 500
private const val GEOFENCE_MAX_DESTINATIONS_PER_OWNER = 5
private const val GEOFENCE_DEFAULT_RESPONSIVENESS_MS = 60_000L
private const val GEOFENCE_MIN_SAMPLING_LOCATION_AGE_MS = 300_000L

private val TRANSIENT_CANCEL_BACKOFF_MS = longArrayOf(5_000L, 15_000L, 60_000L, 300_000L)
private val BLOCKED_RECOVERY_BACKOFF_MS = longArrayOf(15_000L, 60_000L, 300_000L, 900_000L)
private val DWELL_PROBE_BACKOFF_MS = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L)

// Charging precedes dispatch and the final fix may arrive as GPS is being stopped.
// This allowance only associates an exit with the probe, never extends GPS acquisition.
private const val PROBE_DELIVERY_SLACK_MS = 5_000L

/** Owner-wide safety cap on high-accuracy probes, on top of each fence's own cooldown. */
internal const val GEOFENCE_PROBE_WINDOW_MS = 600_000L
internal const val GEOFENCE_PROBE_MAX_PER_WINDOW = 3
internal const val GEOFENCE_PROBE_MIN_SPACING_MS = 60_000L

internal data class GeofenceOwner(
    val packageName: String,
    val uid: Int,
)

internal data class GeofenceSpec(
    val requestId: String,
    val latitude: Double,
    val longitude: Double,
    val radius: Float,
    val expirationTime: Long,
    val transitionTypes: Int,
    val notificationResponsiveness: Int,
    val loiteringDelay: Int,
    val regionType: Int = 1,
)

internal data class GeofenceFix<L>(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val hasAccuracy: Boolean,
    val elapsedMs: Long,
    val raw: L,
    /** Wall-clock time of the fix, 0 when unknown. Only reported in diagnostics. */
    val timeMs: Long = 0L,
    /** Blended from two real fixes by the network provider: never indoor evidence of its own. */
    val interpolated: Boolean = false,
)

/**
 * In-memory evidence about one fence since it was registered in this process. Never persisted:
 * it describes what this service has seen, not the fence's state.
 */
internal data class GeofenceDiagnostics(
    val ambiguousCount: Int = 0,
    val lastAccuracyM: Float? = null,
    val lastDistanceM: Float? = null,
    /** Wall clock, 0 when unknown. */
    val lastFixAtMs: Long = 0L,
    val pendingConfirm: Boolean = false,
) {
    /**
     * The fields of the `ai.cyclon.core.GEOFENCES_V1` `stats` reply, in Bundle types (Int, Float, Long, Boolean).
     * A value that is unknown is left out rather than sent as 0 or NaN.
     */
    fun statsFields(inside: Boolean?): Map<String, Any> = buildMap {
        put("ambiguousCount", ambiguousCount)
        lastAccuracyM?.takeIf { it.isFinite() }?.let { put("lastAccuracyM", it) }
        lastDistanceM?.takeIf { it.isFinite() }?.let { put("lastDistanceM", it) }
        if (lastFixAtMs > 0L) put("lastFixAt", lastFixAtMs)
        put("pendingConfirm", pendingConfirm)
        inside?.let { put("inside", it) }
    }
}

/** What one high-accuracy probe spent: its time and each charged fence's previous cooldown stamp. */
internal data class GeofenceProbeCharge(val atMs: Long, val previous: Map<String, Long?>)

/**
 * High-accuracy probe budget of one owner: each fence has its own cooldown ([geofenceProbeCooldownMs]), so a
 * fence that stays ambiguous (indoors at home) cannot starve the owner's other fences,
 * while the owner as a whole gets at most [GEOFENCE_PROBE_MAX_PER_WINDOW] probes per
 * [GEOFENCE_PROBE_WINDOW_MS], [GEOFENCE_PROBE_MIN_SPACING_MS] apart. The owner-wide history outlives the
 * owner's fences, so removing and adding fences cannot reset it.
 */
internal class GeofenceProbeBudget {
    private val lastProbeByFence = HashMap<String, Long>()
    private val recent = ArrayDeque<Long>()

    fun fenceReady(nowMs: Long, fenceId: String, cooldownMs: Long = GEOFENCE_CONFIRMATION_COOLDOWN_MS): Boolean =
        geofenceCanProbe(nowMs, lastProbeByFence[fenceId], cooldownMs)

    // Compare receipt times on both sides. A fresh GPS measurement can predate the
    // charge when it follows a delayed network scan.
    fun recentlyProbedStay(fenceId: String, enteredAt: Long, nowMs: Long): Boolean {
        val chargedAt = lastProbeByFence[fenceId] ?: return false
        return chargedAt > enteredAt && nowMs - chargedAt in 0L..(GEOFENCE_CONFIRMATION_DURATION_MS + PROBE_DELIVERY_SLACK_MS)
    }

    // A probe that found the device outside cannot also check the next arrival. Permit one
    // recheck after the pause, still subject to owner spacing and cap. A new charge consumes it.
    fun canRecheck(fenceId: String, state: GeofenceState, elapsedMs: Long): Boolean {
        val until = state.indoorSuppressedUntilMs
        return until > 0L && elapsedMs >= until && (lastProbeByFence[fenceId] ?: return false) < until
    }

    fun spacingLimited(nowMs: Long): Boolean =
        recent.lastOrNull()?.let { nowMs - it < GEOFENCE_PROBE_MIN_SPACING_MS } == true

    fun ownerReady(nowMs: Long): Boolean {
        while (recent.isNotEmpty() && nowMs - recent.first() >= GEOFENCE_PROBE_WINDOW_MS) recent.removeFirst()
        return recent.size < GEOFENCE_PROBE_MAX_PER_WINDOW && !spacingLimited(nowMs)
    }

    /**
     * Spends one probe when one of [fenceIds] is out of its cooldown ([cooldownMs] of each) and the owner is
     * under its cap, and charges all of [fenceIds]: the one fix the probe returns is judged against each of
     * them. Returns null, and spends nothing, otherwise.
     */
    fun tryAcquire(
        nowMs: Long,
        fenceIds: Collection<String>,
        cooldownMs: (String) -> Long = { GEOFENCE_CONFIRMATION_COOLDOWN_MS },
    ): GeofenceProbeCharge? {
        if (fenceIds.none { fenceReady(nowMs, it, cooldownMs(it)) } || !ownerReady(nowMs)) return null
        val previous = fenceIds.associateWith { lastProbeByFence[it] }
        for (id in fenceIds) lastProbeByFence[id] = nowMs
        recent.addLast(nowMs)
        return GeofenceProbeCharge(nowMs, previous)
    }

    /** Gives back a [charge] whose probe never ran. Later charges of the same fences are kept. */
    fun release(charge: GeofenceProbeCharge) {
        for ((id, previous) in charge.previous) {
            if (lastProbeByFence[id] != charge.atMs) continue
            if (previous == null) lastProbeByFence.remove(id) else lastProbeByFence[id] = previous
        }
        val index = recent.lastIndexOf(charge.atMs)
        if (index >= 0) recent.removeAt(index)
    }

    /** Forgets the cooldowns of fences that are gone; the owner-wide history stays. */
    fun retain(fenceIds: Set<String>) {
        lastProbeByFence.keys.retainAll(fenceIds)
    }

    /** True when nothing in this budget still limits a probe at [nowMs]: it can be dropped. */
    fun isIdle(nowMs: Long): Boolean {
        lastProbeByFence.values.removeAll { geofenceCanProbe(nowMs, it, GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS) }
        return lastProbeByFence.isEmpty() && ownerReady(nowMs) && recent.isEmpty()
    }
}

internal data class GeofenceRecord<P, F>(
    val owner: GeofenceOwner,
    val destination: P,
    val spec: GeofenceSpec,
    val initialTrigger: Int,
    val payload: F,
    val state: GeofenceState = GeofenceState(),
) {
    val key: Pair<String, String>
        get() = owner.packageName to spec.requestId
}

internal data class GeofenceDelivery<P, L, F>(
    val destination: P,
    val transitionType: Int,
    val triggeringLocation: L,
    val fences: List<F>,
)

internal enum class GeofenceOwnerAccess {
    ALLOWED,
    BLOCKED,
    REMOVED,
}

internal interface GeofenceEnvironment {
    val ownAvailable: Boolean
    fun ownerAccess(owner: GeofenceOwner): GeofenceOwnerAccess
}

internal enum class GeofenceProbeReason {
    AMBIGUOUS,
    APPROACH,
    DWELL_CONFIRMATION,
    RECOVERY,
}

internal data class GeofenceProbeRequest(
    val ownerPackage: String,
    val reason: GeofenceProbeReason,
    val targetElapsedMs: Long? = null,
    /** The budget this probe spent; give it back with [GeofenceLifecycleEngine.releaseProbe] if it never runs. */
    val charge: GeofenceProbeCharge? = null,
)

internal data class GeofenceSamplerRequest(
    val ownerPackage: String,
    val plan: GeofenceSamplingPlan,
    val minUpdateIntervalMs: Long,
)

internal data class GeofenceStepOutcome<P, L, F>(
    val deliveries: List<GeofenceDelivery<P, L, F>> = emptyList(),
    val saved: List<GeofenceRecord<P, F>> = emptyList(),
    val removedKeys: List<Pair<String, String>> = emptyList(),
    val probeRequests: List<GeofenceProbeRequest> = emptyList(),
    val desiredSamplers: Map<String, GeofenceSamplerRequest> = emptyMap(),
    val nextDeadlineElapsedMs: Long? = null,
    val hasEntries: Boolean = false,
)

internal enum class GeofenceAddError {
    INSUFFICIENT_LOCATION_PERMISSION,
    NOT_AVAILABLE,
    TOO_MANY_GEOFENCES,
    TOO_MANY_PENDING_INTENTS,
    DEVELOPER_ERROR,
}

internal sealed class GeofenceAddResult<P, L, F> {
    data class Rejected<P, L, F>(
        val error: GeofenceAddError,
        val outcome: GeofenceStepOutcome<P, L, F>? = null,
    ) : GeofenceAddResult<P, L, F>()

    data class Accepted<P, L, F>(
        val outcome: GeofenceStepOutcome<P, L, F>,
        val previousEntries: Map<String, GeofenceRecord<P, F>?>,
        /** Diagnostics of replaced fences, for [GeofenceLifecycleEngine.rollbackAdd]. */
        val previousDiagnostics: Map<String, GeofenceDiagnostics> = emptyMap(),
    ) : GeofenceAddResult<P, L, F>()
}

internal interface WakeLockAdapter {
    fun acquire(timeoutMs: Long)
    fun release()
}

/**
 * Coordinates overlapping bounded CPU wake leases across deadline wakes, location evaluation,
 * and asynchronous PendingIntent delivery completion, with idempotent release and hard ceiling.
 */
internal class WakeLeaseGate(
    private val wakeLock: WakeLockAdapter,
    private val defaultTimeoutMs: Long = GEOFENCE_DELIVERY_WAKE_TIMEOUT_MS,
) {
    private val lock = Any()
    private var nextId = 1L
    private val activeLeases = mutableMapOf<Long, Long>()
    private var held = false

    fun acquire(nowMs: Long, timeoutMs: Long = defaultTimeoutMs): Long {
        val boundMs = timeoutMs.coerceIn(1_000L, GEOFENCE_MAX_WAKE_TIMEOUT_MS)
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val id = nextId++
            val expiry = safeAdd(nowMs, boundMs)
            activeLeases[id] = expiry
            val maxExpiry = activeLeases.values.maxOrNull() ?: expiry
            val osTimeoutMs = (maxExpiry - nowMs).coerceIn(1_000L, GEOFENCE_MAX_WAKE_TIMEOUT_MS)
            wakeLock.acquire(osTimeoutMs)
            held = true
            return id
        }
    }

    fun release(leaseId: Long, nowMs: Long) {
        synchronized(lock) {
            activeLeases.remove(leaseId)
            pruneExpiredLocked(nowMs)
            if (held && activeLeases.isEmpty()) {
                held = false
                wakeLock.release()
            }
        }
    }

    fun pruneExpired(nowMs: Long) {
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            if (held && activeLeases.isEmpty()) {
                held = false
                wakeLock.release()
            }
        }
    }

    fun releaseAll() {
        synchronized(lock) {
            activeLeases.clear()
            if (held) {
                held = false
                wakeLock.release()
            }
        }
    }

    fun activeCount(): Int = synchronized(lock) { activeLeases.size }

    fun isHeld(): Boolean = synchronized(lock) { held }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = activeLeases.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= nowMs) {
                iterator.remove()
            }
        }
    }
}

/**
 * Pure monotonic-clock geofence lifecycle engine shared by [GeofenceManager] and host unit tests.
 *
 * Manages registration preservation on unchanged replacement, transient unavailability and
 * temporary AppOps suspension/recovery without destroying registrations, chronological batch evaluation,
 * fresh post-deadline positive dwell confirmation, passive update floor, and earliest wakeup
 * deadline computation without periodic idle polling.
 */
internal class GeofenceLifecycleEngine<P, L, F>(
    private val distanceMeters: (Double, Double, Double, Double) -> Float = ::haversineDistanceMeters,
) {
    private data class OwnerRuntime<L>(
        var lastFix: GeofenceFix<L>? = null,
        var motion: GeofenceMotion? = null,
        var firstFix: Boolean = false,
        var fastUntilMs: Long = Long.MIN_VALUE,
        var preparedDwellAtMs: Long = Long.MIN_VALUE,
        var lastAcceptedFixElapsedMs: Long = Long.MIN_VALUE,
        var minFixElapsedMs: Long = Long.MIN_VALUE,
        var lastPlan: GeofenceSamplingPlan? = null,
        var blocked: Boolean = false,
        var locationAvailable: Boolean = true,
        var recoveryAttempts: Int = 0,
        var recoveryRetryAtMs: Long? = null,
        var dwellProbeAttempts: Int = 0,
        var lastDwellProbeAtMs: Long = Long.MIN_VALUE,
        var nextDwellProbeAtMs: Long? = null,
    ) {
        fun clearTrack() {
            lastFix = null
            motion = null
            fastUntilMs = Long.MIN_VALUE
            preparedDwellAtMs = Long.MIN_VALUE
        }
    }

    private val entries = LinkedHashMap<Pair<String, String>, GeofenceRecord<P, F>>()
    private val runtimes = mutableMapOf<String, OwnerRuntime<L>>()
    private val diagnostics = HashMap<Pair<String, String>, GeofenceDiagnostics>()
    // By owner package. Kept apart from the runtimes, which go with the owner's last fence.
    private val probeBudgets = HashMap<String, GeofenceProbeBudget>()
    private var globalBlocked: Boolean = false
    private var globalRecoveryAttempts: Int = 0
    private var globalRecoveryRetryAtMs: Long? = null

    fun hasEntries(): Boolean = entries.isNotEmpty()

    fun hasOwner(ownerPackage: String): Boolean = entries.values.any { it.owner.packageName == ownerPackage }

    fun getRecord(ownerPackage: String, requestId: String): GeofenceRecord<P, F>? = entries[ownerPackage to requestId]

    fun allRecords(): List<GeofenceRecord<P, F>> = entries.values.toList()

    /** What this process has seen of [requestId] as of [nowMs]; null when [ownerPackage] holds no such fence. */
    fun diagnostics(ownerPackage: String, requestId: String, nowMs: Long): GeofenceDiagnostics? {
        val record = entries[ownerPackage to requestId] ?: return null
        return (diagnostics[record.key] ?: GeofenceDiagnostics()).copy(pendingConfirm = geofenceIndoorPending(record.state, nowMs))
    }

    /** The `stats` reply fields for [owner]'s fence [requestId], or null when that owner (package and uid) holds none. */
    fun stats(owner: GeofenceOwner, requestId: String, nowMs: Long): Map<String, Any>? {
        val record = entries[owner.packageName to requestId]?.takeIf { it.owner.uid == owner.uid } ?: return null
        return diagnostics(owner.packageName, requestId, nowMs)?.statsFields(record.state.inside)
    }

    /** Gives back the budget of a [probe] that was not dispatched, so it does not cost a 10 minute cooldown. */
    fun releaseProbe(probe: GeofenceProbeRequest) {
        val charge = probe.charge ?: return
        probeBudgets[probe.ownerPackage]?.release(charge)
    }

    fun restoreEntry(record: GeofenceRecord<P, F>, nowMs: Long, env: GeofenceEnvironment): Boolean {
        if (isExpired(record.spec, nowMs)) return false
        if (env.ownerAccess(record.owner) == GeofenceOwnerAccess.REMOVED) return false
        if (record.key !in entries) entries[record.key] = record
        runtimes.getOrPut(record.owner.packageName) { OwnerRuntime() }
        return true
    }

    fun add(
        owner: GeofenceOwner,
        destination: P,
        fences: List<Pair<GeofenceSpec, F>>,
        initialTrigger: Int,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceAddResult<P, L, F> {
        val access = env.ownerAccess(owner)
        if (access != GeofenceOwnerAccess.ALLOWED) {
            return GeofenceAddResult.Rejected(GeofenceAddError.INSUFFICIENT_LOCATION_PERMISSION)
        }
        if (!env.ownAvailable) {
            return GeofenceAddResult.Rejected(GeofenceAddError.NOT_AVAILABLE)
        }
        if (fences.size > GEOFENCE_MAX_PER_OWNER) {
            return GeofenceAddResult.Rejected(GeofenceAddError.TOO_MANY_GEOFENCES)
        }
        if (fences.isEmpty() || fences.any { !isValidSpec(it.first) }) {
            return GeofenceAddResult.Rejected(GeofenceAddError.DEVELOPER_ERROR)
        }

        val removedKeys = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removedKeys)

        val ownerEntries = entries.values.filter { it.owner.packageName == owner.packageName }
        val replacementIds = fences.map { it.first.requestId }.toSet()
        val keptOwnerEntries = ownerEntries.filter { it.spec.requestId !in replacementIds }
        val newOwnerCount = keptOwnerEntries.size + replacementIds.size
        val newTotalCount = entries.size - (ownerEntries.size - keptOwnerEntries.size) + replacementIds.size
        if (newOwnerCount > GEOFENCE_MAX_PER_OWNER || newTotalCount > GEOFENCE_MAX_TOTAL) {
            val cleanup = if (removedKeys.isNotEmpty()) {
                buildOutcome(nowMs, env, removedKeys = removedKeys, allowImmediateRecovery = false)
            } else {
                null
            }
            return GeofenceAddResult.Rejected(GeofenceAddError.TOO_MANY_GEOFENCES, cleanup)
        }
        val destinationsCount = (keptOwnerEntries.map { it.destination } + destination).toSet().size
        if (destinationsCount > GEOFENCE_MAX_DESTINATIONS_PER_OWNER) {
            val cleanup = if (removedKeys.isNotEmpty()) {
                buildOutcome(nowMs, env, removedKeys = removedKeys, allowImmediateRecovery = false)
            } else {
                null
            }
            return GeofenceAddResult.Rejected(GeofenceAddError.TOO_MANY_PENDING_INTENTS, cleanup)
        }

        val before = replacementIds.associateWith { entries[owner.packageName to it] }
        val replacedDiagnostics = HashMap<String, GeofenceDiagnostics>()
        val savedByKey = LinkedHashMap<Pair<String, String>, GeofenceRecord<P, F>>()
        var anyChangedReplacement = false
        for ((spec, payload) in fences) {
            val key = owner.packageName to spec.requestId
            val previous = before[spec.requestId]
            val preserve = shouldPreserveState(previous, owner, destination, spec, nowMs)
            if (previous != null && !preserve) {
                anyChangedReplacement = true
            }
            val nextState = if (preserve) previous!!.state else GeofenceState()
            if (!preserve) diagnostics.remove(key)?.let { replacedDiagnostics[spec.requestId] = it }
            val record = GeofenceRecord(owner, destination, spec, initialTrigger, payload, nextState)
            entries[key] = record
            savedByKey[key] = record
        }

        val rt = runtimes.getOrPut(owner.packageName) { OwnerRuntime() }
        if (rt.blocked) {
            rt.minFixElapsedMs = maxOf(rt.minFixElapsedMs, nowMs)
        }
        rt.blocked = false
        rt.recoveryAttempts = 0
        rt.recoveryRetryAtMs = null
        if (anyChangedReplacement) {
            rt.dwellProbeAttempts = 0
            rt.nextDwellProbeAtMs = null
        }

        val outcome = buildOutcome(
            nowMs = nowMs,
            env = env,
            saved = savedByKey.values.toList(),
            removedKeys = removedKeys,
            allowImmediateRecovery = true,
        )
        return GeofenceAddResult.Accepted(outcome, before, replacedDiagnostics)
    }

    fun rollbackAdd(
        ownerPackage: String,
        previousEntries: Map<String, GeofenceRecord<P, F>?>,
        nowMs: Long,
        env: GeofenceEnvironment,
        previousDiagnostics: Map<String, GeofenceDiagnostics> = emptyMap(),
    ): GeofenceStepOutcome<P, L, F> {
        val saved = mutableListOf<GeofenceRecord<P, F>>()
        val removed = mutableListOf<Pair<String, String>>()
        for ((id, previous) in previousEntries) {
            val key = ownerPackage to id
            entries.remove(key)
            if (previous != null && !isExpired(previous.spec, nowMs)) {
                entries[key] = previous
                previousDiagnostics[id]?.let { diagnostics[key] = it }
                saved += previous
            } else {
                removed += key
            }
        }
        cleanupEmptyRuntimes()
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            saved = saved,
            removedKeys = removed,
            allowImmediateRecovery = false,
        )
    }

    fun remove(
        owner: GeofenceOwner,
        requestIds: Set<String>,
        destination: P?,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        val matching = entries.values.filter {
            it.owner.packageName == owner.packageName &&
                it.owner.uid == owner.uid &&
                (it.spec.requestId in requestIds || (destination != null && it.destination == destination))
        }.map { it.key }
        for (key in matching) {
            if (entries.remove(key) != null) removed += key
        }
        cleanupEmptyRuntimes()
        return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
    }

    fun removeAll(
        owner: GeofenceOwner,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        val matching = entries.values.filter {
            it.owner.packageName == owner.packageName && it.owner.uid == owner.uid
        }.map { it.key }
        for (key in matching) {
            if (entries.remove(key) != null) removed += key
        }
        cleanupEmptyRuntimes()
        return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
    }

    fun onDestinationCanceled(
        destination: P,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        val matching = entries.values.filter { it.destination == destination }.map { it.key }
        for (key in matching) {
            if (entries.remove(key) != null) removed += key
        }
        cleanupEmptyRuntimes()
        return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
    }

    fun onLocationAvailabilityChanged(
        ownerPackage: String,
        available: Boolean,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        val probes = mutableListOf<GeofenceProbeRequest>()
        val rt = runtimes[ownerPackage]
        if (rt != null) {
            val wasUnavailable = !rt.locationAvailable
            rt.locationAvailable = available
            if (!available) {
                rt.clearTrack()
            } else if (wasUnavailable && env.ownAvailable && hasOwner(ownerPackage)) {
                val owner = entries.values.first { it.owner.packageName == ownerPackage }.owner
                if (env.ownerAccess(owner) == GeofenceOwnerAccess.ALLOWED) {
                    probes += GeofenceProbeRequest(ownerPackage, GeofenceProbeReason.RECOVERY)
                }
            }
        }
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            removedKeys = removed,
            extraProbes = probes,
            allowImmediateRecovery = available,
        )
    }

    fun onLocationBatch(
        ownerPackage: String,
        fixes: List<GeofenceFix<L>>,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)

        val ownerRecord = entries.values.firstOrNull { it.owner.packageName == ownerPackage }
        if (ownerRecord == null) {
            cleanupEmptyRuntimes()
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        val access = env.ownerAccess(ownerRecord.owner)
        if (access == GeofenceOwnerAccess.REMOVED) {
            removeOwnerEntries(ownerPackage, removed)
            cleanupEmptyRuntimes()
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        if (!env.ownAvailable || access == GeofenceOwnerAccess.BLOCKED) {
            // Honor temporary AppOps denial or location unavailability: drop fixes without destroying registrations.
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        val rt = runtimes.getOrPut(ownerPackage) { OwnerRuntime() }
        if (globalBlocked) {
            onGlobalRestored(nowMs)
        }
        if (rt.blocked) {
            rt.blocked = false
            rt.recoveryAttempts = 0
            rt.recoveryRetryAtMs = null
            rt.minFixElapsedMs = maxOf(rt.minFixElapsedMs, nowMs)
        }

        val deliveries = mutableListOf<GeofenceDelivery<P, L, F>>()
        val savedByKey = LinkedHashMap<Pair<String, String>, GeofenceRecord<P, F>>()

        val budget = probeBudgets.getOrPut(ownerPackage) { GeofenceProbeBudget() }
        val ambiguousFences = LinkedHashMap<String, Long>()
        val approachTargets = LinkedHashMap<String, Long>()
        val orderedFixes = fixes.sortedBy { it.elapsedMs }
        for (fix in orderedFixes) {
            if (fix.interpolated || !isValidAndFreshFix(fix, nowMs)) continue
            if (fix.elapsedMs <= rt.lastAcceptedFixElapsedMs) continue
            if (fix.elapsedMs < rt.minFixElapsedMs) continue

            ambiguousFences.clear()
            approachTargets.clear()
            rt.firstFix = rt.lastFix == null
            rt.motion = GeofenceMotion.between(rt.lastFix, fix)
            rt.lastAcceptedFixElapsedMs = fix.elapsedMs
            rt.lastFix = fix
            rt.locationAvailable = true
            rt.recoveryAttempts = 0
            rt.recoveryRetryAtMs = null

            val grouped = LinkedHashMap<Pair<P, Int>, MutableList<F>>()
            val ownerSnapshot = entries.values.filter { it.owner.packageName == ownerPackage }
            for (entry in ownerSnapshot) {
                if (isExpired(entry.spec, nowMs) || isExpired(entry.spec, fix.elapsedMs)) {
                    if (entries.remove(entry.key) != null) {
                        removed += entry.key
                        savedByKey.remove(entry.key)
                    }
                    continue
                }
                val distance = distanceMeters(fix.latitude, fix.longitude, entry.spec.latitude, entry.spec.longitude)
                recordDiagnostics(entry, fix, distance)
                var deferForRecheck = false
                if (geofenceNeedsConfirmation(distance, fix.accuracy, entry.spec.radius, entry.state, fix.elapsedMs)) {
                    val recheck = budget.canRecheck(entry.spec.requestId, entry.state, fix.elapsedMs) &&
                        geofenceIndoorCandidate(distance, fix.accuracy, entry.spec.radius)
                    // Start the pair on the fix that can actually request GPS. Wait out
                    // owner spacing, but never block arrivals for the whole ten-minute cap.
                    deferForRecheck = recheck && !budget.ownerReady(nowMs) &&
                        (budget.spacingLimited(nowMs) ||
                            fix.elapsedMs - entry.state.indoorSuppressedUntilMs < GEOFENCE_PROBE_MIN_SPACING_MS)
                    ambiguousFences[entry.spec.requestId] = if (recheck) 0L else {
                        geofenceProbeCooldownMs(distance, fix.accuracy, entry.spec.radius, entry.state, fix.elapsedMs)
                    }
                }
                if (entry.state.inside != true) {
                    val approach = rt.motion?.approach(fix, entry.spec, nowMs)
                    approach?.probeTargetMs?.let { approachTargets[entry.spec.requestId] = it }
                    // The owner may have spent its GPS budget on another, larger fence.
                    // Keep accepting passive fixes even if the next pair is too close to infer speed.
                    if (approach?.imminent == true && entry.spec.loiteringDelay > 0 &&
                        entry.spec.transitionTypes and Geofence.GEOFENCE_TRANSITION_DWELL != 0) {
                        rt.fastUntilMs = safeAdd(fix.elapsedMs, GEOFENCE_APPROACH_LIFETIME_MS)
                    }
                }
                val step = geofenceStep(
                    entry.state,
                    distance,
                    fix.accuracy,
                    entry.spec.radius,
                    fix.elapsedMs,
                    entry.spec.transitionTypes,
                    entry.initialTrigger,
                    entry.spec.loiteringDelay,
                    deferForRecheck = deferForRecheck,
                    recentStayProbe = entry.state.inside == true &&
                        budget.recentlyProbedStay(entry.spec.requestId, entry.state.enteredAt, nowMs),
                )
                if (step.state != entry.state) {
                    if (step.state.dwellArmed && entry.state.inside != true && fix.elapsedMs < rt.fastUntilMs) {
                        rt.fastUntilMs = safeAdd(fix.elapsedMs, GEOFENCE_APPROACH_LIFETIME_MS)
                    }
                    val updated = entry.copy(state = step.state)
                    entries[entry.key] = updated
                    // Evidence alone (a pending indoor fix, the last outside fix) is not worth rewriting the cache.
                    if (step.state.durable() != entry.state.durable() || entry.key in savedByKey) {
                        savedByKey[entry.key] = updated
                    }
                }
                for (transition in step.transitions) {
                    grouped.getOrPut(entry.destination to transition) { mutableListOf() }.add(entry.payload)
                }
            }
            for ((destination, fences) in grouped) {
                deliveries += GeofenceDelivery(destination.first, destination.second, fix.raw, fences)
            }
        }

        // Only the newest accepted fix can start a probe. Older fixes still contribute transitions.
        // Each fence pays for its own probes, so a fence in cooldown does not block another's.
        val ambiguous = budget.tryAcquire(nowMs, ambiguousFences.keys) { ambiguousFences.getValue(it) }
        val probes = if (ambiguous != null) {
            listOf(GeofenceProbeRequest(ownerPackage, GeofenceProbeReason.AMBIGUOUS, charge = ambiguous))
        } else {
            // Only the fences aiming at the chosen target are charged for it.
            val ready = approachTargets.filterKeys { budget.fenceReady(nowMs, it) }
            val target = ready.values.minOrNull()
            val charge = target?.let { t -> budget.tryAcquire(nowMs, ready.filterValues { it == t }.keys) }
            if (charge != null) listOf(GeofenceProbeRequest(ownerPackage, GeofenceProbeReason.APPROACH, target, charge)) else emptyList()
        }

        // Clear dwell probe backoff once all overdue dwells for this owner have resolved.
        val remainingOverdue = entries.values.any { it.owner.packageName == ownerPackage && isOverduePositiveDwell(it, nowMs) }
        if (!remainingOverdue) {
            rt.dwellProbeAttempts = 0
            rt.nextDwellProbeAtMs = null
        }

        cleanupEmptyRuntimes()
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            deliveries = deliveries,
            saved = savedByKey.values.toList(),
            removedKeys = removed,
            extraProbes = probes,
            allowImmediateRecovery = false,
        )
    }

    fun onSamplerCancelled(
        ownerPackage: String,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)

        val ownerRecord = entries.values.firstOrNull { it.owner.packageName == ownerPackage }
        if (ownerRecord == null) {
            cleanupEmptyRuntimes()
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        val access = env.ownerAccess(ownerRecord.owner)
        if (access == GeofenceOwnerAccess.REMOVED) {
            removeOwnerEntries(ownerPackage, removed)
            cleanupEmptyRuntimes()
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        val rt = runtimes.getOrPut(ownerPackage) { OwnerRuntime() }
        rt.lastPlan = null
        rt.clearTrack()
        if (!env.ownAvailable || access == GeofenceOwnerAccess.BLOCKED) {
            // Unavailability or temporary AppOps denial will be handled by buildOutcome without destroying entries.
            return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
        }

        // Transient sampler cancellation while permitted: keep entries and schedule bounded retry.
        val delayMs = backoffDelay(TRANSIENT_CANCEL_BACKOFF_MS, rt.recoveryAttempts)
        rt.recoveryAttempts = (rt.recoveryAttempts + 1).coerceAtMost(TRANSIENT_CANCEL_BACKOFF_MS.size)
        rt.recoveryRetryAtMs = safeAdd(nowMs, delayMs)

        return buildOutcome(nowMs, env, removedKeys = removed, allowImmediateRecovery = false)
    }

    fun onSamplerBindFailed(
        ownerPackage: String,
        nowMs: Long,
        env: GeofenceEnvironment,
    ): GeofenceStepOutcome<P, L, F> = onSamplerCancelled(ownerPackage, nowMs, env)

    fun onDeadline(nowMs: Long, env: GeofenceEnvironment): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            removedKeys = removed,
            allowImmediateRecovery = false,
            processDwellDeadlines = true,
        )
    }

    fun onEnvironmentChanged(nowMs: Long, env: GeofenceEnvironment): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            removedKeys = removed,
            allowImmediateRecovery = true,
            processDwellDeadlines = true,
        )
    }

    fun reconcile(nowMs: Long, env: GeofenceEnvironment): GeofenceStepOutcome<P, L, F> {
        val removed = mutableListOf<Pair<String, String>>()
        pruneExpired(nowMs, removed)
        return buildOutcome(
            nowMs = nowMs,
            env = env,
            removedKeys = removed,
            allowImmediateRecovery = true,
            processDwellDeadlines = false,
        )
    }

    private fun buildOutcome(
        nowMs: Long,
        env: GeofenceEnvironment,
        deliveries: List<GeofenceDelivery<P, L, F>> = emptyList(),
        saved: List<GeofenceRecord<P, F>> = emptyList(),
        removedKeys: MutableList<Pair<String, String>> = mutableListOf(),
        extraProbes: List<GeofenceProbeRequest> = emptyList(),
        allowImmediateRecovery: Boolean,
        processDwellDeadlines: Boolean = false,
    ): GeofenceStepOutcome<P, L, F> {
        val probeRequests = LinkedHashSet<GeofenceProbeRequest>(extraProbes)
        val distinctOwners = entries.values.map { it.owner }.distinctBy { it.packageName }

        // 1. Prune uninstallations, UID changes and revoked grants even if location is disabled.
        for (owner in distinctOwners) {
            if (env.ownerAccess(owner) == GeofenceOwnerAccess.REMOVED) {
                removeOwnerEntries(owner.packageName, removedKeys)
            }
        }
        cleanupEmptyRuntimes()

        if (entries.isEmpty()) {
            globalBlocked = false
            globalRecoveryAttempts = 0
            globalRecoveryRetryAtMs = null
            return GeofenceStepOutcome(
                deliveries = deliveries,
                saved = saved,
                removedKeys = removedKeys,
                probeRequests = emptyList(),
                desiredSamplers = emptyMap(),
                nextDeadlineElapsedMs = null,
                hasEntries = false,
            )
        }

        val activeOwners = entries.values.map { it.owner }.distinctBy { it.packageName }

        // 2. Handle global unavailability (microG own permission missing or system location disabled).
        if (!env.ownAvailable) {
            if (!globalBlocked) {
                globalBlocked = true
                globalRecoveryAttempts = 0
                globalRecoveryRetryAtMs = null
                for (owner in activeOwners) {
                    val rt = runtimes.getOrPut(owner.packageName) { OwnerRuntime() }
                    rt.clearTrack()
                    rt.lastPlan = null
                }
            }
            if (globalRecoveryRetryAtMs == null || globalRecoveryRetryAtMs!! <= nowMs) {
                val delayMs = backoffDelay(BLOCKED_RECOVERY_BACKOFF_MS, globalRecoveryAttempts)
                globalRecoveryAttempts = (globalRecoveryAttempts + 1).coerceAtMost(BLOCKED_RECOVERY_BACKOFF_MS.size)
                globalRecoveryRetryAtMs = safeAdd(nowMs, delayMs)
            }
            return GeofenceStepOutcome(
                deliveries = deliveries,
                saved = saved,
                removedKeys = removedKeys,
                probeRequests = emptyList(),
                desiredSamplers = emptyMap(),
                nextDeadlineElapsedMs = computeNextDeadlineElapsedMs(nowMs, envAvailable = false),
                hasEntries = true,
            )
        }

        // Global availability restored!
        val globalJustRestored = globalBlocked
        if (globalJustRestored) {
            onGlobalRestored(nowMs)
        }

        val desiredSamplers = LinkedHashMap<String, GeofenceSamplerRequest>()

        // 3. Reconcile each owner's permission state, recovery, dwell confirmation, and sampling plan.
        for (owner in activeOwners) {
            val pkg = owner.packageName
            val rt = runtimes.getOrPut(pkg) { OwnerRuntime() }
            val access = env.ownerAccess(owner)

            if (access == GeofenceOwnerAccess.BLOCKED) {
                if (!rt.blocked) {
                    rt.blocked = true
                    rt.clearTrack()
                    rt.lastPlan = null
                    rt.recoveryAttempts = 0
                    rt.recoveryRetryAtMs = null
                    rt.dwellProbeAttempts = 0
                    rt.nextDwellProbeAtMs = null
                }
                if (rt.recoveryRetryAtMs == null || rt.recoveryRetryAtMs!! <= nowMs) {
                    val delayMs = backoffDelay(BLOCKED_RECOVERY_BACKOFF_MS, rt.recoveryAttempts)
                    rt.recoveryAttempts = (rt.recoveryAttempts + 1).coerceAtMost(BLOCKED_RECOVERY_BACKOFF_MS.size)
                    rt.recoveryRetryAtMs = safeAdd(nowMs, delayMs)
                }
                continue
            }

            // Owner is ALLOWED and global is available.
            val ownerJustRestored = rt.blocked
            if (ownerJustRestored) {
                rt.blocked = false
                rt.recoveryAttempts = 0
                rt.recoveryRetryAtMs = null
                rt.minFixElapsedMs = maxOf(rt.minFixElapsedMs, nowMs)
                rt.dwellProbeAttempts = 0
                rt.nextDwellProbeAtMs = null
            }

            // Transient cancellation retry gate: wait until retry deadline unless an environment/add event occurred.
            val pendingRetry = rt.recoveryRetryAtMs
            if (pendingRetry != null) {
                if (allowImmediateRecovery || pendingRetry <= nowMs) {
                    rt.recoveryRetryAtMs = null
                } else {
                    continue
                }
            }

            if (ownerJustRestored || globalJustRestored) {
                probeRequests += GeofenceProbeRequest(pkg, GeofenceProbeReason.RECOVERY)
            }

            val ownerEntries = entries.values.filter { it.owner.packageName == pkg }
            if (processDwellDeadlines) {
                val overdueEntries = ownerEntries.filter { isOverduePositiveDwell(it, nowMs) }
                if (overdueEntries.isEmpty()) {
                    rt.dwellProbeAttempts = 0
                    rt.nextDwellProbeAtMs = null
                } else {
                    val newlyDue = overdueEntries.any { positiveDwellDeadlineMs(it)!! > rt.lastDwellProbeAtMs }
                    val retryDue = rt.nextDwellProbeAtMs != null && rt.nextDwellProbeAtMs!! <= nowMs
                    if (newlyDue || retryDue) {
                        probeRequests += GeofenceProbeRequest(pkg, GeofenceProbeReason.DWELL_CONFIRMATION)
                        rt.lastDwellProbeAtMs = nowMs
                        val attemptIndex = if (newlyDue && !retryDue) 0 else rt.dwellProbeAttempts
                        rt.dwellProbeAttempts = attemptIndex + 1
                        // Once the schedule is spent (an indoor stay whose fixes stay ambiguous), stop waking and
                        // wait for the sampler: a clearer fix, or indoor evidence, confirms the dwell on its own.
                        rt.nextDwellProbeAtMs = DWELL_PROBE_BACKOFF_MS.getOrNull(attemptIndex)?.let { safeAdd(nowMs, it) }
                    }
                }
            } else {
                val hasOverdue = ownerEntries.any { isOverduePositiveDwell(it, nowMs) }
                if (!hasOverdue) {
                    rt.dwellProbeAttempts = 0
                    rt.nextDwellProbeAtMs = null
                }
            }

            // Acquire ahead of a moving dwell. Keep the ordinary deadline and retry
            // path in case this overlaps another probe or the provider goes quiet.
            if (processDwellDeadlines && nowMs < rt.fastUntilMs) {
                val target = ownerEntries.mapNotNull { positiveDwellDeadlineMs(it) }
                    .filter { it > nowMs && it <= rt.fastUntilMs && it > rt.preparedDwellAtMs }
                    .minOrNull()
                if (target != null && target - nowMs <= DWELL_ACQUISITION_LEAD_MS) {
                    probeRequests += GeofenceProbeRequest(pkg, GeofenceProbeReason.DWELL_CONFIRMATION, target)
                    rt.preparedDwellAtMs = target
                }
            }

            val plan = samplingPlanFor(rt, ownerEntries, nowMs)
            rt.lastPlan = plan
            desiredSamplers[pkg] = GeofenceSamplerRequest(
                ownerPackage = pkg,
                plan = plan,
                minUpdateIntervalMs = if (nowMs < rt.fastUntilMs) FAST_PASSIVE_INTERVAL_MS else GEOFENCE_PASSIVE_MIN_UPDATE_INTERVAL_MS,
            )
        }

        return GeofenceStepOutcome(
            deliveries = deliveries,
            saved = saved,
            removedKeys = removedKeys,
            probeRequests = probeRequests.toList(),
            desiredSamplers = desiredSamplers,
            nextDeadlineElapsedMs = computeNextDeadlineElapsedMs(nowMs, envAvailable = true),
            hasEntries = entries.isNotEmpty(),
        )
    }

    private fun onGlobalRestored(nowMs: Long) {
        globalBlocked = false
        globalRecoveryAttempts = 0
        globalRecoveryRetryAtMs = null
        for (rt in runtimes.values) {
            rt.minFixElapsedMs = maxOf(rt.minFixElapsedMs, nowMs)
            rt.dwellProbeAttempts = 0
            rt.nextDwellProbeAtMs = null
        }
    }

    private fun samplingPlanFor(
        rt: OwnerRuntime<L>,
        ownerEntries: List<GeofenceRecord<P, F>>,
        nowMs: Long,
    ): GeofenceSamplingPlan {
        val responsiveness = ownerEntries.minOf {
            if (it.spec.notificationResponsiveness <= 0) {
                GEOFENCE_DEFAULT_RESPONSIVENESS_MS
            } else {
                it.spec.notificationResponsiveness.toLong()
            }
        }
        val prevPlan = rt.lastPlan
        val maxLocationAgeMs = maxOf(
            GEOFENCE_MIN_SAMPLING_LOCATION_AGE_MS,
            (prevPlan?.intervalMs ?: GEOFENCE_DEFAULT_RESPONSIVENESS_MS) * 3L,
        )
        val fix = rt.lastFix?.takeIf {
            val ageMs = nowMs - it.elapsedMs
            ageMs in 0L..maxLocationAgeMs && it.hasAccuracy && it.accuracy.isFinite() && it.accuracy >= 0f
        }
        if (fix == null) {
            return geofenceSamplingPlan(responsiveness, null, null, prevPlan?.priority).let {
                it.copy(intervalMs = maxOf(it.intervalMs, LocationManager.MAX_FINE_UPDATE_INTERVAL))
            }
        }
        val interval = ownerEntries.minOf { entry ->
            val distance = distanceMeters(fix.latitude, fix.longitude, entry.spec.latitude, entry.spec.longitude)
            val normal = geofenceIntervalForFix(entry.spec.notificationResponsiveness.toLong(), distance,
                fix.accuracy, entry.spec.radius, entry.state, nowMs).coerceAtLeast(LocationManager.MAX_FINE_UPDATE_INTERVAL)
            val approach = if (entry.state.inside != true) rt.motion?.approach(fix, entry.spec, nowMs) else null
            // With one point there is no bearing yet. Allow highway travel and
            // one acquisition window before the edge. Distant fences keep their normal cadence.
            if (rt.firstFix && entry.state.inside != true) {
                val travelMs = ((distance - entry.spec.radius - fix.accuracy) * 1000 / FIRST_FIX_TRAVEL_MPS).toLong()
                val next = (travelMs - GEOFENCE_CONFIRMATION_DURATION_MS) / 5_000L * 5_000L
                minOf(normal, next.coerceAtLeast(LocationManager.MAX_FINE_UPDATE_INTERVAL))
            } else minOf(normal, approach?.intervalMs ?: Long.MAX_VALUE)
        }
        return GeofenceSamplingPlan(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, interval)
    }

    private fun computeNextDeadlineElapsedMs(nowMs: Long, envAvailable: Boolean): Long? {
        var earliest: Long? = null
        fun consider(candidate: Long?) {
            if (candidate == null) return
            if (earliest == null || candidate < earliest!!) earliest = candidate
        }

        // 1. Finite expirations always apply, even while suspended.
        for (entry in entries.values) {
            if (entry.spec.expirationTime != Geofence.NEVER_EXPIRE) {
                consider(entry.spec.expirationTime)
            }
        }

        // 2. Global recovery deadline when microG permission or system location is unavailable.
        if (!envAvailable) {
            consider(globalRecoveryRetryAtMs)
            return earliest
        }

        // 3. Per-owner recovery retries and armed positive dwell deadlines.
        for ((pkg, rt) in runtimes) {
            if (rt.blocked || rt.recoveryRetryAtMs != null) {
                consider(rt.recoveryRetryAtMs)
                continue
            }
            // Restore the normal radio floor even when the provider stops delivering fixes.
            if ((rt.lastPlan?.intervalMs ?: Long.MAX_VALUE) < LocationManager.MAX_FINE_UPDATE_INTERVAL) {
                rt.lastFix?.let { consider(safeAdd(it.elapsedMs, GEOFENCE_APPROACH_LIFETIME_MS)) }
            }
            if (rt.fastUntilMs > nowMs) consider(rt.fastUntilMs)
            var hasUnprobedOverdue = false
            for (entry in entries.values) {
                if (entry.owner.packageName != pkg) continue
                val dwellAt = positiveDwellDeadlineMs(entry) ?: continue
                if (dwellAt > nowMs) {
                    if (dwellAt <= rt.fastUntilMs && dwellAt > rt.preparedDwellAtMs) {
                        consider(maxOf(nowMs, dwellAt - DWELL_ACQUISITION_LEAD_MS))
                    } else consider(dwellAt)
                } else if (dwellAt > rt.lastDwellProbeAtMs) {
                    hasUnprobedOverdue = true
                }
            }
            if (hasUnprobedOverdue) {
                consider(nowMs)
            } else {
                consider(rt.nextDwellProbeAtMs)
            }
        }
        return earliest
    }

    private fun pruneExpired(nowMs: Long, removedKeys: MutableList<Pair<String, String>>) {
        val expired = entries.values.filter { isExpired(it.spec, nowMs) }.map { it.key }
        for (key in expired) {
            if (entries.remove(key) != null) removedKeys += key
        }
        cleanupEmptyRuntimes()
        probeBudgets.values.removeAll { it.isIdle(nowMs) }
    }

    private fun removeOwnerEntries(ownerPackage: String, removedKeys: MutableList<Pair<String, String>>) {
        val matching = entries.values.filter { it.owner.packageName == ownerPackage }.map { it.key }
        for (key in matching) {
            if (entries.remove(key) != null) removedKeys += key
        }
    }

    private fun cleanupEmptyRuntimes() {
        val activePackages = entries.values.map { it.owner.packageName }.toSet()
        runtimes.keys.retainAll(activePackages)
        diagnostics.keys.retainAll(entries.keys)
        for ((pkg, budget) in probeBudgets) {
            budget.retain(entries.keys.filter { it.first == pkg }.mapTo(HashSet()) { it.second })
        }
    }

    private fun recordDiagnostics(entry: GeofenceRecord<P, F>, fix: GeofenceFix<L>, distance: Float) {
        val previous = diagnostics[entry.key] ?: GeofenceDiagnostics()
        val ambiguous = geofenceClassify(distance, fix.accuracy, entry.spec.radius, entry.state.inside) ==
            GeofenceClassification.AMBIGUOUS
        diagnostics[entry.key] = previous.copy(
            ambiguousCount = if (ambiguous && previous.ambiguousCount < Int.MAX_VALUE) previous.ambiguousCount + 1 else previous.ambiguousCount,
            lastAccuracyM = fix.accuracy,
            lastDistanceM = distance.takeIf { it.isFinite() },
            lastFixAtMs = fix.timeMs.coerceAtLeast(0L),
        )
    }

    private fun shouldPreserveState(
        previous: GeofenceRecord<P, F>?,
        owner: GeofenceOwner,
        destination: P,
        spec: GeofenceSpec,
        nowMs: Long,
    ): Boolean {
        if (previous == null) return false
        if (isExpired(previous.spec, nowMs)) return false
        return previous.owner.uid == owner.uid &&
            previous.destination == destination &&
            previous.spec.regionType == spec.regionType &&
            previous.spec.latitude == spec.latitude &&
            previous.spec.longitude == spec.longitude &&
            previous.spec.radius == spec.radius &&
            previous.spec.transitionTypes == spec.transitionTypes &&
            previous.spec.loiteringDelay == spec.loiteringDelay
    }

    private fun positiveDwellDeadlineMs(entry: GeofenceRecord<P, F>): Long? {
        if (entry.state.inside != true || entry.state.dwelled || !entry.state.dwellArmed) return null
        if (entry.spec.transitionTypes and Geofence.GEOFENCE_TRANSITION_DWELL == 0) return null
        if (entry.spec.loiteringDelay <= 0) return null
        // Continued indoor evidence cannot confirm a positive dwell before trial end. A
        // measured, confident fix can still settle the stay (and earn dwell) at any time.
        val delay = if (entry.state.enteredViaIndoor) {
            maxOf(entry.spec.loiteringDelay.toLong(), GEOFENCE_INDOOR_ENTRY_TRIAL_MS)
        } else entry.spec.loiteringDelay.toLong()
        return safeAdd(entry.state.enteredAt, delay)
    }

    private fun isOverduePositiveDwell(entry: GeofenceRecord<P, F>, nowMs: Long): Boolean {
        val dwellAt = positiveDwellDeadlineMs(entry) ?: return false
        return dwellAt <= nowMs
    }

    private fun isExpired(spec: GeofenceSpec, nowMs: Long): Boolean =
        spec.expirationTime != Geofence.NEVER_EXPIRE && spec.expirationTime <= nowMs

    private fun isValidSpec(spec: GeofenceSpec): Boolean =
        spec.requestId.isNotBlank() &&
            spec.requestId.length <= 100 &&
            spec.latitude.isFinite() && spec.latitude in -90.0..90.0 &&
            spec.longitude.isFinite() && spec.longitude in -180.0..180.0 &&
            spec.radius.isFinite() && spec.radius > 0f &&
            spec.transitionTypes and 7 != 0 &&
            spec.transitionTypes and 7 == spec.transitionTypes &&
            (spec.transitionTypes and Geofence.GEOFENCE_TRANSITION_DWELL == 0 || spec.loiteringDelay >= 0) &&
            spec.regionType == 1

    private fun isValidAndFreshFix(fix: GeofenceFix<L>, nowMs: Long): Boolean {
        if (!fix.hasAccuracy || !fix.accuracy.isFinite() || fix.accuracy < 0f) return false
        if (!fix.latitude.isFinite() || fix.latitude !in -90.0..90.0) return false
        if (!fix.longitude.isFinite() || fix.longitude !in -180.0..180.0) return false
        val ageMs = nowMs - fix.elapsedMs
        return ageMs in 0L..GEOFENCE_MAX_FIX_AGE_MS
    }
}

private fun backoffDelay(schedule: LongArray, attemptIndex: Int): Long =
    schedule[attemptIndex.coerceIn(0, schedule.lastIndex)]

private fun safeAdd(a: Long, b: Long): Long {
    if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
    if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
    return a + b
}

internal fun haversineDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
    val earthRadiusM = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
        sin(dLon / 2) * sin(dLon / 2)
    val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    return (earthRadiusM * c).toFloat()
}
