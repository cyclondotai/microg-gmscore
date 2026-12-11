/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastStatusCodes
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastProbeResult
import org.microg.gms.cast.protocol.CastTcpProber
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

private const val TAG = "GmsCastAvailability"

/**
 * Finds out what receivers can do for those who look for receivers, by asking them.
 *
 * Everything happens on the thread of [handler], which also is where all methods have to be called. Only [prober] is called by
 * [executor].
 *
 * @param onChanged when there are new answers
 */
internal class CastAppAvailability(
    private val handler: Handler,
    private val executor: Executor,
    private val cache: CastAppAvailabilityCache,
    private val prober: Prober,
    private val onChanged: () -> Unit
) {
    fun interface Prober {
        /** May block, see [CastTcpProber.probe]. */
        fun probe(deviceId: String, host: String, port: Int, criteria: Collection<String>): CastProbeResult
    }

    private class Receiver(var device: CastDevice) {
        /** The last answer to each criterion, no matter how old. */
        val answers = HashMap<String, Boolean>()

        /** The last time it did tell about a criterion that is not in the cache. */
        val answerTimes = HashMap<String, Long>()

        /** What it was asked for but did not tell. */
        val unanswered = HashSet<String>()
        var isProbing = false

        /** How often it did not tell in a row. */
        var failures = 0

        /** When it may be asked again. */
        var notBefore = 0L
        var retry: Runnable? = null
    }

    private val receivers = HashMap<String, Receiver>()
    private var criteria: Set<String> = emptySet()

    /**
     * Asks the receivers for everything that is not known yet.
     *
     * @param criteria see [CastProbeResult.matchedCriteria]
     */
    fun update(devices: Collection<CastDevice>, criteria: Set<String>) {
        this.criteria = criteria
        val candidates = devices.filter { isProbed(it) }.associateBy { it.deviceId }
        (receivers.keys - candidates.keys).forEach { id -> receivers.remove(id)?.let { cancelRetry(it) } }
        for ((id, device) in candidates) {
            val receiver = receivers.getOrPut(id) { Receiver(device) }
            if (receiver.device.address != device.address || receiver.device.servicePort != device.servicePort) {
                // It probably was not reachable because of that
                receiver.failures = 0
                receiver.notBefore = 0
                cancelRetry(receiver)
            }
            receiver.device = device
            probe(receiver)
        }
    }

    /** Whether the receiver fulfills the criterion, `null` if it was not asked yet. */
    fun isSupported(device: CastDevice, criterion: String): Boolean? {
        if (!isProbed(device)) return true
        val receiver = receivers[device.deviceId] ?: return null
        // If it can't be asked, it is better to offer it in vain than to hide it
        return receiver.answers[criterion] ?: if (criterion in receiver.unanswered) true else null
    }

    fun clear() = update(emptyList(), emptySet())

    private fun probe(receiver: Receiver) {
        val deviceId = receiver.device.deviceId
        for (criterion in criteria) cache.get(deviceId, criterion)?.let { receiver.answers[criterion] = it }
        if (receiver.isProbing) return
        val unknown = criteria.filter { isUnknown(receiver, it) }
        if (unknown.isEmpty()) return
        val wait = receiver.notBefore - SystemClock.elapsedRealtime()
        if (wait > 0) {
            if (receiver.retry == null) receiver.retry = Runnable {
                receiver.retry = null
                probe(receiver)
            }.also { handler.postDelayed(it, wait) }
            return
        }
        cancelRetry(receiver)
        receiver.isProbing = true
        val host = receiver.device.address
        val port = receiver.device.servicePort
        executor.execute {
            val result = try {
                prober.probe(deviceId, host, port, unknown)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to probe", e)
                CastProbeResult(CastStatusCodes.NETWORK_ERROR)
            }
            handler.post {
                receiver.isProbing = false
                if (receivers[deviceId] === receiver) onProbed(receiver, unknown, result)
            }
        }
    }

    private fun isUnknown(receiver: Receiver, criterion: String): Boolean =
        if (criterion.startsWith(CastTcpProber.NAMESPACE_CRITERION_PREFIX)) {
            val time = receiver.answerTimes[criterion]
            time == null || SystemClock.elapsedRealtime() - time >= NAMESPACE_MAX_AGE_MS
        } else {
            cache.get(receiver.device.deviceId, criterion) == null
        }

    private fun onProbed(receiver: Receiver, asked: List<String>, result: CastProbeResult) {
        val deviceId = receiver.device.deviceId
        val now = SystemClock.elapsedRealtime()
        // Nobody can use it until it is set up
        val isNotSetUp = result.eurekaInfo?.isTosAccepted == false
        val matched = result.matchedCriteria(asked)
        for (criterion in asked) {
            val isNamespace = criterion.startsWith(CastTcpProber.NAMESPACE_CRITERION_PREFIX)
            val isAnswered = isNotSetUp || if (isNamespace) result.isSuccess else criterion in result.appAvailability
            if (!isAnswered) {
                receiver.unanswered.add(criterion)
                continue
            }
            receiver.unanswered.remove(criterion)
            receiver.answers[criterion] = criterion in matched
            if (isNamespace) receiver.answerTimes[criterion] = now else cache.putAll(deviceId, mapOf(criterion to (criterion in matched)))
        }
        if (isNotSetUp) {
            // Once it is, this should be noticed earlier than the cache would allow
            cache.remove(deviceId)
            receiver.answerTimes.clear()
            receiver.notBefore = now + RETRY_DELAYS_MS.last()
        } else if (asked.any { it in receiver.unanswered }) {
            Log.d(TAG, "No answer from receiver: ${result.statusCode}")
            receiver.notBefore = now + RETRY_DELAYS_MS[receiver.failures.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
            receiver.failures++
        } else {
            receiver.notBefore = 0
            receiver.failures = 0
        }
        // There may be more to ask for meanwhile
        probe(receiver)
        onChanged()
    }

    private fun cancelRetry(receiver: Receiver) {
        receiver.retry?.let { handler.removeCallbacks(it) }
        receiver.retry = null
    }

    /** Groups are not asked, as they can do everything their members can do. */
    private fun isProbed(device: CastDevice) = !device.hasCapability(CastDevice.CAPABILITY_MULTIZONE_GROUP)

    companion object {
        /** How long to wait until a receiver that did not tell is asked again. */
        internal val RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 60_000L, 300_000L)

        /** The app on a receiver changes more often than what apps it can run. */
        private val NAMESPACE_MAX_AGE_MS = TimeUnit.MINUTES.toMillis(1)
    }
}
